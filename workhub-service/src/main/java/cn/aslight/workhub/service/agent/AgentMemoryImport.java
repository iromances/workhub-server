package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.agent.AgentMemoryFiles.Body;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 旧存储只在显式迁移时读。客户端只能选择服务端登记过的根，不接收文件名或目录。 */
final class AgentMemoryImport {
    private static final Pattern LINK = Pattern.compile("\\]\\(\\s*<?([^)>\\n]+?\\.md)>?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final int MAX_FILES = 20_000;
    private static final int MAX_INDEX = 16 * 1024 * 1024;
    private final AgentMemoryStore store;
    private final Map<String, Path> roots;

    AgentMemoryImport(AgentMemoryStore store, Map<String, Path> roots) {
        this.store = store;
        this.roots = Map.copyOf(roots);
    }

    record FileRef(String source, String project, String filename, String digest, String itemId,
                   String name, String canonicalDigest, String error) {
        boolean index() { return INDEX.equals(filename); }
        // 仅已处置过的同一来源、同一内容可跳过归类。另一个 slug 可能对应另一业务范围。
        String signature() { return hash(itemId + "\0" + canonicalDigest); }
    }
    record Scan(List<String> sources, List<FileRef> files, List<String> directories,
                List<String> errors, int missingIndexes) {}

    private Path projects(String source, String employee) {
        Path root = roots.get(key(source));
        if (root == null) throw bad("旧存储标识未登记");
        if (!"LOCAL".equals(source)) {
            // 登记的外部根卸载或不可用时，不能将该员工当作没有历史。
            checked(root.getRoot(), root);
            if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isReadable(root)) throw unavailable();
        }
        return checked(root, root.resolve(key(employee)).resolve("storage/cli/memories/projects"));
    }

    private static List<Path> list(Path directory) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw unavailable();
        try (var stream = Files.list(directory)) {
            var entries = stream.limit(MAX_FILES + 1).sorted().toList();
            if (entries.size() > MAX_FILES) throw bad("旧目录超过预检上限");
            return entries;
        } catch (IOException | java.io.UncheckedIOException ex) {
            throw unavailable();
        }
    }

    Scan scan(String agentId, List<String> identifiers) {
        List<String> sources = identifiers.stream().distinct().sorted().toList();
        if (sources.isEmpty() || sources.size() != identifiers.size()) throw bad("旧存储标识为空或重复");
        var directories = new ArrayList<String>();
        var files = new ArrayList<FileRef>();
        var errors = new ArrayList<String>();
        int missing = 0;
        boolean confirmedEmpty = sources.equals(List.of("CONFIRMED_EMPTY"));
        if (confirmedEmpty) {
            // 由管理人明确确认历史无记忆。任何登记根出现旧项目都不可按空库处理。
            for (String source : roots.keySet()) {
                Path dir = projects(source, agentId);
                if (!Files.notExists(dir, NOFOLLOW_LINKS) && !list(dir).isEmpty()) throw conflict("MIGRATION_CONFLICT");
            }
            return new Scan(sources, files, directories, errors, 0);
        }
        for (String source : sources) {
            Path projects = projects(source, agentId);
            if (!Files.isDirectory(projects, NOFOLLOW_LINKS)) throw unavailable();
            var all = list(projects);
            for (Path project : all) {
                String slug = project.getFileName().toString();
                if (!Files.isDirectory(project, NOFOLLOW_LINKS) || slug.isBlank()
                        || slug.chars().anyMatch(Character::isISOControl)) throw denied();
                var memory = checked(projects, project.resolve("memory"));
                directories.add(hash(source + "\0" + slug));
                var names = new HashSet<String>();
                var links = new HashSet<String>();
                boolean indexed = false;
                if (Files.notExists(memory, NOFOLLOW_LINKS)) {
                    errors.add("MISSING_DIRECTORY/" + directories.getLast());
                    continue;
                }
                for (Path path : list(memory)) {
                    if (files.size() >= MAX_FILES) throw bad("旧目录超过预检上限");
                    String file = path.getFileName().toString();
                    String identity = hash(source + "\0" + slug + "\0" + file);
                    boolean index = INDEX.equals(file);
                    byte[] data = read(projects, path, index ? MAX_INDEX : MAX_FILE);
                    String digest = hash(data);
                    if (index) {
                        var raw = utf8(data);
                        checkContent(raw);
                        var matches = LINK.matcher(raw);
                        while (matches.find()) {
                            String target = matches.group(1).strip();
                            if (target.startsWith("./")) target = target.substring(2);
                            links.add(target);
                        }
                        indexed = true;
                        files.add(new FileRef(source, slug, file, digest, identity, null, null, null));
                        continue;
                    }
                    names.add(file);
                    try {
                        if (!file.endsWith(".md") || !file.equals(name(file) + ".md")) throw bad("无效旧条目名称");
                        checkContent(utf8(data));
                        Body body = parse(name(file), data);
                        files.add(new FileRef(source, slug, file, digest, identity, body.name(),
                                hash(body.markdown(body.name())), null));
                    } catch (AgentMemoryException ex) {
                        files.add(new FileRef(source, slug, file, digest, identity, null, null, ex.code()));
                        errors.add(ex.code() + "/" + identity);
                    }
                }
                if (!indexed) missing++;
                for (String target : new TreeSet<>(links)) {
                    if (!names.contains(target)) errors.add("MISSING_BODY/" + hash(source + "\0" + slug + "\0" + target));
                }
            }
        }
        return new Scan(sources, List.copyOf(files), directories, errors, missing);
    }

    private Path sourceFile(String agentId, FileRef file) {
        Path projects = projects(file.source(), agentId);
        return checked(projects, projects.resolve(file.project()).resolve("memory").resolve(file.filename()));
    }

    Path backup(String agentId, String planId, String attempt, Scan scan) {
        Path dir = directory(store.root, store.agentDirectory(agentId).resolve("backups")
                .resolve(key(planId)).resolve(key(attempt)));
        for (var file : scan.files()) {
            byte[] raw = read(roots.get(file.source()), sourceFile(agentId, file), file.index() ? MAX_INDEX : MAX_FILE);
            if (!hash(raw).equals(file.digest())) throw conflict("MIGRATION_CONFLICT");
            Path dest = dir.resolve(key(file.itemId()) + ".md");
            write(store.root, dest, raw);
            if (!hash(read(store.root, dest, raw.length)).equals(file.digest())) throw unavailable();
        }
        return dir;
    }

    Body body(Path backup, FileRef file) {
        byte[] data = read(store.root, backup.resolve(key(file.itemId()) + ".md"), MAX_FILE);
        if (!hash(data).equals(file.digest())) throw unavailable();
        return parse(file.name(), data);
    }
}
