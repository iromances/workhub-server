package cn.aslight.workhub.service.im;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.service.agent.AgentWorkspaceService;
import cn.aslight.workhub.service.im.ImAgentClient.ImAttachment;
import cn.aslight.workhub.service.im.ImAgentClient.ImDownloadedFile;
import cn.aslight.workhub.service.im.ImTaskPromptBuilder.Attachment;
import cn.aslight.workhub.service.runtime.PrivateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 平台任务触发消息里的附件（REQ-f28567e3 T-09，Design 3.6「给数字员工的输入」）：从平台的 /files/{fileId} 下载到该员工工作区的
 * {@code im/<任务号>/}，核对平台给的校验值，文本类的内容取出来给 {@link ImTaskPromptBuilder} 放进输入；任务结束后清理。
 *
 * <p>下载不了、没下完整、校验值对不上、写不进工作区，都抛 {@link AttachmentException}：任务按失败交回，数字员工不运行。
 * 平台本身调不通时原样抛 {@link ImAgentClientException}，由任务处理决定稍后再试。
 * 附件是群成员上传的文件，这里只把它当字节存下来、当文本读出来，不执行、不解析；日志里只记任务号和文件数。
 *
 * <p>数字员工的每一轮在自己的隔离目录里运行（{@code AgentMemoryWorkspace}），按设计写在工作区里的路径在那一轮里通常打不开，
 * 所以文本类附件的内容同时直接写进输入；图片、表格、压缩包这类文件本轮读不了，输入里会如实说明。
 */
@Component
public class ImTaskAttachments {

    /** 附件取不到或校验没过。消息可以直接发到群里，不含路径和文件内容。 */
    public static final class AttachmentException extends RuntimeException {
        AttachmentException(String message) {
            super(message);
        }
    }

    /** 员工工作区下放平台任务附件的目录名。 */
    static final String DIRECTORY = "im";
    private static final String MISMATCH = " 下载后与平台给的校验值对不上，文件可能已经损坏";
    private static final String UNRECOGNIZED = " 的校验值不是认得的写法，没法核对";
    private static final int FILE_NAME_LENGTH = 120;
    private static final int DIRECTORY_NAME_LENGTH = 64;
    /** 控制字符（制表、换行、回车除外）超过这个比例就不当文本。 */
    private static final double CONTROL_RATIO_LIMIT = 0.05;
    private static final Set<String> TEXT_TYPES = Set.of("application/json", "application/xml", "application/javascript",
            "application/x-yaml", "application/yaml", "application/sql", "application/x-sh", "application/x-shellscript",
            "text/csv", "application/csv");
    private static final List<String> BINARY_TYPE_PREFIXES = List.of("image/", "audio/", "video/", "font/");
    private static final Set<String> BINARY_TYPES = Set.of("application/pdf", "application/zip", "application/x-zip-compressed",
            "application/octet-stream", "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
            "application/gzip", "application/x-rar-compressed", "application/x-7z-compressed", "application/java-archive");
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "md", "markdown", "csv", "tsv", "json", "xml", "log", "yml",
            "yaml", "ini", "properties", "conf", "config", "sql", "java", "py", "js", "ts", "tsx", "jsx", "html", "htm", "css",
            "scss", "sh", "bat", "ps1", "go", "rs", "c", "h", "cpp", "kt", "groovy", "toml", "env", "puml", "svg", "wsdl",
            "xsd", "dtd", "ftl", "vm", "gradle", "cfg");
    /** Windows 上不能当文件名的保留名。 */
    private static final Set<String> RESERVED_NAMES = Set.of("CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5",
            "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
    private static final Logger log = LoggerFactory.getLogger(ImTaskAttachments.class);

    private final ImAgentClient client;
    private final AgentWorkspaceService workspaces;

    @Autowired
    public ImTaskAttachments(ImAgentClient client, AgentWorkspaceService workspaces) {
        this.client = client;
        this.workspaces = workspaces;
    }

    /**
     * 把触发消息的附件下载到 {@code 工作区/im/<任务号>/} 并核对校验值，返回放进输入用的清单。
     * 同一个任务重试时覆盖同名文件。没有附件时什么都不做，也不建目录。
     */
    public List<Attachment> download(AgentDefinitionEntity agent, String imTaskId, List<ImAttachment> attachments, ImAccess access) {
        if (attachments == null || attachments.isEmpty()) return List.of();
        Path directory = directory(agent.id(), imTaskId);
        try {
            PrivateFiles.directory(directory);
        } catch (IOException | RuntimeException ex) {
            throw new AttachmentException("附件目录建不了，附件没有下载");
        }
        List<Attachment> stored = new ArrayList<>();
        Set<String> used = new HashSet<>();
        int index = 0;
        for (ImAttachment attachment : attachments) {
            index++;
            String described = blank(attachment.fileName()) ? "第 " + index + " 个附件" : attachment.fileName();
            if (blank(attachment.fileId())) throw new AttachmentException(described + " 没有文件编号，下载不了");
            ImDownloadedFile file = client.downloadFile(access.gateway(), access.token(), attachment.fileId());
            byte[] bytes = file.bytes() == null ? new byte[0] : file.bytes();
            if (attachment.sizeBytes() != null && attachment.sizeBytes() != bytes.length) {
                throw new AttachmentException(described + " 没有下载完整（平台说 " + attachment.sizeBytes() + " 字节，实际 " + bytes.length + " 字节）");
            }
            if (!blank(attachment.sha256())) {
                String problem = checksumProblem(attachment.sha256(), bytes);
                if (problem != null) throw new AttachmentException(described + problem);
            }
            String name = uniqueName(fileName(attachment, file, index), used);
            Path target = directory.resolve(name);
            try {
                Files.deleteIfExists(target);
                PrivateFiles.writeNew(target, bytes);
            } catch (IOException | RuntimeException ex) {
                throw new AttachmentException(described + " 写不进数字员工的工作区");
            }
            stored.add(new Attachment(name, target.toString(), sha256(bytes), bytes.length, attachment.mimeType(),
                    textContent(name, attachment.mimeType(), bytes)));
        }
        return List.copyOf(stored);
    }

    /** 任务结束后清掉这个任务的附件目录；目录本来就不在时什么都不做。清不干净只记日志（删员工时会一并清掉）。 */
    public void cleanup(String agentId, String imTaskId) {
        try {
            Path directory = directory(agentId, imTaskId);
            deleteRecursively(directory);
            Path parent = directory.getParent();
            if (parent != null && Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> siblings = Files.list(parent)) {
                    if (siblings.findAny().isEmpty()) Files.deleteIfExists(parent);
                }
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("平台任务附件没有清理干净，删员工时会一并清掉. agentId={}, platformTaskId={}, errorType={}",
                    agentId, imTaskId, ex.getClass().getSimpleName());
        }
    }

    /** 员工工作区下的 im/<任务号>/。任务号里只留字母、数字、下划线和短横线，其余换成下划线，免得拼出别的路径。 */
    private Path directory(String agentId, String imTaskId) {
        String name = (imTaskId == null ? "" : imTaskId).replaceAll("[^A-Za-z0-9_-]", "_");
        if (name.length() > DIRECTORY_NAME_LENGTH) name = name.substring(0, DIRECTORY_NAME_LENGTH);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "task";
        return workspaces.ensureWorkspace(agentId).resolve(DIRECTORY).resolve(name);
    }

    /**
     * 平台给的校验值与算出来的对不对。十六进制（64 位）和 Base64 两种写法都认，大小写（十六进制）、空白、「sha256:」前缀都不计较。
     * 返回 null 表示对得上；否则返回可以直接拼进失败说明的原因。
     */
    static String checksumProblem(String expected, byte[] actual) {
        String raw = expected.strip().replace(" ", "").replaceFirst("^[Ss][Hh][Aa]256[:_-]", "");
        String digest = sha256(actual);
        String lowered = raw.toLowerCase(Locale.ROOT);
        if (lowered.matches("[0-9a-f]{64}")) {
            return lowered.equals(digest) ? null : MISMATCH;
        }
        if (lowered.matches("[a-z0-9+/_-]{43}=?")) {
            // Base64 区分大小写，解码要用原串
            Base64.Decoder decoder = lowered.contains("-") || lowered.contains("_") ? Base64.getUrlDecoder() : Base64.getDecoder();
            try {
                return HexFormat.of().formatHex(decoder.decode(raw)).equals(digest) ? null : MISMATCH;
            } catch (IllegalArgumentException notBase64) {
                return UNRECOGNIZED;
            }
        }
        return UNRECOGNIZED;
    }

    /**
     * 文本类附件的内容（截到放进输入的上限），不是文本的返回 null。
     * 类型或扩展名明确是二进制的不试；声明是文本、或类型和扩展名都说明不了的，试着按 UTF-8 严格解码，
     * 声明是文本而解不出来时再按 GB18030 试一次（Windows 上导出的 CSV、TXT 常是这种编码）。带 NUL 或控制字符过多的按二进制处理。
     */
    static String textContent(String name, String mimeType, byte[] bytes) {
        String type = normalizedType(mimeType);
        if (BINARY_TYPE_PREFIXES.stream().anyMatch(type::startsWith) || BINARY_TYPES.contains(type)) return null;
        boolean declared = type.startsWith("text/") || TEXT_TYPES.contains(type) || isTextExtension(name);
        String text = utf8(bytes);
        if (text == null && declared) text = gb18030(bytes);
        return text == null ? null : ImBindingService.clip(text, ImTaskPromptBuilder.ATTACHMENT_CHARS);
    }

    private static String normalizedType(String mimeType) {
        String type = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        int parameter = type.indexOf(';');
        return parameter < 0 ? type.strip() : type.substring(0, parameter).strip();
    }

    private static boolean isTextExtension(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 && TEXT_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static String utf8(byte[] bytes) {
        byte[] body = bytes;
        Charset charset = StandardCharsets.UTF_8;
        boolean utf16 = bytes.length >= 2 && ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE
                || (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF);
        boolean utf8Bom = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF;
        if (utf16) {
            charset = StandardCharsets.UTF_16;
        } else if (utf8Bom) {
            body = new byte[bytes.length - 3];
            System.arraycopy(bytes, 3, body, 0, body.length);
        }
        try {
            String text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
            return printable(text) ? text : null;
        } catch (CharacterCodingException notText) {
            return null;
        }
    }

    private static String gb18030(byte[] bytes) {
        try {
            String text = new String(bytes, Charset.forName("GB18030"));
            return printable(text) ? text : null;
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    private static boolean printable(String text) {
        int controls = 0;
        for (int index = 0; index < text.length(); index++) {
            char symbol = text.charAt(index);
            if (symbol == '\u0000') return false;
            if (Character.isISOControl(symbol) && symbol != '\t' && symbol != '\n' && symbol != '\r' && symbol != '\f') controls++;
        }
        return text.isEmpty() || controls <= text.length() * CONTROL_RATIO_LIMIT;
    }

    private static String fileName(ImAttachment attachment, ImDownloadedFile file, int index) {
        String name = safeName(attachment.fileName());
        if (name == null) name = safeName(file.fileName());
        if (name != null) return name;
        String extension = switch (normalizedType(attachment.mimeType())) {
            case "text/plain" -> ".txt";
            case "text/csv", "application/csv" -> ".csv";
            case "application/json" -> ".json";
            case "application/pdf" -> ".pdf";
            case "text/html" -> ".html";
            case "text/xml", "application/xml" -> ".xml";
            default -> "";
        };
        return "attachment-" + index + extension;
    }

    /** 只留文件名部分，去掉路径分隔、控制字符和 Windows 不允许的字符；去掉首尾的点和空格，不让它成为隐藏文件、「.」或「..」。 */
    private static String safeName(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String name = raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        var kept = new StringBuilder();
        for (int index = 0; index < name.length() && kept.length() < FILE_NAME_LENGTH; index++) {
            char symbol = name.charAt(index);
            boolean plain = symbol >= 0x20 && symbol != 0x7F && symbol != '<' && symbol != '>' && symbol != ':' && symbol != '"'
                    && symbol != '|' && symbol != '?' && symbol != '*' && symbol != '/' && symbol != '\\';
            kept.append(plain ? symbol : '_');
        }
        String result = kept.toString().replaceAll("^[.\\s]+|[.\\s]+$", "");
        if (result.isEmpty() || result.equals(".") || result.equals("..")) return null;
        int dot = result.indexOf('.');
        if (dot > 0 && RESERVED_NAMES.contains(result.substring(0, dot).toUpperCase(Locale.ROOT))) result = "_" + result;
        return result;
    }

    private static String uniqueName(String name, Set<String> used) {
        if (used.add(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int serial = 2;
        String candidate;
        do {
            candidate = base + " (" + serial++ + ")" + extension;
        } while (!used.add(candidate));
        return candidate;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK 缺少 SHA-256", impossible);
        }
    }

    /** 不跟随链接，从最深的开始删。这里只写过自己下载的普通文件。 */
    private static void deleteRecursively(Path root) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path path : paths) Files.deleteIfExists(path);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
