package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpIntakeAttachmentAuthorizationTest {

    private static final String READ = "get_intake_attachment";
    private static final String DOWNLOAD = "download_intake_attachment";
    private static final McpCallerContext CALLER = new McpCallerContext(
            McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
            42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null);

    private final McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private final McpCapabilityCatalog catalog = new McpCapabilityCatalog();
    private final AttachmentMapper attachments = mock(AttachmentMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final McpAuthorizationService auth = new McpAuthorizationService(
            governance, roles, catalog, attachments, intakes);
    private final ObjectNode args = JsonNodeFactory.instance.objectNode().put("attachmentId", "5");

    @BeforeEach
    void enableExternalReadOnly() {
        McpGovernanceConfigEntity config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        config.setExternalWriteEnabled(false);
        when(governance.getEntity()).thenReturn(config);
    }

    @Test
    void textPermissionDoesNotIncludeOriginalBytes() {
        grant(false, "INTAKE_READ");
        assertTrue(auth.isToolVisible(CALLER, READ));
        assertFalse(auth.isToolVisible(CALLER, DOWNLOAD));
        assertThrows(AccessDeniedException.class,
                () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args.put("intakeId", 9), null));
        verifyNoInteractions(attachments, intakes);
    }

    @Test
    void separateDownloadPermissionResolvesActualScopeWithoutWriteAccess() {
        grant(false, "INTAKE_ATTACHMENT_DOWNLOAD");
        stubIntake("BL000005");
        assertTrue(auth.isToolVisible(CALLER, DOWNLOAD));
        assertFalse(auth.isToolVisible(CALLER, READ));
        assertThrows(IllegalArgumentException.class, () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args, null));
        args.put("intakeId", "9").put("businessLine", "BL000002").put("environment", "PROD");
        var scope = auth.authorizeToolCall(CALLER, DOWNLOAD, args, null);
        assertEquals("INTAKE_ATTACHMENT_DOWNLOAD", scope.capabilityGroup());
        assertEquals("BL000005", scope.businessLineCode());
        assertNull(scope.environmentCode());
    }

    @Test
    void optionalIntakeIdDoesNotAllowCrossLineReadsOrSpoofedScopes() {
        grant(false, "INTAKE_READ", "INTAKE_ATTACHMENT_DOWNLOAD");
        IntakeRecordEntity intake = stubIntake("BL000005");
        assertEquals("BL000005", auth.authorizeToolCall(CALLER, READ, args, null).businessLineCode());
        args.put("businessLineCode", "BL000005").put("targetKey", "public-database");
        intake.setBusinessLineCode("BL000002");
        assertThrows(AccessDeniedException.class, () -> auth.authorizeToolCall(CALLER, READ, args, null));
        args.put("intakeId", 9);
        assertThrows(AccessDeniedException.class, () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args, null));
        intake.setBusinessLineCode(null);
        assertThrows(AccessDeniedException.class, () -> auth.authorizeToolCall(CALLER, READ, args, null));
        assertThrows(AccessDeniedException.class, () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args, null));
    }

    @Test
    void allLinesStillRequiresMatchingExistingIntake() {
        grant(true, "INTAKE_READ", "INTAKE_ATTACHMENT_DOWNLOAD");
        stubIntake(null);
        assertDoesNotThrow(() -> auth.authorizeToolCall(CALLER, READ, args, null));
        args.put("intakeId", 8);
        assertThrows(IllegalArgumentException.class, () -> auth.authorizeToolCall(CALLER, READ, args, null));
        assertThrows(IllegalArgumentException.class, () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args, null));
        args.put("intakeId", 9);
        when(intakes.findById(9L)).thenReturn(null);
        assertThrows(AccessDeniedException.class, () -> auth.authorizeToolCall(CALLER, DOWNLOAD, args, null));
    }

    @Test
    void onlyDetailAttachmentTypesAreAcceptedEvenWithoutIntakeId() {
        AttachmentEntity entity = new AttachmentEntity();
        entity.setBizId(9L);
        for (String type : List.of("INTAKE_SCREENSHOT", "INTAKE_ATTACHMENT", "INTAKE_DELIVERY_FILE")) {
            entity.setBizType(type);
            assertDoesNotThrow(() -> McpAuthorizationService.requireIntakeAttachment(entity, null));
        }
        for (String type : List.of("INTAKE_TODO_SCREENSHOT", "USER_AVATAR", "INTAKE_UNKNOWN")) {
            entity.setBizType(type);
            assertThrows(IllegalArgumentException.class,
                    () -> McpAuthorizationService.requireIntakeAttachment(entity, null));
        }
        assertThrows(IllegalArgumentException.class, () -> McpAuthorizationService.requireIntakeAttachment(null, 9L));
    }

    @Test
    void legacyConstructorKeepsInternalAccessAndFailsClosedForExternalAttachments() {
        var legacy = new McpAuthorizationService(governance, roles, catalog);
        grant(false, "INTAKE_READ");
        assertThrows(AccessDeniedException.class, () -> legacy.authorizeToolCall(CALLER, READ, args, null));
        assertTrue(legacy.isToolVisible(McpCallerContext.internalService(), DOWNLOAD));
        assertDoesNotThrow(() -> legacy.authorizeToolCall(McpCallerContext.internalService(), READ, args, null));
    }

    private void grant(boolean allLines, String... groups) {
        List<String> enabledGroups = List.of(groups);
        var grant = new McpRolePolicyService.EffectiveRoleGrant(true, List.of("READER"), enabledGroups,
                catalog.toolsInGroups(enabledGroups), allLines, Set.of("BL000005"), false);
        when(roles.evaluateForUser(CALLER.userId(), CALLER.userName(), CALLER.clientTier())).thenReturn(grant);
    }

    private IntakeRecordEntity stubIntake(String code) {
        AttachmentEntity entity = new AttachmentEntity();
        entity.setId(5L);
        entity.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        entity.setBizId(9L);
        when(attachments.findById(5L)).thenReturn(entity);
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(9L);
        intake.setBusinessLineCode(code);
        when(intakes.findById(9L)).thenReturn(intake);
        return intake;
    }
}
