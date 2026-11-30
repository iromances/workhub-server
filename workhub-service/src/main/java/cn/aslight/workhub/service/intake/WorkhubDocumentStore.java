package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.runtime.InstanceDirectories;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 数据库保存逻辑路径和原始字节。缓存始终由数据库内容重建。 */
@Service
public class WorkhubDocumentStore {
    private static final Logger LOG = LoggerFactory.getLogger(WorkhubDocumentStore.class);
    private final Path root;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final TransactionTemplate cacheTransaction;

    public WorkhubDocumentStore(InstanceDirectories directories, DataSource dataSource, PlatformTransactionManager manager) {
        root = directories.documents;
        db = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(manager);
        cacheTransaction = new TransactionTemplate(manager);
        cacheTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    <T> T update(KnowledgeArchiveFiles.Operation<T> action) {
        return transaction.execute(status -> {
            lock();
            try {
                return action.run();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    String requirementCode(long intakeId, String knownCode) {
        return cacheTransaction.execute(status -> {
            var codes = db.queryForList("SELECT requirement_code FROM pm_workhub_requirement_number WHERE intake_id = ?",
                    String.class, intakeId);
            if (!codes.isEmpty()) return codes.getFirst();
            String code = knownCode == null ? "REQ-" + java.util.UUID.randomUUID() : knownCode;
            db.update("""
                    INSERT INTO pm_workhub_requirement_number (intake_id, requirement_code) VALUES (?, ?)
                    ON DUPLICATE KEY UPDATE intake_id = pm_workhub_requirement_number.intake_id
                    """, intakeId, code);
            return db.queryForObject("SELECT requirement_code FROM pm_workhub_requirement_number WHERE intake_id = ? FOR UPDATE",
                    String.class, intakeId);
        });
    }

    private void lock() {
        db.queryForObject("SELECT id FROM pm_workhub_document_lock WHERE id = 1 FOR UPDATE", Integer.class);
    }

    private String relative(Path file) throws IOException {
        return root.relativize(KnowledgeArchiveFiles.checked(root, file)).toString().replace(java.io.File.separatorChar, '/');
    }

    private String key(String relative) {
        return KnowledgeArchiveFiles.digest(relative.getBytes(StandardCharsets.UTF_8));
    }

    byte[] body(Path file) throws IOException {
        return db.query("SELECT body FROM pm_workhub_document WHERE path_key = ? FOR UPDATE",
                rs -> rs.next() ? rs.getBytes(1) : null, key(relative(file)));
    }

    List<Path> files(Path folder) throws IOException {
        String prefix = relative(folder);
        if (!prefix.isEmpty()) prefix += "/";
        return db.query("SELECT relative_path FROM pm_workhub_document WHERE LOCATE(?, relative_path) = 1 FOR UPDATE",
                (rs, n) -> root.resolve(rs.getString(1)), prefix);
    }

    void save(Path file, byte[] bytes) throws IOException {
        String path = relative(file);
        db.update("""
                INSERT INTO pm_workhub_document (path_key, relative_path, content_sha256, body)
                VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE content_sha256 = VALUES(content_sha256), body = VALUES(body)
                """, key(path), path, KnowledgeArchiveFiles.digest(bytes), bytes);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    refresh(file, false, cacheTransaction);
                } catch (RuntimeException ex) {
                    LOG.warn("文档已入库，缓存将在下次读取时恢复。path={}", path, ex);
                }
            }
        });
    }

    /** 数据库索引使用可迁移的相对链接；调用者已持有归档事务锁。 */
    void indexReport(Path report) throws IOException {
        Path lines = root;
        Path index = lines.resolve("index.md");
        String destination = lines.relativize(report).toString().replace(java.io.File.separatorChar, '/');
        String link = "](<" + destination + ">)";
        byte[] bytes = body(index);
        String previous = bytes == null ? "# 公司项目研发需求\n\n## 已确认自动评估\n" : new String(bytes, StandardCharsets.UTF_8);
        if (!previous.contains(link)) {
            save(index, (previous + "\n- [" + relative(report) + link + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final String PLATFORM = "BL000000-工作台/";

    /** 规范化老归档的相对路径；输入文件内容及历史证据保持原字节。 */
    Path legacyTarget(Path relative) {
        return legacyTarget(relative, true);
    }

    private Path legacyTarget(Path relative, boolean migrating) {
        String path = relative.toString().replace(java.io.File.separatorChar, '/');
        if (path.equals("测试用例/需求清单测试用例-20261103.md")) {
            path = "模块回归用例/需求清单/需求清单测试用例-20261103.md";
        } else if (path.startsWith("需求迭代/")) {
            path = path.substring("需求迭代/".length()).replaceFirst("^[^/]+/[0-9]{4}/", "");
            var old = java.util.regex.Pattern.compile("^INTAKE-([0-9]+)(?=-)").matcher(path);
            if (old.find()) {
                long id = Long.parseLong(old.group(1));
                String code = migrating ? requirementCode(id, null)
                        : db.queryForObject("SELECT requirement_code FROM pm_workhub_requirement_number WHERE intake_id = ?", String.class, id);
                path = old.replaceFirst(java.util.regex.Matcher.quoteReplacement(code));
            }
            path = "需求/" + path;
        }
        return root.resolve(PLATFORM).resolve(path);
    }

    void migrateLegacyPaths() {
        update(() -> {
            Path lines = root.resolve("docs/业务线");
            Path platform = lines.resolve("BL000012-工作台");
            Path oldIndex = lines.resolve("index.md");
            byte[] originalIndex = body(oldIndex);
            if (originalIndex != null && body(root.resolve("index.md")) == null) {
                String revised = new String(originalIndex, StandardCharsets.UTF_8)
                        .replace("docs/业务线/BL000012-工作台/", "BL000000-工作台/")
                        .replace("BL000012-工作台/", "BL000000-工作台/");
                for (Path report : files(platform)) {
                    if (report.endsWith("研发评估.md")) {
                        String previousLink = platform.relativize(report).toString().replace(java.io.File.separatorChar, '/');
                        String newLink = relative(legacyTarget(platform.relativize(report)));
                        revised = revised.replace("BL000000-工作台/" + previousLink, newLink);
                    }
                }
                save(root.resolve("index.md"), revised.getBytes(StandardCharsets.UTF_8));
            }
            for (Path old : files(platform)) {
                Path target = legacyTarget(platform.relativize(old));
                byte[] previous = body(target);
                byte[] bytes = body(old);
                String digest = db.queryForObject("SELECT content_sha256 FROM pm_workhub_document WHERE path_key = ?",
                        String.class, key(relative(old)));
                if (!KnowledgeArchiveFiles.digest(bytes).equals(digest)) throw new IOException("原文档摘要不匹配：" + old);
                if (previous != null && !java.util.Arrays.equals(previous, bytes)) {
                    throw new IOException("文档迁移路径冲突：" + target);
                }
                if (previous == null) {
                    db.update("UPDATE pm_workhub_document SET path_key = ?, relative_path = ? WHERE path_key = ?",
                            key(relative(target)), relative(target), key(relative(old)));
                } else {
                    db.update("DELETE FROM pm_workhub_document WHERE path_key = ?", key(relative(old)));
                }
                if (target.endsWith("研发评估.md") && !target.toString().contains("历史版本")) indexReport(target);
            }
            return null;
        });
    }

    /** 分页列出数据库中真实存在的工作台资料。文件名相对于工作台目录。 */
    public List<String> listPlatformDocuments(String prefix, int offset, int limit) {
        String directory = PLATFORM + (prefix == null ? "" : prefix);
        return db.query("SELECT relative_path FROM pm_workhub_document WHERE LOCATE(?, relative_path) = 1 "
                        + "ORDER BY relative_path, path_key LIMIT ? OFFSET ?",
                (rs, n) -> rs.getString(1).substring(PLATFORM.length()), directory, limit, offset);
    }

    /** 只返回被数据库登记且摘要相符的内容；缓存中的其他文件不可经此入口读取。 */
    public java.util.Map<String, Object> readPlatformDocument(String name, int offset, int limit) {
        Path relative = Path.of(name);
        if (name.contains("\\") || relative.isAbsolute() || !relative.normalize().equals(relative)
                || relative.startsWith("..") || name.isBlank()) throw new IllegalArgumentException("工作台文档路径无效");
        Path file = legacyTarget(relative, false);
        return update(() -> {
            String path = relative(file);
            String digest = db.query("SELECT content_sha256 FROM pm_workhub_document WHERE path_key = ? AND relative_path = ?",
                    rs -> rs.next() ? rs.getString(1) : null, key(path), path);
            if (digest == null) throw new IllegalArgumentException("文档未入库");
            refresh(file, false);
            byte[] bytes = Files.readAllBytes(KnowledgeArchiveFiles.checked(root, file));
            if (!digest.equals(KnowledgeArchiveFiles.digest(bytes))) throw new IOException("缓存文件在读取期间发生变化");
            if (offset > bytes.length) throw new IllegalArgumentException("偏移量超过文档大小");
            int end = (int) Math.min((long) offset + limit, bytes.length);
            byte[] part = java.util.Arrays.copyOfRange(bytes, offset, end);
            String text = part.length == bytes.length ? decodeText(part) : null;
            String encoding = text == null ? "base64" : "utf-8";
            String content = text == null ? java.util.Base64.getEncoder().encodeToString(part) : text;
            return java.util.Map.of("path", name, "sha256", digest, "bytes", bytes.length, "nextOffset", end,
                    "complete", end == bytes.length, "encoding", encoding, "content", content);
        });
    }

    private static String decodeText(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return text.indexOf(0) < 0 ? text : null;
        } catch (java.nio.charset.CharacterCodingException binary) {
            return null;
        }
    }

    /** 文件工具完成白名单校验后，按路径恢复已入库的文件或目录。 */
    public void refreshAuthorizedPath(Path path, boolean directory) {
        if (path.startsWith(root)) refresh(path, directory);
    }

    /** 缓存命中只读取数据库摘要；在同一锁内校验和导出，以避免旧版本覆盖新版本。 */
    void refresh(Path path, boolean directory) {
        refresh(path, directory, transaction);
    }

    private void refresh(Path path, boolean directory, TransactionTemplate template) {
        template.executeWithoutResult(status -> {
            lock();
            try {
                String value = relative(path);
                var entries = directory
                        ? db.query("SELECT relative_path, content_sha256 FROM pm_workhub_document WHERE LOCATE(?, relative_path) = 1",
                                (rs, n) -> new CacheEntry(root.resolve(rs.getString(1)), rs.getString(2)), value.isEmpty() ? "" : value + "/")
                        : db.query("SELECT relative_path, content_sha256 FROM pm_workhub_document WHERE path_key = ?",
                                (rs, n) -> new CacheEntry(root.resolve(rs.getString(1)), rs.getString(2)), key(value));
                for (CacheEntry entry : entries) {
                    Path file = KnowledgeArchiveFiles.checked(root, entry.file());
                    if (!file.startsWith(path)) continue;
                    String digest = entry.digest();
                    if (Files.isRegularFile(file) && digest.equals(KnowledgeArchiveFiles.digest(Files.readAllBytes(file)))) continue;
                    byte[] content = body(file);
                    if (!digest.equals(KnowledgeArchiveFiles.digest(content))) throw new IOException("文档摘要校验失败：" + file);
                    KnowledgeArchiveFiles.atomicWrite(root, file, content);
                }
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }
    private record CacheEntry(Path file, String digest) {}
}
