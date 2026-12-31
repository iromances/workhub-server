package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeAiDevelopmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisDraft;
import cn.aslight.workhub.model.intake.DevelopmentWorkItemDraft;
import cn.aslight.workhub.model.intake.IntakeAiDevelopmentEntity;
import cn.aslight.workhub.model.intake.IntakeAiDevelopmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.TreeSet;

/**
 * 设计完成后的 AI 分支开发编排（REQ-c051a911 改接到对话）：按系统配置把需求开发交给平台数字员工，
 * 启动 = 新建一个来源为 INTAKE_DEV 的会话并写入第一条消息（目标、资料、验收、交付方式），重试 = 在同一会话追加一条消息。
 * 回复完成且交付经平台回读 GitLab 核验通过才算开发完成。
 * 设计完成时可经 aiDevelopmentEnabled 选择人工开发，之后在开发中经 {@link #retry} 手动首次启动。
 * 配置（系统配置组 intake.aiDevelopment）：agentId 必填；environmentCode 默认 TEST。
 */
@Service
public class IntakeAiDevelopmentService {

    public static final String CONFIG_GROUP = "intake.aiDevelopment";
    public static final String CONFIG_KEY_AGENT_ID = "agentId";
    public static final String CONFIG_KEY_ENVIRONMENT_CODE = "environmentCode";

    private static final Logger log = LoggerFactory.getLogger(IntakeAiDevelopmentService.class);
    private static final String STATUS_PENDING = "PENDING";
    /** 已启动：数字员工正在 INTAKE_DEV 会话中执行，等待回复完成与交付核验。 */
    private static final String STATUS_SUCCEEDED = "SUCCEEDED";
    private static final String STATUS_FAILED = "FAILED";
    /** 对话回复完成且代码交付经平台核验通过。 */
    private static final String STATUS_COMPLETED = "COMPLETED";

    private final IntakeMapper intakeMapper;
    private final IntakeAiDevelopmentMapper aiDevelopmentMapper;
    private final DevelopmentAnalysisMapper developmentAnalysisMapper;
    private final cn.aslight.workhub.dao.intake.IntakeHistoryMapper intakeHistoryMapper;
    private final AgentWorkbenchService agentWorkbenchService;
    private final AgentConversationService agentConversationService;
    private final AgentDeliveryVerificationService deliveries;
    private final AgentMapper agentMapper;
    private final BusinessLineMapper businessLines;
    private final SysConfigService sysConfigService;
    private final ObjectMapper objectMapper;
    private final TaskExecutor taskExecutor;
    private final TransactionTemplate transaction;

    public IntakeAiDevelopmentService(IntakeMapper intakeMapper,
                                      IntakeAiDevelopmentMapper aiDevelopmentMapper,
                                      DevelopmentAnalysisMapper developmentAnalysisMapper,
                                      cn.aslight.workhub.dao.intake.IntakeHistoryMapper intakeHistoryMapper,
                                      AgentWorkbenchService agentWorkbenchService,
                                      AgentConversationService agentConversationService,
                                      AgentDeliveryVerificationService deliveries,
                                      AgentMapper agentMapper,
                                      BusinessLineMapper businessLines,
                                      SysConfigService sysConfigService,
                                      ObjectMapper objectMapper,
                                      @Qualifier("workhubTaskExecutor") TaskExecutor taskExecutor,
                                      PlatformTransactionManager transactionManager) {
        this.intakeMapper = intakeMapper;
        this.aiDevelopmentMapper = aiDevelopmentMapper;
        this.developmentAnalysisMapper = developmentAnalysisMapper;
        this.intakeHistoryMapper = intakeHistoryMapper;
        this.agentWorkbenchService = agentWorkbenchService;
        this.agentConversationService = agentConversationService;
        this.deliveries = deliveries;
        this.agentMapper = agentMapper;
        this.businessLines = businessLines;
        this.sysConfigService = sysConfigService;
        this.objectMapper = objectMapper;
        this.taskExecutor = taskExecutor;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 设计完成已提交，另开事务保存执行状态，提交后再交给后台线程。 */
    public void triggerAfterDesignConfirmed(Long intakeId, String operatorUserName) {
        transaction.executeWithoutResult(status -> {
            IntakeAiDevelopmentEntity entity = aiDevelopmentMapper.lockByIntakeId(intakeId);
            if (entity == null) {
                entity = new IntakeAiDevelopmentEntity();
                entity.setIntakeId(intakeId);
                entity.setRequestKey("intake-dev-" + intakeId);
                entity.setExecutionStatus(STATUS_PENDING);
                entity.setCreatedBy(operatorUserName);
                entity.setUpdatedBy(operatorUserName);
                aiDevelopmentMapper.insert(entity);
            } else {
                entity.setDevelopmentBranch(null);
                entity.setAgentId(null);
                entity.setAgentConversationId(null);
                resetPending(entity, operatorUserName);
            }
        });
        submit(intakeId, operatorUserName);
    }

    public IntakeAiDevelopmentResponse detail(Long intakeId) {
        IntakeAiDevelopmentEntity entity = aiDevelopmentMapper.findByIntakeId(intakeId);
        return entity == null ? null : toResponse(entity);
    }

    public void validateBeforeDesignConfirmed(Long intakeId, String user) {
        var intake = intakeMapper.findById(intakeId);
        if (intake == null) throw new IllegalArgumentException("需求不存在");
        String agentId = firstNonBlank(trimToNull(intake.getAiAgentId()),
                trimToNull(sysConfigService.findPlainValue(CONFIG_GROUP, CONFIG_KEY_AGENT_ID)));
        if (agentId == null) throw new IllegalArgumentException("还没有指定负责开发的数字员工，请先选择数字员工再确认设计完成");
        String environment = firstNonBlank(trimToNull(sysConfigService.findPlainValue(CONFIG_GROUP, CONFIG_KEY_ENVIRONMENT_CODE)), "TEST");
        agentWorkbenchService.requireAssignable(agentId, List.of(new AgentScope(requireBusinessLineCode(intake), environment)), user);
    }

    /**
     * 开发中直接重试或手动启动：失败或待执行且无关联会话时重试（在同一会话追加一条消息）；
     * 无执行记录（设计完成时选择人工开发）时视为首次启动，创建记录并启动。
     */
    public IntakeAiDevelopmentResponse retry(Long intakeId, String operatorUserName) {
        boolean firstStart = transaction.execute(status -> {
            IntakeAnalysisGuard.lockForEdit(intakeMapper, intakeId);
            requireDevelopmentIntake(intakeId);
            IntakeAiDevelopmentEntity entity = aiDevelopmentMapper.lockByIntakeId(intakeId);
            if (entity == null) {
                return true;
            }
            if (STATUS_FAILED.equals(entity.getExecutionStatus())) {
                resetPending(entity, operatorUserName);
            } else if (!STATUS_PENDING.equals(entity.getExecutionStatus()) || entity.getAgentConversationId() != null) {
                throw new IllegalArgumentException("仅失败或尚未启动的待执行记录允许重试");
            }
            return false;
        });
        if (firstStart) {
            try {
                triggerAfterDesignConfirmed(intakeId, operatorUserName);
            } catch (DuplicateKeyException ex) {
                // 并发双击时另一请求已创建记录（intake_id 唯一键），直接返回当前状态
                log.info("AI development first start raced for intake {}, returning current state", intakeId);
            }
        } else {
            submit(intakeId, operatorUserName);
        }
        return detail(intakeId);
    }

    private void resetPending(IntakeAiDevelopmentEntity entity, String operatorUserName) {
        entity.setExecutionStatus(STATUS_PENDING);
        entity.setExecutionMessage(null);
        entity.setUpdatedBy(operatorUserName);
        aiDevelopmentMapper.updateByIntakeId(entity);
    }

    private void submit(Long intakeId, String operatorUserName) {
        try {
            taskExecutor.execute(() -> start(intakeId, operatorUserName));
        } catch (TaskRejectedException ex) {
            markFailed(intakeId, operatorUserName, "后台任务队列暂不可用，请重试", ex);
        }
    }

    private void start(Long intakeId, String operatorUserName) {
        try {
            transaction.executeWithoutResult(status -> startLocked(intakeId, operatorUserName));
        } catch (Exception ex) {
            String message = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? ex.getClass().getSimpleName() : ex.getMessage();
            markFailed(intakeId, operatorUserName, message, ex);
        }
    }

    private void markFailed(Long intakeId, String operatorUserName, String message, Exception ex) {
        log.warn("AI development start failed for intake {}", intakeId, ex);
        String summary = message.length() > 500 ? message.substring(0, 500) : message;
        transaction.executeWithoutResult(status -> aiDevelopmentMapper.failPending(intakeId, summary, operatorUserName));
    }

    private IntakeRecordEntity requireDevelopmentIntake(Long intakeId) {
        IntakeRecordEntity intake = intakeMapper.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在：" + intakeId);
        }
        if (!IntakeDemandStatusRules.IN_DEVELOPMENT.equals(IntakeDemandStatusRules.resolve(intake, readStructuredDataOrNull(intake)))) {
            throw new IllegalArgumentException("仅开发中的需求可以启动 AI 开发");
        }
        return intake;
    }

    /** 启动：准入校验后新建（或续用）INTAKE_DEV 会话并排队一轮；记录关联会话。 */
    private void startLocked(Long intakeId, String operatorUserName) {
        IntakeAiDevelopmentEntity entity = aiDevelopmentMapper.lockByIntakeId(intakeId);
        if (entity == null || !STATUS_PENDING.equals(entity.getExecutionStatus())) {
            return;
        }
        IntakeRecordEntity intake = requireDevelopmentIntake(intakeId);
        String branch = trimToNull(intake.getDevelopmentBranchName());
        if (branch == null) {
            throw new IllegalArgumentException("需求未设置研发分支，无法启动 AI 开发");
        }
        DevelopmentAnalysisDraft draft = readConfirmedDraft(intakeId);
        if (draft == null || draft.workItems() == null || draft.workItems().isEmpty()) {
            throw new IllegalArgumentException("需求没有已确认的任务拆解，无法启动 AI 开发");
        }
        // 需求录入时选择的数字员工优先；未选择回退系统配置 intake.aiDevelopment.agentId
        String agentId = firstNonBlank(
                trimToNull(intake.getAiAgentId()),
                trimToNull(sysConfigService.findPlainValue(CONFIG_GROUP, CONFIG_KEY_AGENT_ID)));
        log.info("AI development start preconditions. intakeId={}, branch={}, agentId={}, fromIntake={}",
                intakeId, branch, agentId, trimToNull(intake.getAiAgentId()) != null);
        if (agentId == null) {
            throw new IllegalArgumentException("未选择 AI 开发数字员工，且系统未配置默认（intake.aiDevelopment.agentId）");
        }
        String environmentCode = firstNonBlank(
                trimToNull(sysConfigService.findPlainValue(CONFIG_GROUP, CONFIG_KEY_ENVIRONMENT_CODE)), "TEST");
        var scope = new AgentScope(requireBusinessLineCode(intake), environmentCode);
        agentWorkbenchService.requireAssignable(agentId, List.of(scope), operatorUserName);
        var turn = agentConversationService.startSystemTurn(agentId, AgentConversationEntity.INTAKE_DEV, String.valueOf(intakeId),
                "需求 AI 开发：" + firstNonBlank(intake.getRequirementName(), intake.getApprovalTitle()),
                buildStartMessage(intake, draft, branch, scope), operatorUserName);

        entity.setDevelopmentBranch(branch);
        entity.setAgentId(agentId);
        entity.setAgentConversationId(turn.conversationId());
        entity.setExecutionStatus(STATUS_SUCCEEDED);
        entity.setExecutionMessage("已启动 AI 开发，数字员工正在会话中执行");
        entity.setUpdatedBy(operatorUserName);
        aiDevelopmentMapper.updateByIntakeId(entity);
        log.info("AI development conversation started. intakeId={}, agentConversationId={}, branch={}", intakeId, turn.conversationId(), branch);
    }

    /** 会话首条消息：目标与验收、需求资料、任务拆解、涉及仓库与交付方式。 */
    private String buildStartMessage(IntakeRecordEntity intake, DevelopmentAnalysisDraft draft, String branch, AgentScope scope) {
        var businessLine = businessLines.findByCode(scope.businessLineCode());
        String group = businessLine == null ? null : trimToNull(businessLine.getGitlabGroupName());
        var projects = new TreeSet<String>();
        for (DevelopmentWorkItemDraft item : draft.workItems()) {
            if (item.systemTags() == null) continue;
            for (String tag : item.systemTags()) {
                if (tag != null && !tag.isBlank()) projects.add(group == null ? tag : group + "/" + tag);
            }
        }
        StringBuilder builder = new StringBuilder();
        builder.append("请按已确认的任务拆解在研发分支 ").append(branch).append(" 完成本需求的开发。\n")
                .append("验收：全部任务项完成开发并自测通过，代码交付到研发分支 ").append(branch).append("。\n\n")
                .append(buildContext(intake, draft, branch));
        if (!projects.isEmpty()) {
            builder.append("\n涉及仓库（GitLab 项目路径）：\n");
            for (String project : projects) builder.append("- ").append(project).append('\n');
        }
        builder.append("\n交付要求：\n")
                .append("1. 在工位 work/ 目录下克隆涉及仓库（使用运行环境已有的 Git 凭据），在研发分支 ").append(branch).append(" 上提交并推送到远端；\n")
                .append("2. 对每个涉及的仓库调用 submit_delivery（projectPath 为上面的项目路径，branch 为研发分支，commit 为远端分支头提交的完整 40 位 SHA）；\n")
                .append("3. 平台会回读 GitLab 核验：全部仓库核验通过后本次开发记为完成；未声明或未核验通过时记为失败，可在需求页重试（会在本会话追加消息继续）。\n")
                .append("自测结果与尚未执行的联调请分别如实说明，不要虚构未做的修改。");
        return builder.toString();
    }

    private String buildContext(IntakeRecordEntity intake, DevelopmentAnalysisDraft draft, String branch) {
        StringBuilder builder = new StringBuilder();
        builder.append("需求 ID：").append(intake.getId()).append('\n')
                .append("需求名称：").append(firstNonBlank(intake.getRequirementName(), intake.getApprovalTitle())).append('\n')
                .append("研发分支：").append(branch).append('\n')
                .append("研发规范：").append("SDD".equalsIgnoreCase(trimToNull(intake.getDevelopmentStandard())) ? "SDD" : "常规").append('\n');
        if (draft.sddDocuments() != null && draft.sddDocuments().sddTasks() != null) {
            builder.append("\n已确认 SDD tasks：\n").append(draft.sddDocuments().sddTasks()).append('\n');
        }
        builder.append("\n已确认任务拆解：\n");
        for (DevelopmentWorkItemDraft item : draft.workItems()) {
            builder.append("- ").append(item.title());
            if (item.estimatedEffort() != null) {
                builder.append("（").append(item.estimatedEffort()).append("）");
            }
            builder.append('\n');
        }
        return builder.toString();
    }

    private DevelopmentAnalysisDraft readConfirmedDraft(Long intakeId) {
        var analysis = developmentAnalysisMapper.findLatestByIntakeId(intakeId);
        if (analysis == null || analysis.getDraftJson() == null || analysis.getDraftJson().isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(analysis.getDraftJson(), DevelopmentAnalysisDraft.class);
        } catch (Exception ex) {
            throw new IllegalStateException("任务拆解草稿解析失败", ex);
        }
    }

    private String requireBusinessLineCode(IntakeRecordEntity intake) {
        String code = trimToNull(intake.getBusinessLineCode());
        if (code == null) {
            throw new IllegalArgumentException("需求未关联业务线，无法确定 Agent 的业务线范围");
        }
        return code;
    }

    private IntakeAiDevelopmentResponse toResponse(IntakeAiDevelopmentEntity entity) {
        return new IntakeAiDevelopmentResponse(
                entity.getIntakeId(),
                entity.getDevelopmentBranch(),
                entity.getAgentId(),
                entity.getAgentConversationId(),
                entity.getExecutionStatus(),
                entity.getExecutionMessage(),
                entity.getUpdatedAt()
        );
    }

    /**
     * 定时巡检（WorkhubJob 调用）：按关联会话最新一轮的状态回写——
     * 回复完成且本轮交付全部经平台核验 → COMPLETED，需求处于开发中时自动流转为开发完成；
     * 回复完成但没有核验通过的交付、或对话执行失败/被停止 → FAILED，需求停留开发中等待人工重试。幂等，单条失败不中断整批。
     */
    public void watchProgress() {
        java.util.List<java.util.Map<String, Object>> targets;
        try {
            targets = aiDevelopmentMapper.findWatchTargets();
        } catch (Exception ex) {
            log.warn("AI development watch query failed", ex);
            return;
        }
        for (java.util.Map<String, Object> target : targets) {
            try {
                watchOne(((Number) target.get("intakeId")).longValue(), String.valueOf(target.get("agentConversationId")));
            } catch (Exception ex) {
                log.warn("AI development watch failed for intake {}", target.get("intakeId"), ex);
            }
        }
    }

    private void watchOne(Long intakeId, String conversationId) {
        IntakeAiDevelopmentEntity entity = aiDevelopmentMapper.findByIntakeId(intakeId);
        if (entity == null || conversationId == null || !java.util.Objects.equals(entity.getAgentConversationId(), conversationId)) return;
        var run = agentMapper.latestRunOfConversation(conversationId);
        if (run == null || !List.of("COMPLETED", "FAILED", "CANCELLED").contains(run.status())) return;
        if (!STATUS_SUCCEEDED.equals(entity.getExecutionStatus())) return; // 状态已被人工重试等改变，交由下一轮
        entity.setUpdatedBy("system");
        if ("COMPLETED".equals(run.status())) {
            var declarations = deliveries.finalDeclarations(run.id()).values();
            if (!declarations.isEmpty() && AgentDeliveryVerificationService.allVerified(declarations)) {
                entity.setExecutionStatus(STATUS_COMPLETED);
                entity.setExecutionMessage("AI 开发完成，代码已交付研发分支 " + entity.getDevelopmentBranch()
                        + "（" + declarations.size() + " 个仓库经平台核验）");
                aiDevelopmentMapper.updateByIntakeId(entity);
                advanceOnSelfTestPassed(intakeId, entity.getDevelopmentBranch());
                return;
            }
            String reason = declarations.isEmpty() ? "数字员工已回复但没有声明代码交付"
                    : "声明的代码交付未通过平台核验（共 " + declarations.size() + " 个仓库）";
            entity.setExecutionStatus(STATUS_FAILED);
            entity.setExecutionMessage(reason + "；需求停留「开发中」，可在 AI 分支开发区块重试");
            aiDevelopmentMapper.updateByIntakeId(entity);
            insertHistory(intakeId, "UPDATE", "AI 开发未通过", reason + "，需求停留「开发中」，可在 AI 分支开发区块重试。", "system");
        } else {
            String reason = "CANCELLED".equals(run.status()) ? "AI 开发会话已停止" : "AI 开发会话执行失败";
            entity.setExecutionStatus(STATUS_FAILED);
            entity.setExecutionMessage(reason + "；需求停留「开发中」，可在 AI 分支开发区块重试");
            aiDevelopmentMapper.updateByIntakeId(entity);
            insertHistory(intakeId, "UPDATE", "AI 开发未通过", reason + "，需求停留「开发中」，可在 AI 分支开发区块重试。", "system");
        }
    }

    /** 开发完成且核验通过后：需求当前为开发中时自动流转为开发完成并记历史；其他状态不动。 */
    private void advanceOnSelfTestPassed(Long intakeId, String branch) {
        IntakeRecordEntity intake = intakeMapper.findById(intakeId);
        if (intake == null) {
            return;
        }
        IntakeStructuredData structuredData = readStructuredDataOrNull(intake);
        String currentStatus = IntakeDemandStatusRules.resolve(intake, structuredData);
        if (!IntakeDemandStatusRules.IN_DEVELOPMENT.equals(currentStatus)) {
            return;
        }
        intakeMapper.updateManagementFields(
                intakeId,
                intake.getStructuredDataJson(),
                intake.getDevelopmentOwnerUserName(),
                IntakeDemandStatusRules.DEVELOPMENT_COMPLETED
        );
        insertHistory(intakeId, "UPDATE", "AI 开发完成",
                "AI 已在研发分支 " + branch + " 完成开发，代码交付经平台回读核验通过，阶段自动流转：开发中 → 开发完成。", "system");
    }

    private IntakeStructuredData readStructuredDataOrNull(IntakeRecordEntity intake) {
        String json = intake.getStructuredDataJson();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, IntakeStructuredData.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private void insertHistory(Long intakeId, String actionType, String actionSummary, String detailText, String operatorUserName) {
        cn.aslight.workhub.model.intake.IntakeHistoryEntity history = new cn.aslight.workhub.model.intake.IntakeHistoryEntity();
        history.setIntakeId(intakeId);
        history.setActionType(actionType);
        history.setActionSummary(actionSummary);
        history.setDetailText(detailText);
        history.setOperatorUserName(trimToNull(operatorUserName) == null ? "system" : operatorUserName.trim());
        intakeHistoryMapper.insert(history);
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String firstNonBlank(String first, String second) {
        return trimToNull(first) != null ? trimToNull(first) : trimToNull(second);
    }
}
