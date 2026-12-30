package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.system.DeveloperAccountMatcher;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 仓库提交归属查询（REQ-2c66af44 v2.2）：经 GitLab 查业务线仓库里某个文件各段代码的提交与作者，供数字员工巡检时定位问题引入人；
 * 巡检自动建单时也用它按提交复核真实作者与提交时间。只读；结果在平台侧聚合，不回传文件内容。
 */
@Service
public class RepositoryBlameService {
    private static final Logger log = LoggerFactory.getLogger(RepositoryBlameService.class);
    private static final Duration API_TIMEOUT = Duration.ofSeconds(30);
    /** 行区间上限；整份文件超过 {@link #MAX_WHOLE_FILE_LINES} 行时必须给出区间，避免把大文件的逐段结果回给模型。 */
    static final int MAX_RANGE_LINES = 500;
    static final int MAX_WHOLE_FILE_LINES = 5000;
    private static final Comparator<Author> BY_LINES = Comparator.comparingLong((Author a) -> -a.lines)
            .thenComparing(a -> a.name == null ? "" : a.name);

    private final GitlabRepositoryService repositories;
    private final GitlabSettingsService settings;
    private final DeveloperAccountMatcher accountMatcher;
    private final ObjectMapper json;
    private final HttpClient http;

    public RepositoryBlameService(GitlabRepositoryService repositories, SysConfigService sysConfigService,
                                  DeveloperAccountMatcher accountMatcher, ObjectMapper json) {
        this(repositories, accountMatcher, json, new GitlabSettingsService(sysConfigService));
    }

    RepositoryBlameService(GitlabRepositoryService repositories, SysConfigService sysConfigService,
                           DeveloperAccountMatcher accountMatcher, ObjectMapper json, HttpClient http) {
        this(repositories, accountMatcher, json, new GitlabSettingsService(sysConfigService), http);
    }

    @Autowired
    RepositoryBlameService(GitlabRepositoryService repositories, DeveloperAccountMatcher accountMatcher,
                           ObjectMapper json, GitlabSettingsService settings) {
        this(repositories, accountMatcher, json, settings,
                HttpClient.newBuilder().connectTimeout(API_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    private RepositoryBlameService(GitlabRepositoryService repositories, DeveloperAccountMatcher accountMatcher,
                                   ObjectMapper json, GitlabSettingsService settings, HttpClient http) {
        this.repositories = repositories;
        this.settings = settings;
        this.accountMatcher = accountMatcher;
        this.json = json;
        this.http = http;
    }

    /** 一次提交的真实作者与提交时间（取自 GitLab）。 */
    public record CommitAuthor(String id, String authorName, String authorEmail, String committedAt, String title) {
    }

    /**
     * 查文件各段代码的最后提交与作者并按作者聚合。
     *
     * @param businessLine 业务线编码或名称
     * @param repository   仓库名、仓库路径或仓库地址
     * @param file         仓库内相对路径
     * @param lineStart    行区间起始行（可选，1 起始）
     * @param lineEnd      行区间结束行（可选；只给起始行时取该行）
     * @param ref          分支、标签或提交，缺省为项目默认分支（GitLab 的 blame 接口要求 ref 必填，所以平台代为查出）
     */
    public ObjectNode blame(String businessLine, String repository, String file, Integer lineStart, Integer lineEnd, String ref) {
        String line = requireText(businessLine, "业务线不能为空");
        String path = normalizeFilePath(file);
        boolean ranged = lineStart != null || lineEnd != null;
        int start = lineStart == null ? 1 : lineStart;
        int end = lineEnd == null ? (lineStart == null ? 0 : lineStart) : lineEnd;
        if (ranged && (start < 1 || end < start)) {
            throw new IllegalArgumentException("行号从 1 开始，结束行不能小于起始行");
        }
        if (ranged && (long) end - start + 1 > MAX_RANGE_LINES) {
            throw new IllegalArgumentException("行区间不能超过 " + MAX_RANGE_LINES + " 行，请缩小 lineStart / lineEnd");
        }

        var project = resolveProject(line, repository);
        var connection = settings.connection();
        // GitLab 的 blame 接口要求 ref 不能为空：未给分支时先查项目默认分支，查不到再用 HEAD
        String reference = trimToNull(ref);
        if (reference == null) reference = defaultBranch(project, connection);
        String blamePath = "/projects/" + project.id() + "/repository/files/" + encode(path) + "/blame?ref=" + encode(reference);
        JsonNode segments = get(connection, ranged ? blamePath + "&range[start]=" + start + "&range[end]=" + end : blamePath);
        if (segments == null || !segments.isArray()) {
            throw new IllegalArgumentException("仓库 " + project.pathWithNamespace() + " 里找不到文件"
                    + "（分支 " + reference + " 上）：" + path);
        }

        Map<String, Author> authors = new LinkedHashMap<>();
        ArrayNode ranges = json.createArrayNode();
        long totalLines = 0;
        long nextLine = ranged ? firstReturnedLine(connection, blamePath, segments, start, end) : 1;
        for (JsonNode segment : segments) {
            JsonNode commit = segment.path("commit");
            JsonNode lines = segment.path("lines");
            long first = nextLine;
            nextLine += lines.isArray() ? lines.size() : 0;
            long last = nextLine - 1;
            if (ranged) {
                first = Math.max(first, start);
                last = Math.min(last, end);
            }
            if (first > last) continue;
            long count = last - first + 1;
            totalLines += count;
            Author author = authors.computeIfAbsent(text(commit, "author_name") + "\n" + text(commit, "author_email"),
                    ignored -> new Author(text(commit, "author_name"), text(commit, "author_email")));
            author.lines += count;
            String committedAt = text(commit, "committed_date");
            if (committedAt != null && (author.lastCommitAt == null || committedAt.compareTo(author.lastCommitAt) > 0)) {
                author.lastCommitAt = committedAt;
                author.lastCommit = text(commit, "id");
            }
            if (ranged) {
                ObjectNode range = ranges.addObject();
                range.put("startLine", (int) first);
                range.put("endLine", (int) last);
                putText(range, "commit", text(commit, "id"));
                putText(range, "committedAt", committedAt);
                putText(range, "authorName", author.name);
                putText(range, "authorEmail", author.email);
                putText(range, "summary", truncate(text(commit, "title"), 200));
            }
        }
        if (!ranged && totalLines > MAX_WHOLE_FILE_LINES) {
            throw new IllegalArgumentException("文件共 " + totalLines + " 行，超过 " + MAX_WHOLE_FILE_LINES
                    + " 行，请用 lineStart / lineEnd 指定不超过 " + MAX_RANGE_LINES + " 行的区间后再查");
        }

        List<Author> ordered = new ArrayList<>(authors.values());
        ordered.sort(BY_LINES);
        ObjectNode result = json.createObjectNode();
        result.put("businessLine", line);
        result.put("projectPath", project.pathWithNamespace());
        result.put("ref", reference);
        result.put("file", path);
        result.put("totalLines", totalLines);
        ArrayNode authorArray = result.putArray("authors");
        ArrayNode matchedArray = result.putArray("matchedUsers");
        Set<String> seenUsers = new HashSet<>();
        for (Author author : ordered) {
            ObjectNode item = authorArray.addObject();
            putText(item, "authorName", author.name);
            putText(item, "authorEmail", author.email);
            item.put("lines", author.lines);
            putText(item, "lastCommitAt", author.lastCommitAt);
            putText(item, "lastCommit", author.lastCommit);
            accountMatcher.match(author.name, author.email, line).ifPresent(user -> {
                item.put("userName", user.userName());
                if (seenUsers.add(user.userName())) {
                    ObjectNode matched = matchedArray.addObject();
                    matched.put("userName", user.userName());
                    putText(matched, "displayName", user.displayName());
                }
            });
        }
        if (ranged) result.set("ranges", ranges);
        log.info("Repository blame finished. businessLine={}, project={}, file={}, ranged={}, authors={}",
                line, project.pathWithNamespace(), path, ranged, ordered.size());
        return result;
    }

    /** 有些 GitLab 实例忽略行区间。只有与同一 ref 的整份归属结果相同时，才能从第 1 行重新计数。 */
    private int firstReturnedLine(GitlabSettingsService.Connection connection, String path, JsonNode segments,
                                  int start, int end) {
        long received = 0;
        for (JsonNode segment : segments) {
            JsonNode lines = segment.path("lines");
            if (!lines.isArray()) throw new IllegalStateException("GitLab 返回的归属记录缺少行信息，无法核实行号");
            received += lines.size();
        }
        if (received <= (long) end - start + 1) return start;
        if (!segments.equals(get(connection, path))) {
            throw new IllegalStateException("GitLab 行区间与整份文件的归属记录不一致，无法核实行号");
        }
        return 1;
    }

    /**
     * 按提交复核：取 GitLab 上该提交的真实作者与提交时间。
     * 没给仓库或提交、仓库对不上、提交不存在时返回空，由调用方保留报告里的值；GitLab 不可达等故障照常抛出。
     */
    public Optional<CommitAuthor> commitAuthor(String businessLine, String repository, String sha) {
        String line = requireText(businessLine, "业务线不能为空");
        String repo = trimToNull(repository);
        String commit = trimToNull(sha);
        if (repo == null || commit == null || !commit.matches("[0-9a-fA-F]{7,40}")) return Optional.empty();
        var project = resolveProjectOrNull(line, repo);
        if (project == null) return Optional.empty();
        JsonNode value = get(settings.connection(), "/projects/" + project.id() + "/repository/commits/" + commit);
        if (value == null || !value.isObject() || !value.path("id").isString()) return Optional.empty();
        return Optional.of(new CommitAuthor(value.path("id").asText(), text(value, "author_name"),
                text(value, "author_email"), text(value, "committed_date"), text(value, "title")));
    }

    /** 项目默认分支；项目接口取不到或没有默认分支时用 HEAD。 */
    private String defaultBranch(GitlabRepositoryService.GitlabProject project, GitlabSettingsService.Connection connection) {
        JsonNode value = get(connection, "/projects/" + project.id());
        String branch = value != null && value.isObject() ? text(value, "default_branch") : null;
        return branch == null ? "HEAD" : branch;
    }

    private static final class Author {
        private final String name;
        private final String email;
        private long lines;
        private String lastCommitAt;
        private String lastCommit;

        private Author(String name, String email) {
            this.name = name;
            this.email = email;
        }
    }

    private GitlabRepositoryService.GitlabProject resolveProject(String businessLine, String repository) {
        String wanted = normalizeRepository(requireText(repository, "仓库不能为空"));
        List<GitlabRepositoryService.GitlabProject> projects = repositories.groupProjects(businessLine);
        var matched = findProject(projects, wanted);
        if (matched == null) {
            throw new IllegalArgumentException("业务线 " + businessLine + " 的 GitLab 组下找不到仓库「" + repository.trim() + "」，可用仓库："
                    + projectNames(projects));
        }
        return matched;
    }

    private GitlabRepositoryService.GitlabProject resolveProjectOrNull(String businessLine, String repository) {
        try {
            return resolveProject(businessLine, repository);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static GitlabRepositoryService.GitlabProject findProject(List<GitlabRepositoryService.GitlabProject> projects,
                                                                      String wanted) {
        if (projects == null) return null;
        for (var project : projects) {
            if (project == null || project.id() == null) continue;
            if (wanted.equals(project.id())) return project;
        }
        for (var project : projects) {
            if (project == null) continue;
            if (sameRepository(wanted, project.path()) || sameRepository(wanted, project.pathWithNamespace())
                    || sameRepository(wanted, project.name())) {
                return project;
            }
        }
        return null;
    }

    /** 名称、路径、带组路径或仓库地址按忽略大小写匹配；带路径的写法允许只写后半段（如 scf/scf-order）。 */
    private static boolean sameRepository(String wanted, String candidate) {
        String normalized = normalizeRepository(candidate);
        if (normalized == null) return false;
        if (wanted.equalsIgnoreCase(normalized)) return true;
        return wanted.contains("/") && (wanted.endsWith("/" + normalized) || normalized.endsWith("/" + wanted));
    }

    private static String projectNames(List<GitlabRepositoryService.GitlabProject> projects) {
        if (projects == null || projects.isEmpty()) return "（无）";
        List<String> names = new ArrayList<>();
        for (var project : projects) {
            if (project == null) continue;
            names.add(project.pathWithNamespace() == null ? String.valueOf(project.path()) : project.pathWithNamespace());
            if (names.size() >= 30) break;
        }
        return String.join("、", names);
    }

    /** GET {GitLab 地址}/api/v4{path}：404 返回 null，其余非 2xx 抛异常。 */
    private JsonNode get(GitlabSettingsService.Connection connection, String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(connection.webApiUrl() + "/api/v4" + path))
                .timeout(API_TIMEOUT)
                .header("PRIVATE-TOKEN", connection.accessToken())
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("GitLab 访问被中断", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("GitLab 访问失败：" + summarize(ex), ex);
        }
        int status = response.statusCode();
        if (status == 404) return null;
        if (status == 401 || status == 403) {
            throw new IllegalStateException("GitLab 访问令牌无效或无权限（状态码 " + status + "）");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("GitLab API 返回状态码 " + status + "：" + truncate(response.body(), 200));
        }
        try {
            return json.readTree(response.body());
        } catch (RuntimeException ex) {
            throw new IllegalStateException("GitLab 返回内容无法解析", ex);
        }
    }

    private static String normalizeFilePath(String file) {
        String path = requireText(file, "文件不能为空").replace('\\', '/');
        while (path.startsWith("./")) path = path.substring(2);
        if (path.startsWith("/") || path.endsWith("/") || path.contains("..") || path.contains(":")) {
            throw new IllegalArgumentException("文件须为仓库内的相对路径：" + file.trim());
        }
        return path;
    }

    private static String normalizeRepository(String repository) {
        if (repository == null) return null;
        String normalized = repository.trim();
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        if (normalized.endsWith(".git")) normalized = normalized.substring(0, normalized.length() - 4);
        return normalized.isEmpty() ? null : normalized;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() && !value.asText().isBlank() ? value.asText().trim() : null;
    }

    private static void putText(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field);
        else node.put(field, value);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String requireText(String value, String message) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String summarize(Exception ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : truncate(message, 160);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength);
    }

}
