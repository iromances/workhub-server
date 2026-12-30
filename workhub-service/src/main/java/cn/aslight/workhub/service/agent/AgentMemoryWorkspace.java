package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.service.agent.AgentMemoryFiles.Body;
import cn.aslight.workhub.service.agent.AgentMemoryStore.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 每次尝试都从可信快照生成投影。只允许同会话、同边界续接其原生会话文件。 */
final class AgentMemoryWorkspace {
    private final AgentMemoryStore store;
    private final Context ctx;
    private final Path root;
    private final Path memory;
    private final Session manifest;

    private record Session(String project, String location, Map<String, String> files) {}

    /** 技能文件（REQ-e28a2785）：{@code {code}/SKILL.md}。{@code code} 是目录名，只能是小写字母、数字和连字符。 */
    record Skill(String code, String content) {}
    private Path sockets;
    private final boolean zcode;
    private final boolean shared;
    private final Map<String, String> projected = new HashMap<>();

    AgentMemoryWorkspace(AgentMemoryStore store, Context ctx, String guide, String cliType,
                         List<AgentMemorySelector.Source> sources, String resume, boolean useV3) {
        this.store = store;
        this.ctx = ctx;
        this.zcode = "ZCODE".equals(cliType);
        this.shared = sources.stream().anyMatch(AgentMemorySelector.Source::shared);
        Path container = directory(store.root, store.root.resolve(".agent-turns").resolve(key(ctx.agentId())));
        try {
            manifest = session(resume);
            root = create(container.toRealPath());
        } catch (IOException ex) {
            throw isolation();
        }
        memory = nativeDirectory(root);
        try {
            for (String path : List.of("work", "storage", "home", "home/codex", "tmp", "turn", ".workhub")) {
                directory(root, root.resolve(path));
            }
            write(root, root.resolve("AGENTS.md"), bytes(guide));
            write(root, root.resolve(".workhub/report-schema.json"), bytes(AgentReportContract.SCHEMA));
            if (useV3) write(root, root.resolve(".workhub/report-v3.schema.json"), bytes(AgentReportContract.SCHEMA_V3));
            if (zcode && ctx.canRead()) project(sources);
        } catch (RuntimeException ex) {
            discard();
            throw ex;
        }
    }

    // ZCode 按工作路径定位项目。只有同边界的会话能用原路径新建空目录，绝不接管已有目录。
    private Path create(Path parent) throws IOException {
        if (zcode && manifest != null) {
            Path expected = parent.resolve(manifest.project());
            if (hash(expected.toString()).equals(manifest.location())) {
                try {
                    return directory(parent, Files.createDirectory(expected));
                } catch (FileAlreadyExistsException occupied) {
                    // 旧尝试尚未退出或目录被占用，交由执行器在新目录安全回放。
                }
            }
        }
        return directory(parent, Files.createDirectory(parent.resolve(id())));
    }

    /**
     * 把技能写进本轮目录（REQ-e28a2785）：工作目录和用户目录各一份——员工所用的 CLI 实际从哪边发现技能没有先例，
     * 两边都写是为了不依赖其中一处。清单由上层在建目录之前解析好。没有技能时不建 {@code .zcode} 目录。
     */
    void skills(List<Skill> skills) {
        if (skills.isEmpty()) return;
        for (Skill skill : skills) {
            if (skill.code() == null || !skill.code().matches("[a-z0-9]+(-[a-z0-9]+)*")) throw bad("技能目录名不合法");
            for (String base : List.of("work", "home")) {
                Path dir = directory(root, root.resolve(base).resolve(".zcode").resolve("skills").resolve(skill.code()));
                write(root, dir.resolve("SKILL.md"), bytes(skill.content() == null ? "" : skill.content()));
            }
        }
    }

    private void project(List<AgentMemorySelector.Source> sources) {
        directory(root, memory);
        var index = new StringBuilder("# Memory Index\n");
        for (var source : sources) {
            Body body = source.loader().get();
            String alias = source.shared() ? SHARED + key(source.ref().split("/")[0]) : name(source.name());
            var data = body.markdown(alias);
            write(root, memory.resolve(alias + ".md"), data);
            projected.put(alias, hash(data));
            index.append(body.indexLine(alias));
        }
        write(root, memory.resolve(INDEX), bytes(index + "\n"));
    }

    /** macOS 的 Unix socket 路径上限很短。单独创建 0700 目录，不放入可交付的 work 目录。 */
    Path socketDirectory() throws IOException {
        if (sockets == null) {
            sockets = Files.createTempDirectory(Path.of("/private/tmp"), "wh-",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))).toRealPath();
        }
        return sockets;
    }

    Path root() { return root; }
    Path work() { return checked(root, root.resolve("work")); }
    boolean writable() { return ctx.canRead() && !shared; }

    /** 只能从普通 Markdown 的差异产生新增和修改。删除必须有本轮显式操作。 */
    Map<String, Body> changes(Set<String> deleted) {
        Map<String, Body> changed = new LinkedHashMap<>();
        if (!zcode || !ctx.canRead()) return changed;
        var missing = new HashSet<>(projected.keySet());
        checked(root, memory);
        // 本轮原生目录由进程可见的工作路径唯一确定。遇到另一个项目不能猜测或静默忽略。
        Path slug = memory.getParent();
        try (var projects = Files.newDirectoryStream(slug.getParent())) {
            for (Path other : projects) {
                if (Files.isSymbolicLink(other) || !other.equals(slug)) throw conflict("UNEXPECTED_PROJECT");
            }
        } catch (IOException ex) {
            throw unavailable();
        }
        try (var stream = Files.newDirectoryStream(memory)) {
            for (Path file : stream) {
                String filename = file.getFileName().toString();
                if (INDEX.equals(filename)) {
                    checkContent(utf8(read(root, file, 16 * 1024 * 1024)));
                    continue;
                }
                if (!filename.endsWith(".md")) throw bad("记忆目录出现非 Markdown 文件");
                String alias = filename.substring(0, filename.length() - 3);
                byte[] data = read(root, file, MAX_FILE);
                missing.remove(alias);
                if (hash(data).equals(projected.get(alias))) continue;
                if (!writable() || !name(alias).equals(alias)) throw denied();
                checkContent(utf8(data));
                changed.put(alias, parse(alias, data));
            }
        } catch (IOException ex) {
            throw unavailable();
        }
        if (!deleted.containsAll(missing)) throw conflict("UNCONFIRMED_DELETE");
        return changed;
    }

    private static Path sessions(AgentMemoryStore store, Context ctx) {
        return store.agentDirectory(ctx.agentId()).resolve("sessions").resolve(key(ctx.conversationId()));
    }

    private static Path saved(AgentMemoryStore store, Context ctx, String token) {
        if (token == null || !token.matches("[0-9a-f-]{36}/[a-f0-9]{64}")) throw unavailable();
        return checked(store.root, sessions(store, ctx).resolve(token.substring(0, 36)));
    }

    /** 续接只恢复清单中的数据库或会话记录，不能带回旧的工位、配置文件、凭据或原生记忆。 */
    private Session session(String token) {
        if (token == null) return null;
        Path source = saved(store, ctx, token);
        if (Files.notExists(source, NOFOLLOW_LINKS)) return null;
        byte[] data = read(store.root, source.resolve("session.json"), 128 * 1024);
        if (!hash(data).equals(token.substring(37))) throw unavailable();
        Session result = store.json.readValue(data, Session.class);
        if (result == null || result.project() == null || !result.project().matches("[0-9a-f-]{36}")
                || result.files() == null || result.files().isEmpty()) throw unavailable();
        return result;
    }

    boolean restoreSession(String token) {
        if (manifest == null || zcode && !hash(root.toString()).equals(manifest.location())) return false;
        var evidence = copySession(saved(store, ctx, token), root);
        if (!manifest.files().equals(evidence)) throw unavailable();
        return true;
    }

    String saveSession() {
        String object = id();
        Path dest = directory(store.root, sessions(store, ctx).resolve(object));
        try {
            var evidence = copySession(root, dest);
            if (!evidence.isEmpty()) {
                byte[] data = store.json.writeValueAsBytes(new Session(root.getFileName().toString(),
                        hash(root.toString()), evidence));
                write(store.root, dest.resolve("session.json"), data);
                return object + "/" + hash(data);
            }
            store.clean(dest);
            return null;
        } catch (RuntimeException ex) {
            store.clean(dest);
            throw ex;
        }
    }

    private SortedMap<String, String> copySession(Path from, Path dest) {
        var evidence = new TreeMap<String, String>();
        int left = 64 * 1024 * 1024;
        Path base = checked(from, from.resolve(zcode ? "storage" : "home/codex/sessions"));
        if (Files.notExists(base, NOFOLLOW_LINKS)) return evidence;
        try (var stream = Files.walk(base, zcode ? 1 : 6)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path file = it.next();
                String name = file.getFileName().toString();
                if (zcode && !Set.of("session.db", "session.db-wal").contains(name)) continue;
                if (!zcode && !name.endsWith(".jsonl")) continue;
                if (evidence.size() >= 256) throw unavailable();
                byte[] content = read(from, file, left);
                left -= content.length;
                String path = from.relativize(file).toString();
                directory(dest, dest.resolve(path).getParent());
                write(dest, dest.resolve(path), content);
                evidence.put(path, hash(content));
            }
        } catch (IOException | java.io.UncheckedIOException ex) {
            throw unavailable();
        }
        if (zcode && !evidence.isEmpty() && !evidence.containsKey(Path.of("storage/session.db").toString())) {
            throw unavailable();
        }
        return evidence;
    }

    static void removeSession(AgentMemoryStore store, Context ctx, String token) {
        if (token == null) return;
        try {
            store.clean(saved(store, ctx, token));
        } catch (AgentMemoryException invalid) {
            // 正式事务已结束，清理异常不得把成功轮次改写为失败或尝试其他路径。
            org.slf4j.LoggerFactory.getLogger(AgentMemoryWorkspace.class)
                    .warn("原生会话目录未清理，轮次={}，原因码={}", ctx.runId(), invalid.code());
        }
    }

    void discard() {
        // root 是新建后解析过的规范路径，绝不跟随 CLI 运行时留下的链接。
        try {
            if (sockets != null) removeTree(sockets);
            removeTree(root);
        } catch (IOException ex) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("本轮临时目录待清理，轮次={}", ctx.runId());
        }
    }
}
