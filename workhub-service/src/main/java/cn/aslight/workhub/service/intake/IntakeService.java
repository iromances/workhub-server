package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.test.TestRoundGateService;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisDraft;
import cn.aslight.workhub.model.intake.DevelopmentWorkItemDraft;
import cn.aslight.workhub.model.intake.IntakeAIDraft;
import cn.aslight.workhub.model.intake.IntakeApprovalCodeUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeBoardResponse;
import cn.aslight.workhub.model.intake.IntakeBusinessLineUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeAiAgentUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeCreateRequest;
import cn.aslight.workhub.model.intake.IntakeDashboardResponse;
import cn.aslight.workhub.model.intake.IntakeDevelopmentBranchRequest;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeProcessInfoResponse;
import cn.aslight.workhub.model.intake.IntakeProcessInfoUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeHistoryResponse;
import cn.aslight.workhub.model.intake.IntakePauseRequest;
import cn.aslight.workhub.model.intake.IntakePriorityUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeListQuery;
import cn.aslight.workhub.model.intake.IntakePageResponse;
import cn.aslight.workhub.model.intake.IntakeRelatedWorkItemResponse;
import cn.aslight.workhub.model.intake.IntakeRequirementTypeUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeRequestSource;
import cn.aslight.workhub.model.intake.IntakeStageActions;
import cn.aslight.workhub.model.intake.IntakeTodoEntity;
import cn.aslight.workhub.model.intake.IntakeTodoResponse;
import cn.aslight.workhub.model.intake.IntakeWorkItemRelationEntity;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.model.intake.IntakeStageRollbackRequest;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeSqlDraft;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeUploadRequest;
import cn.aslight.workhub.model.intake.WecomCallbackRequest;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.IntakeZentaoLinkRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import tools.jackson.databind.node.ObjectNode;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.web.multipart.MultipartFile;

/**
 * 待整理箱业务服务。
 */
@Service
public class IntakeService {

    private static final Logger log = LoggerFactory.getLogger(IntakeService.class);

    private static final List<Map.Entry<String, String>> BRANCH_SUBJECT_TRANSLATIONS = List.of(
            Map.entry("里易二轮车", "liyi_ebike"),
            Map.entry("二轮车", "ebike"),
            Map.entry("沃橙", "wocheng"),
            Map.entry("嘉泰保理", "jiatai_factoring"),
            Map.entry("嘉泰", "jiatai"),
            Map.entry("易宝", "yeepay"),
            Map.entry("苏宁支付", "suning_pay")
    );

    private static final List<Map.Entry<String, String>> BRANCH_KEYWORD_TRANSLATIONS = List.of(
            Map.entry("分账", "split_account"),
            Map.entry("核验", "verify"),
            Map.entry("绑卡", "bind_card"),
            Map.entry("换电", "battery_swap"),
            Map.entry("银行卡", "bank_card"),
            Map.entry("接口", "api"),
            Map.entry("对接", "integration"),
            Map.entry("支付", "payment"),
            Map.entry("扣款", "withhold"),
            Map.entry("还款", "repayment"),
            Map.entry("放款", "loan"),
            Map.entry("取数", "data_export"),
            Map.entry("导出", "data_export"),
            Map.entry("数据", "data"),
            Map.entry("报表", "report"),
            Map.entry("审批", "approval"),
            Map.entry("商户", "merchant"),
            Map.entry("客户", "customer"),
            Map.entry("产品", "product"),
            Map.entry("校验", "validate"),
            Map.entry("规则", "rule"),
            Map.entry("配置", "config"),
            Map.entry("优化", "optimize"),
            Map.entry("改造", "refactor"),
            Map.entry("修复", "fix"),
            Map.entry("新增", "add")
    );
    private static final List<String> DEMAND_STATUS_SORT_ORDER = List.of(
            IntakeDemandStatusRules.CLARIFYING,
            IntakeDemandStatusRules.PENDING_PROCESSING,
            IntakeDemandStatusRules.PROCESSING,
            IntakeDemandStatusRules.PENDING_EVALUATION,
            IntakeDemandStatusRules.PENDING_SCHEDULING,
            IntakeDemandStatusRules.PENDING_DESIGN,
            IntakeDemandStatusRules.IN_DEVELOPMENT,
            IntakeDemandStatusRules.DEVELOPMENT_COMPLETED,
            IntakeDemandStatusRules.TESTING,
            IntakeDemandStatusRules.PENDING_ACCEPTANCE,
            IntakeDemandStatusRules.PENDING_RELEASE,
            IntakeDemandStatusRules.RECORDED,
            IntakeDemandStatusRules.PAUSED,
            IntakeDemandStatusRules.COMPLETED,
            IntakeDemandStatusRules.TERMINATED
    );
    private static final List<DashboardDemandGroup> DASHBOARD_DEMAND_GROUPS = List.of(
            new DashboardDemandGroup(
                    "not-started",
                    "未启动的需求",
                    List.of(
                            IntakeDemandStatusRules.RECORDED,
                            IntakeDemandStatusRules.CLARIFYING,
                            IntakeDemandStatusRules.PENDING_PROCESSING,
                            IntakeDemandStatusRules.PENDING_EVALUATION,
                            IntakeDemandStatusRules.PENDING_SCHEDULING,
                            IntakeDemandStatusRules.PENDING_DESIGN
                    ),
                    "已进入需求台账，但还未开始研发或执行",
                    "metric-card--idle",
                    "stage-tag--idle"
            ),
            new DashboardDemandGroup(
                    "developing",
                    "开发中的需求",
                    List.of(IntakeDemandStatusRules.IN_DEVELOPMENT, IntakeDemandStatusRules.DEVELOPMENT_COMPLETED, IntakeDemandStatusRules.PROCESSING),
                    "已指定研发人员或执行人，正在推进实现",
                    "metric-card--developing",
                    "stage-tag--developing"
            ),
            new DashboardDemandGroup(
                    "testing",
                    "测试中的需求",
                    List.of(IntakeDemandStatusRules.TESTING),
                    "已进入测试验证",
                    "metric-card--testing",
                    "stage-tag--testing"
            ),
            new DashboardDemandGroup(
                    "pending-release",
                    "待上线的需求",
                    List.of(IntakeDemandStatusRules.PENDING_ACCEPTANCE, IntakeDemandStatusRules.PENDING_RELEASE),
                    "等待业务验收或上线发布闭环",
                    "metric-card--release",
                    "stage-tag--release"
            ),
            new DashboardDemandGroup(
                    "paused",
                    "已暂停的需求",
                    List.of(IntakeDemandStatusRules.PAUSED),
                    "因故暂停推进，恢复后回到原阶段",
                    "metric-card--paused",
                    "stage-tag--paused"
            )
    );
    private static final Set<String> UNRELEASED_EXCLUDED_STATUSES = Set.of(
            IntakeDemandStatusRules.COMPLETED,
            IntakeDemandStatusRules.TERMINATED,
            IntakeDemandStatusRules.PAUSED
    );
    private static final String DEFAULT_DEMAND_PRIORITY = "中";
    private static final List<String> DEMAND_PRIORITY_SORT_ORDER = List.of("高", "中", "低");

    private final IntakeMapper intakeMapper;
    private final IntakeHistoryMapper intakeHistoryMapper;
    private final IntakeWorkItemRelationMapper intakeWorkItemRelationMapper;
    private final IntakeTodoMapper intakeTodoMapper;
    private final IntakeStructuredFieldMapper intakeStructuredFieldMapper;
    private final BusinessLineMapper businessLineMapper;
    private final AttachmentService attachmentService;
    private final IntakeStructuredDataExtractor intakeStructuredDataExtractor;
    private final IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer;
    private final IntakeEnrichmentService intakeEnrichmentService;
    private final CodexCliSqlDraftGenerator codexCliSqlDraftGenerator;
    private final IntakeClarificationAnalysisService intakeClarificationAnalysisService;
    private final ObjectMapper objectMapper;
    private final RequirementFolderService requirementFolderService;
    private final UserMapper userMapper;
    private final IntakeAiDevelopmentService intakeAiDevelopmentService;
    /** 阶段处理人（REQ-d4ba7da5）；旧构造器不接，不接时不校验处理人，与放开前一致。 */
    private final IntakeStageHandlerService intakeStageHandlerService;
    /** 「测试通过」的测试门禁（REQ-e28a2785）；旧构造器不接，不接时不卡门禁，与放开前一致。 */
    private final TestRoundGateService testRoundGateService;

    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper) {
        this(intakeMapper, intakeHistoryMapper, intakeWorkItemRelationMapper, intakeTodoMapper,
                intakeStructuredFieldMapper, businessLineMapper, attachmentService, intakeStructuredDataExtractor,
                intakeStructuredFieldNormalizer, intakeEnrichmentService, codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService, objectMapper, null, null, null);
    }

    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper,
                         RequirementFolderService requirementFolderService) {
        this(intakeMapper, intakeHistoryMapper, intakeWorkItemRelationMapper, intakeTodoMapper,
                intakeStructuredFieldMapper, businessLineMapper, attachmentService, intakeStructuredDataExtractor,
                intakeStructuredFieldNormalizer, intakeEnrichmentService, codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService, objectMapper, requirementFolderService, null, null);
    }

    /** 兼容既有调用：无 AI 开发编排服务时该自动化不启用。 */
    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper,
                         RequirementFolderService requirementFolderService,
                         UserMapper userMapper) {
        this(intakeMapper, intakeHistoryMapper, intakeWorkItemRelationMapper, intakeTodoMapper,
                intakeStructuredFieldMapper, businessLineMapper, attachmentService, intakeStructuredDataExtractor,
                intakeStructuredFieldNormalizer, intakeEnrichmentService, codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService, objectMapper, requirementFolderService, userMapper, null);
    }

    /** 兼容既有调用：不接阶段处理人服务，此时不校验处理人，与放开前一致。 */
    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper,
                         RequirementFolderService requirementFolderService,
                         UserMapper userMapper,
                         IntakeAiDevelopmentService intakeAiDevelopmentService) {
        this(intakeMapper, intakeHistoryMapper, intakeWorkItemRelationMapper, intakeTodoMapper,
                intakeStructuredFieldMapper, businessLineMapper, attachmentService, intakeStructuredDataExtractor,
                intakeStructuredFieldNormalizer, intakeEnrichmentService, codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService, objectMapper, requirementFolderService, userMapper,
                intakeAiDevelopmentService, null);
    }

    /** 兼容既有调用：不接测试门禁，此时「测试通过」不卡，与放开前一致。 */
    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper,
                         RequirementFolderService requirementFolderService,
                         UserMapper userMapper,
                         IntakeAiDevelopmentService intakeAiDevelopmentService,
                         IntakeStageHandlerService intakeStageHandlerService) {
        this(intakeMapper, intakeHistoryMapper, intakeWorkItemRelationMapper, intakeTodoMapper,
                intakeStructuredFieldMapper, businessLineMapper, attachmentService, intakeStructuredDataExtractor,
                intakeStructuredFieldNormalizer, intakeEnrichmentService, codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService, objectMapper, requirementFolderService, userMapper,
                intakeAiDevelopmentService, intakeStageHandlerService, null);
    }

    @Autowired
    public IntakeService(IntakeMapper intakeMapper,
                         IntakeHistoryMapper intakeHistoryMapper,
                         IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                         IntakeTodoMapper intakeTodoMapper,
                         IntakeStructuredFieldMapper intakeStructuredFieldMapper,
                         BusinessLineMapper businessLineMapper,
                         AttachmentService attachmentService,
                         IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                         IntakeStructuredFieldNormalizer intakeStructuredFieldNormalizer,
                         IntakeEnrichmentService intakeEnrichmentService,
                         CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                         IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                         ObjectMapper objectMapper,
                         RequirementFolderService requirementFolderService,
                         UserMapper userMapper,
                         IntakeAiDevelopmentService intakeAiDevelopmentService,
                         IntakeStageHandlerService intakeStageHandlerService,
                         TestRoundGateService testRoundGateService) {
        this.intakeMapper = intakeMapper;
        this.intakeHistoryMapper = intakeHistoryMapper;
        this.intakeWorkItemRelationMapper = intakeWorkItemRelationMapper;
        this.intakeTodoMapper = intakeTodoMapper;
        this.intakeStructuredFieldMapper = intakeStructuredFieldMapper;
        this.businessLineMapper = businessLineMapper;
        this.attachmentService = attachmentService;
        this.intakeStructuredDataExtractor = intakeStructuredDataExtractor;
        this.intakeStructuredFieldNormalizer = intakeStructuredFieldNormalizer;
        this.intakeEnrichmentService = intakeEnrichmentService;
        this.codexCliSqlDraftGenerator = codexCliSqlDraftGenerator;
        this.intakeClarificationAnalysisService = intakeClarificationAnalysisService;
        this.objectMapper = objectMapper;
        this.requirementFolderService = requirementFolderService;
        this.userMapper = userMapper;
        this.intakeAiDevelopmentService = intakeAiDevelopmentService;
        this.intakeStageHandlerService = intakeStageHandlerService;
        this.testRoundGateService = testRoundGateService;
    }

    IntakeService(IntakeMapper intakeMapper,
                  IntakeHistoryMapper intakeHistoryMapper,
                  AttachmentService attachmentService,
                  IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                  IntakeEnrichmentService intakeEnrichmentService,
                  CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                  ObjectMapper objectMapper) {
        this(
                intakeMapper,
                intakeHistoryMapper,
                new NoopIntakeWorkItemRelationMapper(),
                new NoopIntakeTodoMapper(),
                new NoopIntakeStructuredFieldMapper(),
                null,
                attachmentService,
                intakeStructuredDataExtractor,
                new IntakeStructuredFieldNormalizer(),
                intakeEnrichmentService,
                codexCliSqlDraftGenerator,
                null,
                objectMapper
        );
    }

    protected IntakeService(IntakeMapper intakeMapper,
                            IntakeHistoryMapper intakeHistoryMapper,
                            IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                            BusinessLineMapper businessLineMapper,
                            AttachmentService attachmentService,
                            IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                            IntakeEnrichmentService intakeEnrichmentService,
                            CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                            IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                            ObjectMapper objectMapper) {
        this(
                intakeMapper,
                intakeHistoryMapper,
                intakeWorkItemRelationMapper,
                new NoopIntakeTodoMapper(),
                new NoopIntakeStructuredFieldMapper(),
                businessLineMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                new IntakeStructuredFieldNormalizer(),
                intakeEnrichmentService,
                codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService,
                objectMapper
        );
    }

    IntakeService(IntakeMapper intakeMapper,
                  IntakeHistoryMapper intakeHistoryMapper,
                  IntakeWorkItemRelationMapper intakeWorkItemRelationMapper,
                  AttachmentService attachmentService,
                  IntakeStructuredDataExtractor intakeStructuredDataExtractor,
                  IntakeEnrichmentService intakeEnrichmentService,
                  CodexCliSqlDraftGenerator codexCliSqlDraftGenerator,
                  IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                  ObjectMapper objectMapper) {
        this(
                intakeMapper,
                intakeHistoryMapper,
                intakeWorkItemRelationMapper,
                new NoopIntakeTodoMapper(),
                new NoopIntakeStructuredFieldMapper(),
                null,
                attachmentService,
                intakeStructuredDataExtractor,
                new IntakeStructuredFieldNormalizer(),
                intakeEnrichmentService,
                codexCliSqlDraftGenerator,
                intakeClarificationAnalysisService,
                objectMapper
        );
    }

    private static class NoopIntakeWorkItemRelationMapper implements IntakeWorkItemRelationMapper {
        @Override
        public int upsert(IntakeWorkItemRelationEntity entity) {
            return 0;
        }

        @Override
        public List<IntakeRelatedWorkItemResponse> findByIntakeId(Long intakeId) {
            return List.of();
        }

        @Override
        public IntakeWorkItemRelationEntity findLatestByWorkItemId(Long workItemId) {
            return null;
        }
    }

    private static class NoopIntakeTodoMapper implements IntakeTodoMapper {
        @Override
        public List<IntakeTodoEntity> findByIntakeId(Long intakeId) {
            return List.of();
        }

        @Override
        public IntakeTodoEntity findById(Long id) {
            return null;
        }

        @Override
        public int insert(IntakeTodoEntity entity) {
            return 0;
        }

        @Override
        public int updateEditableFields(IntakeTodoEntity entity) {
            return 0;
        }

        @Override
        public int updateStatus(IntakeTodoEntity entity) {
            return 0;
        }

        @Override
        public int deleteById(Long id) {
            return 0;
        }
    }

    private static class NoopIntakeStructuredFieldMapper implements IntakeStructuredFieldMapper {
        @Override
        public List<IntakeStructuredFieldEntity> findByIntakeId(Long intakeId) {
            return List.of();
        }

        @Override
        public int deleteByIntakeId(Long intakeId) {
            return 0;
        }

        @Override
        public int upsertBatch(List<IntakeStructuredFieldEntity> fields) {
            return 0;
        }
    }

    @Transactional(readOnly = true)
    public IntakePageResponse page(String status,
                                   String requirementName,
                                   String approvalCode,
                                   String proposerName,
                                   String developmentOwnerUserName,
                                   String businessLine,
                                   String requirementType,
                                   String demandStatus,
                                   String releasedStartDate,
                                   String releasedEndDate,
                                   int page,
                                   int pageSize) {
        return page(status, requirementName, approvalCode, proposerName, developmentOwnerUserName, businessLine,
                requirementType, demandStatus, releasedStartDate, releasedEndDate, page, pageSize, null, null);
    }

    /**
     * operatorUserName 是当前登录人：有它才算得出这一行 TA 能做哪些阶段动作（REQ-d4ba7da5）。
     * keyword 是页面的关键词框：一个词命中编号、名称、描述、备注、提出人、研发负责人（账号或显示名）任一字段，
     * 不区分大小写；和其余条件是「并且」关系。
     */
    @Transactional(readOnly = true)
    public IntakePageResponse page(String status,
                                   String requirementName,
                                   String approvalCode,
                                   String proposerName,
                                   String developmentOwnerUserName,
                                   String businessLine,
                                   String requirementType,
                                   String demandStatus,
                                   String releasedStartDate,
                                   String releasedEndDate,
                                   int page,
                                   int pageSize,
                                   String operatorUserName,
                                   String keyword) {
        int normalizedPage = Math.max(page, 1);
        int normalizedPageSize = Math.max(pageSize, 1);
        IntakeListQuery query = new IntakeListQuery(
                trimToNull(status), trimToNull(requirementName), trimToNull(approvalCode),
                trimToNull(proposerName), trimToNull(developmentOwnerUserName),
                trimToNull(businessLine), trimToNull(requirementType),
                trimToNull(demandStatus),
                parseFilterDate(releasedStartDate, "上线开始日期"),
                parseFilterDate(releasedEndDate, "上线结束日期"),
                (long) (normalizedPage - 1) * normalizedPageSize, normalizedPageSize, trimToNull(keyword));
        long total = intakeMapper.count(query);
        if (query.offset() >= total) {
            return new IntakePageResponse(total, List.of());
        }
        List<IntakeRecordEntity> records = intakeMapper.findPage(query);
        Map<Long, IntakeStageActions> stageActions = resolveStageActions(records, operatorUserName);
        List<IntakeSummaryResponse> items = records.stream()
                .map(entity -> toSummaryResponse(entity, true, stageActions.get(entity.getId())))
                .toList();
        return new IntakePageResponse(total, items);
    }

    /** 没接阶段处理人服务、或没有当前登录人时返回空表，响应里 stageActions 为空。算不出来时按都不可做处理，不影响列表。 */
    private Map<Long, IntakeStageActions> resolveStageActions(List<IntakeRecordEntity> records, String operatorUserName) {
        if (intakeStageHandlerService == null || trimToNull(operatorUserName) == null) {
            return Map.of();
        }
        try {
            return intakeStageHandlerService.resolveAll(records, operatorUserName);
        } catch (RuntimeException ex) {
            log.warn("计算阶段可做动作失败，按都不可做处理，异常={}", ex.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** 阶段处理人校验（REQ-d4ba7da5）。没接处理人服务时不校验，与放开前一致。 */
    private boolean enforceStageHandler(IntakeRecordEntity entity, String action, String operatorUserName) {
        if (intakeStageHandlerService == null) {
            return false;
        }
        return intakeStageHandlerService.check(entity, action, operatorUserName);
    }

    private String overrideSuffix(boolean override) {
        return override ? "（代操作）" : "";
    }

    /** 阶段变化后通知新阶段的处理人；通知失败不影响已经完成的阶段变化。 */
    private void notifyStageChanged(Long id, String demandStatus, String operatorUserName) {
        if (intakeStageHandlerService == null) {
            return;
        }
        try {
            intakeStageHandlerService.notifyStageChanged(requireExisting(id), demandStatus, operatorUserName);
        } catch (RuntimeException ex) {
            log.warn("阶段变化通知失败，需求 ID={}，异常={}", id, ex.getClass().getSimpleName());
        }
    }

    public List<IntakeSummaryResponse> search(String approvalCode, String requirementName, String keyword, int limit) {
        IntakeListQuery query = new IntakeListQuery(null, trimToNull(requirementName), trimToNull(approvalCode),
                null, null, null, null, null, null, null, 0, Math.max(1, Math.min(limit, 50)), trimToNull(keyword));
        return intakeMapper.findPage(query).stream()
                .map(entity -> toSummaryResponse(entity, true))
                .toList();
    }

    public IntakeDashboardResponse dashboard(String demandType) {
        DashboardDemandType normalizedDemandType = DashboardDemandType.from(demandType);
        List<IntakeSummaryResponse> records = intakeMapper.findAll(null).stream()
                .map(this::toSummaryResponse)
                .sorted(demandManagementComparator())
                .toList();
        List<IntakeSummaryResponse> businessLineRecords = records.stream()
                .filter(item -> normalizedDemandType.matches(item.requirementType()))
                .toList();
        return new IntakeDashboardResponse(
                normalizedDemandType.name(),
                normalizedDemandType.label,
                businessLineRecords.size(),
                buildDashboardStageCards(records),
                buildDashboardBusinessLineStats(businessLineRecords),
                buildDashboardHighlightedDemands(records),
                buildProgressReport(records)
        );
    }

    /**
     * 需求看板聚合维度。
     */
    private enum BoardGroupDimension {
        /** 按需求研发负责人聚合，该人对整条需求的任务与工时负责。 */
        DEMAND_OWNER("demandOwner"),
        /** 按需求内任务项负责人聚合，无主任务归入未指定负责人。 */
        TASK_OWNER("taskOwner");

        private final String value;

        BoardGroupDimension(String value) {
            this.value = value;
        }

        static BoardGroupDimension from(String value) {
            String normalized = value == null ? null : value.trim();
            if (normalized == null || normalized.isEmpty() || DEMAND_OWNER.value.equals(normalized)) {
                return DEMAND_OWNER;
            }
            if (TASK_OWNER.value.equals(normalized)) {
                return TASK_OWNER;
            }
            throw new IllegalArgumentException("不支持的看板维度: " + value + "，仅支持 demandOwner / taskOwner");
        }
    }

    /**
     * 按负责人维度聚合需求看板：每人当前在负责的需求及其任务数、工时与计划起止时间。
     *
     * <p>任务数取最新研发拆解草稿的任务项数量；工时沿用过程信息的预估口径（人工覆盖优先）；
     * 开始时间优先取实际开发开始日期，截止时间优先取预计完成日期，缺失时回退计划日期。</p>
     *
     * <p>任务负责人维度下，同一条需求会按任务拆分到多个负责人的面板；未指派负责人的任务
     * 归入"未指定负责人"列；没有任务项的需求不进入该维度看板，不回退到需求负责人。</p>
     *
     * @param includeClosed 是否包含已完成、终止关闭的终态需求
     * @param groupBy 聚合维度：demandOwner（默认，按需求研发负责人）或 taskOwner（按任务项负责人）
     * @return 需求看板数据
     */
    public IntakeBoardResponse board(boolean includeClosed, String groupBy) {
        BoardGroupDimension dimension = BoardGroupDimension.from(groupBy);
        Map<String, String> displayNames = new HashMap<>();
        if (userMapper != null) {
            List<UserOptionResponse> users = userMapper.findActiveUsers();
            if (users != null) {
                for (UserOptionResponse user : users) {
                    String userName = trimToNull(user.userName());
                    if (userName != null) {
                        displayNames.putIfAbsent(userName, trimToNull(user.displayName()));
                    }
                }
            }
        }
        Map<String, List<IntakeBoardResponse.BoardRequirement>> requirementsByOwner = new LinkedHashMap<>();
        for (IntakeRecordEntity entity : intakeMapper.findAll(null)) {
            IntakeStructuredData structuredData = toStructuredData(entity);
            String demandStatus = IntakeDemandStatusRules.resolve(entity, structuredData);
            if (demandStatus == null || (!includeClosed && IntakeDemandStatusRules.isTerminalStatus(demandStatus))) {
                continue;
            }
            DevelopmentAnalysisDraft draft = readDevelopmentAnalysisDraft(entity.getLatestDevelopmentDraftJson());
            List<DevelopmentWorkItemDraft> workItems = draft == null || draft.workItems() == null ? List.of()
                    : draft.workItems().stream().filter(Objects::nonNull).toList();
            if (dimension == BoardGroupDimension.TASK_OWNER) {
                if (workItems.isEmpty()) {
                    // 没有任务项的需求不进入任务维度看板
                    continue;
                }
                Map<String, List<DevelopmentWorkItemDraft>> tasksByOwner = new LinkedHashMap<>();
                for (DevelopmentWorkItemDraft item : workItems) {
                    String taskOwner = trimToNull(item.ownerUserName());
                    tasksByOwner
                            .computeIfAbsent(taskOwner == null ? "" : taskOwner, ignored -> new ArrayList<>())
                            .add(item);
                }
                for (Map.Entry<String, List<DevelopmentWorkItemDraft>> entry : tasksByOwner.entrySet()) {
                    requirementsByOwner
                            .computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>())
                            .add(toBoardRequirement(entity, structuredData, demandStatus, workItems,
                                    entry.getValue().size(), sumEffortHours(entry.getValue().stream()
                                            .map(DevelopmentWorkItemDraft::estimatedEffort)
                                            .toList())));
                }
            } else {
                // 需求负责人维度，该人对整条需求负责。
                String totalEstimatedEffort = IntakeProcessInfoSupport.estimates(entity, objectMapper)
                        .get("totalEstimatedEffort");
                String demandOwner = trimToNull(firstNonBlank(entity.getDevelopmentOwnerUserName(),
                        structuredData == null ? null : structuredData.developmentOwnerUserName()));
                requirementsByOwner
                        .computeIfAbsent(demandOwner == null ? "" : demandOwner, ignored -> new ArrayList<>())
                        .add(toBoardRequirement(entity, structuredData, demandStatus, workItems,
                                workItems.size(), parseEffortHours(totalEstimatedEffort)));
            }
        }
        List<IntakeBoardResponse.PersonBoard> people = new ArrayList<>();
        for (Map.Entry<String, List<IntakeBoardResponse.BoardRequirement>> entry : requirementsByOwner.entrySet()) {
            boolean unassigned = entry.getKey().isEmpty();
            people.add(toPersonBoard(unassigned ? null : entry.getKey(),
                    unassigned ? null : displayNames.get(entry.getKey()),
                    entry.getValue()));
        }
        people.sort(Comparator
                .comparing((IntakeBoardResponse.PersonBoard person) -> Boolean.valueOf(person.userName() == null))
                .thenComparing(person -> person.displayName() == null ? "" : person.displayName()));
        return new IntakeBoardResponse(dimension.value, includeClosed, people);
    }

    private IntakeBoardResponse.PersonBoard toPersonBoard(String userName,
                                                          String displayName,
                                                          List<IntakeBoardResponse.BoardRequirement> requirements) {
        BigDecimal totalHours = BigDecimal.ZERO;
        boolean hasEffort = false;
        for (IntakeBoardResponse.BoardRequirement requirement : requirements) {
            BigDecimal hours = parseEffortHours(requirement.ownedEstimatedEffort());
            if (hours != null) {
                totalHours = totalHours.add(hours);
                hasEffort = true;
            }
        }
        List<IntakeBoardResponse.BoardRequirement> sorted = requirements.stream()
                .sorted(Comparator
                        .comparing((IntakeBoardResponse.BoardRequirement item) -> parseBoardDate(item.dueDate()),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(item -> DEMAND_PRIORITY_SORT_ORDER.indexOf(
                                firstNonBlank(item.priority(), DEFAULT_DEMAND_PRIORITY)))
                        .thenComparing(IntakeBoardResponse.BoardRequirement::id,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        return new IntakeBoardResponse.PersonBoard(
                userName,
                firstNonBlank(firstNonBlank(displayName, userName), "未指定负责人"),
                sorted.size(),
                hasEffort ? EffortUnitNormalizer.normalizeEffort(totalHours.stripTrailingZeros().toPlainString() + "h") : null,
                sorted
        );
    }

    private IntakeBoardResponse.BoardRequirement toBoardRequirement(IntakeRecordEntity entity,
                                                                   IntakeStructuredData structuredData,
                                                                   String demandStatus,
                                                                   List<DevelopmentWorkItemDraft> workItems,
                                                                   int ownedTaskCount,
                                                                   BigDecimal ownedEffortHours) {
        String totalEstimatedEffort = IntakeProcessInfoSupport.estimates(entity, objectMapper).get("totalEstimatedEffort");
        LocalDate start = firstBoardDate(structuredData == null ? null : structuredData.developmentStartedDate(),
                structuredData == null ? null : structuredData.plannedDevelopmentStartDate());
        LocalDate due = firstBoardDate(structuredData == null ? null : structuredData.plannedDueDate(),
                structuredData == null ? null : structuredData.plannedReleaseDate());
        return new IntakeBoardResponse.BoardRequirement(
                entity.getId(),
                firstNonBlank(entity.getRequirementName(), structuredData == null ? null : structuredData.requirementName()),
                entity.getApprovalCode(),
                demandStatus,
                entity.getRequirementType(),
                entity.getPriority(),
                firstNonBlank(entity.getBusinessLine(), structuredData == null ? null : structuredData.businessLine()),
                entity.getBusinessLineCode(),
                workItems.size(),
                totalEstimatedEffort,
                EffortUnitNormalizer.normalizeEffort(structuredData == null ? null : structuredData.actualEffort()),
                start == null ? null : start.toString(),
                due == null ? null : due.toString(),
                ownedTaskCount,
                ownedEffortHours == null
                        ? null
                        : EffortUnitNormalizer.normalizeEffort(ownedEffortHours.stripTrailingZeros().toPlainString() + "h")
        );
    }

    private BigDecimal sumEffortHours(List<String> efforts) {
        BigDecimal total = null;
        for (String effort : efforts) {
            BigDecimal hours = parseEffortHours(effort);
            if (hours != null) {
                total = total == null ? hours : total.add(hours);
            }
        }
        return total;
    }

    private LocalDate firstBoardDate(String preferred, String fallback) {
        LocalDate preferredDate = parseBoardDate(preferred);
        return preferredDate != null ? preferredDate : parseBoardDate(fallback);
    }

    private LocalDate parseBoardDate(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "无".equals(normalized) || "-".equals(normalized)) {
            return null;
        }
        String datePart = normalized.split("[T ]", 2)[0];
        for (String pattern : new String[] {"uuuu/M/d", "uuuu-M-d"}) {
            try {
                return LocalDate.parse(datePart, DateTimeFormatter.ofPattern(pattern)
                        .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            } catch (DateTimeParseException ignored) {
                // 继续尝试其他日期格式
            }
        }
        return null;
    }

    private BigDecimal parseEffortHours(String effort) {
        String normalized = EffortUnitNormalizer.normalizeEffort(effort);
        if (normalized == null || !normalized.endsWith("h")) {
            return null;
        }
        try {
            return new BigDecimal(normalized.substring(0, normalized.length() - 1));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private List<IntakeDashboardResponse.StageCard> buildDashboardStageCards(List<IntakeSummaryResponse> records) {
        return DASHBOARD_DEMAND_GROUPS.stream()
                .map(group -> new IntakeDashboardResponse.StageCard(
                        group.key,
                        group.label,
                        group.statuses,
                        group.note,
                        group.className,
                        group.tagClass,
                        (int) records.stream().filter(item -> group.matches(item.demandStatus())).count()
                ))
                .toList();
    }

    private List<IntakeDashboardResponse.BusinessLineStats> buildDashboardBusinessLineStats(List<IntakeSummaryResponse> records) {
        Map<String, MutableBusinessLineStats> statsByBusinessLine = new HashMap<>();
        Map<String, String> businessLineNameByCode = new HashMap<>();
        Map<String, BusinessLineEntity> businessLineByName = new HashMap<>();
        int totalDemandCount = records.size();
        for (IntakeSummaryResponse record : records) {
            DashboardBusinessLine businessLine = dashboardBusinessLine(record, businessLineNameByCode, businessLineByName);
            MutableBusinessLineStats stats = statsByBusinessLine.computeIfAbsent(businessLine.key(), ignored -> new MutableBusinessLineStats(
                    businessLine.code(),
                    businessLine.name()
            ));
            stats.refreshBusinessLineCode(businessLine.code());
            stats.refreshBusinessLineName(businessLine.name());
            stats.demandCount++;
            if (DASHBOARD_DEMAND_GROUPS.get(0).matches(record.demandStatus())) {
                stats.notStartedCount++;
                stats.totalCount++;
            } else if (DASHBOARD_DEMAND_GROUPS.get(1).matches(record.demandStatus())) {
                stats.developingCount++;
                stats.totalCount++;
            } else if (DASHBOARD_DEMAND_GROUPS.get(2).matches(record.demandStatus())) {
                stats.testingCount++;
                stats.totalCount++;
            } else if (DASHBOARD_DEMAND_GROUPS.get(3).matches(record.demandStatus())) {
                stats.pendingReleaseCount++;
                stats.totalCount++;
            } else if (DASHBOARD_DEMAND_GROUPS.get(4).matches(record.demandStatus())) {
                stats.pausedCount++;
                stats.totalCount++;
            }
        }
        return statsByBusinessLine.values().stream()
                .map(stats -> stats.toResponse(totalDemandCount))
                .sorted(Comparator
                        .comparingInt(IntakeDashboardResponse.BusinessLineStats::demandCount).reversed()
                        .thenComparing(Comparator.comparingInt(IntakeDashboardResponse.BusinessLineStats::totalCount).reversed())
                        .thenComparing(IntakeDashboardResponse.BusinessLineStats::businessLine, Comparator.nullsLast(String::compareTo)))
                .toList();
    }

    private List<IntakeDashboardResponse.DashboardDemand> buildDashboardHighlightedDemands(List<IntakeSummaryResponse> records) {
        List<IntakeDashboardResponse.DashboardDemand> demands = new ArrayList<>();
        for (DashboardDemandGroup group : DASHBOARD_DEMAND_GROUPS) {
            records.stream()
                    .filter(item -> group.matches(item.demandStatus()))
                    .sorted((left, right) -> Long.compare(sortableDemandTime(right), sortableDemandTime(left)))
                    .map(item -> toDashboardDemand(item, group.label, group.tagClass))
                    .forEach(demands::add);
        }
        return demands.stream().limit(12).toList();
    }

    private IntakeDashboardResponse.ProgressReport buildProgressReport(List<IntakeSummaryResponse> records) {
        LocalDateTime generatedAt = LocalDateTime.now();
        List<IntakeDashboardResponse.ProgressReportSummary> summary = DASHBOARD_DEMAND_GROUPS.stream()
                .map(group -> new IntakeDashboardResponse.ProgressReportSummary(
                        group.key,
                        group.label.replace("的需求", ""),
                        (int) records.stream().filter(item -> group.matches(item.demandStatus())).count(),
                        group.statuses
                ))
                .toList();
        List<IntakeDashboardResponse.ProgressReportReleasedDemand> releasedDemands = records.stream()
                .filter(item -> isWeeklyReleasedDemand(item, generatedAt.toLocalDate()))
                .sorted((left, right) -> Long.compare(sortableReleaseTime(right), sortableReleaseTime(left)))
                .map(this::toProgressReportReleasedDemand)
                .toList();
        List<IntakeDashboardResponse.ProgressReportDemand> pendingDemands = records.stream()
                .filter(this::isUnreleasedDemand)
                .sorted(demandManagementComparator())
                .map(this::toProgressReportDemand)
                .toList();
        return new IntakeDashboardResponse.ProgressReport(
                "项目进度",
                formatDashboardDateTime(generatedAt),
                "待上线包含待验收和待上线",
                summary,
                releasedDemands,
                pendingDemands
        );
    }

    public IntakeDetailResponse detail(Long id) {
        return detail(id, null, false);
    }

    public IntakeDetailResponse detail(Long id, String operatorUserName, boolean recordView) {
        IntakeRecordEntity entity = requireExisting(id);
        if (recordView) {
            recordHistory(id, "VIEW", "查看需求详情", "查看需求详情。", operatorUserName);
        }
        return toDetailResponse(entity, operatorUserName);
    }

    @Transactional
    public IntakeDetailResponse pauseDemand(Long id,
                                            IntakePauseRequest request,
                                            String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData structuredData = toStructuredData(entity);
        String currentDemandStatus = IntakeDemandStatusRules.resolve(entity, structuredData);
        if (currentDemandStatus == null) {
            throw new IllegalArgumentException("需求尚未识别成功，暂不能暂停");
        }
        if (IntakeDemandStatusRules.PAUSED.equals(currentDemandStatus)) {
            throw new IllegalArgumentException("需求已经处于暂停状态");
        }
        if (IntakeDemandStatusRules.isTerminalStatus(currentDemandStatus)) {
            throw new IllegalArgumentException("终态需求不允许暂停");
        }
        boolean override = enforceStageHandler(entity, IntakeStageHandlerService.ACTION_PAUSE, operatorUserName);
        String reason = requireValue(request == null ? null : request.getReason(), "暂停原因不能为空");
        LocalDate pauseDate = request == null ? null : request.getPauseDate();
        if (pauseDate == null) {
            throw new IllegalArgumentException("暂停日期不能为空");
        }

        intakeMapper.pauseDemand(id, currentDemandStatus, reason, pauseDate);
        recordHistory(id,
                "UPDATE",
                "暂停需求" + overrideSuffix(override),
                buildPauseDemandHistory(currentDemandStatus, reason, pauseDate),
                operatorUserName);
        return detail(id, operatorUserName, false);
    }

    @Transactional
    public IntakeDetailResponse resumeDemand(Long id, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData structuredData = toStructuredData(entity);
        String currentDemandStatus = IntakeDemandStatusRules.resolve(entity, structuredData);
        if (!IntakeDemandStatusRules.PAUSED.equals(currentDemandStatus)) {
            throw new IllegalArgumentException("仅暂停中的需求允许恢复");
        }
        boolean override = enforceStageHandler(entity, IntakeStageHandlerService.ACTION_RESUME, operatorUserName);
        String previousDemandStatus = trimToNull(entity.getPausePreviousDemandStatus());
        if (previousDemandStatus == null) {
            throw new IllegalArgumentException("暂停前状态缺失，不能恢复");
        }
        intakeMapper.restorePausedDemand(id, previousDemandStatus);
        recordHistory(id,
                "UPDATE",
                "恢复需求" + overrideSuffix(override),
                buildResumeDemandHistory(previousDemandStatus),
                operatorUserName);
        notifyStageChanged(id, previousDemandStatus, operatorUserName);
        return detail(id, operatorUserName, false);
    }

    @Transactional
    public void delete(Long id, String operatorUserName) {
        requireEditable(id);
        intakeMapper.markDeleted(id, LocalDateTime.now(), trimToNull(operatorUserName));
    }

    /**
     * 重新触发识别失败或待人工核对需求的结构化识别。
     *
     * <p>该动作只重新执行 intake enrichment，结果仍然只回写待整理记录的结构化字段和识别状态，
     * 不会绕过人工确认创建正式工作项。</p>
     *
     * @param id 需求 ID
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse retryEnrichment(Long id, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        String enrichmentStatus = IntakeDemandStatusRules.resolveEnrichmentStatus(entity);
        if (!IntakeEnrichmentStatus.FAILED.equals(enrichmentStatus) && !IntakeEnrichmentStatus.UNVERIFIED.equals(enrichmentStatus)) {
            throw new IllegalArgumentException("当前需求不是识别失败或待人工核对状态，不能重新识别");
        }
        recordHistory(id,
                "UPDATE",
                "重试需求识别",
                "重新触发截图和附件结构化识别。当前识别状态：" + defaultHistoryValue(enrichmentStatus)
                        + "；上次失败原因：" + defaultHistoryValue(entity.getEnrichmentErrorSummary()),
                operatorUserName);
        intakeEnrichmentService.scheduleUploadedEnrichment(id, entity.getSourceChannel(), entity.getRawContent());
        return detail(id, null, false);
    }

    /**
     * 修正需求的审批编号。
     *
     * <p>人工填写的编号是事实来源，不做格式校验。研发分支名只在它仍是由旧编号自动生成时才按新编号重新生成。
     * 需求停在「待人工核对」时，修正后视为识别成功；已归档的研发评估目录不会改名。</p>
     *
     * @param id 需求 ID
     * @param request 审批编号请求
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse updateApprovalCode(Long id,
                                                   IntakeApprovalCodeUpdateRequest request,
                                                   String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        String approvalCode = normalizeApprovalCodeInput(request == null ? null : request.getApprovalCode());
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData baseline = normalizeStructuredData(currentStructuredData);
        if (baseline == null) {
            throw new IllegalArgumentException("当前需求尚未生成结构化信息，不能修改审批编号");
        }
        String previousApprovalCode = trimToNull(baseline.approvalCode());
        if (Objects.equals(previousApprovalCode, approvalCode)) {
            return detail(id, null, false);
        }
        String nextDevelopmentBranchName = resolveBranchNameAfterApprovalCodeChange(baseline, approvalCode);
        IntakeStructuredData nextStructuredData = withApprovalCode(baseline, approvalCode, nextDevelopmentBranchName);

        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(nextStructuredData));
        replaceStructuredFields(id, nextStructuredData);
        List<String> changes = new ArrayList<>();
        appendChange(changes, "审批编号", previousApprovalCode, approvalCode);
        appendChange(changes, "研发分支", baseline.developmentBranchName(), nextDevelopmentBranchName);
        if (IntakeEnrichmentStatus.UNVERIFIED.equals(entity.getEnrichmentStatus())) {
            // 其余字段在识别时已保存，人工确认编号后按识别成功处理；识别失败的需求要重试识别。
            intakeMapper.updateEnrichmentState(
                    id,
                    IntakeEnrichmentStatus.SUCCEEDED,
                    IntakeDemandStatusRules.resolveAfterEnrichment(entity.getDemandStatus(), IntakeEnrichmentStatus.SUCCEEDED, nextStructuredData),
                    null,
                    LocalDateTime.now()
            );
            changes.add("识别状态：待人工核对 -> 已完成");
            scheduleMaterialExport(id);
        }
        recordHistory(id, "UPDATE", "修正审批编号", String.join("\n", changes), operatorUserName);
        return detail(id, null, false);
    }

    /** 审批单同步对账回填需求时记在历史里的操作人：是系统按审批单改的，不是某个人。 */
    static final String APPROVAL_SYNC_OPERATOR = "wecom-sync";

    /**
     * 企微审批单的提出人或部门从待核实解析成具体值之后，回填由它收录的需求（REQ-c90e9b73）。
     * 只由审批单同步的对账调用，没有接口入口。只把仍是待核实的提出人、所在部门换成新值；收录时这两格写在几处，
     * 一起改：两列、结构化 JSON（含 fields 里的两项）、动态字段表里的两行、原文里的两行，再记一条历史。
     * 当前值不是待核实的不动，新值还是待核实的不换，不是企微审批收录的不处理。整体一个事务。
     *
     * @param id 需求 ID
     * @param applicant 审批单当前的提出人
     * @param department 审批单当前的提单部门
     * @return 是否有改动
     */
    @Transactional
    public boolean backfillApprovalIdentity(Long id, String applicant, String department) {
        IntakeRecordEntity entity = intakeMapper.findById(id);
        if (entity == null || !WecomApprovalMaterial.imported(entity)) {
            return false;
        }
        // 页面显示的是两列优先、其次 JSON 里的值，所以按这个口径判断「现在是不是待核实」。
        ObjectNode payload = readStructuredTree(entity.getStructuredDataJson());
        String currentProposer = firstNonBlank(entity.getProposerName(), text(payload, "proposerName"));
        String currentDepartment = firstNonBlank(entity.getDepartment(), text(payload, "department"));
        String nextProposer = resolvedReplacement(currentProposer, applicant);
        String nextDepartment = resolvedReplacement(currentDepartment, department);
        if (nextProposer == null && nextDepartment == null) {
            return false;
        }
        intakeMapper.updateApprovalIdentity(id,
                nextProposer == null ? entity.getProposerName() : nextProposer,
                nextDepartment == null ? entity.getDepartment() : nextDepartment);
        if (payload != null) {
            if (nextProposer != null) {
                payload.put("proposerName", nextProposer);
                replaceFieldValue(payload.get("fields"), "提出人", nextProposer);
            }
            if (nextDepartment != null) {
                payload.put("department", nextDepartment);
                replaceFieldValue(payload.get("fields"), "所在部门", nextDepartment);
            }
            intakeMapper.updateStructuredData(id, payload.toString());
        }
        if (nextProposer != null) {
            intakeMapper.updateFieldValueByLabel(id, "提出人", nextProposer);
        }
        if (nextDepartment != null) {
            intakeMapper.updateFieldValueByLabel(id, "所在部门", nextDepartment);
        }
        String rawContent = replaceLabeledLine(entity.getRawContent(), "提出人", nextProposer);
        rawContent = replaceLabeledLine(rawContent, "所在部门", nextDepartment);
        if (!Objects.equals(rawContent, entity.getRawContent())) {
            intakeMapper.updateRawContent(id, rawContent);
        }
        List<String> changes = new ArrayList<>();
        appendChange(changes, "提出人", currentProposer, nextProposer == null ? currentProposer : nextProposer);
        appendChange(changes, "所在部门", currentDepartment, nextDepartment == null ? currentDepartment : nextDepartment);
        recordHistory(id, "UPDATE", "回填提出人与部门", String.join("\n", changes), APPROVAL_SYNC_OPERATOR);
        return true;
    }

    /** 当前值还是待核实、新值是具体值时返回新值；否则返回 null，表示这一格不动。 */
    private static String resolvedReplacement(String current, String next) {
        return WecomApprovalParser.unresolved(current) && !WecomApprovalParser.unresolved(next) ? next.strip() : null;
    }

    /** 结构化 JSON 的对象视图；没有、或读不出来（被改过、不是对象）时为 null，回填就跳过这一处。 */
    private ObjectNode readStructuredTree(String structuredDataJson) {
        if (trimToNull(structuredDataJson) == null) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(structuredDataJson);
            return node instanceof ObjectNode object ? object : null;
        } catch (JacksonException ex) {
            return null;
        }
    }

    private String text(ObjectNode payload, String name) {
        return payload == null ? null : trimToNull(payload.path(name).asString(""));
    }

    /** fields 里指定标签的项换成新值；没有这一项时不动，不凭空加。 */
    private static void replaceFieldValue(JsonNode fields, String label, String value) {
        if (!fields.isArray()) {
            return;
        }
        for (JsonNode item : fields) {
            if (item instanceof ObjectNode field && label.equals(field.path("label").asString(""))) {
                field.put("value", value);
            }
        }
    }

    /** 原文里「标签：待核实」这一行换成新值。只认收录时写下的这个样子；写成别的样子时原文不动，不猜着改。 */
    private static String replaceLabeledLine(String rawContent, String label, String value) {
        if (rawContent == null || value == null) {
            return rawContent;
        }
        return Pattern.compile("(?m)^(" + Pattern.quote(label + "：") + ")"
                        + Pattern.quote(WecomApprovalParser.UNVERIFIED) + "[ \\t]*$")
                .matcher(rawContent)
                .replaceAll(Matcher.quoteReplacement(label + "：" + value));
    }

    private String normalizeApprovalCodeInput(String approvalCode) {
        String normalized = trimToNull(approvalCode);
        if (normalized == null) {
            return null;
        }
        if (normalized.length() > 64) {
            throw new IllegalArgumentException("审批编号不能超过 64 个字符");
        }
        if (normalized.chars().anyMatch(Character::isWhitespace) || normalized.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("审批编号不能包含空白字符或换行");
        }
        return normalized;
    }

    /** 分支名为空或仍等于按旧编号自动生成的名字时按新编号重新生成；人工改过的分支名保持不变。 */
    private String resolveBranchNameAfterApprovalCodeChange(IntakeStructuredData baseline, String approvalCode) {
        String generatedForOldCode = normalizeDevelopmentBranchName(
                null,
                baseline.requirementType(),
                baseline.approvalCode(),
                baseline.submittedTime(),
                baseline.requirementName(),
                baseline.requirementSummary()
        );
        if (baseline.developmentBranchName() != null && !Objects.equals(baseline.developmentBranchName(), generatedForOldCode)) {
            return baseline.developmentBranchName();
        }
        return normalizeDevelopmentBranchName(
                null,
                baseline.requirementType(),
                approvalCode,
                baseline.submittedTime(),
                baseline.requirementName(),
                baseline.requirementSummary()
        );
    }

    private IntakeStructuredData withApprovalCode(IntakeStructuredData structuredData,
                                                  String approvalCode,
                                                  String developmentBranchName) {
        List<IntakeStructuredField> fields = new ArrayList<>();
        boolean approvalCodeFieldFound = false;
        for (IntakeStructuredField field : structuredData.fields() == null ? List.<IntakeStructuredField>of() : structuredData.fields()) {
            String label = field == null ? null : field.label();
            if ("审批编号".equals(trimToNull(label))) {
                approvalCodeFieldFound = true;
                fields.add(new IntakeStructuredField(label, approvalCode == null ? "" : approvalCode));
            } else {
                fields.add(field);
            }
        }
        if (!approvalCodeFieldFound && approvalCode != null) {
            fields.add(new IntakeStructuredField("审批编号", approvalCode));
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                structuredData.proposerName(),
                structuredData.developmentOwnerUserName(),
                approvalCode,
                structuredData.submittedTime(),
                structuredData.requirementType(),
                developmentBranchName,
                structuredData.zentaoUrl(),
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                structuredData.businessLine(),
                structuredData.businessLineCode(),
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                structuredData.projectHint(),
                fields,
                structuredData.attachmentSummaries(),
                structuredData.sqlDraft()
        );
    }

    /**
     * 补充上传需求截图和需求附件。
     *
     * @param id 需求 ID
     * @param screenshots 需求截图
     * @param attachments 需求附件
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse appendAttachments(Long id,
                                                  List<MultipartFile> screenshots,
                                                  List<MultipartFile> attachments,
                                                  String operatorUserName) {
        requireEditable(id);
        if (!hasAnyFile(screenshots) && !hasAnyFile(attachments)) {
            throw new IllegalArgumentException("请至少上传一个需求截图或需求附件");
        }
        List<String> uploadedNames = uploadedMaterialNames(screenshots, attachments);
        attachmentService.appendIntakeFiles(id, screenshots, attachments);
        scheduleMaterialExport(id);
        recordHistory(id,
                "UPDATE",
                "更新需求附件",
                "新增材料：" + String.join("、", uploadedNames),
                operatorUserName);
        return detail(id, null, false);
    }

    /**
     * 删除需求截图或需求附件。
     *
     * @param id 需求 ID
     * @param attachmentId 附件 ID
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse deleteAttachment(Long id, Long attachmentId, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        AttachmentResponse deleted = attachmentService.deleteIntakeMaterial(id, attachmentId);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData nextStructuredData = removeAttachmentSummary(currentStructuredData, deleted.fileName());
        if (nextStructuredData != currentStructuredData) {
            replaceStructuredFields(id, nextStructuredData);
        }
        recordHistory(id,
                "UPDATE",
                "删除需求附件",
                "删除材料：" + deleted.fileName(),
                operatorUserName);
        return detail(id, null, false);
    }

    /**
     * 替换需求截图或需求附件。
     *
     * @param id 需求 ID
     * @param attachmentId 附件 ID
     * @param file 新文件
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse replaceAttachment(Long id, Long attachmentId, MultipartFile file, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        AttachmentService.AttachmentReplaceResult replaced = attachmentService.replaceIntakeMaterial(id, attachmentId, file);
        scheduleMaterialExport(id);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData nextStructuredData = removeAttachmentSummary(currentStructuredData, replaced.before().fileName());
        if (nextStructuredData != currentStructuredData) {
            replaceStructuredFields(id, nextStructuredData);
        }
        recordHistory(id,
                "UPDATE",
                "替换需求附件",
                "替换材料：" + replaced.before().fileName() + " -> " + replaced.after().fileName(),
                operatorUserName);
        return detail(id, null, false);
    }

    /**
     * 通过需求截图和需求附件录入待整理需求。
     *
     * <p>处理流程：</p>
     * <ol>
     *   <li>校验原始说明、需求截图、需求附件至少有一项存在。</li>
     *   <li>将前端上传表单归一化成待整理箱内部使用的创建请求。</li>
     *   <li>先创建待整理记录并写入基础结构化字段，保证台账主记录优先落库。</li>
     *   <li>保存需求截图和需求附件，形成可追溯的附件记录。</li>
     *   <li>异步触发 enrichment，从截图和附件中继续抽取结构化信息并回写。</li>
     * </ol>
     *
     * @param request     上传表单
     * @param screenshots 需求截图文件列表
     * @param attachments 需求附件文件列表
     * @return 最新的待整理需求详情
     */
    @Transactional
    public IntakeDetailResponse createUploaded(IntakeUploadRequest request,
                                               List<MultipartFile> screenshots,
                                               List<MultipartFile> attachments) {
        if (!hasAnyContent(request, screenshots, attachments)) {
            throw new IllegalArgumentException("原始内容、截图和附件不能同时为空");
        }

        // 统一整理前端上传参数，复用现有待整理创建逻辑，避免上传入口单独维护一套字段规则。
        requireActiveOwner(request.getDevelopmentOwnerUserName());
        IntakeCreateRequest intakeCreateRequest = new IntakeCreateRequest();
        intakeCreateRequest.setSenderName(request.getSenderName());
        intakeCreateRequest.setDevelopmentOwnerUserName(request.getDevelopmentOwnerUserName());
        intakeCreateRequest.setDevelopmentStandard(request.getDevelopmentStandard());
        intakeCreateRequest.setAiAgentId(trimToNull(request.getAiAgentId()));
        intakeCreateRequest.setSourceChannel(defaultChannel(request.getSourceChannel(), "需求截图录入"));
        intakeCreateRequest.setReceivedAt(request.getReceivedAt());
        BusinessLineEntity businessLine = resolveEnabledBusinessLine(request.getBusinessLineCode(), request.getBusinessLine(), false);
        intakeCreateRequest.setRawContent(buildUploadRawContent(
                request.getRawContent(),
                businessLine == null ? request.getBusinessLine() : businessLine.getBusinessLineName(),
                businessLine == null ? request.getBusinessLineCode() : businessLine.getBusinessLineCode(),
                screenshots,
                attachments
        ));

        // 先落待整理主记录，确保即使后续附件处理或异步增强失败，原始需求也不会丢失。
        IntakeDetailResponse detail = createIntakeRecord("需求截图附件录入",
                intakeCreateRequest.getSourceChannel(),
                null,
                intakeCreateRequest);

        // 再保存需求截图和需求附件，便于后续下载、审计和内容增强。
        attachmentService.saveIntakeFiles(detail.id(), screenshots, attachments);

        // 附件内容识别走异步增强，不阻塞上传接口响应。
        intakeEnrichmentService.scheduleUploadedEnrichment(detail.id(),
                intakeCreateRequest.getSourceChannel(),
                intakeCreateRequest.getRawContent());
        return detail(detail.id(), null, false);
    }

    BusinessLineEntity validateApprovalAssignment(WecomApproval.Import request) {
        requireActiveOwner(requireValue(request.developmentOwnerUserName(), "请选择研发负责人"));
        normalizeDevelopmentStandard(request.developmentStandard());
        return resolveEnabledBusinessLine(request.businessLineCode(), null, true);
    }

    /** 企微网络请求已结束。主记录、动态字段、附件及增强调度共用同一事务。 */
    @Transactional
    public IntakeDetailResponse saveApproval(WecomApproval.Import request, String operator,
                                              WecomApprovalService.Source source,
                                              List<WecomApprovalClient.Download> files) {
        BusinessLineEntity line = validateApprovalAssignment(request);
        if (intakeMapper.existsApproval(source.externalId(), request.approvalCode())) {
            throw new IllegalArgumentException("该审批单已录入，请勿重复导入");
        }
        // 兼容历史删除。与新记录一起提交，收录失败时旧来源键也会回滚。
        intakeMapper.findDeletedWecomApprovalId(source.externalId()).ifPresent(deletedId -> {
            if (intakeMapper.releaseDeletedWecomApproval(deletedId, source.externalId()) != 1) {
                throw new IllegalArgumentException("该审批单的收录状态已变化，请刷新后重试");
            }
        });
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setSourceType(WecomApprovalMaterial.SOURCE);
        entity.setSourceChannel("企业微信审批");
        entity.setExternalMessageId(source.externalId());
        entity.setSenderName(operator);
        entity.setReceivedAt(LocalDateTime.now());
        entity.setDevelopmentOwnerUserName(request.developmentOwnerUserName().trim());
        entity.setDevelopmentStandard(normalizeDevelopmentStandard(request.developmentStandard()));
        entity.setAiAgentId(trimToNull(request.aiAgentId()));
        // 表单的质量负责人换算成账号后落到需求上（REQ-d4ba7da5）；换不上或没填就是空，测试环节退回研发负责人。
        entity.setTestOwnerUserName(trimToNull(source.preview().suggestedTesterUserName()));
        List<IntakeStructuredField> fields = WecomApprovalMaterial.apply(entity, source.preview(), line);
        var notices = source.preview().attachmentNotices();
        if (notices != null && !notices.isEmpty()) {
            entity.setWecomAttachmentNoticesJson(objectMapper.writeValueAsString(notices));
        }
        insertPending(entity);
        var values = intakeStructuredFieldNormalizer.toFieldEntitiesFromList(entity.getId(), fields);
        if (!values.isEmpty()) {
            intakeStructuredFieldMapper.upsertBatch(values);
        }
        for (var file : files) {
            attachmentService.saveIntakeAttachment(entity.getId(), file.filename(), file.contentType(), file.bytes());
        }
        intakeEnrichmentService.scheduleUploadedEnrichment(entity.getId(), entity.getSourceChannel(), entity.getRawContent());
        return detail(entity.getId(), null, false);
    }

    /** 需求单收录后的来源类型；外部编号是 INTAKE_REQUEST:{单号}，用来查重。 */
    public static final String REQUEST_SOURCE_TYPE = "工作台需求单";
    public static final String REQUEST_SOURCE_CHANNEL = "需求单审批";

    /**
     * 立项审批通过后生成需求（REQ-d4ba7da5），做法同企微收录 saveApproval：先落待整理主记录，再写结构化字段、
     * 复制附件、调度识别。和审批在同一个事务里：这里抛异常，审批人的「同意」一起回滚。
     * 预估工时只进正文和结构化字段，不写进需求的过程信息。
     */
    @Transactional
    public IntakeDetailResponse createFromRequest(IntakeRequestSource source) {
        String requestNo = requireValue(source.requestNo(), "需求单号不能为空");
        BusinessLineEntity line;
        try {
            line = resolveEnabledBusinessLine(source.businessLineCode(), null, true);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("业务线已停用，无法收录，请联系管理员");
        }
        String externalId = "INTAKE_REQUEST:" + requestNo;
        if (intakeMapper.existsApproval(externalId, null)) {
            throw new IllegalArgumentException("该需求单已收录，请勿重复收录");
        }
        requireActiveOwner(source.devOwnerUserName());
        boolean operations = IntakeStageHandlerService.OPERATIONS_TYPE.equals(trimToNull(source.requirementType()));
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setSourceType(REQUEST_SOURCE_TYPE);
        entity.setSourceChannel(REQUEST_SOURCE_CHANNEL);
        entity.setExternalMessageId(externalId);
        entity.setSenderName(requireValue(source.applicantUserName(), "提出人不能为空"));
        entity.setApplicantUserName(entity.getSenderName());
        entity.setReceivedAt(LocalDateTime.now());
        entity.setSubmittedAt(source.submittedAt() == null ? entity.getReceivedAt() : source.submittedAt());
        entity.setDevelopmentOwnerUserName(requireValue(source.devOwnerUserName(), "请选择研发负责人"));
        entity.setTestOwnerUserName(trimToNull(source.qualityOwnerUserName()));
        entity.setDevelopmentStandard("SDD");
        entity.setProposerName(trimToNull(source.applicantDisplayName()));
        entity.setRequirementType(requireValue(source.requirementType(), "请选择需求类型"));
        entity.setBusinessLineCode(line.getBusinessLineCode());
        entity.setBusinessLine(line.getBusinessLineName());
        entity.setRequirementName(requireValue(source.title(), "需求名称不能为空"));
        entity.setRequirementSummary(trimToNull(source.summary()));
        // remark 列只有 255 字，放不下就只留在结构化字段和正文里。
        String remark = trimToNull(source.remark());
        entity.setRemark(remark != null && remark.length() <= 255 ? remark : null);

        List<IntakeStructuredField> fields = new ArrayList<>();
        fields.add(new IntakeStructuredField("需求单号", requestNo));
        fields.add(new IntakeStructuredField("需求类型", entity.getRequirementType()));
        fields.add(new IntakeStructuredField("需求名称", entity.getRequirementName()));
        fields.add(new IntakeStructuredField(operations ? "需求描述" : "需求简介", source.summary()));
        fields.add(new IntakeStructuredField("业务归属子公司", source.subsidiary()));
        if (source.expectedDate() != null) {
            fields.add(new IntakeStructuredField(operations ? "预估完成时间" : "预估启动时间",
                    source.expectedDate().format(DateTimeFormatter.ISO_LOCAL_DATE)));
        }
        if (trimToNull(source.estimatedEffort()) != null) {
            fields.add(new IntakeStructuredField("预估工时", source.estimatedEffort()));
        }
        if (entity.getTestOwnerUserName() != null) {
            fields.add(new IntakeStructuredField("质量负责人", entity.getTestOwnerUserName()));
        }
        if (source.etcBusiness() != null) {
            fields.add(new IntakeStructuredField("是否属ETC业务", source.etcBusiness() ? "是" : "否"));
        }
        if (remark != null) {
            fields.add(new IntakeStructuredField("备注", remark));
        }
        entity.setRawContent(buildRequestRawContent(fields));
        insertPending(entity);
        var values = intakeStructuredFieldNormalizer.toFieldEntitiesFromList(entity.getId(), fields);
        if (!values.isEmpty()) {
            intakeStructuredFieldMapper.upsertBatch(values);
        }
        attachmentService.copyIntakeRequestFilesToIntake(source.requestId(), entity.getId());
        intakeEnrichmentService.scheduleUploadedEnrichment(entity.getId(), entity.getSourceChannel(), entity.getRawContent());
        return detail(entity.getId(), null, false);
    }

    /**
     * 正文供异步识别用。raw_content 列上限 65535 字节：放不下时先去掉备注，再把简介截短（完整简介在结构化字段里），
     * 其余栏保持原样。
     */
    private String buildRequestRawContent(List<IntakeStructuredField> fields) {
        String raw = joinFields(fields);
        if (fitsRawContent(raw)) {
            return raw;
        }
        IntakeStructuredField summaryField = fields.stream()
                .filter(field -> "需求简介".equals(field.label()) || "需求描述".equals(field.label()))
                .findFirst().orElse(null);
        List<IntakeStructuredField> others = fields.stream()
                .filter(field -> !"备注".equals(field.label()) && field != summaryField)
                .toList();
        String head = joinFields(others);
        if (summaryField == null) {
            return requireFittingRaw(head);
        }
        String value = trimToNull(summaryField.value()) == null ? "" : summaryField.value();
        String prefix = head + "\n" + summaryField.label() + "：";
        if (fitsRawContent(prefix + value)) {
            return prefix + value;
        }
        String suffix = "…（正文过长已截断，完整内容见需求简介）";
        int budget = 65535 - (prefix + suffix).getBytes(StandardCharsets.UTF_8).length;
        if (budget <= 0) {
            throw new IllegalArgumentException("需求单正文超过存储上限，无法收录，请联系管理员");
        }
        // 汉字每字 3 字节：先按最多的字符数估，再往下减到放得下为止。
        int chars = Math.min(value.length(), budget / 3 + 1);
        while (chars > 0 && value.substring(0, chars).getBytes(StandardCharsets.UTF_8).length > budget) {
            chars -= 100;
        }
        return prefix + value.substring(0, Math.max(chars, 0)) + suffix;
    }

    private static String requireFittingRaw(String raw) {
        if (!fitsRawContent(raw)) {
            throw new IllegalArgumentException("需求单正文超过存储上限，无法收录，请联系管理员");
        }
        return raw;
    }

    private String joinFields(List<IntakeStructuredField> fields) {
        return fields.stream().map(field -> field.label() + "：" + defaultHistoryValue(field.value()))
                .collect(Collectors.joining("\n"));
    }

    private static boolean fitsRawContent(String raw) {
        return raw.getBytes(StandardCharsets.UTF_8).length <= 65535;
    }

    private void scheduleMaterialExport(Long intakeId) {
        // 旧构造器仅用于现有独立测试，Spring 使用注入目录服务的完整构造器。
        if (requirementFolderService != null) {
            requirementFolderService.scheduleMaterialExport(intakeId);
        }
    }

    @Transactional
    public IntakeDetailResponse receiveWecomCallback(WecomCallbackRequest request) {
        String messageId = request.getExternalMessageId().trim();
        // 原生审批的来源键只能由鉴权后的导入流程产生，不能通过旧回调占用或查询。
        if (messageId.matches("(?i)WECOM:[^:]+:[0-9]{1,64}")) {
            throw new IllegalArgumentException("回调消息标识无效");
        }
        IntakeRecordEntity existing = findCallbackRecord(messageId);
        if (existing != null) {
            return toDetailResponse(existing);
        }
        IntakeCreateRequest intakeCreateRequest = new IntakeCreateRequest();
        intakeCreateRequest.setSenderName(request.getSenderName());
        intakeCreateRequest.setSourceChannel(defaultChannel(request.getSourceChannel(), "企业微信"));
        intakeCreateRequest.setReceivedAt(request.getReceivedAt());
        intakeCreateRequest.setRawContent(request.getRawContent());
        try {
            return createIntakeRecord("企业微信回调",
                    intakeCreateRequest.getSourceChannel(),
                    messageId,
                    intakeCreateRequest);
        } catch (DuplicateKeyException ex) {
            IntakeRecordEntity duplicated = findCallbackRecord(messageId);
            if (duplicated != null) {
                return toDetailResponse(duplicated);
            }
            throw ex;
        }
    }

    private IntakeRecordEntity findCallbackRecord(String messageId) {
        IntakeRecordEntity record = intakeMapper.findByExternalMessageId(messageId);
        if (record != null && !"企业微信回调".equals(record.getSourceType())) {
            throw new IllegalArgumentException("回调消息标识无效");
        }
        return record;
    }

    /** 禅道建单不可随本地事务回退，发送前复用阶段处理人及工时、日期的正式校验。 */
    void validateTestingAction(IntakeRecordEntity entity, IntakeStageActionRequest request, String actor) {
        enforceStageHandler(entity, IntakeDemandStatusRules.ACTION_SUBMIT_TESTING, actor);
        var structured = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(entity.getId()));
        applyStageAction(structured, request, IntakeDemandStatusRules.ACTION_SUBMIT_TESTING);
    }

    @Transactional
    public IntakeDetailResponse advanceStage(Long id,
                                             IntakeStageActionRequest request,
                                             String operatorUserName) {
        return advanceStage(id, request, null, operatorUserName);
    }

    @Transactional
    public IntakeDetailResponse advanceStage(Long id,
                                             IntakeStageActionRequest request,
                                             List<MultipartFile> dataFiles,
                                             String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        String currentDemandStatus = IntakeDemandStatusRules.resolve(entity, currentStructuredData);
        if (currentDemandStatus == null) {
            throw new IllegalArgumentException("需求尚未识别成功，暂不能推进业务阶段");
        }
        String action = IntakeDemandStatusRules.normalizeAction(request.getAction());
        // 谁该处理这一步（REQ-d4ba7da5）：在任何写入之前校验，不是处理人又没有代操作权限就拒绝。
        boolean override = enforceStageHandler(entity, action, operatorUserName);
        String nextDemandStatus = IntakeDemandStatusRules.resolveNextStatus(
                currentDemandStatus,
                currentStructuredData == null ? null : currentStructuredData.requirementType(),
                action
        );
        if (IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN.equals(action) && intakeAiDevelopmentService != null
                && isDevelopmentRequirement(currentStructuredData)
                && !Boolean.FALSE.equals(request.getAiDevelopmentEnabled())) {
            intakeAiDevelopmentService.validateBeforeDesignConfirmed(id, operatorUserName);
        }
        IntakeStructuredData nextStructuredData = applyStageAction(currentStructuredData, request, action);
        // REQ-e28a2785：「测试通过」再过测试门禁（最近一轮已关闭、P0/P1 测试缺陷已关闭或填了理由）。
        // 放在必填项校验之后——先让处理人把表单补齐；放在任何写入之前——被拦时需求字段和附件都没有变化。
        if (IntakeDemandStatusRules.ACTION_PASS_TESTING.equals(action) && testRoundGateService != null) {
            testRoundGateService.requirePassable(id, request.getTestWaiverReason(), operatorUserName);
        }

        List<String> uploadedFileNames = saveStageActionFiles(id, action, dataFiles);
        String historyDetail = buildStageActionHistory(
                currentStructuredData,
                nextStructuredData,
                currentDemandStatus,
                nextDemandStatus,
                uploadedFileNames
        );
        if (IntakeDemandStatusRules.ACTION_START_CLARIFICATION.equals(action) && isDevelopmentRequirement(nextStructuredData)) {
            boolean clarify = Boolean.TRUE.equals(request.getAiClarificationEnabled());
            boolean analyze = Boolean.TRUE.equals(request.getAiDevelopmentAnalysisEnabled());
            intakeMapper.updateDevelopmentAnalysisChoice(id, analyze);
            String choices = "AI 辅助澄清：" + (clarify ? "开启" : "关闭")
                    + "，AI 辅助分析开发任务：" + (analyze ? "开启" : "关闭");
            historyDetail = historyDetail == null ? choices : historyDetail + "\n" + choices;
        }
        if (IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN.equals(action) && isDevelopmentRequirement(nextStructuredData)) {
            String aiDevelopmentChoice = Boolean.FALSE.equals(request.getAiDevelopmentEnabled())
                    ? "未启用（人工开发）" : "启用";
            historyDetail = historyDetail == null
                    ? "AI 自动开发：" + aiDevelopmentChoice
                    : historyDetail + "\nAI 自动开发：" + aiDevelopmentChoice;
        }
        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateManagementFields(
                id,
                writeStructuredDataJson(nextStructuredData),
                entity.getDevelopmentOwnerUserName(),
                nextDemandStatus
        );
        replaceStructuredFields(id, nextStructuredData);
        if (historyDetail != null || override) {
            recordHistory(id, "UPDATE", resolveStageActionSummary(action) + overrideSuffix(override),
                    historyDetail == null ? "由非处理人代操作" : historyDetail, operatorUserName);
        }
        notifyStageChanged(id, nextDemandStatus, operatorUserName);
        schedulePostStageAutomation(entity, action, nextStructuredData, request, operatorUserName);
        return detail(id, operatorUserName, false);
    }

    /**
     * 阶段回退：退回上一阶段并必填原因写入历史；仅改变阶段状态，不触发任何阶段自动化（澄清/评估/AI 开发）。
     */
    @Transactional
    public IntakeDetailResponse rollbackStage(Long id, IntakeStageRollbackRequest request, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData structuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        String currentDemandStatus = IntakeDemandStatusRules.resolve(entity, structuredData);
        if (currentDemandStatus == null) {
            throw new IllegalArgumentException("需求尚未识别成功，暂不能回退业务阶段");
        }
        String reason = trimToNull(request == null ? null : request.getReason());
        if (reason == null) {
            throw new IllegalArgumentException("回退原因不能为空");
        }
        boolean override = enforceStageHandler(entity, IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE, operatorUserName);
        String nextDemandStatus = IntakeDemandStatusRules.resolveNextStatus(
                currentDemandStatus,
                structuredData == null ? null : structuredData.requirementType(),
                IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE
        );
        intakeMapper.updateManagementFields(
                id,
                entity.getStructuredDataJson(),
                entity.getDevelopmentOwnerUserName(),
                nextDemandStatus
        );
        recordHistory(id, "UPDATE", "阶段回退" + overrideSuffix(override),
                "阶段由「" + currentDemandStatus + "」回退到「" + nextDemandStatus + "」。原因：" + reason,
                operatorUserName);
        notifyStageChanged(id, nextDemandStatus, operatorUserName);
        return detail(id, operatorUserName, false);
    }

    public IntakeProcessInfoResponse processInfo(Long id) {
        IntakeRecordEntity entity = requireExisting(id);
        return IntakeProcessInfoSupport.read(entity, toStructuredData(entity), objectMapper);
    }

    @Transactional
    public IntakeProcessInfoResponse updateProcessInfo(Long id,
                                                        IntakeProcessInfoUpdateRequest request,
                                                        String operatorUserName) {
        if (request.original() == null || request.original().values() == null || request.changes() == null) {
            throw new IllegalArgumentException("原始过程信息和修改内容不能为空");
        }
        Map<String, String> changes = new LinkedHashMap<>();
        request.changes().forEach((name, value) ->
                changes.put(name, IntakeProcessInfoSupport.normalize(IntakeProcessInfoSupport.field(name), value)));
        // 先锁主记录，再锁最新评估，锁定后的快照用于比较；写入与历史同一事务提交。
        if (intakeMapper.lockProcessInfo(id) == null) {
            throw new IllegalArgumentException("待整理记录不存在");
        }
        intakeMapper.lockProcessAnalysis(id);
        IntakeRecordEntity entity = requireExisting(id);
        IntakeAnalysisGuard.requireIdle(entity.getAnalysisPhase());
        IntakeStructuredData structured = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeProcessInfoResponse before = IntakeProcessInfoSupport.read(entity, structured, objectMapper);
        // 历史数据可能只有总预估，没有开发/测试拆分；显式清空也须覆盖该历史总值。
        boolean clearLegacyTotal = (changes.containsKey("developmentEstimatedEffort") || changes.containsKey("testingEstimatedEffort"))
                && changes.getOrDefault("developmentEstimatedEffort", before.values().get("developmentEstimatedEffort")) == null
                && changes.getOrDefault("testingEstimatedEffort", before.values().get("testingEstimatedEffort")) == null
                && before.values().get("totalEstimatedEffort") != null;
        changes.entrySet().removeIf(entry -> Objects.equals(before.values().get(entry.getKey()), entry.getValue())
                && !(clearLegacyTotal && IntakeProcessInfoSupport.field(entry.getKey()).column() == null));
        if (changes.isEmpty()) {
            return before;
        }
        if (!before.equals(request.original())) {
            throw new IllegalArgumentException("过程信息已更新，请重新打开后修改");
        }
        Map<String, String> values = new LinkedHashMap<>(before.values());
        values.putAll(changes);
        IntakeProcessInfoSupport.validateDates(values);
        boolean estimateChanged = changes.keySet().stream()
                .anyMatch(name -> IntakeProcessInfoSupport.field(name).column() == null);
        String estimateJson = entity.getProcessEstimatedEffort();
        if (estimateChanged) {
            Map<String, String> estimates = new LinkedHashMap<>();
            for (String name : List.of("developmentEstimatedEffort", "testingEstimatedEffort")) {
                String effort = IntakeProcessInfoSupport.normalize(IntakeProcessInfoSupport.field(name), values.get(name));
                values.put(name, effort);
                estimates.put(name, effort);
            }
            String total = IntakeProcessInfoSupport.total(estimates.get("developmentEstimatedEffort"), estimates.get("testingEstimatedEffort"));
            values.put("totalEstimatedEffort", total);
            estimates.put("totalEstimatedEffort", total);
            estimateJson = objectMapper.writeValueAsString(estimates);
        }
        ObjectNode payload = structured == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(structured);
        Map<String, Object> formalChanges = new LinkedHashMap<>();
        for (var change : changes.entrySet()) {
            var field = IntakeProcessInfoSupport.field(change.getKey());
            if (field.column() == null) {
                continue;
            }
            payload.put(field.name(), change.getValue());
            formalChanges.put(field.column(), field.date() && change.getValue() != null
                    ? LocalDate.parse(change.getValue()) : change.getValue());
        }
        // 同步已有动态字段中的别名，不改审批原文或任务评估工时。
        List<IntakeStructuredField> fields = new ArrayList<>();
        for (IntakeStructuredField field : structured == null || structured.fields() == null ? List.<IntakeStructuredField>of() : structured.fields()) {
            String key = intakeStructuredFieldNormalizer.normalizedKey(field.label());
            String value = field.value();
            for (var change : changes.entrySet()) {
                var definition = IntakeProcessInfoSupport.field(change.getKey());
                if (definition.column() != null && definition.column().equals(key)) {
                    value = change.getValue();
                }
            }
            fields.add(new IntakeStructuredField(field.label(), value));
        }
        payload.set("fields", objectMapper.valueToTree(fields));
        payload.remove("businessLine");
        // 不调用阶段动作、全实体更新或自动化，保留状态、人员和其他正式字段。
        if (intakeMapper.updateProcessInfo(id, formalChanges, objectMapper.writeValueAsString(payload), estimateJson) != 1) {
            throw new IllegalArgumentException("过程信息保存失败，请重新打开后修改");
        }
        replaceStructuredFields(id, objectMapper.treeToValue(payload, IntakeStructuredData.class));
        List<String> history = new ArrayList<>();
        for (var field : IntakeProcessInfoSupport.FIELDS) {
            appendChange(history, field.label(), before.values().get(field.name()), values.get(field.name()));
        }
        appendChange(history, "总预估工时", before.values().get("totalEstimatedEffort"), values.get("totalEstimatedEffort"));
        if (estimateChanged && !before.estimatedEffortOverridden()) {
            history.add("预估工时来源：研发评估 -> 人工调整");
        }
        recordHistory(id, "UPDATE", "编辑需求过程信息", String.join("\n", history), operatorUserName);
        return new IntakeProcessInfoResponse(values, before.estimatedEffortOverridden() || estimateChanged);
    }

    @Transactional
    public IntakeDetailResponse updateZentaoLink(Long id,
                                                 IntakeZentaoLinkRequest request,
                                                 String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData nextStructuredData = mergeZentaoLink(currentStructuredData, request);
        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(nextStructuredData));
        replaceStructuredFields(id, nextStructuredData);
        String historyDetail = buildZentaoLinkHistory(currentStructuredData, nextStructuredData);
        if (historyDetail != null) {
            recordHistory(id, "UPDATE", "关联禅道地址", historyDetail, operatorUserName);
        }
        return detail(id, null, false);
    }

    @Transactional
    public IntakeDetailResponse updateDevelopmentBranch(Long id,
                                                        IntakeDevelopmentBranchRequest request,
                                                        String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData nextStructuredData = mergeDevelopmentBranch(currentStructuredData, request);
        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(nextStructuredData));
        replaceStructuredFields(id, nextStructuredData);
        String historyDetail = buildDevelopmentBranchHistory(currentStructuredData, nextStructuredData);
        if (historyDetail != null) {
            recordHistory(id, "UPDATE", "更新研发分支", historyDetail, operatorUserName);
        }
        return detail(id, null, false);
    }

    /** 设置或清除需求的开发数字员工：AI 分支开发触发时优先使用，清除后回退系统配置默认。 */
    @Transactional
    public IntakeDetailResponse updateAiAgent(Long id, IntakeAiAgentUpdateRequest request, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        String agentId = trimToNull(request == null ? null : request.getAgentId());
        if (agentId != null && agentId.length() > 64) {
            throw new IllegalArgumentException("数字员工 ID 不能超过 64 字符");
        }
        String previous = trimToNull(entity.getAiAgentId());
        intakeMapper.updateAiAgent(id, agentId);
        recordHistory(id, "UPDATE", "设置开发数字员工",
                agentId == null ? "已清除开发数字员工，AI 开发将回退系统配置默认"
                        : "开发数字员工：" + agentId + (previous == null ? "" : "（原：" + previous + "）"),
                operatorUserName);
        return detail(id, null, false);
    }

    @Transactional
    public IntakeDetailResponse updateBusinessLine(Long id,
                                                   IntakeBusinessLineUpdateRequest request,
                                                   String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        BusinessLineEntity businessLineEntity = resolveEnabledBusinessLine(
                request == null ? null : request.getBusinessLineCode(),
                request == null ? null : request.getBusinessLine(),
                true
        );
        String businessLine = businessLineEntity.getBusinessLineName();
        String businessLineCode = businessLineEntity.getBusinessLineCode();

        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        IntakeStructuredData nextStructuredData = withBusinessLine(currentStructuredData, businessLine, businessLineCode);
        String previousBusinessLine = currentStructuredData == null ? null : trimToNull(currentStructuredData.businessLine());
        String previousBusinessLineCode = currentStructuredData == null ? null : trimToNull(currentStructuredData.businessLineCode());
        String previousProjectHint = currentStructuredData == null ? null : trimToNull(currentStructuredData.projectHint());
        if (java.util.Objects.equals(previousBusinessLine, businessLine)
                && java.util.Objects.equals(previousBusinessLineCode, businessLineCode)
                && java.util.Objects.equals(previousProjectHint, businessLine)) {
            return detail(id, null, false);
        }

        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(nextStructuredData));
        replaceStructuredFields(id, nextStructuredData);
        recordHistory(id,
                "UPDATE",
                "修改业务线",
                buildBusinessLineHistory(previousBusinessLine, previousBusinessLineCode, businessLine, businessLineCode,
                        previousProjectHint),
                operatorUserName);
        return detail(id, null, false);
    }

    @Transactional
    public IntakeDetailResponse updatePriority(Long id,
                                               IntakePriorityUpdateRequest request,
                                               String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        String priority = requireDemandPriority(request == null ? null : request.getPriority());
        String previousPriority = trimToNull(entity.getPriority());
        if (Objects.equals(previousPriority, priority)) {
            return detail(id, null, false);
        }
        intakeMapper.updatePriority(id, priority);
        recordHistory(id,
                "UPDATE",
                "修改优先级",
                "优先级：" + defaultHistoryValue(previousPriority) + " -> " + priority,
                operatorUserName);
        return detail(id, null, false);
    }

    @Transactional
    public IntakeDetailResponse updateRequirementType(Long id,
                                                      IntakeRequirementTypeUpdateRequest request,
                                                      String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        String requirementType = requireRequirementType(request == null ? null : request.getRequirementType());
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        String previousRequirementType = currentStructuredData == null ? null : trimToNull(currentStructuredData.requirementType());
        if (Objects.equals(previousRequirementType, requirementType)) {
            return detail(id, null, false);
        }
        IntakeStructuredData baseline = normalizeStructuredData(currentStructuredData);
        String previousDevelopmentBranchName = baseline == null ? null : trimToNull(baseline.developmentBranchName());
        IntakeStructuredData nextStructuredData = normalizeStructuredData(withRequirementType(baseline, requirementType));
        String nextDevelopmentBranchName = nextStructuredData == null ? null : trimToNull(nextStructuredData.developmentBranchName());
        intakeStructuredFieldNormalizer.applyStructuredData(entity, nextStructuredData);
        intakeMapper.updateFormalFields(entity);
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(nextStructuredData));
        replaceStructuredFields(id, nextStructuredData);
        recordHistory(id,
                "UPDATE",
                "修改需求类型",
                buildRequirementTypeHistory(previousRequirementType, requirementType,
                        previousDevelopmentBranchName, nextDevelopmentBranchName),
                operatorUserName);
        return detail(id, null, false);
    }

    /**
     * 为数据提取/运维类需求生成 SQL 草稿。
     *
     * <p>该动作只调用 Codex CLI 生成文本草稿，不连接任何数据库、不执行 SQL。
     * 生成结果写入结构化数据并记录修改历史，供人工确认后复制执行。</p>
     *
     * @param id               需求 ID
     * @param operatorUserName 操作人用户名
     * @return 更新后的需求详情
     */
    @Transactional
    public IntakeDetailResponse generateSqlDraft(Long id, String operatorUserName) {
        IntakeRecordEntity entity = requireEditable(id);
        IntakeStructuredData currentStructuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(id));
        if (currentStructuredData == null) {
            throw new IllegalArgumentException("当前需求尚未生成结构化信息，不能生成 SQL 草稿");
        }
        if (!"数据提取/运维".equals(trimToNull(currentStructuredData.requirementType()))) {
            throw new IllegalArgumentException("只有数据提取/运维类需求支持生成 SQL 草稿");
        }

        List<AttachmentService.AttachmentFileContext> attachments = attachmentService.listIntakeFileContexts(id);
        CodexCliSqlDraftGenerator.SqlDraftGenerationResult result =
                codexCliSqlDraftGenerator.generate(entity, currentStructuredData, attachments);
        if (!result.succeeded()) {
            throw new IllegalArgumentException(result.failureSummary());
        }

        IntakeStructuredData nextStructuredData = withSqlDraft(currentStructuredData, result.draft());
        intakeMapper.updateStructuredData(id, writeStructuredDataJson(toSqlDraftPayload(result.draft())));
        recordHistory(id, "UPDATE", "生成 SQL 草稿", buildSqlDraftHistory(result.draft()), operatorUserName);
        return detail(id, null, false);
    }

    private IntakeDetailResponse createIntakeRecord(String sourceType,
                                                    String sourceChannel,
                                                    String externalMessageId,
                                                    IntakeCreateRequest request) {
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setSourceType(sourceType);
        entity.setSourceChannel(sourceChannel);
        entity.setExternalMessageId(externalMessageId);
        entity.setSenderName(request.getSenderName().trim());
        entity.setReceivedAt(request.getReceivedAt() == null ? LocalDateTime.now() : request.getReceivedAt());
        entity.setRawContent(request.getRawContent().trim());
        entity.setDevelopmentOwnerUserName(trimToNull(request.getDevelopmentOwnerUserName()));
        entity.setDevelopmentStandard(normalizeDevelopmentStandard(request.getDevelopmentStandard()));
        entity.setAiAgentId(trimToNull(request.getAiAgentId()));
        IntakeStructuredData structuredData = normalizeStructuredData(intakeStructuredDataExtractor.extract(entity.getRawContent()));
        intakeStructuredFieldNormalizer.applyStructuredData(entity, structuredData);
        insertPending(entity);
        replaceStructuredFields(entity.getId(), structuredData);
        return detail(entity.getId());
    }

    private void insertPending(IntakeRecordEntity entity) {
        if (trimToNull(entity.getPriority()) == null) {
            entity.setPriority(DEFAULT_DEMAND_PRIORITY);
        }
        entity.setStructuredDataJson(null);
        entity.setAiDraftJson(null);
        entity.setIntakeStatus(IntakeStatusRules.PENDING);
        entity.setDemandStatus(null);
        entity.setEnrichmentStatus(null);
        entity.setEnrichmentErrorSummary(null);
        entity.setEnrichmentUpdatedAt(null);
        entity.setConvertedWorkItemId(null);
        entity.setDeleted(Boolean.FALSE);
        entity.setDeletedAt(null);
        entity.setDeletedBy(null);
        intakeMapper.insert(entity);
    }

    private IntakeRecordEntity requireEditable(Long id) {
        intakeMapper.lockProcessInfo(id);
        IntakeRecordEntity entity = requireExisting(id);
        IntakeAnalysisGuard.requireIdle(entity.getAnalysisPhase());
        return entity;
    }

    private IntakeRecordEntity requireExisting(Long id) {
        IntakeRecordEntity entity = intakeMapper.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("待整理记录不存在");
        }
        return entity;
    }

    /**
     * 研发负责人必须是账号管理中的活跃账号；人员不再由录入流程自由填写或自动登记。
     */
    private void requireActiveOwner(String developmentOwnerUserName) {
        if (userMapper == null) {
            return;
        }
        String owner = trimToNull(developmentOwnerUserName);
        if (owner == null) {
            return;
        }
        boolean exists = userMapper.findActiveUsers().stream()
                .anyMatch(user -> owner.equals(user.userName()));
        if (!exists) {
            throw new IllegalArgumentException("研发负责人「" + owner + "」不是有效账号，请先在账号管理中创建");
        }
    }

    /**
     * 研发规范取值归一：SDD 存 SDD，常规（含空值）存 NULL，与旧数据兼容；非法取值直接拒绝。
     */
    private String normalizeDevelopmentStandard(String developmentStandard) {
        String normalized = trimToNull(developmentStandard);
        if (normalized == null) {
            return "SDD";
        }
        if ("SDD".equalsIgnoreCase(normalized)) {
            return "SDD";
        }
        if ("STANDARD".equalsIgnoreCase(normalized)) {
            return null;
        }
        throw new IllegalArgumentException("研发规范仅支持 SDD 或常规（STANDARD）");
    }

    /**
     * SDD 规范判断：列值为 SDD 即走 SDD 模式，NULL/其他按常规处理。
     */
    public boolean isSddStandard(IntakeRecordEntity entity) {
        return "SDD".equalsIgnoreCase(trimToNull(entity.getDevelopmentStandard()));
    }

    private void replaceStructuredFields(Long intakeId, IntakeStructuredData structuredData) {
        intakeStructuredFieldMapper.deleteByIntakeId(intakeId);
        List<IntakeStructuredFieldEntity> fields = intakeStructuredFieldNormalizer.toFieldEntities(intakeId, structuredData);
        if (!fields.isEmpty()) {
            intakeStructuredFieldMapper.upsertBatch(fields);
        }
    }

    private IntakeDetailResponse toDetailResponse(IntakeRecordEntity entity) {
        return toDetailResponse(entity, null);
    }

    /** operatorUserName 是当前登录人：有它才算得出 TA 能做哪些阶段动作（REQ-d4ba7da5）。 */
    private IntakeDetailResponse toDetailResponse(IntakeRecordEntity entity, String operatorUserName) {
        List<AttachmentResponse> attachments = attachmentService.listIntakeAttachments(entity.getId());
        IntakeStructuredData structuredData = toStructuredData(entity, intakeStructuredFieldMapper.findByIntakeId(entity.getId()));
        List<IntakeHistoryResponse> histories = intakeHistoryMapper.findRecentByIntakeId(entity.getId(), 20).stream()
                .filter(history -> "UPDATE".equals(history.getActionType()))
                .map(this::toHistoryResponse)
                .toList();
        List<IntakeTodoEntity> todos = intakeTodoMapper.findByIntakeId(entity.getId());
        Map<Long, List<AttachmentResponse>> todoScreenshots = attachmentService.mapTodoScreenshots(
                todos.stream().map(IntakeTodoEntity::getId).toList());
        IntakeStageActions stageActions = resolveStageActions(List.of(entity), operatorUserName).get(entity.getId());
        return new IntakeDetailResponse(
                entity.getId(),
                entity.getSourceType(),
                entity.getSourceChannel(),
                entity.getExternalMessageId(),
                entity.getSenderName(),
                entity.getDevelopmentOwnerUserName(),
                entity.getDevelopmentStandard(),
                entity.getReceivedAt(),
                IntakeDemandStatusRules.resolve(entity, structuredData),
                entity.getPausePreviousDemandStatus(),
                entity.getPauseReason(),
                entity.getPauseDate(),
                entity.getRawContent(),
                structuredData,
                summarizeInvolvedSystems(entity.getLatestDevelopmentDraftJson()),
                intakeWorkItemRelationMapper.findByIntakeId(entity.getId()),
                histories,
                entity.getIntakeStatus(),
                IntakeDemandStatusRules.resolveEnrichmentStatus(entity),
                entity.getEnrichmentErrorSummary(),
                entity.getEnrichmentUpdatedAt(),
                readDraft(entity.getAiDraftJson()),
                attachments,
                todos.stream()
                        .map(todo -> toTodoResponse(todo, todoScreenshots))
                        .toList(),
                entity.getConvertedWorkItemId(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                IntakeProcessInfoSupport.read(entity, structuredData, objectMapper),
                entity.getAiAgentId(),
                readAttachmentNotices(entity),
                entity.getApplicantUserName(),
                entity.getTestOwnerUserName(),
                stageActions,
                entity.getAnalysisPhase(),
                Boolean.TRUE.equals(entity.getAiDevelopmentAnalysisEnabled())
        );
    }

    private List<WecomApproval.AttachmentNotice> readAttachmentNotices(IntakeRecordEntity entity) {
        String json = entity.getWecomAttachmentNoticesJson();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<WecomApproval.AttachmentNotice> notices = objectMapper.readValue(json, new TypeReference<>() {});
            return notices == null ? List.of() : notices.stream()
                    .filter(item -> item != null && item.position() > 0
                            && trimToNull(item.fileName()) != null && trimToNull(item.note()) != null)
                    .toList();
        } catch (JacksonException ex) {
            // 说明损坏不能阻止下载已入库的附件，也不将外部文件名或原始数据写入日志。
            log.warn("企微附件说明解析失败，需求 ID={}", entity.getId());
            return List.of();
        }
    }

    private IntakeStructuredData toStructuredData(IntakeRecordEntity entity) {
        return toStructuredData(entity, List.of());
    }

    private IntakeStructuredData toStructuredData(IntakeRecordEntity entity, List<IntakeStructuredFieldEntity> fieldEntities) {
        IntakeStructuredData legacyPayload = tryReadStructuredData(entity.getStructuredDataJson());
        if (!hasStructuredFormalFields(entity)) {
            if (legacyPayload != null) {
                return legacyPayload;
            }
            return normalizeStructuredData(intakeStructuredDataExtractor.extract(entity.getRawContent()));
        }
        return new IntakeStructuredData(
                legacyPayload == null ? null : legacyPayload.category(),
                firstNonBlank(entity.getApprovalTitle(), legacyPayload == null ? null : legacyPayload.approvalTitle()),
                firstNonBlank(entity.getProposerName(), legacyPayload == null ? null : legacyPayload.proposerName()),
                firstNonBlank(entity.getDevelopmentOwnerUserName(), legacyPayload == null ? null : legacyPayload.developmentOwnerUserName()),
                firstNonBlank(entity.getApprovalCode(), legacyPayload == null ? null : legacyPayload.approvalCode()),
                firstNonBlank(formatDateTime(entity.getSubmittedAt()), legacyPayload == null ? null : legacyPayload.submittedTime()),
                firstNonBlank(entity.getRequirementType(), legacyPayload == null ? null : legacyPayload.requirementType()),
                firstNonBlank(entity.getDevelopmentBranchName(), legacyPayload == null ? null : legacyPayload.developmentBranchName()),
                firstNonBlank(entity.getZentaoUrl(), legacyPayload == null ? null : legacyPayload.zentaoUrl()),
                firstNonBlank(legacyPayload == null ? null : legacyPayload.requirementName(), entity.getRequirementName()),
                firstNonBlank(legacyPayload == null ? null : legacyPayload.requirementSummary(), entity.getRequirementSummary()),
                firstNonBlank(entity.getDepartment(), legacyPayload == null ? null : legacyPayload.department()),
                firstNonBlank(entity.getBusinessLine(), legacyPayload == null ? null : legacyPayload.businessLine()),
                firstNonBlank(entity.getBusinessLineCode(), legacyPayload == null ? null : legacyPayload.businessLineCode()),
                firstNonBlank(entity.getRemark(), legacyPayload == null ? null : legacyPayload.remark()),
                firstNonBlank(formatDate(entity.getPlannedDueDate()), legacyPayload == null ? null : legacyPayload.plannedDueDate()),
                firstNonBlank(formatDate(entity.getPlannedDevelopmentStartDate()), legacyPayload == null ? null : legacyPayload.plannedDevelopmentStartDate()),
                firstNonBlank(formatDate(entity.getPlannedTestingStartDate()), legacyPayload == null ? null : legacyPayload.plannedTestingStartDate()),
                firstNonBlank(formatDate(entity.getPlannedReleaseDate()), legacyPayload == null ? null : legacyPayload.plannedReleaseDate()),
                firstNonBlank(formatDate(entity.getDevelopmentStartedDate()), legacyPayload == null ? null : legacyPayload.developmentStartedDate()),
                firstNonBlank(entity.getActualEffort(), legacyPayload == null ? null : legacyPayload.actualEffort()),
                firstNonBlank(formatDate(entity.getTestingStartedDate()), legacyPayload == null ? null : legacyPayload.testingStartedDate()),
                firstNonBlank(formatDate(entity.getActualCompletedDate()), legacyPayload == null ? null : legacyPayload.actualCompletedTime()),
                firstNonBlank(formatDate(entity.getScheduledAcceptanceDate()), legacyPayload == null ? null : legacyPayload.scheduledAcceptanceDate()),
                firstNonBlank(entity.getActualTestingEffort(), legacyPayload == null ? null : legacyPayload.actualTestingEffort()),
                firstNonBlank(formatDate(entity.getActualTestingCompletedDate()), legacyPayload == null ? null : legacyPayload.actualTestingCompletedDate()),
                firstNonBlank(formatDate(entity.getAcceptanceDate()), legacyPayload == null ? null : legacyPayload.acceptanceTime()),
                firstNonBlank(formatDate(entity.getReleasedDate()), legacyPayload == null ? null : legacyPayload.releasedTime()),
                firstNonBlank(formatDate(entity.getClosedDate()), legacyPayload == null ? null : legacyPayload.closedTime()),
                firstNonBlank(entity.getCloseReason(), legacyPayload == null ? null : legacyPayload.closeReason()),
                firstNonBlank(entity.getProjectHint(), legacyPayload == null ? null : legacyPayload.projectHint()),
                mergeStructuredFields(fieldEntities, legacyPayload),
                legacyPayload == null || legacyPayload.attachmentSummaries() == null ? List.of() : legacyPayload.attachmentSummaries(),
                legacyPayload == null ? null : legacyPayload.sqlDraft()
        );
    }

    private boolean hasStructuredFormalFields(IntakeRecordEntity entity) {
        return trimToNull(entity.getApprovalCode()) != null
                || trimToNull(entity.getApprovalTitle()) != null
                || trimToNull(entity.getProposerName()) != null
                || entity.getSubmittedAt() != null
                || trimToNull(entity.getRequirementType()) != null
                || trimToNull(entity.getRequirementName()) != null
                || trimToNull(entity.getRequirementSummary()) != null
                || trimToNull(entity.getDepartment()) != null
                || trimToNull(entity.getBusinessLine()) != null
                || trimToNull(entity.getBusinessLineCode()) != null
                || trimToNull(entity.getProjectHint()) != null
                || trimToNull(entity.getDevelopmentBranchName()) != null
                || trimToNull(entity.getZentaoUrl()) != null
                || trimToNull(entity.getRemark()) != null
                || entity.getPlannedDueDate() != null
                || entity.getPlannedDevelopmentStartDate() != null
                || entity.getPlannedTestingStartDate() != null
                || entity.getPlannedReleaseDate() != null
                || entity.getDevelopmentStartedDate() != null
                || entity.getTestingStartedDate() != null
                || entity.getActualCompletedDate() != null
                || entity.getScheduledAcceptanceDate() != null
                || entity.getActualTestingCompletedDate() != null
                || entity.getAcceptanceDate() != null
                || entity.getReleasedDate() != null
                || entity.getClosedDate() != null
                || trimToNull(entity.getCloseReason()) != null
                || trimToNull(entity.getEstimatedEffort()) != null
                || trimToNull(entity.getActualEffort()) != null
                || trimToNull(entity.getActualTestingEffort()) != null;
    }

    private IntakeStructuredData toSqlDraftPayload(IntakeSqlDraft sqlDraft) {
        return new IntakeStructuredData(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(),
                List.of(),
                sqlDraft
        );
    }

    private List<IntakeStructuredField> toStructuredFields(List<IntakeStructuredFieldEntity> entities) {
        if (entities == null || entities.isEmpty()) {
            return List.of();
        }
        return entities.stream()
                .map(entity -> new IntakeStructuredField(entity.getFieldLabel(), entity.getFieldValue()))
                .toList();
    }

    private List<IntakeStructuredField> mergeStructuredFields(List<IntakeStructuredFieldEntity> entities,
                                                              IntakeStructuredData legacyPayload) {
        List<IntakeStructuredField> formalFields = toStructuredFields(entities);
        List<IntakeStructuredField> legacyFields = legacyPayload == null || legacyPayload.fields() == null
                ? List.of()
                : legacyPayload.fields();
        if (!legacyFields.isEmpty()) {
            return legacyFields;
        }
        return formalFields;
    }

    private String formatDate(LocalDate value) {
        return value == null ? null : value.toString().replace('-', '/');
    }

    private String formatDateTime(LocalDateTime value) {
        return value == null ? null : value.format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"));
    }

    private IntakeTodoResponse toTodoResponse(IntakeTodoEntity entity, Map<Long, List<AttachmentResponse>> screenshots) {
        return new IntakeTodoResponse(
                entity.getId(),
                entity.getIntakeId(),
                entity.getTitle(),
                entity.getContent(),
                entity.getTodoStatus(),
                entity.getAssigneeUserName(),
                entity.getPlannedAt(),
                entity.getCompletedAt(),
                entity.getProcessResult(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                screenshots.getOrDefault(entity.getId(), List.of())
        );
    }

    private IntakeSummaryResponse toSummaryResponse(IntakeRecordEntity entity) {
        return toSummaryResponse(entity, false);
    }

    private IntakeSummaryResponse toSummaryResponse(IntakeRecordEntity entity, boolean formalQueryFields) {
        return toSummaryResponse(entity, formalQueryFields, null);
    }

    private IntakeSummaryResponse toSummaryResponse(IntakeRecordEntity entity,
                                                    boolean formalQueryFields,
                                                    IntakeStageActions stageActions) {
        // 列表与搜索的查询字段直接展示主表值，避免 JSON 回退值与 SQL 筛选口径不一致。
        IntakeStructuredData structuredData = toStructuredData(entity);
        Map<String, String> estimates = IntakeProcessInfoSupport.estimates(entity, objectMapper);
        String totalEstimatedEffort = estimates.get("totalEstimatedEffort");
        String developmentEstimatedEffort = estimates.get("developmentEstimatedEffort");
        String testingEstimatedEffort = estimates.get("testingEstimatedEffort");
        String testingStartedDate = structuredData == null ? null : structuredData.testingStartedDate();
        return new IntakeSummaryResponse(
                entity.getId(),
                entity.getSourceType(),
                entity.getSourceChannel(),
                entity.getSenderName(),
                entity.getDevelopmentOwnerUserName(),
                entity.getReceivedAt(),
                formalQueryFields ? entity.getDemandStatus() : IntakeDemandStatusRules.resolve(entity, structuredData),
                formalQueryFields ? entity.getProposerName() : structuredData == null ? null : structuredData.proposerName(),
                formalQueryFields ? entity.getApprovalCode() : structuredData == null ? null : structuredData.approvalCode(),
                structuredData == null ? null : structuredData.submittedTime(),
                formalQueryFields ? entity.getRequirementType() : structuredData == null ? null : structuredData.requirementType(),
                entity.getPriority(),
                structuredData == null ? null : structuredData.developmentBranchName(),
                structuredData == null ? null : structuredData.zentaoUrl(),
                structuredData == null ? null : structuredData.department(),
                formalQueryFields ? entity.getRequirementName() : structuredData == null ? null : structuredData.requirementName(),
                formalQueryFields ? entity.getRequirementSummary() : structuredData == null ? null : structuredData.requirementSummary(),
                formalQueryFields ? entity.getBusinessLine() : structuredData == null ? null : structuredData.businessLine(),
                formalQueryFields ? entity.getBusinessLineCode() : structuredData == null ? null : structuredData.businessLineCode(),
                formalQueryFields ? entity.getRemark() : structuredData == null ? null : structuredData.remark(),
                totalEstimatedEffort,
                developmentEstimatedEffort,
                testingEstimatedEffort,
                structuredData == null ? null : structuredData.plannedDueDate(),
                structuredData == null ? null : structuredData.plannedDevelopmentStartDate(),
                structuredData == null ? null : structuredData.plannedTestingStartDate(),
                structuredData == null ? null : structuredData.plannedReleaseDate(),
                structuredData == null ? null : structuredData.developmentStartedDate(),
                structuredData == null ? null : structuredData.actualEffort(),
                testingStartedDate,
                structuredData == null ? null : structuredData.actualCompletedTime(),
                structuredData == null ? null : structuredData.scheduledAcceptanceDate(),
                structuredData == null ? null : structuredData.actualTestingEffort(),
                structuredData == null ? null : structuredData.actualTestingCompletedDate(),
                structuredData == null ? null : structuredData.acceptanceTime(),
                formalQueryFields ? formatDate(entity.getReleasedDate()) : structuredData == null ? null : structuredData.releasedTime(),
                structuredData == null ? null : structuredData.projectHint(),
                summarizeInvolvedSystems(entity.getLatestDevelopmentDraftJson()),
                IntakeDemandStatusRules.resolveEnrichmentStatus(entity),
                entity.getIntakeStatus(),
                entity.getAiAgentId(),
                entity.getConvertedWorkItemId(),
                entity.getActiveTodoCount() == null ? 0L : entity.getActiveTodoCount(),
                entity.getApplicantUserName(),
                entity.getTestOwnerUserName(),
                stageActions,
                entity.getAnalysisPhase(),
                Boolean.TRUE.equals(entity.getAiDevelopmentAnalysisEnabled())
        );
    }

    private List<String> summarizeInvolvedSystems(String draftJson) {
        DevelopmentAnalysisDraft draft = readDevelopmentAnalysisDraft(draftJson);
        return summarizeInvolvedSystems(draft);
    }

    private List<String> summarizeInvolvedSystems(DevelopmentAnalysisDraft draft) {
        if (draft == null || draft.workItems() == null || draft.workItems().isEmpty()) {
            return List.of();
        }
        List<String> systems = new ArrayList<>();
        for (DevelopmentWorkItemDraft item : draft.workItems()) {
            if (item == null || item.systemTags() == null) {
                continue;
            }
            for (String tag : item.systemTags()) {
                String normalized = trimToNull(tag);
                if (normalized != null && !systems.contains(normalized)) {
                    systems.add(normalized);
                }
            }
        }
        return systems;
    }

    private DevelopmentAnalysisDraft readDevelopmentAnalysisDraft(String draftJson) {
        if (draftJson == null || draftJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(draftJson, DevelopmentAnalysisDraft.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("研发拆解草稿解析失败", ex);
        }
    }

    private IntakeStructuredData tryReadStructuredData(String structuredDataJson) {
        try {
            return readStructuredData(structuredDataJson);
        } catch (IllegalStateException ex) {
            return null;
        }
    }

    private boolean hasAnyContent(IntakeUploadRequest request,
                                  List<MultipartFile> screenshots,
                                  List<MultipartFile> attachments) {
        return trimToNull(request.getRawContent()) != null
                || hasAnyFile(screenshots)
                || hasAnyFile(attachments);
    }

    private boolean hasAnyFile(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            return false;
        }
        for (MultipartFile file : files) {
            if (file != null && !file.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private String buildUploadRawContent(String rawContent,
                                         String businessLine,
                                         String businessLineCode,
                                         List<MultipartFile> screenshots,
                                         List<MultipartFile> attachments) {
        StringBuilder builder = new StringBuilder();
        String normalizedBusinessLine = trimToNull(businessLine);
        if (normalizedBusinessLine != null) {
            builder.append("业务线：").append(normalizedBusinessLine);
        }
        String normalizedBusinessLineCode = trimToNull(businessLineCode);
        if (normalizedBusinessLineCode != null) {
            if (!builder.isEmpty()) {
                builder.append("\n");
            }
            builder.append("业务线编码：").append(normalizedBusinessLineCode);
        }
        String content = trimToNull(rawContent);
        if (content != null) {
            if (!builder.isEmpty()) {
                builder.append("\n");
            }
            builder.append(content.trim());
        }
        // 将文件名拼入原始文本，保证即使异步增强尚未完成，也能在待整理详情中看到上传上下文。
        appendFileSection(builder, "需求截图", screenshots);
        appendFileSection(builder, "需求附件", attachments);
        return builder.toString().trim();
    }

    private void appendFileSection(StringBuilder builder, String title, List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            return;
        }
        // 这里只记录文件名摘要，不直接处理二进制内容；真正的正文抽取和截图识别在异步 enrichment 中完成。
        List<String> fileNames = files.stream()
                .filter(file -> file != null && !file.isEmpty())
                .map(MultipartFile::getOriginalFilename)
                .filter(this::hasText)
                .map(String::trim)
                .toList();
        if (fileNames.isEmpty()) {
            return;
        }
        if (!builder.isEmpty()) {
            builder.append("\n\n");
        }
        builder.append(title).append("：\n");
        for (String fileName : fileNames) {
            builder.append("- ").append(fileName).append('\n');
        }
    }

    private List<String> uploadedMaterialNames(List<MultipartFile> screenshots, List<MultipartFile> attachments) {
        List<String> names = new ArrayList<>();
        appendUploadedMaterialNames(names, "需求截图", screenshots);
        appendUploadedMaterialNames(names, "需求附件", attachments);
        return names;
    }

    private void appendUploadedMaterialNames(List<String> names, String category, List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            return;
        }
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                continue;
            }
            String fileName = trimToNull(file.getOriginalFilename());
            if (fileName != null) {
                names.add(category + "：" + fileName);
            }
        }
    }

    private IntakeStructuredData removeAttachmentSummary(IntakeStructuredData structuredData, String fileName) {
        if (structuredData == null || structuredData.attachmentSummaries() == null || structuredData.attachmentSummaries().isEmpty()) {
            return structuredData;
        }
        List<cn.aslight.workhub.model.intake.IntakeAttachmentSummary> summaries = structuredData.attachmentSummaries().stream()
                .filter(summary -> !java.util.Objects.equals(summary.fileName(), fileName))
                .toList();
        if (summaries.size() == structuredData.attachmentSummaries().size()) {
            return structuredData;
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                structuredData.proposerName(),
                structuredData.developmentOwnerUserName(),
                structuredData.approvalCode(),
                structuredData.submittedTime(),
                structuredData.requirementType(),
                structuredData.developmentBranchName(),
                structuredData.zentaoUrl(),
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                structuredData.businessLine(),
                structuredData.businessLineCode(),
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                structuredData.projectHint(),
                structuredData.fields(),
                summaries,
                structuredData.sqlDraft()
        );
    }

    private IntakeStructuredData withBusinessLine(IntakeStructuredData structuredData, String businessLine) {
        return withBusinessLine(structuredData, businessLine, null);
    }

    private IntakeStructuredData withBusinessLine(IntakeStructuredData structuredData,
                                                  String businessLine,
                                                  String businessLineCode) {
        if (structuredData == null) {
            return new IntakeStructuredData(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    businessLine,
                    businessLineCode,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    businessLine,
                    List.of(),
                    List.of(),
                    null
            );
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                structuredData.proposerName(),
                structuredData.developmentOwnerUserName(),
                structuredData.approvalCode(),
                structuredData.submittedTime(),
                structuredData.requirementType(),
                structuredData.developmentBranchName(),
                structuredData.zentaoUrl(),
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                businessLine,
                businessLineCode,
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                businessLine,
                structuredData.fields(),
                structuredData.attachmentSummaries(),
                structuredData.sqlDraft()
        );
    }

    private IntakeStructuredData withRequirementType(IntakeStructuredData structuredData, String requirementType) {
        if (structuredData == null) {
            return new IntakeStructuredData(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    requirementType,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null
            );
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                structuredData.proposerName(),
                structuredData.developmentOwnerUserName(),
                structuredData.approvalCode(),
                structuredData.submittedTime(),
                requirementType,
                structuredData.developmentBranchName(),
                structuredData.zentaoUrl(),
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                structuredData.businessLine(),
                structuredData.businessLineCode(),
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                structuredData.projectHint(),
                structuredData.fields(),
                structuredData.attachmentSummaries(),
                structuredData.sqlDraft()
        );
    }

    private BusinessLineEntity resolveEnabledBusinessLine(String businessLineCode,
                                                          String businessLine,
                                                          boolean required) {
        String normalizedCode = trimToNull(businessLineCode);
        String normalizedName = trimToNull(businessLine);
        if (normalizedCode == null && normalizedName == null) {
            if (required) {
                throw new IllegalArgumentException("业务线不能为空");
            }
            return null;
        }
        if (businessLineMapper == null) {
            BusinessLineEntity fallback = new BusinessLineEntity();
            fallback.setBusinessLineCode(normalizedCode);
            fallback.setBusinessLineName(normalizedName);
            fallback.setEnabled(true);
            return fallback;
        }
        BusinessLineEntity entity = null;
        if (normalizedCode != null) {
            entity = businessLineMapper.findByCode(normalizedCode);
        }
        if (entity == null && normalizedName != null) {
            entity = businessLineMapper.findByName(normalizedName);
        }
        String label = normalizedCode == null ? normalizedName : normalizedCode;
        if (entity == null || !Boolean.TRUE.equals(entity.getEnabled())) {
            throw new IllegalArgumentException("业务线不存在或未启用：" + label);
        }
        return entity;
    }

    /** 改线记录：业务线写「名称（编码）」，没有编码的旧数据只写名称。 */
    private String buildBusinessLineHistory(String previousBusinessLine,
                                            String previousBusinessLineCode,
                                            String businessLine,
                                            String businessLineCode,
                                            String previousProjectHint) {
        StringBuilder builder = new StringBuilder();
        String line = defaultHistoryValue(BusinessLineLabels.of(businessLineCode, businessLine));
        builder.append("业务线：")
                .append(defaultHistoryValue(BusinessLineLabels.of(previousBusinessLineCode, previousBusinessLine)))
                .append(" -> ")
                .append(line);
        if (!java.util.Objects.equals(previousProjectHint, businessLine)) {
            builder.append("\n项目提示：")
                    .append(defaultHistoryValue(previousProjectHint))
                    .append(" -> ")
                    .append(line);
        }
        return builder.toString();
    }

    private String buildRequirementTypeHistory(String previousRequirementType,
                                               String requirementType,
                                               String previousDevelopmentBranchName,
                                               String nextDevelopmentBranchName) {
        StringBuilder builder = new StringBuilder();
        builder.append("需求类型：")
                .append(defaultHistoryValue(previousRequirementType))
                .append(" -> ")
                .append(defaultHistoryValue(requirementType));
        if (!java.util.Objects.equals(previousDevelopmentBranchName, nextDevelopmentBranchName)) {
            builder.append("\n研发分支名：")
                    .append(defaultHistoryValue(previousDevelopmentBranchName))
                    .append(" -> ")
                    .append(defaultHistoryValue(nextDevelopmentBranchName));
        }
        return builder.toString();
    }

    private IntakeAIDraft readDraft(String aiDraftJson) {
        if (aiDraftJson == null || aiDraftJson.isBlank()) {
            return null;
        }
        try {
            return EffortUnitNormalizer.normalizeDraft(objectMapper.readValue(aiDraftJson, IntakeAIDraft.class));
        } catch (JacksonException ex) {
            throw new IllegalStateException("AI 草稿解析失败", ex);
        }
    }

    private IntakeStructuredData readStructuredData(String structuredDataJson) {
        if (structuredDataJson == null || structuredDataJson.isBlank()) {
            return null;
        }
        try {
            return normalizeStructuredData(objectMapper.readValue(structuredDataJson, IntakeStructuredData.class));
        } catch (JacksonException ex) {
            throw new IllegalStateException("结构化需求解析失败", ex);
        }
    }

    private String writeDraftJson(IntakeAIDraft draft) {
        try {
            return objectMapper.writeValueAsString(EffortUnitNormalizer.normalizeDraft(draft));
        } catch (JacksonException ex) {
            throw new IllegalStateException("AI 草稿写入失败", ex);
        }
    }

    private String writeStructuredDataJson(IntakeStructuredData structuredData) {
        if (structuredData == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(normalizeStructuredData(structuredData));
        } catch (JacksonException ex) {
            throw new IllegalStateException("结构化需求写入失败", ex);
        }
    }

    private IntakeStructuredData normalizeStructuredData(IntakeStructuredData structuredData) {
        if (structuredData == null) {
            return null;
        }
        IntakeStructuredData effortNormalized = EffortUnitNormalizer.normalizeStructuredData(structuredData);
        structuredData = effortNormalized;
        BusinessLineEntity configuredBusinessLine = findConfiguredBusinessLine(
                structuredData.businessLineCode(),
                structuredData.businessLine()
        );
        String businessLine = configuredBusinessLine == null
                ? structuredData.businessLine()
                : configuredBusinessLine.getBusinessLineName();
        String businessLineCode = configuredBusinessLine == null
                ? structuredData.businessLineCode()
                : configuredBusinessLine.getBusinessLineCode();
        String requirementType = normalizeRequirementType(structuredData.requirementType());
        String proposerName = normalizeProposerName(structuredData.proposerName(), structuredData.approvalTitle());
        String developmentBranchName = normalizeDevelopmentBranchName(
                structuredData.developmentBranchName(),
                requirementType,
                structuredData.approvalCode(),
                structuredData.submittedTime(),
                structuredData.requirementName(),
                structuredData.requirementSummary()
        );
        String zentaoUrl = trimToNull(structuredData.zentaoUrl());
        if (java.util.Objects.equals(requirementType, structuredData.requirementType())
                && java.util.Objects.equals(proposerName, structuredData.proposerName())
                && structuredData.developmentOwnerUserName() == null
                && java.util.Objects.equals(developmentBranchName, structuredData.developmentBranchName())
                && java.util.Objects.equals(zentaoUrl, structuredData.zentaoUrl())
                && java.util.Objects.equals(businessLine, structuredData.businessLine())
                && java.util.Objects.equals(businessLineCode, structuredData.businessLineCode())) {
            return structuredData;
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                proposerName,
                null,
                structuredData.approvalCode(),
                structuredData.submittedTime(),
                requirementType,
                developmentBranchName,
                zentaoUrl,
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                businessLine,
                businessLineCode,
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                structuredData.projectHint(),
                structuredData.fields(),
                structuredData.attachmentSummaries(),
                structuredData.sqlDraft()
        );
    }

    private BusinessLineEntity findConfiguredBusinessLine(String businessLineCode, String businessLine) {
        String normalizedCode = trimToNull(businessLineCode);
        String normalizedName = trimToNull(businessLine);
        if (businessLineMapper == null) {
            if (normalizedCode == null && normalizedName == null) {
                return null;
            }
            BusinessLineEntity fallback = new BusinessLineEntity();
            fallback.setBusinessLineCode(normalizedCode);
            fallback.setBusinessLineName(normalizedName);
            fallback.setEnabled(true);
            return fallback;
        }
        BusinessLineEntity entity = normalizedCode == null ? null : businessLineMapper.findByCode(normalizedCode);
        if (entity == null && normalizedName != null) {
            entity = businessLineMapper.findByName(normalizedName);
        }
        return entity != null && Boolean.TRUE.equals(entity.getEnabled()) ? entity : null;
    }

    private String normalizeProposerName(String proposerName, String approvalTitle) {
        String normalized = trimToNull(proposerName);
        if (normalized != null) {
            return normalized;
        }
        String title = trimToNull(approvalTitle);
        if (title == null) {
            return null;
        }
        int separator = title.indexOf('的');
        if (separator <= 0) {
            return null;
        }
        return trimToNull(title.substring(0, separator));
    }

    private String normalizeRequirementType(String requirementType) {
        String normalized = trimToNull(requirementType);
        if (normalized == null) {
            return null;
        }
        if ("研发".equals(normalized)) {
            return "研发需求";
        }
        return normalized;
    }

    private String normalizeDevelopmentBranchName(String developmentBranchName,
                                                  String requirementType,
                                                  String approvalCode,
                                                  String submittedTime,
                                                  String requirementName,
                                                  String requirementSummary) {
        return DevelopmentBranchNameGenerator.normalize(
                developmentBranchName,
                requirementType,
                approvalCode,
                submittedTime,
                requirementName,
                requirementSummary
        );
    }

    private String buildEnglishBranchSubject(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : BRANCH_SUBJECT_TRANSLATIONS) {
            if (normalized.contains(entry.getKey())) {
                return firstBranchWords(toBranchWords(entry.getValue()), 3);
            }
        }
        return null;
    }

    private String buildEnglishBranchSummary(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        LinkedHashSet<String> words = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : BRANCH_KEYWORD_TRANSLATIONS) {
            if (normalized.contains(entry.getKey())) {
                appendBranchWords(words, entry.getValue());
                if (words.size() >= 3) {
                    return firstBranchWords(words, 3);
                }
            }
        }
        String asciiToken = sanitizeAsciiBranchToken(normalized);
        if (asciiToken != null) {
            for (String word : asciiToken.split("_")) {
                appendBranchWords(words, word);
                if (words.size() >= 3) {
                    return firstBranchWords(words, 3);
                }
            }
        }
        if (words.isEmpty()) {
            return null;
        }
        return firstBranchWords(words, 3);
    }

    private void appendBranchWords(LinkedHashSet<String> words, String token) {
        String normalized = trimToNull(token);
        if (normalized == null) {
            return;
        }
        for (String word : normalized.split("_")) {
            String safeWord = sanitizeAsciiBranchToken(word);
            if (safeWord != null) {
                words.add(safeWord);
            }
        }
    }

    private LinkedHashSet<String> toBranchWords(String token) {
        LinkedHashSet<String> words = new LinkedHashSet<>();
        appendBranchWords(words, token);
        return words;
    }

    private String firstBranchWords(LinkedHashSet<String> words, int limit) {
        return words.stream().limit(limit).collect(java.util.stream.Collectors.joining("_"));
    }

    private String resolveBranchDateToken(String submittedTime, String approvalCode) {
        String fromSubmittedTime = formatBranchDate(trimToNull(submittedTime));
        if (fromSubmittedTime != null) {
            return fromSubmittedTime;
        }
        String fromApprovalCode = firstRegexGroup(trimToNull(approvalCode), "(20\\d{6})");
        return fromApprovalCode == null ? null : fromApprovalCode;
    }

    private String formatBranchDate(String value) {
        if (value == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(\\d{4})\\D*(\\d{1,2})\\D*(\\d{1,2})")
                .matcher(value);
        if (!matcher.find()) {
            return null;
        }
        return matcher.group(1) + padDatePart(matcher.group(2)) + padDatePart(matcher.group(3));
    }

    private String firstRegexGroup(String value, String regex) {
        if (value == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(regex).matcher(value);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String padDatePart(String value) {
        return value.length() == 1 ? "0" + value : value;
    }

    private String sanitizeBranchToken(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        String sanitized = normalized.toLowerCase(Locale.ROOT).replaceAll("[^\\p{IsHan}\\p{IsAlphabetic}\\p{IsDigit}]+", "-");
        sanitized = sanitized.replaceAll("^-+", "").replaceAll("-+$", "");
        return sanitized.isEmpty() ? null : sanitized;
    }

    private String sanitizeAsciiBranchToken(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        String sanitized = normalized.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        sanitized = sanitized.replaceAll("^_+", "").replaceAll("_+$", "");
        return sanitized.isEmpty() ? null : sanitized;
    }

    private IntakeStructuredData applyStageAction(IntakeStructuredData currentStructuredData,
                                                  IntakeStageActionRequest request,
                                                  String action) {
        IntakeStructuredData baseline = currentStructuredData == null
                ? intakeStructuredDataExtractor.extract("")
                : currentStructuredData;
        if (baseline == null) {
            baseline = new IntakeStructuredData(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    List.of(),
                    List.of(),
                    null
            );
        }
        String plannedDueDate = baseline.plannedDueDate();
        String plannedDevelopmentStartDate = baseline.plannedDevelopmentStartDate();
        String plannedTestingStartDate = baseline.plannedTestingStartDate();
        String plannedReleaseDate = baseline.plannedReleaseDate();
        String developmentStartedDate = baseline.developmentStartedDate();
        String actualEffort = baseline.actualEffort();
        String testingStartedDate = baseline.testingStartedDate();
        String actualCompletedTime = baseline.actualCompletedTime();
        String scheduledAcceptanceDate = baseline.scheduledAcceptanceDate();
        String actualTestingEffort = baseline.actualTestingEffort();
        String actualTestingCompletedDate = baseline.actualTestingCompletedDate();
        String acceptanceTime = baseline.acceptanceTime();
        String releasedTime = baseline.releasedTime();
        String closedTime = baseline.closedTime();
        String closeReason = baseline.closeReason();

        switch (action) {
            case IntakeDemandStatusRules.ACTION_START_CLARIFICATION,
                    IntakeDemandStatusRules.ACTION_CONFIRM_RECORDED,
                    IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION -> {
            }
            case IntakeDemandStatusRules.ACTION_START_PROCESSING -> {
                if (isOperationsRequirement(baseline.requirementType())) {
                    developmentStartedDate = resolveActionDate(request.getOccurredAt());
                }
            }
            case IntakeDemandStatusRules.ACTION_CONFIRM_SCHEDULING -> {
                plannedDevelopmentStartDate = normalizeBusinessDate(request.getPlannedDevelopmentStartDate(), "预估开发日期");
                plannedTestingStartDate = normalizeBusinessDate(request.getPlannedTestingStartDate(), "预估提测日期");
                plannedReleaseDate = normalizeBusinessDate(request.getPlannedReleaseDate(), "预估上线日期");
                validateOrderedBusinessDate(plannedDevelopmentStartDate, plannedTestingStartDate, "预估提测日期不能早于预估开发日期");
                validateOrderedBusinessDate(plannedTestingStartDate, plannedReleaseDate, "预估上线日期不能早于预估提测日期");
            }
            case IntakeDemandStatusRules.ACTION_COMPLETE_EVALUATION ->
                    throw new IllegalArgumentException("待评估需求必须通过研发任务评估确认推进到待排期");
            case IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN ->
                    developmentStartedDate = resolveActionDate(request.getOccurredAt());
            case IntakeDemandStatusRules.ACTION_SUBMIT_TESTING -> {
                actualEffort = requireEffortValue(request.getActualEffort(), "实际开发工时不能为空");
                actualCompletedTime = requireBusinessDate(request.getActualCompletedTime(), "实际开发完成日期不能为空", "实际开发完成日期");
                testingStartedDate = requireBusinessDate(request.getOccurredAt(), "实际提测日期不能为空", "实际提测日期");
            }
            case IntakeDemandStatusRules.ACTION_SUBMIT_ACCEPTANCE -> {
                actualEffort = normalizeEffortValue(request.getActualEffort());
                actualCompletedTime = firstNonBlank(request.getActualCompletedTime(), resolveActionDate(request.getOccurredAt()));
                if (isOperationsRequirement(baseline.requirementType())) {
                    releasedTime = actualCompletedTime;
                }
            }
            case IntakeDemandStatusRules.ACTION_PASS_TESTING -> {
                if (trimToNull(request.getActualEffort()) != null) {
                    actualEffort = requireEffortValue(request.getActualEffort(), "实际开发工时不能为空");
                }
                scheduledAcceptanceDate = requireBusinessDate(request.getScheduledAcceptanceDate(), "预约验收日期不能为空", "预约验收日期");
                actualTestingEffort = requireEffortValue(request.getActualTestingEffort(), "实际测试工时不能为空");
                actualTestingCompletedDate = requireBusinessDate(request.getActualTestingCompletedDate(), "实际测试完成日期不能为空", "实际测试完成日期");
            }
            case IntakeDemandStatusRules.ACTION_CONFIRM_RELEASE ->
                    releasedTime = requireBusinessDate(request.getOccurredAt(), "上线日期不能为空", "上线日期");
            case IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE ->
                    acceptanceTime = requireBusinessDate(request.getAcceptanceTime(), "实际验收日期不能为空", "实际验收日期");
            case IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT -> {
                closeReason = requireValue(request.getCloseReason(), "关闭原因不能为空");
                closedTime = resolveActionDate(request.getOccurredAt());
            }
            default -> throw new IllegalArgumentException("不支持的阶段动作");
        }

        return new IntakeStructuredData(
                baseline.category(),
                baseline.approvalTitle(),
                baseline.proposerName(),
                baseline.developmentOwnerUserName(),
                baseline.approvalCode(),
                baseline.submittedTime(),
                baseline.requirementType(),
                baseline.developmentBranchName(),
                baseline.zentaoUrl(),
                baseline.requirementName(),
                baseline.requirementSummary(),
                baseline.department(),
                baseline.businessLine(),
                baseline.businessLineCode(),
                baseline.remark(),
                plannedDueDate,
                plannedDevelopmentStartDate,
                plannedTestingStartDate,
                plannedReleaseDate,
                developmentStartedDate,
                actualEffort,
                testingStartedDate,
                actualCompletedTime,
                scheduledAcceptanceDate,
                actualTestingEffort,
                actualTestingCompletedDate,
                acceptanceTime,
                releasedTime,
                closedTime,
                closeReason,
                baseline.projectHint(),
                baseline.fields() == null ? List.of() : baseline.fields(),
                baseline.attachmentSummaries() == null ? List.of() : baseline.attachmentSummaries(),
                baseline.sqlDraft()
        );
    }

    private IntakeStructuredData mergeZentaoLink(IntakeStructuredData currentStructuredData,
                                                 IntakeZentaoLinkRequest request) {
        IntakeStructuredData baseline = normalizeStructuredData(currentStructuredData);
        if (baseline == null) {
            throw new IllegalArgumentException("当前需求尚未生成结构化信息，不能关联禅道地址");
        }
        return new IntakeStructuredData(
                baseline.category(),
                baseline.approvalTitle(),
                baseline.proposerName(),
                baseline.developmentOwnerUserName(),
                baseline.approvalCode(),
                baseline.submittedTime(),
                baseline.requirementType(),
                baseline.developmentBranchName(),
                trimToNull(request.getZentaoUrl()),
                baseline.requirementName(),
                baseline.requirementSummary(),
                baseline.department(),
                baseline.businessLine(),
                baseline.businessLineCode(),
                baseline.remark(),
                baseline.plannedDueDate(),
                baseline.plannedDevelopmentStartDate(),
                baseline.plannedTestingStartDate(),
                baseline.plannedReleaseDate(),
                baseline.developmentStartedDate(),
                baseline.actualEffort(),
                baseline.testingStartedDate(),
                baseline.actualCompletedTime(),
                baseline.scheduledAcceptanceDate(),
                baseline.actualTestingEffort(),
                baseline.actualTestingCompletedDate(),
                baseline.acceptanceTime(),
                baseline.releasedTime(),
                baseline.closedTime(),
                baseline.closeReason(),
                baseline.projectHint(),
                baseline.fields() == null ? List.of() : baseline.fields(),
                baseline.attachmentSummaries() == null ? List.of() : baseline.attachmentSummaries(),
                baseline.sqlDraft()
        );
    }

    private IntakeStructuredData mergeDevelopmentBranch(IntakeStructuredData currentStructuredData,
                                                        IntakeDevelopmentBranchRequest request) {
        IntakeStructuredData baseline = normalizeStructuredData(currentStructuredData);
        if (baseline == null) {
            throw new IllegalArgumentException("当前需求尚未生成结构化信息，不能更新研发分支");
        }
        String normalizedBranchName = normalizeDevelopmentBranchName(
                request.getDevelopmentBranchName(),
                baseline.requirementType(),
                baseline.approvalCode(),
                baseline.submittedTime(),
                baseline.requirementName(),
                baseline.requirementSummary()
        );
        return new IntakeStructuredData(
                baseline.category(),
                baseline.approvalTitle(),
                baseline.proposerName(),
                baseline.developmentOwnerUserName(),
                baseline.approvalCode(),
                baseline.submittedTime(),
                baseline.requirementType(),
                normalizedBranchName,
                baseline.zentaoUrl(),
                baseline.requirementName(),
                baseline.requirementSummary(),
                baseline.department(),
                baseline.businessLine(),
                baseline.businessLineCode(),
                baseline.remark(),
                baseline.plannedDueDate(),
                baseline.plannedDevelopmentStartDate(),
                baseline.plannedTestingStartDate(),
                baseline.plannedReleaseDate(),
                baseline.developmentStartedDate(),
                baseline.actualEffort(),
                baseline.testingStartedDate(),
                baseline.actualCompletedTime(),
                baseline.scheduledAcceptanceDate(),
                baseline.actualTestingEffort(),
                baseline.actualTestingCompletedDate(),
                baseline.acceptanceTime(),
                baseline.releasedTime(),
                baseline.closedTime(),
                baseline.closeReason(),
                baseline.projectHint(),
                baseline.fields() == null ? List.of() : baseline.fields(),
                baseline.attachmentSummaries() == null ? List.of() : baseline.attachmentSummaries(),
                baseline.sqlDraft()
        );
    }

    private IntakeStructuredData withSqlDraft(IntakeStructuredData baseline, IntakeSqlDraft sqlDraft) {
        IntakeStructuredData normalized = normalizeStructuredData(baseline);
        if (normalized == null) {
            throw new IllegalArgumentException("当前需求尚未生成结构化信息，不能生成 SQL 草稿");
        }
        return new IntakeStructuredData(
                normalized.category(),
                normalized.approvalTitle(),
                normalized.proposerName(),
                normalized.developmentOwnerUserName(),
                normalized.approvalCode(),
                normalized.submittedTime(),
                normalized.requirementType(),
                normalized.developmentBranchName(),
                normalized.zentaoUrl(),
                normalized.requirementName(),
                normalized.requirementSummary(),
                normalized.department(),
                normalized.businessLine(),
                normalized.businessLineCode(),
                normalized.remark(),
                normalized.plannedDueDate(),
                normalized.plannedDevelopmentStartDate(),
                normalized.plannedTestingStartDate(),
                normalized.plannedReleaseDate(),
                normalized.developmentStartedDate(),
                normalized.actualEffort(),
                normalized.testingStartedDate(),
                normalized.actualCompletedTime(),
                normalized.scheduledAcceptanceDate(),
                normalized.actualTestingEffort(),
                normalized.actualTestingCompletedDate(),
                normalized.acceptanceTime(),
                normalized.releasedTime(),
                normalized.closedTime(),
                normalized.closeReason(),
                normalized.projectHint(),
                normalized.fields() == null ? List.of() : normalized.fields(),
                normalized.attachmentSummaries() == null ? List.of() : normalized.attachmentSummaries(),
                sqlDraft
        );
    }

    private String resolveActionDate(String preferredDate) {
        return firstNonBlank(preferredDate, LocalDate.now().toString().replace('-', '/'));
    }

    private String requireBusinessDate(String value, String blankMessage, String fieldName) {
        String normalized = requireValue(value, blankMessage);
        LocalDate parsed = parseBusinessDate(normalized);
        if (parsed == null) {
            throw new IllegalArgumentException(fieldName + "格式不正确，请使用 yyyy/MM/dd");
        }
        return parsed.toString().replace('-', '/');
    }

    private String normalizeBusinessDate(String value, String fieldName) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        LocalDate parsed = parseBusinessDate(normalized);
        if (parsed == null) {
            throw new IllegalArgumentException(fieldName + "格式不正确，请使用 yyyy/MM/dd");
        }
        return parsed.toString().replace('-', '/');
    }

    private void validateOrderedBusinessDate(String earlier, String later, String message) {
        LocalDate earlierDate = parseBusinessDate(earlier);
        LocalDate laterDate = parseBusinessDate(later);
        if (earlierDate != null && laterDate != null && laterDate.isBefore(earlierDate)) {
            throw new IllegalArgumentException(message);
        }
    }

    private String requireValue(String value, String errorMessage) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException(errorMessage);
        }
        return normalized;
    }

    private String requireDemandPriority(String value) {
        String priority = requireValue(value, "优先级不能为空");
        if (!DEMAND_PRIORITY_SORT_ORDER.contains(priority)) {
            throw new IllegalArgumentException("优先级仅支持高、中、低");
        }
        return priority;
    }

    private String requireRequirementType(String value) {
        String requirementType = requireValue(value, "需求类型不能为空");
        if (!isDevelopmentRequirementType(requirementType) && !isOperationsRequirement(requirementType)) {
            throw new IllegalArgumentException("需求类型仅支持研发需求、数据提取/运维");
        }
        return requirementType;
    }

    private boolean isDevelopmentRequirementType(String requirementType) {
        return "研发需求".equals(trimToNull(requirementType));
    }

    private String requireEffortValue(String value, String errorMessage) {
        String normalized = EffortUnitNormalizer.normalizeEffort(requireValue(value, errorMessage));
        if (!isNormalizedEffort(normalized)) {
            throw new IllegalArgumentException(resolveEffortFormatMessage(errorMessage));
        }
        return normalized;
    }

    private String normalizeEffortValue(String value) {
        String rawValue = trimToNull(value);
        if (rawValue == null) {
            return null;
        }
        String normalized = EffortUnitNormalizer.normalizeEffort(rawValue);
        if (!isNormalizedEffort(normalized)) {
            throw new IllegalArgumentException("实际工时格式不正确，请输入如 8h 或 1d");
        }
        return normalized;
    }

    private boolean isNormalizedEffort(String value) {
        return value != null && java.util.regex.Pattern
                .compile("^([0-9]+(?:\\.[0-9]+)?)h$")
                .matcher(value)
                .matches();
    }

    private String resolveEffortFormatMessage(String blankMessage) {
        return blankMessage.startsWith("实际")
                ? "实际工时格式不正确，请输入如 8h 或 1d"
                : "预估工时格式不正确，请输入如 8h 或 1d";
    }

    private String buildStageActionHistory(IntakeStructuredData before,
                                           IntakeStructuredData after,
                                           String beforeDemandStatus,
                                           String afterDemandStatus,
                                           List<String> uploadedFileNames) {
        List<String> changes = new java.util.ArrayList<>();
        appendChange(changes, "需求状态", beforeDemandStatus, afterDemandStatus);
        appendChange(changes, "预估完成时间", before == null ? null : before.plannedDueDate(), after == null ? null : after.plannedDueDate());
        appendChange(changes, "预估开发日期", before == null ? null : before.plannedDevelopmentStartDate(), after == null ? null : after.plannedDevelopmentStartDate());
        appendChange(changes, "预估提测日期", before == null ? null : before.plannedTestingStartDate(), after == null ? null : after.plannedTestingStartDate());
        appendChange(changes, "预估上线日期", before == null ? null : before.plannedReleaseDate(), after == null ? null : after.plannedReleaseDate());
        appendChange(changes, "研发开始日期", before == null ? null : before.developmentStartedDate(), after == null ? null : after.developmentStartedDate());
        appendChange(changes, "实际开发工时", before == null ? null : before.actualEffort(), after == null ? null : after.actualEffort());
        appendChange(changes, "实际提测日期", before == null ? null : before.testingStartedDate(), after == null ? null : after.testingStartedDate());
        appendChange(changes, "实际开发完成日期", before == null ? null : before.actualCompletedTime(), after == null ? null : after.actualCompletedTime());
        appendChange(changes, "预约验收日期", before == null ? null : before.scheduledAcceptanceDate(), after == null ? null : after.scheduledAcceptanceDate());
        appendChange(changes, "实际测试工时", before == null ? null : before.actualTestingEffort(), after == null ? null : after.actualTestingEffort());
        appendChange(changes, "实际测试完成日期", before == null ? null : before.actualTestingCompletedDate(), after == null ? null : after.actualTestingCompletedDate());
        appendChange(changes, "实际验收日期", before == null ? null : before.acceptanceTime(), after == null ? null : after.acceptanceTime());
        appendChange(changes, "实际上线日期", before == null ? null : before.releasedTime(), after == null ? null : after.releasedTime());
        appendChange(changes, "关闭时间", before == null ? null : before.closedTime(), after == null ? null : after.closedTime());
        appendChange(changes, "关闭原因", before == null ? null : before.closeReason(), after == null ? null : after.closeReason());
        appendUploadedFiles(changes, uploadedFileNames);
        if (changes.isEmpty()) {
            return null;
        }
        return String.join("\n", changes);
    }

    private String buildPauseDemandHistory(String beforeDemandStatus,
                                           String pauseReason,
                                           LocalDate pauseDate) {
        List<String> changes = new java.util.ArrayList<>();
        appendChange(changes, "需求状态", beforeDemandStatus, IntakeDemandStatusRules.PAUSED);
        appendChange(changes, "暂停日期", null, pauseDate == null ? null : pauseDate.toString());
        appendChange(changes, "暂停原因", null, pauseReason);
        return String.join("\n", changes);
    }

    private String buildResumeDemandHistory(String previousDemandStatus) {
        List<String> changes = new java.util.ArrayList<>();
        appendChange(changes, "需求状态", IntakeDemandStatusRules.PAUSED, previousDemandStatus);
        changes.add("暂停前状态：" + defaultHistoryValue(previousDemandStatus));
        return String.join("\n", changes);
    }

    private boolean isOperationsRequirement(String requirementType) {
        return "数据提取/运维".equals(trimToNull(requirementType));
    }

    private boolean isDevelopmentRequirement(IntakeStructuredData structuredData) {
        return structuredData != null && "研发需求".equals(trimToNull(structuredData.requirementType()));
    }

    private void schedulePostStageAutomation(IntakeRecordEntity entity,
                                             String action,
                                             IntakeStructuredData nextStructuredData,
                                             IntakeStageActionRequest request,
                                             String operatorUserName) {
        if (!isDevelopmentRequirement(nextStructuredData)) {
            return;
        }
        Long intakeId = entity.getId();
        if (IntakeDemandStatusRules.ACTION_START_CLARIFICATION.equals(action)) {
            if (Boolean.TRUE.equals(request.getAiClarificationEnabled())) {
                runAfterCommit(intakeClarificationAnalysisService.prepareAfterStage(intakeId, operatorUserName));
            }
        } else if (IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION.equals(action)) {
            if (Boolean.TRUE.equals(entity.getAiDevelopmentAnalysisEnabled())) {
                runAfterCommit(intakeClarificationAnalysisService.prepareDevelopmentAfterStage(intakeId, operatorUserName));
            }
        } else if (IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN.equals(action)) {
            if (intakeAiDevelopmentService != null && !Boolean.FALSE.equals(request.getAiDevelopmentEnabled())) {
                runAfterCommit(() -> intakeAiDevelopmentService.triggerAfterDesignConfirmed(intakeId, operatorUserName));
            }
        }
    }

    private void runAfterCommit(Runnable runnable) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            runAutomationSafely(runnable);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                runAutomationSafely(runnable);
            }
        });
    }

    private void runAutomationSafely(Runnable runnable) {
        try {
            runnable.run();
        } catch (Exception ex) {
            log.warn("Post stage automation failed", ex);
        }
    }

    private String buildZentaoLinkHistory(IntakeStructuredData before, IntakeStructuredData after) {
        List<String> changes = new java.util.ArrayList<>();
        appendChange(changes, "禅道地址", before == null ? null : before.zentaoUrl(), after == null ? null : after.zentaoUrl());
        if (changes.isEmpty()) {
            return null;
        }
        return String.join("\n", changes);
    }

    private String buildDevelopmentBranchHistory(IntakeStructuredData before, IntakeStructuredData after) {
        List<String> changes = new java.util.ArrayList<>();
        appendChange(changes, "研发分支", before == null ? null : before.developmentBranchName(), after == null ? null : after.developmentBranchName());
        if (changes.isEmpty()) {
            return null;
        }
        return String.join("\n", changes);
    }

    private String buildSqlDraftHistory(IntakeSqlDraft sqlDraft) {
        if (sqlDraft == null) {
            return "SQL 草稿生成失败";
        }
        List<String> details = new java.util.ArrayList<>();
        details.add("SQL 方言：" + defaultHistoryValue(sqlDraft.dialect()));
        details.add("用途说明：" + defaultHistoryValue(sqlDraft.explanation()));
        details.add("待确认问题：" + (sqlDraft.questions() == null || sqlDraft.questions().isEmpty()
                ? "-"
                : String.join("；", sqlDraft.questions())));
        details.add("SQL 草稿：\n" + defaultHistoryValue(sqlDraft.sql()));
        return String.join("\n", details);
    }

    private String resolveStageActionSummary(String action) {
        return switch (action) {
            case IntakeDemandStatusRules.ACTION_START_CLARIFICATION -> "开始澄清";
            case IntakeDemandStatusRules.ACTION_CONFIRM_RECORDED -> "确认收录";
            case IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION -> "澄清完成";
            case IntakeDemandStatusRules.ACTION_START_PROCESSING -> "开始处理";
            case IntakeDemandStatusRules.ACTION_SUBMIT_ACCEPTANCE -> "提交验收";
            case IntakeDemandStatusRules.ACTION_COMPLETE_EVALUATION -> "评估完成";
            case IntakeDemandStatusRules.ACTION_CONFIRM_SCHEDULING -> "排期确认";
            case IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN -> "设计完成";
            case IntakeDemandStatusRules.ACTION_SUBMIT_TESTING -> "提交测试";
            case IntakeDemandStatusRules.ACTION_PASS_TESTING -> "测试通过";
            case IntakeDemandStatusRules.ACTION_CONFIRM_RELEASE -> "确认上线";
            case IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE -> "验收通过";
            case IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT -> "关闭需求";
            default -> "推进需求阶段";
        };
    }

    private void appendChange(List<String> changes, String label, String before, String after) {
        String beforeValue = defaultHistoryValue(before);
        String afterValue = defaultHistoryValue(after);
        if (!beforeValue.equals(afterValue)) {
            changes.add(label + "：" + beforeValue + " -> " + afterValue);
        }
    }

    private void appendUploadedFiles(List<String> changes, List<String> uploadedFileNames) {
        if (uploadedFileNames == null || uploadedFileNames.isEmpty()) {
            return;
        }
        changes.add("上传数据文件：" + String.join("、", uploadedFileNames));
    }

    private List<String> saveStageActionFiles(Long intakeId, String action, List<MultipartFile> dataFiles) {
        if (dataFiles == null || dataFiles.isEmpty()) {
            return List.of();
        }
        List<String> uploadedFileNames = new ArrayList<>();
        for (MultipartFile dataFile : dataFiles) {
            if (dataFile == null || dataFile.isEmpty()) {
                continue;
            }
            String fileName = trimToNull(dataFile.getOriginalFilename());
            if (fileName != null) {
                uploadedFileNames.add(fileName);
            }
        }
        if (!uploadedFileNames.isEmpty()) {
            attachmentService.saveIntakeDeliveryFiles(intakeId, dataFiles);
        }
        return uploadedFileNames;
    }

    private String defaultHistoryValue(String value) {
        String normalized = trimToNull(value);
        return normalized == null ? "-" : normalized;
    }

    private void recordHistory(Long intakeId,
                               String actionType,
                               String actionSummary,
                               String detailText,
                               String operatorUserName) {
        IntakeHistoryEntity entity = new IntakeHistoryEntity();
        entity.setIntakeId(intakeId);
        entity.setActionType(actionType);
        entity.setActionSummary(actionSummary);
        entity.setDetailText(detailText);
        entity.setOperatorUserName(trimToNull(operatorUserName) == null ? "system" : operatorUserName.trim());
        intakeHistoryMapper.insert(entity);
    }

    private IntakeHistoryResponse toHistoryResponse(IntakeHistoryEntity entity) {
        return new IntakeHistoryResponse(
                entity.getId(),
                entity.getActionType(),
                entity.getActionSummary(),
                entity.getDetailText(),
                entity.getOperatorUserName(),
                entity.getCreatedAt()
        );
    }

    private String defaultChannel(String channel, String fallback) {
        return trimToNull(channel) == null ? fallback : channel.trim();
    }

    private String firstNonBlank(String preferred, String fallback) {
        String preferredValue = trimToNull(preferred);
        if (preferredValue != null) {
            return preferredValue;
        }
        return trimToNull(fallback);
    }

    private DashboardBusinessLine dashboardBusinessLine(IntakeSummaryResponse record,
                                                        Map<String, String> businessLineNameByCode,
                                                        Map<String, BusinessLineEntity> businessLineByName) {
        String businessLineCode = trimToNull(record.businessLineCode());
        if (businessLineCode != null) {
            return new DashboardBusinessLine(
                    "code:" + businessLineCode,
                    businessLineCode,
                    dashboardBusinessLineName(record, businessLineNameByCode)
            );
        }
        String businessLine = trimToNull(record.businessLine());
        if (businessLine != null) {
            BusinessLineEntity entity = resolveBusinessLineByName(businessLine, businessLineByName);
            String resolvedCode = entity == null ? null : trimToNull(entity.getBusinessLineCode());
            String resolvedName = entity == null ? null : trimToNull(entity.getBusinessLineName());
            if (resolvedCode != null) {
                return new DashboardBusinessLine(
                        "code:" + resolvedCode,
                        resolvedCode,
                        firstNonBlank(resolvedName, businessLine)
                );
            }
            return new DashboardBusinessLine("name:" + businessLine, null, businessLine);
        }
        return new DashboardBusinessLine("empty", null, "未填写业务线");
    }

    private String dashboardBusinessLineName(IntakeSummaryResponse record, Map<String, String> businessLineNameByCode) {
        String businessLineCode = trimToNull(record.businessLineCode());
        if (businessLineCode != null) {
            String catalogName = businessLineNameByCode.computeIfAbsent(businessLineCode, this::resolveBusinessLineNameByCode);
            if (!businessLineCode.equals(catalogName)) {
                return catalogName;
            }
            return firstNonBlank(record.businessLine(), catalogName);
        }
        return firstNonBlank(record.businessLine(), "未填写业务线");
    }

    private BusinessLineEntity resolveBusinessLineByName(String businessLine, Map<String, BusinessLineEntity> businessLineByName) {
        if (businessLineMapper == null) {
            return null;
        }
        String normalizedBusinessLine = trimToNull(businessLine);
        if (normalizedBusinessLine == null) {
            return null;
        }
        if (businessLineByName.containsKey(normalizedBusinessLine)) {
            return businessLineByName.get(normalizedBusinessLine);
        }
        BusinessLineEntity entity = businessLineMapper.findByName(normalizedBusinessLine);
        businessLineByName.put(normalizedBusinessLine, entity);
        return entity;
    }

    private String resolveBusinessLineNameByCode(String businessLineCode) {
        if (businessLineMapper != null) {
            BusinessLineEntity entity = businessLineMapper.findByCode(businessLineCode);
            if (entity != null && trimToNull(entity.getBusinessLineName()) != null) {
                return entity.getBusinessLineName().trim();
            }
        }
        return businessLineCode;
    }

    private IntakeDashboardResponse.DashboardDemand toDashboardDemand(IntakeSummaryResponse record,
                                                                      String groupLabel,
                                                                      String groupTagClass) {
        return new IntakeDashboardResponse.DashboardDemand(
                record.id(),
                dashboardDemandTitle(record),
                firstNonBlank(record.businessLine(), "未填写业务线"),
                record.businessLineCode(),
                firstNonBlank(record.demandStatus(), "-"),
                firstNonBlank(record.requirementType(), "-"),
                firstNonBlank(record.approvalCode(), "-"),
                firstNonBlank(firstNonBlank(record.proposerName(), record.senderName()), "-"),
                formatDashboardDateTime(record.submittedTime(), record.receivedAt()),
                firstNonBlank(firstNonBlank(record.remark(), record.requirementSummary()), "等待继续推进需求阶段"),
                groupLabel,
                groupTagClass
        );
    }

    private IntakeDashboardResponse.ProgressReportDemand toProgressReportDemand(IntakeSummaryResponse record) {
        return new IntakeDashboardResponse.ProgressReportDemand(
                record.id(),
                dashboardDemandTitle(record),
                firstNonBlank(record.businessLine(), "未填写业务线"),
                firstNonBlank(record.demandStatus(), "-"),
                firstNonBlank(record.approvalCode(), "-"),
                firstNonBlank(firstNonBlank(record.proposerName(), record.senderName()), "-"),
                formatDashboardDateTime(record.submittedTime(), record.receivedAt()),
                buildProgressReportDateItems(record),
                trimToNull(record.businessLineCode())
        );
    }

    private List<IntakeDashboardResponse.ProgressReportDateItem> buildProgressReportDateItems(IntakeSummaryResponse record) {
        LocalDate testingStartedDate = parseDashboardDate(record.testingStartedDate());
        if (testingStartedDate == null) {
            return List.of(
                    new IntakeDashboardResponse.ProgressReportDateItem("开发日期", formatDashboardDate(record.developmentStartedDate())),
                    new IntakeDashboardResponse.ProgressReportDateItem("预计提测日期", formatDashboardDate(record.plannedTestingStartDate())),
                    new IntakeDashboardResponse.ProgressReportDateItem("预计上线日期", formatDashboardDate(record.plannedReleaseDate()))
            );
        }
        return List.of(
                new IntakeDashboardResponse.ProgressReportDateItem("实际提测日期", formatDashboardDate(testingStartedDate)),
                new IntakeDashboardResponse.ProgressReportDateItem("预计上线日期", formatDashboardDate(record.plannedReleaseDate()))
        );
    }

    private IntakeDashboardResponse.ProgressReportReleasedDemand toProgressReportReleasedDemand(IntakeSummaryResponse record) {
        return new IntakeDashboardResponse.ProgressReportReleasedDemand(
                record.id(),
                dashboardDemandTitle(record),
                firstNonBlank(record.businessLine(), "未填写业务线"),
                firstNonBlank(record.demandStatus(), "-"),
                firstNonBlank(record.requirementType(), "-"),
                firstNonBlank(record.approvalCode(), "-"),
                firstNonBlank(firstNonBlank(record.proposerName(), record.senderName()), "-"),
                formatDashboardDateTime(record.submittedTime(), record.receivedAt()),
                formatDashboardDate(record.releasedTime()),
                trimToNull(record.businessLineCode())
        );
    }

    private String dashboardDemandTitle(IntakeSummaryResponse record) {
        return firstNonBlank(firstNonBlank(record.requirementName(), record.requirementSummary()), firstNonBlank(record.approvalCode(), "未命名需求"));
    }

    private boolean isUnreleasedDemand(IntakeSummaryResponse record) {
        String demandStatus = trimToNull(record.demandStatus());
        return demandStatus != null && !UNRELEASED_EXCLUDED_STATUSES.contains(demandStatus);
    }

    private boolean isWeeklyReleasedDemand(IntakeSummaryResponse record, LocalDate dateInWeek) {
        LocalDate releasedDate = parseDashboardDate(record.releasedTime());
        if (releasedDate == null) {
            return false;
        }
        int day = dateInWeek.getDayOfWeek().getValue();
        LocalDate start = dateInWeek.minusDays(day - 1L);
        LocalDate end = start.plusDays(6);
        return !releasedDate.isBefore(start) && !releasedDate.isAfter(end);
    }

    private long sortableDemandTime(IntakeSummaryResponse record) {
        LocalDateTime parsed = parseDashboardDateTime(firstNonBlank(record.submittedTime(), formatDashboardDateTime(record.receivedAt())));
        return parsed == null ? 0 : parsed.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private long sortableReleaseTime(IntakeSummaryResponse record) {
        LocalDate releasedDate = parseDashboardDate(record.releasedTime());
        return releasedDate == null ? 0 : releasedDate.toEpochDay();
    }

    private LocalDate parseDashboardDate(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "无".equals(normalized)) {
            return null;
        }
        String datePart = normalized.replace('T', ' ').split(" ")[0].replace('/', '-');
        try {
            return LocalDate.parse(datePart);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private LocalDateTime parseDashboardDateTime(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "无".equals(normalized)) {
            return null;
        }
        String candidate = normalized.replace('T', ' ').replace('/', '-');
        try {
            return LocalDateTime.parse(candidate, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (RuntimeException ignored) {
            try {
                return LocalDateTime.parse(candidate, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            } catch (RuntimeException ignoredAgain) {
                LocalDate date = parseDashboardDate(candidate);
                return date == null ? null : date.atStartOfDay();
            }
        }
    }

    private String formatDashboardDateTime(String submittedTime, LocalDateTime receivedAt) {
        String submitted = trimToNull(submittedTime);
        return submitted == null ? formatDashboardDateTime(receivedAt) : submitted.replace('T', ' ');
    }

    private String formatDashboardDateTime(LocalDateTime value) {
        return value == null ? "-" : value.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private String formatDashboardDate(LocalDate value) {
        return value == null ? "-" : value.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    private String formatDashboardDate(String value) {
        LocalDate date = parseDashboardDate(value);
        return date == null ? "-" : formatDashboardDate(date);
    }

    private String normalizeJsonText(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "null".equalsIgnoreCase(normalized)) {
            return null;
        }
        return normalized;
    }

    private int demandPrioritySortOrder(IntakeSummaryResponse item) {
        String priority = item == null ? null : trimToNull(item.priority());
        if (priority == null) {
            return DEMAND_PRIORITY_SORT_ORDER.size();
        }
        int order = DEMAND_PRIORITY_SORT_ORDER.indexOf(priority);
        return order >= 0 ? order : DEMAND_PRIORITY_SORT_ORDER.size();
    }

    private int demandStatusSortOrder(IntakeSummaryResponse item) {
        String demandStatus = item == null ? null : trimToNull(item.demandStatus());
        if (demandStatus == null) {
            return DEMAND_STATUS_SORT_ORDER.size();
        }
        int order = DEMAND_STATUS_SORT_ORDER.indexOf(demandStatus);
        return order >= 0 ? order : DEMAND_STATUS_SORT_ORDER.size();
    }

    private Comparator<IntakeSummaryResponse> demandManagementComparator() {
        return Comparator.comparingInt(this::demandStatusSortOrder)
                .thenComparingInt(this::demandPrioritySortOrder)
                .thenComparing(IntakeSummaryResponse::receivedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(IntakeSummaryResponse::id, Comparator.nullsLast(Comparator.reverseOrder()));
    }

    private LocalDate parseFilterDate(String value, String fieldName) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return null;
        }
        LocalDate parsed = parseBusinessDate(normalized);
        if (parsed == null) {
            throw new IllegalArgumentException(fieldName + "格式不正确，请使用 yyyy/MM/dd");
        }
        return parsed;
    }

    private LocalDate parseBusinessDate(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "无".equals(normalized) || "-".equals(normalized)) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})")
                .matcher(normalized.replace('T', ' '));
        if (!matcher.find()) {
            return null;
        }
        try {
            return LocalDate.of(
                    Integer.parseInt(matcher.group(1)),
                    Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(3))
            );
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private boolean hasText(String value) {
        return trimToNull(value) != null;
    }

    private String defaultValue(String value) {
        String normalized = trimToNull(value);
        return normalized == null ? "-" : normalized;
    }

    private record DashboardDemandGroup(String key,
                                        String label,
                                        List<String> statuses,
                                        String note,
                                        String className,
                                        String tagClass) {
        private boolean matches(String demandStatus) {
            return demandStatus != null && statuses.contains(demandStatus);
        }
    }

    private record DashboardBusinessLine(String key, String code, String name) {
    }

    private enum DashboardDemandType {
        ALL("所有"),
        DEVELOPMENT("研发需求"),
        OPERATIONS("数据运维需求");

        private final String label;

        DashboardDemandType(String label) {
            this.label = label;
        }

        private boolean matches(String requirementType) {
            return switch (this) {
                case DEVELOPMENT -> "研发需求".equals(requirementType);
                case OPERATIONS -> "数据提取/运维".equals(requirementType);
                case ALL -> true;
            };
        }

        private static DashboardDemandType from(String value) {
            String normalized = value == null ? "" : value.trim();
            for (DashboardDemandType demandType : values()) {
                if (demandType.name().equalsIgnoreCase(normalized)) {
                    return demandType;
                }
            }
            return ALL;
        }
    }

    private static class MutableBusinessLineStats {
        private String businessLineCode;
        private String businessLine;
        private int notStartedCount;
        private int developingCount;
        private int testingCount;
        private int pendingReleaseCount;
        private int pausedCount;
        private int totalCount;
        private int demandCount;

        private MutableBusinessLineStats(String businessLineCode, String businessLine) {
            this.businessLineCode = businessLineCode;
            this.businessLine = businessLine;
        }

        private void refreshBusinessLineCode(String candidate) {
            if (businessLineCode == null && candidate != null) {
                businessLineCode = candidate;
            }
        }

        private void refreshBusinessLineName(String candidate) {
            if (businessLine == null || "未填写业务线".equals(businessLine) || Objects.equals(businessLine, businessLineCode)) {
                businessLine = candidate;
            }
        }

        private IntakeDashboardResponse.BusinessLineStats toResponse(int totalDemandCount) {
            return new IntakeDashboardResponse.BusinessLineStats(
                    businessLineCode,
                    businessLine,
                    notStartedCount,
                    developingCount,
                    testingCount,
                    pendingReleaseCount,
                    pausedCount,
                    totalCount,
                    demandCount,
                    totalDemandCount == 0 ? 0 : (double) demandCount / totalDemandCount
            );
        }
    }
}
