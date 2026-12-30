package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImAgentIntegrationSchema;
import cn.aslight.workhub.dao.im.ImIdentityMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImIdentityEntity;
import cn.aslight.workhub.model.im.ImIdentityView;
import cn.aslight.workhub.model.im.ImUnmappedIdentityView;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.im.ImIdentityService.AlreadyMappedException;
import cn.aslight.workhub.service.im.ImIdentityService.Resolution;
import cn.aslight.workhub.service.im.ImIdentityService.Sender;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REJECTED;
import static cn.aslight.workhub.model.im.ImIdentityEntity.SOURCE_ADMIN;
import static cn.aslight.workhub.model.im.ImIdentityEntity.SOURCE_CREATE;
import static cn.aslight.workhub.service.im.ImIdentityService.RULE_EMAIL;
import static cn.aslight.workhub.service.im.ImIdentityService.RULE_IDENTITY;
import static cn.aslight.workhub.service.im.ImIdentityService.RULE_USERNAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-04：平台用户到 WorkHub 账号的解析与对应。
 * 用真实迁移在 H2（MODE=MySQL）上建表，核对三条规则的顺序、账号停用的处理、待对应清单和两侧唯一。
 */
class ImIdentityServiceTest {
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 12, 24, 9, 0, 0);
    private static final LocalDateTime T2 = T1.plusMinutes(1);
    private static final LocalDateTime T3 = T1.plusMinutes(5);

    private static final UserIdentity SHIHAO = new UserIdentity("shihao", "石浩", "ShiHao@Example.com");
    private static final UserIdentity WANGWU = new UserIdentity("wangwu", "王五", null);
    private static final UserIdentity DUP1 = new UserIdentity("dup1", "甲", "shared@example.com");

    private Connection keepAlive;
    private SqlSession session;
    private JdbcTemplate jdbc;
    private AgentImTaskMapper tasks;
    private SystemAuditService audit;
    private ImIdentityService service;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        ImAgentIntegrationSchema.create(jdbc);
        ImAgentIntegrationSchema.migrate(jdbc);
        // 邮箱列不唯一：shared@example.com 对应两个启用的账号
        jdbc.update("INSERT INTO sys_user (user_name, display_name, email, status, deleted) VALUES "
                + "('shihao', '石浩', 'ShiHao@Example.com', 'ACTIVE', 0), "
                + "('wangwu', '王五', NULL, 'ACTIVE', 0), "
                + "('lisi', '李四', 'lisi@example.com', 'DISABLED', 0), "
                + "('zhaoliu', '赵六', 'zhaoliu@example.com', 'ACTIVE', 1), "
                + "('dup1', '甲', 'shared@example.com', 'ACTIVE', 0), "
                + "('dup2', '乙', 'SHARED@example.com', 'ACTIVE', 0)");

        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), source));
        config.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(ImIdentityMapper.class, UserMapper.class, AgentImTaskMapper.class)) {
            config.addMapper(mapper);
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession(true);
        tasks = session.getMapper(AgentImTaskMapper.class);
        audit = mock(SystemAuditService.class);
        service = new ImIdentityService(session.getMapper(ImIdentityMapper.class), session.getMapper(UserMapper.class), tasks, audit);
    }

    @AfterEach
    void close() throws Exception {
        session.close();
        keepAlive.close();
    }

    @Test
    void resolvesByIdentityFirstThenUniqueEmailThenExactUserName() {
        // 第三条：平台标识与账号名完全相等，多一个空格都不行
        assertEquals(new Resolution("wangwu", RULE_USERNAME, WANGWU), service.resolve(new Sender("wangwu", "王五", null)));
        assertEquals(new Resolution("wangwu ", null, null), service.resolve(new Sender("wangwu ", "王五", null)));

        // 第二条：邮箱，忽略大小写，首尾空白由这里去掉；返回的是库里的账号和显示名
        assertEquals(new Resolution("zhang.san", RULE_EMAIL, SHIHAO),
                service.resolve(new Sender("zhang.san", "张三", "shihao@example.com")));
        assertEquals(new Resolution("zhang.san", RULE_EMAIL, SHIHAO),
                service.resolve(new Sender("zhang.san", "张三", " SHIHAO@example.com ")));

        // 邮箱查出不只一个账号：不认，继续按用户名找
        assertEquals(new Resolution("dup1", RULE_USERNAME, DUP1), service.resolve(new Sender("dup1", "甲", "shared@example.com")));
        // 三条都不中就是没对应上
        assertEquals(new Resolution("nobody", null, null), service.resolve(new Sender("nobody", "无名", "shared@example.com")));
        assertEquals(new Resolution("nobody", null, null), service.resolve(new Sender("nobody", "无名", null)));
        // 没有平台标识就没法解析
        assertFalse(service.resolve(new Sender("", "空", "shihao@example.com")).matched());
        assertFalse(service.resolve(null).matched());

        // 第一条：已对应的标识优先于邮箱和用户名
        service.bind(new Sender("shihao", "石浩", null), "wangwu", SOURCE_CREATE, "system", null);
        assertEquals(new Resolution("shihao", RULE_IDENTITY, WANGWU),
                service.resolve(new Sender("shihao", "石浩", "shihao@example.com")));
    }

    @Test
    void disabledOrDeletedAccountCountsAsUnmappedEvenWhenMapped() {
        // 账号停用或已删除：邮箱和用户名两条规则都不算命中
        assertEquals(new Resolution("lisi", null, null), service.resolve(new Sender("lisi", "李四", "lisi@example.com")));
        assertEquals(new Resolution("zhaoliu", null, null), service.resolve(new Sender("zhaoliu", "赵六", "zhaoliu@example.com")));

        // 已对应，但账号后来停用：算没对应上，也不再按邮箱或用户名换成别的账号（这里平台标识 wangwu 恰好是另一个启用账号的名字）
        service.bind(new Sender("wangwu", "王五", null), "shihao", SOURCE_CREATE, "system", null);
        sql("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = 'shihao'");
        assertEquals(new Resolution("wangwu", null, null), service.resolve(new Sender("wangwu", "王五", "shihao@example.com")));

        // 账号重新启用后这条对应恢复生效
        sql("UPDATE sys_user SET status = 'ACTIVE' WHERE user_name = 'shihao'");
        assertEquals(new Resolution("wangwu", RULE_IDENTITY, SHIHAO), service.resolve(new Sender("wangwu", "王五", null)));
    }

    @Test
    void unmappedSendersAreListedUntilTheyResolveAgain() {
        task("tsk-1", "zhangsan", "张三", null, null, T1);
        task("tsk-2", "zhangsan", "张三", null, null, T3);
        task("tsk-3", "lisi", "李四", "lisi@example.com", null, T2);
        // 解析出账号的任务、没有发起人标识的任务都不进清单
        task("tsk-4", "wangwu", "王五", null, "wangwu", T3);
        task("tsk-5", null, "无名", null, null, T3);

        // 解析不出的发起人：能在待对应清单里看到，最近出现的在前
        assertEquals(List.of(new ImUnmappedIdentityView("zhangsan", "张三", T3, 2),
                new ImUnmappedIdentityView("lisi", "李四", T2, 1)), service.listUnmapped());

        // 管理员做了对应：显示名取任务里用过的，来源记 ADMIN，之后就不再待对应
        ImIdentityView bound = service.bindByAdmin("zhangsan", "shihao", "admin", "10.0.0.9");
        assertNotNull(bound.boundAt());
        assertEquals(new ImIdentityView("zhangsan", "张三", null, "shihao", "石浩", SOURCE_ADMIN, bound.boundAt()), bound);
        assertEquals(List.of(new ImUnmappedIdentityView("lisi", "李四", T2, 1)), service.listUnmapped());

        // 账号重新启用后能按用户名解析出来，也不再待对应
        sql("UPDATE sys_user SET status = 'ACTIVE' WHERE user_name = 'lisi'");
        assertEquals(List.of(), service.listUnmapped());

        // 取消对应后又回到待对应；本来就没有对应时不报错
        assertTrue(service.unbind("zhangsan", "admin", "10.0.0.9"));
        assertFalse(service.unbind("zhangsan", "admin", "10.0.0.9"));
        assertEquals(List.of(new ImUnmappedIdentityView("zhangsan", "张三", T3, 2)), service.listUnmapped());
    }

    @Test
    void bindRequiresAnEnabledAccountAndOneMappingPerSide() {
        assertEquals("平台用户标识不能为空", reason(() -> service.bind(null, "shihao", SOURCE_ADMIN, "admin", null)));
        assertEquals("平台用户标识不能为空",
                reason(() -> service.bind(new Sender("  ", "空", null), "shihao", SOURCE_ADMIN, "admin", null)));
        assertEquals("平台用户标识不能超过 128 个字符",
                reason(() -> service.bind(new Sender("x".repeat(129), "长", null), "shihao", SOURCE_ADMIN, "admin", null)));
        assertEquals("WorkHub 账号不能为空", reason(() -> service.bind(new Sender("a", "甲", null), " ", SOURCE_ADMIN, "admin", null)));
        assertEquals("WorkHub 账号不能超过 64 个字符",
                reason(() -> service.bind(new Sender("a", "甲", null), "x".repeat(65), SOURCE_ADMIN, "admin", null)));
        assertEquals("未知的对应来源：MANUAL",
                reason(() -> service.bind(new Sender("a", "甲", null), "shihao", "MANUAL", "admin", null)));

        // 对应的账号必须存在且启用：不存在、停用、已删除都不行
        assertEquals("WorkHub 账号不存在或已停用：nobody",
                reason(() -> service.bind(new Sender("a", "甲", null), "nobody", SOURCE_ADMIN, "admin", null)));
        assertEquals("WorkHub 账号不存在或已停用：lisi",
                reason(() -> service.bind(new Sender("a", "甲", null), "lisi", SOURCE_ADMIN, "admin", null)));
        assertEquals("WorkHub 账号不存在或已停用：zhaoliu",
                reason(() -> service.bind(new Sender("a", "甲", null), "zhaoliu", SOURCE_ADMIN, "admin", null)));
        assertEquals(0, count("pm_agent_integration_identity"));
        verifyNoInteractions(audit);

        // 建立：显示名和邮箱去掉首尾空白，审计写 sys_operation_log
        ImIdentityView view = service.bind(new Sender(" a ", " 甲 ", " a@example.com "), "shihao", SOURCE_ADMIN, "admin", "10.0.0.1");
        assertEquals(new ImIdentityView("a", "甲", "a@example.com", "shihao", "石浩", SOURCE_ADMIN, view.boundAt()), view);
        verify(audit).operation("admin", "agent:integration:manage", "CREATE", "AGENT_INTEGRATION_IDENTITY", "a", null,
                "平台用户 a 对应账号 shihao（来源 ADMIN）", "SUCCESS", null, "10.0.0.1");

        // 一个平台标识只能对应一个账号
        AlreadyMappedException byImUser = assertThrows(AlreadyMappedException.class,
                () -> service.bind(new Sender("a", "甲", null), "wangwu", SOURCE_ADMIN, "admin", null));
        assertEquals("平台用户 a 已经对应账号 shihao，请先取消原对应", byImUser.getMessage());
        assertEquals("a", byImUser.imUserId());
        assertEquals("wangwu", byImUser.username());

        // 一个账号也只能对应一个平台标识
        AlreadyMappedException byAccount = assertThrows(AlreadyMappedException.class,
                () -> service.bindByAdmin("b", "shihao", "admin", null));
        assertEquals("账号 shihao 已经对应平台用户 a，请先取消原对应", byAccount.getMessage());
        assertEquals("b", byAccount.imUserId());
        assertEquals(1, count("pm_agent_integration_identity"), "重复对应没有写入");
        // 已被对应的账号可以取消后再对应给别的平台用户
        assertTrue(service.unbind("a", "admin", "10.0.0.2"));
        verify(audit).operation("admin", "agent:integration:manage", "DELETE", "AGENT_INTEGRATION_IDENTITY", "a",
                "平台用户 a 对应账号 shihao（来源 ADMIN）", null, "SUCCESS", null, "10.0.0.2");
        assertEquals("shihao", service.bindByAdmin("b", "shihao", "admin", null).username());
    }

    @Test
    void concurrentMappingHitsTheUniqueIndexAndIsReportedAsAlreadyMapped() {
        // 两个人同时做对应：前面的检查都看不到对方的那一行，由唯一索引挡住后一个
        var identities = mock(ImIdentityMapper.class);
        var users = mock(UserMapper.class);
        when(users.findActiveByUserName("shihao")).thenReturn(SHIHAO);
        when(identities.insert(any(ImIdentityEntity.class))).thenThrow(new DuplicateKeyException("uk_agent_integration_identity_user"));
        var racing = new ImIdentityService(identities, users, tasks, audit);

        AlreadyMappedException failure = assertThrows(AlreadyMappedException.class,
                () -> racing.bind(new Sender("a", "甲", null), "shihao", SOURCE_ADMIN, "admin", null));
        assertEquals("这个平台用户或该账号刚刚被对应，请刷新后核对", failure.getMessage());
        assertEquals("a", failure.imUserId());
        assertEquals("shihao", failure.username());
        verifyNoInteractions(audit);
    }

    @Test
    void boundListIsNewestFirstAndShowsDisabledAccountsWithoutDisplayName() {
        ImIdentityView first = service.bind(new Sender("a", "甲", "a@example.com"), "shihao", SOURCE_CREATE, "system", null);
        ImIdentityView second = service.bind(new Sender("b", "乙", null), "wangwu", SOURCE_ADMIN, "admin", null);
        assertEquals("a@example.com", first.platformEmail(), "邮箱原样保留");
        assertEquals(List.of(
                new ImIdentityView("b", "乙", null, "wangwu", "王五", SOURCE_ADMIN, second.boundAt()),
                new ImIdentityView("a", "甲", "a@example.com", "shihao", "石浩", SOURCE_CREATE, first.boundAt())),
                service.listBound());

        // 账号停用后这条对应还在清单里，只是没有显示名
        sql("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = 'shihao'");
        List<ImIdentityView> afterDisable = service.listBound();
        assertEquals("a", afterDisable.get(1).platformUserId());
        assertNull(afterDisable.get(1).userDisplayName());
        assertEquals("王五", afterDisable.get(0).userDisplayName());

        assertEquals("WorkHub 账号不存在或已停用：shihao",
                reason(() -> service.bindByAdmin("c", "shihao", "admin", null)));
    }

    private void task(String imTaskId, String senderId, String displayName, String email, String requester, LocalDateTime at) {
        AgentImTaskEntity task = new AgentImTaskEntity();
        task.setBindingId(1L);
        task.setImTaskId(imTaskId);
        task.setSenderId(senderId);
        task.setSenderDisplayName(displayName);
        task.setSenderEmail(email);
        task.setRequesterUsername(requester);
        task.setStatus(requester == null ? STATUS_REJECTED : STATUS_ACCEPTED);
        task.setReportAttempts(0);
        task.setCreatedAt(at);
        task.setUpdatedAt(at);
        tasks.insert(task);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    /** 直接改库后要清掉 MyBatis 的一级缓存：整个用例共用一个 SqlSession，不清的话读到的还是改之前的结果。 */
    private void sql(String statement) {
        jdbc.update(statement);
        session.clearCache();
    }

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }
}
