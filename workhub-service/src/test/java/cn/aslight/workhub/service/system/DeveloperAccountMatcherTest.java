package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** git 提交作者对 WorkHub 账号（REQ-2c66af44 v2.2）：邮箱 → 邮箱本地部分 → 账号名 → 显示名，多人同名优先业务线成员，对不上不猜。 */
class DeveloperAccountMatcherTest {
    private final UserMapper users = mock(UserMapper.class);
    private final DeveloperAccountMatcher matcher = new DeveloperAccountMatcher(users);

    @BeforeEach
    void setUp() {
        when(users.findActiveUserIdentities()).thenReturn(List.of(
                user("cairui", "蔡锐", null),
                user("zhangsan", "张三", "ZhangSan@xxt.com"),
                user("lisi", "李四", null),
                user("wangwu", "王五", null)));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("wangwu", "王五", "保费分期")));
    }

    @Test
    void matchesByEmailThenLocalPartThenUserNameThenDisplayName() {
        // 1. 作者邮箱 = 账号邮箱（忽略大小写）
        assertEquals("zhangsan", matcher.match("任意昵称", "zhangsan@XXT.com", "BL000001").orElseThrow().userName());
        // 2. 作者邮箱的本地部分 = 账号名
        assertEquals("cairui", matcher.match("sh", "CaiRui@other.com", "BL000001").orElseThrow().userName());
        // 3. 作者名 = 账号名（忽略大小写）
        assertEquals("cairui", matcher.match("CaiRui", "", "BL000001").orElseThrow().userName());
        // 4. 作者名 = 显示名
        assertEquals("cairui", matcher.match("蔡锐", null, "BL000001").orElseThrow().userName());
        // 邮箱优先于姓名：名字像别人，但邮箱是张三的
        assertEquals("zhangsan", matcher.match("蔡锐", "zhangsan@xxt.com", "BL000001").orElseThrow().userName());
        // 唯一命中时不查业务线成员
        verify(users, never()).findBusinessLineMembers(any());
    }

    @Test
    void ambiguousHitsPreferBusinessLineMemberOtherwiseStayUnmatched() {
        when(users.findActiveUserIdentities()).thenReturn(List.of(
                user("wangwu", "王五", null), user("wangwu2", "王五", null),
                user("zhaoliu", "赵六", null), user("zhaoliu2", "赵六", null)));

        // 两个「王五」里只有 wangwu 是该业务线成员
        assertEquals("wangwu", matcher.match("王五", null, "BL000001").orElseThrow().userName());
        // 两个「赵六」都不是成员：不匹配
        assertTrue(matcher.match("赵六", null, "BL000001").isEmpty());
        // 没给业务线：无法取舍，不匹配
        assertTrue(matcher.match("王五", null, null).isEmpty());
    }

    @Test
    void unknownAuthorOrEmptyInputNeverMatches() {
        assertTrue(matcher.match("sh", null, "BL000001").isEmpty());
        assertTrue(matcher.match(null, null, "BL000001").isEmpty());
        assertTrue(matcher.match(" ", "", "BL000001").isEmpty());
        // 不含 @ 的邮箱不会拿整串去比账号名
        assertTrue(matcher.match(null, "cairui", "BL000001").isEmpty());
        verify(users, never()).findBusinessLineMembers(any());
    }

    private static UserIdentity user(String userName, String displayName, String email) {
        return new UserIdentity(userName, displayName, email);
    }
}
