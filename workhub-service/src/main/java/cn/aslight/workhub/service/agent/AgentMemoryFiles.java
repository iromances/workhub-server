package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.runtime.PrivateFiles;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 平台版本、迁移和原生投影共用的文件格式与路径约束。 */
final class AgentMemoryFiles {
    static final int MAX_BODY = 256 * 1024;
    static final int MAX_FILE = MAX_BODY + 8192;
    static final String INDEX = "MEMORY.md";
    static final String SHARED = "wh-shared-";
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final Pattern TYPE = Pattern.compile("[A-Za-z0-9_:-]{1,64}");
    private static final ServerFileContentMasker MASK = new ServerFileContentMasker();

    private AgentMemoryFiles() {}

    static String id() { return UUID.randomUUID().toString(); }

    static String key(String input) {
        if (input == null || !NAME.matcher(input).matches()) throw bad("无效的存储标识");
        return input;
    }

    static String name(String input) {
        String s = input == null ? "" : input.strip();
        if (s.endsWith(".md")) s = s.substring(0, s.length() - 3);
        if (!NAME.matcher(s).matches() || "MEMORY".equalsIgnoreCase(s)
                || s.toLowerCase(Locale.ROOT).startsWith(SHARED)) {
            throw bad("记忆名称须由 1 到 100 个字母、数字、下划线或短横线组成，且不能使用保留名称");
        }
        return s;
    }

    static void checkContent(String text) {
        if (text.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw bad("无效的 UTF-8 内容");
        if (!MASK.mask(text).equals(text)) throw sensitive();
    }

    record Body(String name, String description, String type, String content) {
        Body {
            name = AgentMemoryFiles.name(name);
            description = description == null ? "" : description.strip().replaceAll("[\\r\\n]+", " ");
            type = type == null || type.isBlank() ? "reference" : type.strip();
            if (description.length() > 500 || !TYPE.matcher(type).matches()) throw bad("记忆说明过长或类型不合法");
            if (content != null) content = content.replace("\r\n", "\n");
            if (content == null || content.isBlank() || bytes(content).length > MAX_BODY) {
                throw bad("记忆正文不能为空或超过 256 KiB");
            }
            checkContent(name + "\n" + description + "\n" + type + "\n" + content);
        }

        byte[] markdown(String alias) {
            return bytes("---\nname: " + alias + "\ndescription: " + description
                    + "\nmetadata:\n  node_type: memory\n  type: " + type + "\n---\n\n"
                    + content + "\n");
        }

        String indexLine(String alias) {
            String title = description.isBlank() ? alias : description.replace("[", "［").replace("]", "］");
            return "\n- [" + title + "](" + alias + ".md)";
        }
    }

    static Body parse(String name, byte[] data) {
        String raw = utf8(data).replace("\r\n", "\n");
        String description = "", type = "reference";
        if (raw.startsWith("---\n")) {
            int end = raw.indexOf("\n---\n", 4);
            if (end < 0) throw bad("记忆头部格式不完整");
            for (String field : raw.substring(4, end).split("\n")) {
                if (field.startsWith("description:")) description = field.substring(12).strip();
                if (field.stripLeading().startsWith("type:")) type = field.strip().substring(5).strip();
            }
            raw = raw.substring(end + 5);
            if (raw.startsWith("\n")) raw = raw.substring(1);
        }
        if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
        return new Body(name, description, type, raw);
    }

    static String utf8(byte[] data) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException ex) {
            throw bad("记忆必须为 UTF-8 文件");
        }
    }

    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static String hash(String text) { return hash(bytes(text)); }
    static String hash(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String scopeKey(AgentScope scope) {
        return scope == null ? "private" : hash(scope.businessLineCode() + "\0" + scope.environmentCode());
    }

    static String slug(Path work) {
        Path path = work.toAbsolutePath().normalize();
        String identity = path.toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            identity = identity.toLowerCase(Locale.ROOT);
        }
        return path.getFileName().toString().replaceAll("[^A-Za-z0-9_-]", "-") + "-" + hash(identity).substring(0, 16);
    }

    static Path nativeDirectory(Path workspace) {
        return workspace.resolve("storage/cli/memories/projects").resolve(slug(workspace.resolve("work"))).resolve("memory");
    }

    private static Path within(Path root, Path target) {
        root = root.toAbsolutePath().normalize();
        Path p = target.toAbsolutePath().normalize();
        if (!p.startsWith(root)) throw denied();
        // Windows Path 比较默认忽略大小写，不能让调用者在大小写敏感目录中替换可信前缀。
        return HostTools.windows() ? root.resolve(root.relativize(p)) : p;
    }

    /** 调用者给出可信根。所有路径分量都要检查，最后一个文件再以 NOFOLLOW 打开。 */
    static Path checked(Path root, Path target) {
        Path p = within(root, target);
        if (HostTools.windows()) {
            WindowsAgentFiles.checkTarget(p);
            return p;
        }
        root = root.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)) throw denied();
        Path cursor = root;
        for (Path name : root.relativize(p)) {
            cursor = cursor.resolve(name);
            if (Files.isSymbolicLink(cursor)) throw denied();
        }
        return p;
    }

    static byte[] read(Path root, Path file, int max) {
        if (HostTools.windows()) return WindowsAgentFiles.read(within(root, file), max);
        Path p = checked(root, file);
        try {
            if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) throw unavailable();
            if (p.getFileSystem().supportedFileAttributeViews().contains("unix")
                    && ((Number) Files.getAttribute(p, "unix:nlink", NOFOLLOW_LINKS)).intValue() != 1) throw denied();
            try (var input = Files.newInputStream(p, NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(max + 1);
                if (bytes.length > max) throw bad("文件超过上限");
                return bytes;
            }
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    /**
     * 运行中的 CLI 仍可重命名自己工位的子目录。以工位根的目录描述符为锚逐段打开，
     * 避免路径检查通过后把某级目录改成链接。无法相对描述符安全打开则不读取产出。
     */
    static byte[] readLive(Path work, Path file, int max) {
        Path target = HostTools.windows() ? within(work, file) : checked(work, file);
        Path attempt = work.getParent();
        Path relative = attempt.relativize(target);
        if (relative.getNameCount() < 2 || relative.getNameCount() > 64 || !relative.startsWith("work")) throw denied();
        if (HostTools.windows()) return WindowsAgentFiles.read(target, max);
        try (var stream = Files.newDirectoryStream(attempt)) {
            if (!(stream instanceof SecureDirectoryStream<Path> secure)) throw isolation();
            return readRelative(secure, relative, target, max);
        } catch (IOException | UnsupportedOperationException ex) {
            throw unavailable();
        }
    }

    private static byte[] readRelative(SecureDirectoryStream<Path> dir, Path relative, Path target, int max) throws IOException {
        if (relative.getNameCount() > 1) {
            try (var child = dir.newDirectoryStream(relative.getName(0), NOFOLLOW_LINKS)) {
                return readRelative(child, relative.subpath(1, relative.getNameCount()), target, max);
            }
        }
        var view = dir.getFileAttributeView(relative, java.nio.file.attribute.BasicFileAttributeView.class, NOFOLLOW_LINKS);
        if (view == null) throw denied();
        var attrs = view.readAttributes();
        if (!attrs.isRegularFile() || attrs.fileKey() == null || !target.getFileSystem().supportedFileAttributeViews().contains("unix")
                || ((Number) Files.getAttribute(target, "unix:nlink", NOFOLLOW_LINKS)).intValue() != 1) throw denied();
        try (var channel = dir.newByteChannel(relative, java.util.Set.of(StandardOpenOption.READ, NOFOLLOW_LINKS));
             var input = java.nio.channels.Channels.newInputStream(channel)) {
            if (channel.size() > max) throw bad("文件超过上限");
            byte[] data = input.readNBytes(max + 1);
            if (data.length > max) throw bad("文件超过上限");
            var after = view.readAttributes();
            if (!attrs.fileKey().equals(after.fileKey()) || !attrs.lastModifiedTime().equals(after.lastModifiedTime())
                    || data.length != attrs.size() || after.size() != attrs.size()) throw denied();
            return data;
        }
    }

    static Path directory(Path root, Path dir) {
        try {
            return PrivateFiles.directory(checked(root, dir));
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    static void write(Path root, Path file, byte[] data) {
        try {
            PrivateFiles.writeNew(checked(root, file), data);
        } catch (IOException ex) {
            throw unavailable();
        }
    }

    static void removeTree(Path path) throws IOException {
        if (HostTools.windows()) {
            WindowsAgentFiles.removeTree(path);
            return;
        }
        if (Files.notExists(path, NOFOLLOW_LINKS)) return;
        try (var stream = Files.walk(path)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
