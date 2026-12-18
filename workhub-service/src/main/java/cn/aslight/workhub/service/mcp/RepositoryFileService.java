package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.runtime.WorkhubPaths;
import cn.aslight.workhub.service.intake.GitlabSnapshotService;
import cn.aslight.workhub.service.intake.WorkhubDocumentStore;
import cn.aslight.workhub.service.runtime.InstanceDirectories;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地代码仓库只读文件服务。仅在 workhub.mcp.repository-read-roots 白名单内提供
 * 列目录、读文本、固定串搜索三种只读能力；空白名单即整体关闭，AI 不得自行扩展。
 */
@Component
public class RepositoryFileService {

    private static final int DEFAULT_MAX_DEPTH = 6;
    private static final int LIMIT_MAX_DEPTH = 12;
    private static final int DEFAULT_MAX_ENTRIES = 200;
    private static final int LIMIT_MAX_ENTRIES = 2000;
    private static final int DEFAULT_MAX_BYTES = 256 * 1024;
    private static final int LIMIT_MAX_BYTES = 1024 * 1024;
    private static final int DEFAULT_MAX_MATCHES = 30;
    private static final int LIMIT_MAX_MATCHES = 100;
    private static final int SEARCH_FILE_LIMIT = 2 * 1024 * 1024;

    private final List<Path> readRoots;
    private final WorkhubDocumentStore documents;
    private final InstanceDirectories directories;
    private final Path snapshot;

    @org.springframework.beans.factory.annotation.Autowired
    public RepositoryFileService(@Value("${workhub.mcp.repository-read-roots:}") String roots,
                                 InstanceDirectories directories, WorkhubDocumentStore documents) {
        this.documents = documents;
        this.directories = directories;
        this.snapshot = null;
        this.readRoots = parseRoots(roots, directories.repositories);
    }

    public RepositoryFileService(String roots) {
        this(roots, InstanceDirectories.defaults(), null);
    }

    private RepositoryFileService(RepositoryFileService parent, Path root) throws IOException {
        this.directories = parent.directories;
        this.documents = null;
        if (Files.isSymbolicLink(root)) throw new IllegalArgumentException("快照根目录不能是符号链接");
        this.snapshot = root.toRealPath();
        this.readRoots = List.of(snapshot);
    }

    /** 按原仓库逻辑位置匹配白名单，不把存储快照的目录加入全局白名单。 */
    boolean allowsProject(String projectPath) {
        Path project = WorkhubPaths.namespace(directories.repositories, projectPath);
        return readRoots.stream().anyMatch(root -> project.startsWith(root) && !Files.isSymbolicLink(root));
    }

    RepositoryFileService snapshotView(Path root) throws IOException {
        return new RepositoryFileService(this, root);
    }

    boolean isStandardsPath(String rawPath) {
        Path path = Path.of(rawPath).normalize();
        if (!path.isAbsolute() || !path.startsWith(directories.standards) || Files.isSymbolicLink(directories.standards)
                || overlaps(path, directories.repositories) || readRoots.stream().noneMatch(root ->
                path.startsWith(root) && !path.equals(root) && !Files.isSymbolicLink(root))) return false;
        try {
            // 规范目录可能包含仓库根。禁止从其上级递归扫描，也防止两个配置通过别名指向同一目录。
            Path real = path.toRealPath();
            return real.startsWith(directories.standards.toRealPath())
                    && !overlaps(real, realLocation(directories.repositories));
        } catch (IOException ex) {
            return false;
        }
    }

    private static boolean overlaps(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    /** 首次使用前仓库根可以尚未创建。解析已有父目录，保留 /var 等系统目录别名的真实位置。 */
    private static Path realLocation(Path path) throws IOException {
        Path parent = path;
        while (parent.getParent() != null && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
            parent = parent.getParent();
        }
        return parent.toRealPath().resolve(parent.relativize(path));
    }

    static void validateRelativePath(String rawPath) {
        if (".".equals(rawPath)) return;
        if (rawPath == null || rawPath.isBlank() || rawPath.contains("\\") || rawPath.contains(":")
                || rawPath.indexOf('\0') >= 0 || rawPath.startsWith("/")) {
            throw new IllegalArgumentException("请提供仓库内相对路径，根目录使用 .");
        }
        for (String part : rawPath.split("/", -1)) {
            if (part.isBlank() || part.endsWith(".") || part.endsWith(" ") || hidden(part, true)) {
                throw new IllegalArgumentException("仓库相对路径含非法目录段");
            }
        }
    }

    private static boolean hidden(String part, boolean inSnapshot) {
        return ".git".equalsIgnoreCase(part) || GitlabSnapshotService.CACHE_DIRECTORY.equalsIgnoreCase(part)
                || (inSnapshot && part.toLowerCase(java.util.Locale.ROOT).startsWith(".workhub-"));
    }

    private String display(Path path) {
        if (snapshot == null) return path.toString();
        return snapshot.equals(path) ? "." : snapshot.relativize(path).toString().replace('\\', '/');
    }

    public boolean enabled() {
        return !readRoots.isEmpty();
    }

    public Map<String, Object> list(String rawPath, Integer maxDepth, Integer maxEntries) throws IOException {
        Path directory = requireAllowedDirectory(rawPath);
        int depth = bounded(nonNegativeOrDefault(maxDepth, DEFAULT_MAX_DEPTH), LIMIT_MAX_DEPTH);
        int entries = bounded(nonNegativeOrDefault(maxEntries, DEFAULT_MAX_ENTRIES), LIMIT_MAX_ENTRIES);
        List<Map<String, Object>> items = new ArrayList<>();
        boolean truncated = scan(directory, depth, (path, attributes) -> {
            if (items.size() == entries) return true;
            items.add(Map.of("path", display(path), "directory", attributes.isDirectory()));
            return false;
        });
        items.sort(Comparator.comparing(item -> item.get("path").toString()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", display(directory));
        result.put("truncated", truncated);
        result.put("entries", items);
        return result;
    }

    public Map<String, Object> readTextFile(String rawPath, Integer maxBytes) throws IOException {
        Path file = requireAllowedRegularFile(rawPath);
        int limit = bounded(nonNegativeOrDefault(maxBytes, DEFAULT_MAX_BYTES), LIMIT_MAX_BYTES);
        long size = Files.size(file);
        if (size > limit) throw new IllegalArgumentException("文件超过读取上限 " + limit + " 字节: " + display(file));
        String text = readUtf8(file, limit);
        if (text == null) throw new IllegalArgumentException("仅支持限制大小内的 UTF-8 文本: " + display(file));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", display(file));
        result.put("bytes", size);
        result.put("content", text);
        return result;
    }

    public Map<String, Object> searchText(String rawPath, String keyword, Integer maxMatches) throws IOException {
        Path directory = requireAllowedDirectory(rawPath);
        if (keyword == null || keyword.isBlank()) throw new IllegalArgumentException("keyword 不能为空");
        int limit = bounded(nonNegativeOrDefault(maxMatches, DEFAULT_MAX_MATCHES), LIMIT_MAX_MATCHES);
        List<Map<String, Object>> matches = new ArrayList<>();
        boolean truncated = scan(directory, LIMIT_MAX_DEPTH, (file, attributes) -> {
            if (!attributes.isRegularFile() || attributes.size() > SEARCH_FILE_LIMIT) return false;
            String text = readUtf8(file, SEARCH_FILE_LIMIT);
            if (text == null) return false;
            int line = 1, cursor = 0, index = 0;
            while ((index = text.indexOf(keyword, index)) >= 0) {
                if (matches.size() >= limit) return true;
                while (cursor < index) if (text.charAt(cursor++) == '\n') line++;
                matches.add(Map.of("path", display(file), "line", line));
                index += keyword.length();
            }
            return false;
        });
        return Map.of("root", display(directory), "truncated", truncated, "matches", matches);
    }

    @FunctionalInterface
    private interface EntryVisitor {
        boolean stop(Path path, BasicFileAttributes attributes) throws IOException;
    }

    /** 不跟随软链接，目录和搜索共用边界，遇到 Git 内部目录跳过整棵子树。 */
    private boolean scan(Path root, int depth, EntryVisitor visitor) throws IOException {
        if (depth == 0) return false;
        class Walker extends SimpleFileVisitor<Path> {
            boolean truncated;

            private FileVisitResult visit(Path path, BasicFileAttributes attributes) throws IOException {
                if (root.equals(path)) return FileVisitResult.CONTINUE;
                if (hidden(path.getFileName().toString(), snapshot != null)
                        || (!attributes.isDirectory() && !attributes.isRegularFile())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                truncated = visitor.stop(path, attributes);
                return truncated ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                return visit(path, attrs);
            }

            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                return visit(path, attrs);
            }
        }
        Walker walker = new Walker();
        Files.walkFileTree(root, java.util.Set.of(), depth, walker);
        return walker.truncated;
    }

    private Path requireAllowedDirectory(String rawPath) throws IOException {
        Path path = requireAllowed(rawPath, true);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("路径不是目录: " + display(path));
        return path;
    }

    private Path requireAllowedRegularFile(String rawPath) throws IOException {
        Path path = requireAllowed(rawPath, false);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("路径不是普通文件: " + display(path));
        return path;
    }

    private Path requireAllowed(String rawPath, boolean directory) throws IOException {
        if (rawPath == null || rawPath.isBlank()) throw new IllegalArgumentException("path 不能为空");
        if (snapshot != null) validateRelativePath(rawPath);
        Path path = snapshot == null ? Path.of(rawPath).toAbsolutePath().normalize() : snapshot.resolve(rawPath).normalize();
        if (snapshot == null) {
            for (Path name : path) {
                if (hidden(name.toString(), false)) throw new IllegalArgumentException("禁止读取 Git 内部目录");
            }
        }
        if (rawPath.indexOf('\0') >= 0) throw new IllegalArgumentException("路径非法");
        for (Path root : readRoots) {
            if (path.startsWith(root) && (snapshot != null || !path.equals(root))) {
                if (Files.isSymbolicLink(root)) throw new IllegalArgumentException("仓库读取根目录不能是符号链接");
                Path part = root;
                for (Path name : root.relativize(path)) {
                    part = part.resolve(name);
                    if (Files.isSymbolicLink(part)) throw new IllegalArgumentException("仓库读取路径不能经过符号链接");
                }
                if (documents != null) documents.refreshAuthorizedPath(path, directory);
                Path realRoot = root.toRealPath();
                Path real = path.toRealPath();
                if (!real.startsWith(realRoot) || (snapshot == null && real.equals(realRoot))) {
                    throw new IllegalArgumentException("路径越过 repository-read-roots 白名单");
                }
                return real;
            }
        }
        throw new IllegalArgumentException("路径不在 repository-read-roots 白名单内: " + display(path));
    }

    /** 直接读取和搜索使用同一文本判定，打开文件时再次限制字节数并拒绝链接。 */
    private static String readUtf8(Path file, int limit) throws IOException {
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) return null;
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return text.indexOf('\0') < 0 ? text : null;
        } catch (CharacterCodingException malformed) {
            return null;
        }
    }

    private static List<Path> parseRoots(String roots, Path repositories) {
        if (roots == null || roots.isBlank()) return List.of();
        List<Path> parsed = new ArrayList<>();
        for (String part : roots.split("[,;]")) {
            part = part.trim();
            if (part.isEmpty() || part.equals("@workhub-docs")) continue;
            if (part.equals("@repositories")) {
                parsed.add(repositories);
                continue;
            }
            parsed.add(Path.of(part.trim()).toAbsolutePath().normalize());
        }
        return List.copyOf(parsed);
    }

    private static int nonNegativeOrDefault(Integer value, int fallback) {
        return value == null || value < 0 ? fallback : value;
    }

    private static int bounded(int value, int limit) {
        return Math.min(value, limit);
    }
}
