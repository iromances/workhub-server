package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.system.DeveloperAccountMatcher;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 仓库提交归属查询（REQ-2c66af44 v2.2）：repository_blame 按作者聚合、行区间、仓库解析与错误提示；按提交复核作者。
 */
class RepositoryBlameServiceTest {
    private static final String BASE = "http://10.10.116.21:10000";
    private static final String A = "a".repeat(40);
    private static final String B = "b".repeat(40);

    private final GitlabRepositoryService repositories = mock(GitlabRepositoryService.class);
    private final SysConfigService configs = mock(SysConfigService.class);
    private final DeveloperAccountMatcher matcher = mock(DeveloperAccountMatcher.class);
    private final HttpClient http = mock(HttpClient.class);
    private final HttpResponse<String> response = httpResponse();
    private RepositoryBlameService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new RepositoryBlameService(repositories, configs, matcher, new ObjectMapper(), http);
        when(configs.requirePlainValue("gitlab.global", "webApiUrl")).thenReturn(BASE + "/");
        when(configs.requirePlainValue("gitlab.global", "accessToken")).thenReturn("glpat-test");
        when(repositories.groupProjects("BL000001")).thenReturn(List.of(
                project("11", "scf-order", "scf/scf-order"),
                project("12", "scf-saps", "scf/scf-saps"),
                project("13", "gateway", "scf/pay/gateway")));
        doReturn(response).when(http).send(any(HttpRequest.class), any());
        when(response.statusCode()).thenReturn(200);
        when(matcher.match("cairui", "cairui@xxt.com", "BL000001")).thenReturn(Optional.of(new UserIdentity("cairui", "蔡锐", null)));
        when(matcher.match("lvliuhao", "", "BL000001")).thenReturn(Optional.empty());
    }

    @Test
    void wholeFileBlameAggregatesByAuthorAndResolvesAccounts() throws Exception {
        when(response.body()).thenReturn("[" + segment(A, "cairui", "cairui@xxt.com", "2026-12-01T10:00:00.000+08:00", "限额", 1, 2, 3)
                + "," + segment(B, "lvliuhao", "", "2026-11-01T10:00:00.000+08:00", "初始化", 4)
                + "," + segment(A, "cairui", "cairui@xxt.com", "2026-12-03T10:00:00.000+08:00", "修复", 5) + "]");

        ObjectNode result = service.blame("BL000001", "SCF-Order", "src/main/java/OrderLimit.java", null, null, null);

        assertEquals("scf/scf-order", result.path("projectPath").asText());
        assertEquals("默认分支", result.path("ref").asText());
        assertEquals("src/main/java/OrderLimit.java", result.path("file").asText());
        assertEquals(5, result.path("totalLines").asInt());
        assertFalse(result.has("ranges"), "未给行区间时不返回 ranges");

        // 按行数降序；同一作者的多次提交合并，最近提交与提交时间取最晚一次
        var authors = result.path("authors");
        assertEquals(2, authors.size());
        assertEquals("cairui", authors.get(0).path("authorName").asText());
        assertEquals("cairui@xxt.com", authors.get(0).path("authorEmail").asText());
        assertEquals(4, authors.get(0).path("lines").asInt());
        assertEquals(A, authors.get(0).path("lastCommit").asText());
        assertEquals("2026-12-03T10:00:00.000+08:00", authors.get(0).path("lastCommitAt").asText());
        assertEquals("cairui", authors.get(0).path("userName").asText());
        assertEquals("lvliuhao", authors.get(1).path("authorName").asText());
        assertEquals(1, authors.get(1).path("lines").asInt());
        assertFalse(authors.get(1).has("userName"), "对不上账号的作者不带 userName");

        // matchedUsers 只列对上账号的作者
        assertEquals(1, result.path("matchedUsers").size());
        assertEquals("cairui", result.path("matchedUsers").get(0).path("userName").asText());
        assertEquals("蔡锐", result.path("matchedUsers").get(0).path("displayName").asText());

        // 请求：仓库名忽略大小写解析到项目编号，文件路径整体编码，带访问令牌
        var request = sentRequest();
        assertEquals(BASE + "/api/v4/projects/11/repository/files/src%2Fmain%2Fjava%2FOrderLimit.java/blame", request.uri().toString());
        assertEquals("glpat-test", request.headers().firstValue("PRIVATE-TOKEN").orElse(null));
    }

    @Test
    void rangedBlameReturnsPerRangeCommitsAndEncodesRefAndChinesePath() throws Exception {
        when(response.body()).thenReturn("[" + segment(A, "cairui", "cairui@xxt.com", "2026-12-03T10:00:00.000+08:00", "修复 限额", 10, 11, 12)
                + "," + segment(B, "lvliuhao", "", "2026-11-01T10:00:00.000+08:00", "初始化", 13) + "]");

        ObjectNode result = service.blame("BL000001", "scf/pay/gateway", "a b/支付.java", 10, 13, "feature/x y");

        assertEquals(BASE + "/api/v4/projects/13/repository/files/a%20b%2F%E6%94%AF%E4%BB%98.java/blame"
                + "?ref=feature%2Fx%20y&range[start]=10&range[end]=13", sentRequest().uri().toString());
        assertEquals("feature/x y", result.path("ref").asText());
        assertEquals(4, result.path("totalLines").asInt());
        var ranges = result.path("ranges");
        assertEquals(2, ranges.size());
        assertEquals(10, ranges.get(0).path("startLine").asInt());
        assertEquals(12, ranges.get(0).path("endLine").asInt());
        assertEquals(A, ranges.get(0).path("commit").asText());
        assertEquals("2026-12-03T10:00:00.000+08:00", ranges.get(0).path("committedAt").asText());
        assertEquals("cairui", ranges.get(0).path("authorName").asText());
        assertEquals("修复 限额", ranges.get(0).path("summary").asText());
        assertEquals(13, ranges.get(1).path("startLine").asInt());
        assertEquals(13, ranges.get(1).path("endLine").asInt());
        assertEquals(B, ranges.get(1).path("commit").asText());
        assertTrue(ranges.get(1).path("authorEmail").isNull());
    }

    @Test
    void repositoryMayBeGivenAsIdNamePathNamespaceOrUrl() throws Exception {
        when(response.body()).thenReturn("[" + segment(A, "cairui", "cairui@xxt.com", "2026-12-03T10:00:00.000+08:00", "修复", 1) + "]");

        assertEquals("scf/scf-order", service.blame("BL000001", "scf/scf-order", "A.java", null, null, null).path("projectPath").asText());
        assertEquals("scf/scf-saps", service.blame("BL000001", "http://git/scf/scf-saps.git", "A.java", null, null, null).path("projectPath").asText());
        assertEquals("scf/pay/gateway", service.blame("BL000001", "13", "A.java", null, null, null).path("projectPath").asText());

        // 只给起始行：区间为该行
        service.blame("BL000001", "scf-order", "A.java", 7, null, null);
        assertTrue(sentRequest().uri().toString().endsWith("/blame?range[start]=7&range[end]=7"));
    }

    @Test
    void invalidArgumentsAndUnknownRepositoryGiveClearChineseErrors() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> service.blame("BL000001", "scf-order", "A.java", 1, 501, null));
        assertEquals("行区间不能超过 500 行，请缩小 lineStart / lineEnd", error.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", "scf-order", "A.java", 20, 10, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", "scf-order", "A.java", 0, 10, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", "scf-order", "/etc/passwd", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", "scf-order", "../other/A.java", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame(" ", "scf-order", "A.java", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", " ", "A.java", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.blame("BL000001", "scf-order", " ", null, null, null));

        var missing = assertThrows(IllegalArgumentException.class,
                () -> service.blame("BL000001", "scf-not-exist", "A.java", null, null, null));
        assertTrue(missing.getMessage().contains("找不到仓库「scf-not-exist」"), missing.getMessage());
        assertTrue(missing.getMessage().contains("scf/scf-order、scf/scf-saps、scf/pay/gateway"), missing.getMessage());
        verifyNoInteractions(http);
    }

    @Test
    void gitlabErrorsAreReportedWithoutLeakingTheToken() throws Exception {
        when(response.statusCode()).thenReturn(404);
        var missing = assertThrows(IllegalArgumentException.class,
                () -> service.blame("BL000001", "scf-order", "Nope.java", null, null, "feature/x"));
        assertTrue(missing.getMessage().contains("仓库 scf/scf-order 里找不到文件（分支 feature/x 上）：Nope.java"), missing.getMessage());

        when(response.statusCode()).thenReturn(401);
        var unauthorized = assertThrows(IllegalStateException.class,
                () -> service.blame("BL000001", "scf-order", "A.java", null, null, null));
        assertEquals("GitLab 访问令牌无效或无权限（状态码 401）", unauthorized.getMessage());

        when(response.statusCode()).thenReturn(500);
        when(response.body()).thenReturn("internal error");
        var serverError = assertThrows(IllegalStateException.class,
                () -> service.blame("BL000001", "scf-order", "A.java", null, null, null));
        assertEquals("GitLab API 返回状态码 500：internal error", serverError.getMessage());

        doThrow(new java.io.IOException("Connection refused")).when(http).send(any(HttpRequest.class), any());
        var unreachable = assertThrows(IllegalStateException.class,
                () -> service.blame("BL000001", "scf-order", "A.java", null, null, null));
        assertTrue(unreachable.getMessage().startsWith("GitLab 访问失败：Connection refused"), unreachable.getMessage());

        when(configs.requirePlainValue("gitlab.global", "accessToken")).thenReturn(null);
        var unconfigured = assertThrows(IllegalArgumentException.class,
                () -> service.blame("BL000001", "scf-order", "A.java", null, null, null));
        assertEquals("未配置 GitLab 访问令牌（gitlab.global.accessToken）", unconfigured.getMessage());
    }

    @Test
    void wholeFileBlameOverFiveThousandLinesRequiresARange() throws Exception {
        var lines = new StringBuilder();
        for (int i = 1; i <= 5001; i++) lines.append(i).append(',');
        when(response.body()).thenReturn("[{\"commit\":{\"id\":\"" + A + "\",\"author_name\":\"cairui\"},\"lines\":[" + lines + "5002]}]");

        var error = assertThrows(IllegalArgumentException.class,
                () -> service.blame("BL000001", "scf-order", "Big.java", null, null, null));
        assertEquals("文件共 5002 行，超过 5000 行，请用 lineStart / lineEnd 指定不超过 500 行的区间后再查", error.getMessage());
    }

    @Test
    void commitAuthorReturnsTheRealAuthorOrEmptyWhenItCannotBeVerified() throws Exception {
        when(response.body()).thenReturn("{\"id\":\"" + A + "\",\"author_name\":\"cairui\",\"author_email\":\"cairui@xxt.com\","
                + "\"committed_date\":\"2026-12-03T10:00:00.000+08:00\",\"authored_date\":\"2026-11-30T09:00:00.000+08:00\",\"title\":\"修复限额\"}");

        var author = service.commitAuthor("BL000001", "scf-order", A.substring(0, 8)).orElseThrow();
        assertEquals(A, author.id());
        assertEquals("cairui", author.authorName());
        assertEquals("cairui@xxt.com", author.authorEmail());
        assertEquals("2026-12-03T10:00:00.000+08:00", author.committedAt());
        assertEquals("修复限额", author.title());
        assertEquals(BASE + "/api/v4/projects/11/repository/commits/" + A.substring(0, 8), sentRequest().uri().toString());

        // 提交不存在：空，不抛
        when(response.statusCode()).thenReturn(404);
        assertTrue(service.commitAuthor("BL000001", "scf-order", A).isEmpty());
        // 仓库对不上、没给仓库、提交格式不对：空，且不访问 GitLab
        clearInvocations(http);
        assertTrue(service.commitAuthor("BL000001", "scf-not-exist", A).isEmpty());
        assertTrue(service.commitAuthor("BL000001", null, A).isEmpty());
        assertTrue(service.commitAuthor("BL000001", "scf-order", "not-a-sha").isEmpty());
        verifyNoInteractions(http);
        assertThrows(IllegalArgumentException.class, () -> service.commitAuthor(" ", "scf-order", A));
    }

    private HttpRequest sentRequest() throws Exception {
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, atLeast(0)).send(captor.capture(), any());
        return captor.getValue();
    }

    private static String segment(String commit, String author, String email, String committedAt, String title, int... lines) {
        var joined = new StringBuilder();
        for (int line : lines) {
            if (!joined.isEmpty()) joined.append(',');
            joined.append(line);
        }
        return "{\"commit\":{\"id\":\"" + commit + "\",\"author_name\":\"" + author + "\",\"author_email\":\"" + email
                + "\",\"committed_date\":\"" + committedAt + "\",\"title\":\"" + title + "\"},\"lines\":[" + joined + "]}";
    }

    private static GitlabRepositoryService.GitlabProject project(String id, String path, String pathWithNamespace) {
        return new GitlabRepositoryService.GitlabProject(id, path, path, pathWithNamespace,
                "http://git/" + pathWithNamespace + ".git", "http://git/" + pathWithNamespace);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> httpResponse() {
        return mock(HttpResponse.class);
    }
}
