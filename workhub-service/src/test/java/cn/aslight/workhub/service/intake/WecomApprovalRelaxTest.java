package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * REQ-d4ba7da5：企微审批单是审批人就能看（不需要需求录入权限），没有录入权限只能看「我」；
 * 预览按表单的开发负责人、质量负责人给出建议账号，收录时测试负责人落到需求上。列表跑生产 Mapper SQL（H2）。
 */
class WecomApprovalRelaxTest extends WecomApprovalSyncTestBase {
    private static final String GROUP = "wecom.approval";
    private static final String CODE = "0001234567890123";
    private static final long DAY = 86400;

    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomApprovalClient client = mock(WecomApprovalClient.class);
    private final UserMapper users = mock(UserMapper.class);
    private final IntakeMapper records = mock(IntakeMapper.class);
    private final IntakeStructuredFieldMapper fields = mock(IntakeStructuredFieldMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final AtomicReference<IntakeRecordEntity> saved = new AtomicReference<>();
    private WecomApprovalService service;

    @BeforeEach
    void setUp() {
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("true");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(config.requirePlainValue(GROUP, "corpId")).thenReturn(CORP);
        when(config.requireSecretValue(GROUP, "secret")).thenReturn("mock-only");
        when(records.insert(any())).thenAnswer(call -> {
            IntakeRecordEntity row = call.getArgument(0);
            row.setId(42L);
            saved.set(row);
            return 1;
        });
        when(records.findById(42L)).thenAnswer(call -> saved.get());
        when(records.existsApproval(any(), any())).thenReturn(false);
        IntakeService intake = new IntakeService(records, mock(IntakeHistoryMapper.class),
                mock(IntakeWorkItemRelationMapper.class), mock(IntakeTodoMapper.class), fields, lines, attachments,
                new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(),
                mock(IntakeEnrichmentService.class), null, null, new ObjectMapper(), null, users, null);
        service = new WecomApprovalService(client, new WecomApprovalAccess(config, new WecomApprovalDirectory(mock(WecomContactClient.class))),
                records, mapper, intake, users, mock(WecomApprovalAttachments.class));
        when(users.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("shihao", "石浩", null),
                new UserOptionResponse("wangwenlong", "王文龙", null),
                new UserOptionResponse("zhanghongjun", "张红军", null),
                new UserOptionResponse("dup1", "重名", null),
                new UserOptionResponse("dup2", "重名", null)));
        when(users.findActiveByDisplayName(any())).thenAnswer(call -> users.findActiveUsers().stream()
                .filter(user -> call.getArgument(0).equals(user.displayName())).toList());
    }

    @Test
    void accountWithoutCreatePermissionOnlySeesApprovalsWhereTheyAreAnApprover() {
        long mine = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(mine, "u1");
        long theirs = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        seedApprover(theirs, "u2");
        seedUser("cairui", "蔡锐", "u1");

        // 传 mineOnly=false、指定别人，也被强制按「我」筛。
        var page = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, "u2", false), "cairui", false);

        assertEquals(List.of("A"), codes(page), "只返回自己是审批人的单");
        assertTrue(page.restricted());
        assertTrue(page.approvers().isEmpty(), "不返回候选审批人");
        assertEquals(new WecomApproval.Approver("u1", "蔡锐"), page.me(), "仍返回「我」，页面锁定用它");
    }

    @Test
    void accountWithoutCreatePermissionAndWithoutWecomBindingGetsAnEmptyPage() {
        long mine = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(mine, "u1");
        seedUser("nobody", "没绑定", null);

        var page = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null), "nobody", false);

        assertTrue(page.items().isEmpty(), "没绑定企微账号时不返回全部");
        assertTrue(page.restricted());
        assertTrue(page.approvers().isEmpty());
        assertNull(page.me());
    }

    @Test
    void accountWithCreatePermissionSeesEverythingAsBefore() {
        long mine = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(mine, "u1");
        long theirs = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        seedApprover(theirs, "u2");
        seedUser("cairui", "蔡锐", "u1");
        seedUser("zhangsan", "张三", "u2");

        var page = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null), "cairui");

        assertEquals(List.of("A", "B"), codes(page), "有录入权限：不按审批人筛，行为与放开前一致");
        assertFalse(page.restricted());
        assertEquals(2, page.approvers().size(), "返回候选审批人");
        assertEquals(new WecomApproval.Approver("u1", "蔡锐"), page.me());
    }

    @Test
    void previewIsLimitedToApproversForAccountsWithoutCreatePermission() {
        seedUser("cairui", "蔡锐", "u1");
        long mine = seedApproval(CODE, "DEVELOPMENT", NOW - 100, 2, NOW);
        seedApprover(mine, "u1");
        when(client.detail(CORP, "mock-only", CODE)).thenReturn(info("王文龙", "张红军"));

        var preview = service.preview(CODE, "cairui", false);
        assertEquals("wangwenlong", preview.suggestedOwnerUserName(), "表单的开发负责人王文龙换算成账号");
        assertEquals("zhanghongjun", preview.suggestedTesterUserName(), "表单的质量负责人张红军换算成账号");

        seedUser("stranger", "外人", "u9");
        AccessDeniedException denied = assertThrows(AccessDeniedException.class,
                () -> service.preview(CODE, "stranger", false));
        assertEquals("只能查看自己是审批人的审批单", denied.getMessage());
        verify(client, times(1)).detail(CORP, "mock-only", CODE);

        seedUser("unbound", "没绑定", null);
        assertThrows(AccessDeniedException.class, () -> service.preview(CODE, "unbound", false), "没绑定企微账号同样不能看");
        assertEquals("wangwenlong", service.preview(CODE, "stranger", true).suggestedOwnerUserName(),
                "有录入权限的人不按账号设限");
        assertThrows(IllegalArgumentException.class, () -> service.preview("abc", "stranger", false), "编号格式先校验");
    }

    @Test
    void namesThatDoNotMatchExactlyOneActiveAccountGiveNoSuggestion() {
        long id = seedApproval(CODE, "DEVELOPMENT", NOW - 100, 2, NOW);
        seedApprover(id, "u1");
        when(client.detail(CORP, "mock-only", CODE)).thenReturn(info("耿庆阳", "重名"));

        var preview = service.preview(CODE);

        assertNull(preview.suggestedOwnerUserName(), "没有账号的姓名换不上");
        assertNull(preview.suggestedTesterUserName(), "重名换不上，不能猜");
        when(client.detail(CORP, "mock-only", CODE)).thenReturn(info(" 薛文涛 ", "石浩"));
        assertEquals("shihao", service.preview(CODE).suggestedTesterUserName(), "表单里带空格也能对上");
        assertNull(service.preview(CODE).suggestedOwnerUserName(), "错别字换不上");
    }

    @Test
    void importWritesTheSuggestedTesterOntoTheIntake() {
        long id = seedApproval(CODE, "DEVELOPMENT", NOW - 100, 2, NOW);
        seedApprover(id, "u1");
        when(client.detail(CORP, "mock-only", CODE)).thenReturn(info("石浩", "张红军"));
        BusinessLineEntity line = new BusinessLineEntity();
        line.setEnabled(true);
        line.setBusinessLineCode("BL_TEST");
        line.setBusinessLineName("示例业务线");
        when(lines.findByCode("BL_TEST")).thenReturn(line);
        String fingerprint = service.preview(CODE).fingerprint();

        service.importApproval(new WecomApproval.Import(CODE, fingerprint, "BL_TEST", "shihao", "SDD", null), "cairui");

        assertEquals("zhanghongjun", saved.get().getTestOwnerUserName(), "收录时把表单的质量负责人落到需求上");
        assertEquals("shihao", saved.get().getDevelopmentOwnerUserName(), "研发负责人仍是请求里选的人");

        when(client.detail(CORP, "mock-only", CODE)).thenReturn(info("石浩", "耿庆阳"));
        String next = service.preview(CODE).fingerprint();
        saved.set(null);
        doAnswer(call -> {
            call.<IntakeRecordEntity>getArgument(0).setId(43L);
            saved.set(call.getArgument(0));
            return 1;
        }).when(records).insert(any());
        when(records.findById(43L)).thenAnswer(call -> saved.get());
        service.importApproval(new WecomApproval.Import(CODE, next, "BL_TEST", "shihao", "SDD", null), "cairui");
        assertNull(saved.get().getTestOwnerUserName(), "换不上账号时为空");
    }

    private static List<String> codes(WecomApproval.Page page) {
        return page.items().stream().map(WecomApproval.Summary::approvalCode).toList();
    }

    private ObjectNode info(String devOwner, String tester) {
        return (ObjectNode) new ObjectMapper().readTree("""
                {"sp_no":"0001234567890123","sp_status":2,"sp_name":"示例审批","template_id":"dev",
                 "apply_time":1710000023,"applyer":{"userid":"u1","partyid":8},
                 "apply_data":{"contents":[
                   {"control":"Textarea","title":[{"text":"需求简介"}],"value":{"text":"原始需求"}},
                   {"control":"Text","title":[{"text":"开发负责人"}],"value":{"text":"%s"}},
                   {"control":"Text","title":[{"text":"质量负责人"}],"value":{"text":"%s"}}
                 ]}}
                """.formatted(devOwner, tester));
    }
}
