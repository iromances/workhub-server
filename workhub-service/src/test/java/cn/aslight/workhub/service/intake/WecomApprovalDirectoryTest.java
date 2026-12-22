package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.integration.wecom.WecomContactClient;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** REQ-c90e9b73：审批单取名用的企微通讯录——两张表怎么建、缓存多久、读不到时怎么降级。 */
class WecomApprovalDirectoryTest {
    private static final WecomApprovalAccess.Scope SCOPE = new WecomApprovalAccess.Scope("demo", "mock-only", Map.of());

    private final WecomContactClient client = mock(WecomContactClient.class);
    private final TickClock clock = new TickClock();
    private final WecomApprovalDirectory directory = new WecomApprovalDirectory(client, clock);

    @Test
    void buildsUserAndDepartmentTablesAndCachesThemForTenMinutes() {
        doReturn(List.of(member("u1", " 张三 ", 1), member("u2", "李四", 5), member("u3", " ", 1),
                member("u4", "名".repeat(129), 1))).when(client).members("demo", "mock-only");
        doReturn(List.of(new WecomContactClient.Department(8L, "研发部", 1L, 1),
                new WecomContactClient.Department(9L, " ", 1L, 2))).when(client).departments("demo", "mock-only");

        var first = directory.load(SCOPE);

        assertEquals(Map.of("u1", "张三", "u2", "李四"), first.users(),
                "去掉首尾空白；已退出的成员也带上；没名字或名字放不进两列的不要");
        assertEquals(Map.of("8", "研发部"), first.departments(), "键是企微部门 id 的文本形式");
        assertEquals("张三", first.user("u1"));
        assertNull(first.user("u9"));
        assertNull(first.user(null));
        assertEquals("研发部", first.department("8"));
        assertNull(first.department("研发部"), "按 id 查，不按名称查");

        assertSame(first, directory.load(SCOPE));
        clock.advance(WecomApprovalDirectory.TTL_MILLIS - 1);
        assertSame(first, directory.load(SCOPE), "缓存期内不再拉");
        verify(client, times(1)).members("demo", "mock-only");
        verify(client, times(1)).departments("demo", "mock-only");

        clock.advance(1);
        assertNotSame(first, directory.load(SCOPE), "过了缓存期重新拉");
        verify(client, times(2)).members("demo", "mock-only");
        verify(client, times(2)).departments("demo", "mock-only");
    }

    @Test
    void aChangedCredentialIsNotServedFromTheCacheOfThePreviousOne() {
        doReturn(List.of(member("u1", "张三", 1))).when(client).members("demo", "mock-only");
        assertEquals("张三", directory.load(SCOPE).user("u1"));

        var other = new WecomApprovalAccess.Scope("demo", "another-secret", Map.of());
        doReturn(List.of(member("u1", "王五", 1))).when(client).members("demo", "another-secret");
        assertEquals("王五", directory.load(other).user("u1"));
        assertEquals("张三", directory.load(SCOPE).user("u1"), "换回原凭据要重新拉，不能拿另一份凭据的缓存");
        verify(client, times(2)).members("demo", "mock-only");
        verify(client, times(1)).members("demo", "another-secret");
    }

    @Test
    void aFailedFetchYieldsAnEmptyDirectoryAndIsNotRetriedWithinTheCachePeriod() {
        doThrow(new IllegalArgumentException("企微应用缺少通讯录查看权限，请联系管理员在企微后台开通"))
                .when(client).members(any(), any());

        var first = directory.load(SCOPE);

        assertTrue(first.users().isEmpty());
        assertTrue(first.departments().isEmpty());
        assertNull(first.user("u1"));
        verify(client, never()).departments(any(), any());
        clock.advance(WecomApprovalDirectory.TTL_MILLIS - 1);
        assertSame(first, directory.load(SCOPE), "缓存期内不再试，页面刷新再勤也不会反复打企微");
        verify(client, times(1)).members(any(), any());

        doReturn(List.of(member("u1", "张三", 1))).when(client).members("demo", "mock-only");
        clock.advance(1);
        assertEquals("张三", directory.load(SCOPE).user("u1"), "过了缓存期会再试");
    }

    @Test
    void unexpectedFailuresAreSwallowedTheSameWay() {
        doThrow(new IllegalStateException("boom")).when(client).members(any(), any());
        assertTrue(directory.load(SCOPE).users().isEmpty());

        doReturn(List.of(member("u1", "张三", 1))).when(client).members(any(), any());
        doThrow(new IllegalStateException("boom")).when(client).departments(any(), any());
        assertTrue(directory.load(new WecomApprovalAccess.Scope("demo", "second", Map.of())).users().isEmpty(),
                "成员表拉到了、部门表失败，整份都按空的算，不留下半份");
    }

    private static WecomContactClient.Member member(String userid, String name, int status) {
        return new WecomContactClient.Member(userid, name, null, status, null, List.of());
    }

    /** 可拨动的时钟。 */
    private static final class TickClock extends Clock {
        private Instant instant = Instant.ofEpochMilli(0);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        void advance(long millis) {
            instant = instant.plusMillis(millis);
        }
    }
}
