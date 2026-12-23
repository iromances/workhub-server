package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeRequestMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeEntity;
import cn.aslight.workhub.model.intake.IntakeProcessInfoResponse;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionEntity;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionResponse;
import cn.aslight.workhub.model.intake.IntakeRequestDetailResponse;
import cn.aslight.workhub.model.intake.IntakeRequestEntity;
import cn.aslight.workhub.model.intake.IntakeRequestForm;
import cn.aslight.workhub.model.intake.IntakeRequestNodeApproverEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeResponse;
import cn.aslight.workhub.model.intake.IntakeRequestProgress;
import cn.aslight.workhub.model.intake.IntakeRequestRoundEntity;
import cn.aslight.workhub.model.intake.IntakeRequestRoundResponse;
import cn.aslight.workhub.model.intake.IntakeRequestSource;
import cn.aslight.workhub.model.intake.IntakeRequestSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 需求单与立项审批（REQ-d4ba7da5，Design 3.2、3.6）。
 *
 * <p>提出人提单后，按该类型启用的节点链逐节点审批：或签一人同意即过，会签要全部同意，任何人驳回即整轮驳回；
 * 全部通过后在同一个事务里收录成需求，收录失败整笔回滚，不会出现「审批通过了却没有需求」的中间态。
 * 已驳回、已撤回的单修改后重新提交会产生新一轮，旧轮次的节点和处理记录原样保留。</p>
 *
 * <p>同意、驳回、撤回、重新提交都先把需求单这一行锁住（SELECT … FOR UPDATE），同一张单的处理串行执行；
 * 站内信登记在事务提交之后才发，回滚时不发。</p>
 *
 * <p>跨表按用户名关联一律分两步：业务表里只存账号，显示名拿账号去账号表查，不写 user_name 等号连接的 SQL。</p>
 */
@Service
public class IntakeRequestService {
    /** 「我的需求单」的权限码；「待我审批」「我已处理的」用下面那个。 */
    static final String PERMISSION_VIEW = "intake:request:view";
    static final String PERMISSION_APPROVAL_VIEW = "intake:approval:view";
    /** 有需求查看权限的人也能看需求单详情和附件。 */
    static final String PERMISSION_RECORD_VIEW = "intake:record:view";
    /** 开发负责人、质量负责人只能从有阶段操作权限的人里选。 */
    static final String PERMISSION_STAGE_OPERATE = "intake:stage:operate";

    static final String SCOPE_MINE = "mine";
    static final String SCOPE_PENDING = "pending";
    static final String SCOPE_HANDLED = "handled";

    /** 详情里 allowedActions 的取值。 */
    public static final String ACTION_WITHDRAW = "WITHDRAW";
    public static final String ACTION_RESUBMIT = "RESUBMIT";
    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_REJECT = "REJECT";

    private static final Logger log = LoggerFactory.getLogger(IntakeRequestService.class);
    private static final String NOTIFICATION_TYPE = "INTAKE_REQUEST";
    private static final String ACCESS_DENIED = "无权查看该需求单";
    private static final String NOT_APPROVING = "该需求单不在审批中，不能处理";

    private static final DateTimeFormatter PERIOD = DateTimeFormatter.ofPattern("yyyyMM");
    private static final int TITLE_LIMIT = 200;
    private static final int SUMMARY_LIMIT = 20000;
    private static final int SUBSIDIARY_LIMIT = 128;
    private static final int EFFORT_LIMIT = 32;
    private static final int REMARK_LIMIT = 5000;
    private static final int OPINION_LIMIT = 1000;
    private static final int MAX_FILES = 6;
    private static final long FILE_BYTES = 20L * 1024 * 1024;
    private static final long TOTAL_BYTES = 50L * 1024 * 1024;
    private static final int MAX_PAGE_SIZE = 100;
    /** 站内信标题有长度上限，需求名称过长时截到这个长度。 */
    private static final int NAME_LIMIT = 100;
    private static final List<String> PREVIEWABLE = List.of(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".svg", ".pdf");
    private static final Set<String> STATUSES = Set.of(IntakeRequestEntity.STATUS_APPROVING,
            IntakeRequestEntity.STATUS_APPROVED, IntakeRequestEntity.STATUS_REJECTED, IntakeRequestEntity.STATUS_WITHDRAWN);
    private static final Set<String> RESUBMITTABLE = Set.of(IntakeRequestEntity.STATUS_REJECTED,
            IntakeRequestEntity.STATUS_WITHDRAWN);

    private final IntakeRequestMapper requestMapper;
    private final IntakeFlowService flowService;
    private final UserMapper userMapper;
    private final BusinessLineMapper businessLineMapper;
    private final AttachmentService attachmentService;
    private final AttachmentMapper attachmentMapper;
    private final NotificationService notificationService;
    private final PermissionContextService permissions;
    private final IntakeService intakeService;
    /** 提交之后写站内信用的事务。 */
    private final TransactionTemplate noticeTransaction;

    public IntakeRequestService(IntakeRequestMapper requestMapper,
                                IntakeFlowService flowService,
                                UserMapper userMapper,
                                BusinessLineMapper businessLineMapper,
                                AttachmentService attachmentService,
                                AttachmentMapper attachmentMapper,
                                NotificationService notificationService,
                                PermissionContextService permissions,
                                IntakeService intakeService,
                                PlatformTransactionManager transactionManager) {
        this.requestMapper = requestMapper;
        this.flowService = flowService;
        this.userMapper = userMapper;
        this.businessLineMapper = businessLineMapper;
        this.attachmentService = attachmentService;
        this.attachmentMapper = attachmentMapper;
        this.notificationService = notificationService;
        this.permissions = permissions;
        this.intakeService = intakeService;
        this.noticeTransaction = new TransactionTemplate(transactionManager);
        this.noticeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 分页结果。控制器再包成统一的分页响应，服务层不依赖控制器模块的模型。 */
    public record Page(long total, List<IntakeRequestSummaryResponse> items) {
    }

    /** 一条待发的站内信。 */
    private record Notice(Long requestId, String recipient, String title, String content, String dedupeKey, String targetPath) {
    }

    /** 校验、去空白后的需求单内容。创建与重新提交共用同一套校验。 */
    private record Content(String title,
                           String summary,
                           String subsidiary,
                           String businessLineCode,
                           String devOwnerUserName,
                           String qualityOwnerUserName,
                           LocalDate expectedDate,
                           String estimatedEffort,
                           Boolean etcBusiness,
                           String remark) {

        void applyTo(IntakeRequestEntity request) {
            request.setTitle(title);
            request.setSummary(summary);
            request.setSubsidiary(subsidiary);
            request.setBusinessLineCode(businessLineCode);
            request.setDevOwnerUserName(devOwnerUserName);
            request.setQualityOwnerUserName(qualityOwnerUserName);
            request.setExpectedDate(expectedDate);
            request.setEstimatedEffort(estimatedEffort);
            request.setEtcBusiness(etcBusiness);
            request.setRemark(remark);
        }
    }

    /** 开发负责人、质量负责人的候选：有阶段操作权限的启用账号。只返回账号和显示名。 */
    public List<IntakeUserRef> ownerOptions() {
        return userMapper.findActiveByPermission(PERMISSION_STAGE_OPERATE).stream()
                .map(user -> new IntakeUserRef(user.userName(), displayNameOf(user)))
                .toList();
    }

    /**
     * 创建并提交需求单。字段、附件、启用流程全部校验通过后才开始写库，任何一项不通过都不留下数据
     * （尤其是附件：流程没配置时不能先把文件存进去）。
     */
    @Transactional
    public IntakeRequestDetailResponse create(IntakeRequestForm form, List<MultipartFile> files, String operator) {
        String applicant = requireUser(operator).getUserName();
        if (form == null) {
            throw new IllegalArgumentException("需求单内容不能为空");
        }
        String type = resolveType(form.requirementType());
        Content content = validate(form, type);
        List<MultipartFile> uploads = checkFiles(0, 0L, files);
        IntakeFlowService.EnabledFlow flow = requireEnabledFlow(type);

        LocalDateTime now = LocalDateTime.now();
        IntakeRequestEntity request = new IntakeRequestEntity();
        request.setRequestNo(nextRequestNo(now));
        request.setRequirementType(type);
        content.applyTo(request);
        request.setApplicantUserName(applicant);
        request.setStatus(IntakeRequestEntity.STATUS_APPROVING);
        request.setRoundCount(1);
        request.setSubmittedAt(now);
        requestMapper.insert(request);

        Long roundId = openRound(request, flow, 1, now);
        record(roundId, null, applicant, IntakeRequestDecisionEntity.ACTION_SUBMIT, null);
        attachmentService.saveIntakeRequestFiles(request.getId(), uploads);
        IntakeFlowService.EnabledNode first = firstNode(flow);
        notifyAfterCommit(request.getBusinessLineCode(), nodeNotices(request, 1, first.seq(), first.name(), approversOf(first, request)));
        return detail(request.getId(), applicant);
    }

    /**
     * 三个范围：「我提的」固定按提出人过滤；「待我审批」「我已处理的」由 Mapper 按当前登录人过滤。
     * 范围决定要哪个权限码，所以权限在服务里查，控制器上只写两个权限码任一即可。
     */
    public Page page(String scope, String status, LocalDateTime from, LocalDateTime to, int page, int pageSize,
                     String operator) {
        String userName = requireUser(operator).getUserName();
        String normalized = normalizeScope(scope);
        if (!SCOPE_MINE.equals(normalized)) {
            requirePermission(userName, PERMISSION_APPROVAL_VIEW, "无权查看" + scopeLabel(normalized));
        } else {
            requirePermission(userName, PERMISSION_VIEW, "无权查看" + scopeLabel(normalized));
        }
        String statusFilter = trimToNull(status);
        if (statusFilter != null && !STATUSES.contains(statusFilter)) {
            throw new IllegalArgumentException("需求单状态不支持：" + statusFilter);
        }
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;

        List<IntakeRequestEntity> rows;
        long total;
        switch (normalized) {
            case SCOPE_PENDING -> {
                total = requestMapper.countPending(userName);
                rows = total == 0 ? List.of() : requestMapper.findPending(userName, offset, safeSize);
            }
            case SCOPE_HANDLED -> {
                total = requestMapper.countHandled(userName);
                rows = total == 0 ? List.of() : requestMapper.findHandled(userName, offset, safeSize);
            }
            default -> {
                total = requestMapper.countMine(userName, statusFilter, from, to);
                rows = total == 0 ? List.of()
                        : requestMapper.findMine(userName, statusFilter, from, to, offset, safeSize);
            }
        }
        return new Page(total, summaries(rows));
    }

    /**
     * 详情。能看的人：提出人、任何一轮出现过的审批人、同意或驳回过的人、有需求查看权限的人。
     * 访问规则在这里把关，控制器上不挂权限码（提出人只有「我的需求单」，挂权限码就把自己也挡住了）。
     */
    public IntakeRequestDetailResponse detail(Long id, String operator) {
        SysUserEntity user = requireUser(operator);
        IntakeRequestEntity request = requireRequest(id);
        requireAccess(request, user);
        return detailOf(request, user.getUserName());
    }

    /** 下载附件。访问规则同详情，先过规则再取文件，不让人拿别的需求单的附件。 */
    public AttachmentService.AttachmentResource loadAttachment(Long id, Long attachmentId, String operator) {
        SysUserEntity user = requireUser(operator);
        IntakeRequestEntity request = requireRequest(id);
        requireAccess(request, user);
        return attachmentService.loadIntakeRequestFile(id, attachmentId);
    }

    /** 撤回：只有提出人、只在审批中。这一轮置为已撤回，当前节点和还没轮到的节点置为已取消。 */
    @Transactional
    public IntakeRequestDetailResponse withdraw(Long id, String operator) {
        String userName = requireUser(operator).getUserName();
        IntakeRequestEntity request = lockRequest(id);
        if (!userName.equals(request.getApplicantUserName())) {
            throw new IllegalArgumentException("只有提出人能撤回需求单");
        }
        if (!IntakeRequestEntity.STATUS_APPROVING.equals(request.getStatus())) {
            throw new IllegalArgumentException("该需求单不在审批中，不能撤回");
        }
        IntakeRequestRoundEntity round = currentRoundOf(request, requestMapper.findRounds(id));
        if (round == null || !IntakeRequestRoundEntity.STATUS_APPROVING.equals(round.getStatus())) {
            throw new IllegalArgumentException(NOT_APPROVING);
        }
        LocalDateTime now = LocalDateTime.now();
        IntakeRequestNodeEntity current = nodeOfSeq(requestMapper.findNodes(round.getId()), round.getCurrentNodeSeq());
        if (current != null) {
            requestMapper.finishNode(current.getId(), IntakeRequestNodeEntity.STATUS_CANCELLED, now);
        }
        requestMapper.cancelWaitingNodes(round.getId(), now);
        finishRound(round, IntakeRequestRoundEntity.STATUS_WITHDRAWN, now);
        requestMapper.updateStatus(id, IntakeRequestEntity.STATUS_WITHDRAWN, null);
        record(round.getId(), null, userName, IntakeRequestDecisionEntity.ACTION_WITHDRAW, null);
        return detail(id, userName);
    }

    /**
     * 已驳回、已撤回的单修改后重新提交：内容整体替换，产生新一轮，旧轮次原样不动。
     * 开发负责人可以改，新一轮里取「这张单的开发负责人」的节点随之换成新的人；旧一轮用的是提交时的快照，不受影响。
     */
    @Transactional
    public IntakeRequestDetailResponse resubmit(Long id, IntakeRequestForm form, List<Long> keepAttachmentIds,
                                                List<MultipartFile> files, String operator) {
        String userName = requireUser(operator).getUserName();
        IntakeRequestEntity request = lockRequest(id);
        if (!userName.equals(request.getApplicantUserName())) {
            throw new IllegalArgumentException("只有提出人能重新提交需求单");
        }
        if (IntakeRequestEntity.STATUS_APPROVED.equals(request.getStatus())) {
            throw new IllegalArgumentException("已通过的需求单不能重新提交");
        }
        if (!RESUBMITTABLE.contains(request.getStatus())) {
            throw new IllegalArgumentException("该需求单正在审批中，不能重新提交");
        }
        if (form == null) {
            throw new IllegalArgumentException("需求单内容不能为空");
        }
        // 需求类型在提单时就定了：已有的轮次、收录后的需求都按它走，重新提交只能沿用。
        String type = request.getRequirementType();
        String submittedType = trimToNull(form.requirementType());
        if (submittedType != null && !type.equals(resolveType(submittedType))) {
            throw new IllegalArgumentException("重新提交时不能修改需求类型");
        }
        Content content = validate(form, type);
        IntakeFlowService.EnabledFlow flow = requireEnabledFlow(type);

        // 附件：不在保留名单里的旧附件删掉，保留的与新文件一起受个数、大小限制。先算后删，校验不过时旧附件不动。
        List<AttachmentEntity> existing = attachmentMapper.findDigestsByBiz(id,
                List.of(AttachmentService.INTAKE_REQUEST_ATTACHMENT));
        Set<Long> keep = keepAttachmentIds == null ? Set.of() : new HashSet<>(keepAttachmentIds);
        List<AttachmentEntity> kept = existing.stream()
                .filter(attachment -> keep.contains(attachment.getId())).toList();
        List<Long> removed = existing.stream().map(AttachmentEntity::getId)
                .filter(attachmentId -> !keep.contains(attachmentId)).toList();
        long keptBytes = kept.stream()
                .mapToLong(attachment -> attachment.getFileSize() == null ? 0L : attachment.getFileSize()).sum();
        List<MultipartFile> uploads = checkFiles(kept.size(), keptBytes, files);
        if (!removed.isEmpty()) {
            attachmentMapper.deleteByBizAndIds(AttachmentService.INTAKE_REQUEST_ATTACHMENT, id, removed);
        }

        LocalDateTime now = LocalDateTime.now();
        int roundNo = (request.getRoundCount() == null ? 0 : request.getRoundCount()) + 1;
        content.applyTo(request);
        request.setStatus(IntakeRequestEntity.STATUS_APPROVING);
        request.setRoundCount(roundNo);
        request.setSubmittedAt(now);
        requestMapper.updateForResubmit(request);

        Long roundId = openRound(request, flow, roundNo, now);
        record(roundId, null, userName, IntakeRequestDecisionEntity.ACTION_RESUBMIT, null);
        attachmentService.saveIntakeRequestFiles(id, uploads);
        IntakeFlowService.EnabledNode first = firstNode(flow);
        notifyAfterCommit(request.getBusinessLineCode(), nodeNotices(request, roundNo, first.seq(), first.name(), approversOf(first, request)));
        return detail(id, userName);
    }

    /**
     * 同意或驳回当前节点。锁住需求单后依次校验：这一轮是不是当前轮且在审批中、操作人是不是当前节点的审批人、
     * 会签时这个人是不是已经处理过。或签节点被别人先同意时，后到的请求报「该节点已由某某处理」。
     */
    @Transactional
    public IntakeRequestDetailResponse decide(Long id, String action, String opinion, String operator) {
        String userName = requireUser(operator).getUserName();
        String act = trimToNull(action);
        if (act == null) {
            throw new IllegalArgumentException("请选择处理动作");
        }
        if (!ACTION_APPROVE.equals(act) && !ACTION_REJECT.equals(act)) {
            throw new IllegalArgumentException("处理动作只支持同意或驳回");
        }
        String comment = trimToNull(opinion);
        if (comment != null && comment.length() > OPINION_LIMIT) {
            throw new IllegalArgumentException("意见最长 1000 个字符");
        }

        IntakeRequestEntity request = lockRequest(id);
        IntakeRequestRoundEntity round = currentRoundOf(request, requestMapper.findRounds(id));
        List<IntakeRequestNodeEntity> nodes = round == null ? List.of() : requestMapper.findNodes(round.getId());
        Map<Long, List<String>> approvers = approversOf(nodes);
        List<IntakeRequestDecisionEntity> decisions = round == null ? List.of()
                : requestMapper.findDecisions(List.of(round.getId()));
        boolean live = IntakeRequestEntity.STATUS_APPROVING.equals(request.getStatus()) && round != null
                && IntakeRequestRoundEntity.STATUS_APPROVING.equals(round.getStatus());
        IntakeRequestNodeEntity current = live ? nodeOfSeq(nodes, round.getCurrentNodeSeq()) : null;
        List<String> currentApprovers = current == null ? List.of() : approvers.getOrDefault(current.getId(), List.of());
        boolean atCurrentNode = current != null && IntakeRequestNodeEntity.STATUS_APPROVING.equals(current.getStatus())
                && currentApprovers.contains(userName);
        if (!atCurrentNode) {
            assertNoStaleDecision(userName, nodes, approvers, decisions);
            if (!live || current == null || !IntakeRequestNodeEntity.STATUS_APPROVING.equals(current.getStatus())) {
                throw new IllegalArgumentException(NOT_APPROVING);
            }
            throw new IllegalArgumentException("只有当前节点的审批人才能处理");
        }
        boolean handled = decisions.stream().anyMatch(decision -> current.getId().equals(decision.getNodeId())
                && userName.equals(decision.getUserName()));
        if (handled) {
            throw new IllegalArgumentException("你已处理过该节点");
        }
        if (ACTION_REJECT.equals(act) && comment == null) {
            throw new IllegalArgumentException("请填写驳回意见");
        }

        LocalDateTime now = LocalDateTime.now();
        record(round.getId(), current.getId(), userName, act, comment);
        if (ACTION_REJECT.equals(act)) {
            reject(request, round, current, userName, comment, now);
        } else {
            approve(request, round, nodes, approvers, decisions, current, userName, now);
        }
        return detail(id, userName);
    }

    private void approve(IntakeRequestEntity request, IntakeRequestRoundEntity round, List<IntakeRequestNodeEntity> nodes,
                         Map<Long, List<String>> approvers, List<IntakeRequestDecisionEntity> decisions,
                         IntakeRequestNodeEntity current, String userName, LocalDateTime now) {
        // 或签一人即过；会签要等全部审批人都有同意记录。本次刚插入的那条不在 decisions 里，所以把操作人算进去。
        Set<String> approved = decisions.stream()
                .filter(decision -> current.getId().equals(decision.getNodeId())
                        && ACTION_APPROVE.equals(decision.getAction()))
                .map(IntakeRequestDecisionEntity::getUserName)
                .collect(Collectors.toSet());
        approved.add(userName);
        boolean orSign = IntakeFlowNodeEntity.MODE_OR.equals(current.getApproveMode());
        if (!orSign && !approved.containsAll(approvers.getOrDefault(current.getId(), List.of()))) {
            return;
        }
        requestMapper.finishNode(current.getId(), IntakeRequestNodeEntity.STATUS_APPROVED, now);

        IntakeRequestNodeEntity next = nodeOfSeq(nodes, current.getSeq() + 1);
        if (next != null) {
            requestMapper.startNode(next.getId(), IntakeRequestNodeEntity.STATUS_APPROVING, now);
            IntakeRequestRoundEntity moving = new IntakeRequestRoundEntity();
            moving.setId(round.getId());
            moving.setStatus(IntakeRequestRoundEntity.STATUS_APPROVING);
            moving.setCurrentNodeSeq(next.getSeq());
            requestMapper.updateRound(moving);
            notifyAfterCommit(request.getBusinessLineCode(), nodeNotices(request, round.getRoundNo(),
                    next.getSeq(), next.getName(), approvers.getOrDefault(next.getId(), List.of())));
            return;
        }

        // 最后一个节点通过：这一轮已通过，同一个事务里收录成需求。收录抛出的异常原样向上抛，整笔回滚。
        finishRound(round, IntakeRequestRoundEntity.STATUS_APPROVED, now);
        Map<String, String> names = displayNames();
        String applicantName = names.getOrDefault(request.getApplicantUserName(), request.getApplicantUserName());
        IntakeDetailResponse intake = intakeService.createFromRequest(sourceOf(request, applicantName));
        if (intake == null || intake.id() == null) {
            throw new IllegalStateException("需求单已通过审批，但收录需求没有返回需求 ID，请联系管理员");
        }
        requestMapper.updateStatus(request.getId(), IntakeRequestEntity.STATUS_APPROVED, intake.id());
        String subject = "需求单 " + request.getRequestNo() + "「" + abbreviate(request.getTitle()) + "」";
        notifyAfterCommit(request.getBusinessLineCode(), List.of(
                new Notice(request.getId(), request.getApplicantUserName(),
                        "需求单 " + request.getRequestNo() + " 审批通过，已收录为需求",
                        subject + "已通过立项审批，并已收录为需求，研发负责人会尽快开始澄清。",
                        resultKey(request.getId(), round.getRoundNo(), request.getApplicantUserName()),
                        "/demands/my-requests?requestId=" + request.getId()),
                new Notice(request.getId(), request.getDevOwnerUserName(), "新需求已收录，请开始澄清",
                        subject + "已通过立项审批并收录为需求，请及时开始澄清。",
                        resultKey(request.getId(), round.getRoundNo(), request.getDevOwnerUserName()),
                        "/demands/list?intakeId=" + intake.id())));
    }

    private void reject(IntakeRequestEntity request, IntakeRequestRoundEntity round, IntakeRequestNodeEntity current,
                        String userName, String opinion, LocalDateTime now) {
        requestMapper.finishNode(current.getId(), IntakeRequestNodeEntity.STATUS_REJECTED, now);
        requestMapper.cancelWaitingNodes(round.getId(), now);
        finishRound(round, IntakeRequestRoundEntity.STATUS_REJECTED, now);
        requestMapper.updateStatus(request.getId(), IntakeRequestEntity.STATUS_REJECTED, null);
        String operatorName = displayNames().getOrDefault(userName, userName);
        notifyAfterCommit(request.getBusinessLineCode(), List.of(new Notice(request.getId(), request.getApplicantUserName(),
                "需求单 " + request.getRequestNo() + " 已被驳回",
                "需求单 " + request.getRequestNo() + "「" + abbreviate(request.getTitle()) + "」被「" + operatorName
                        + "」驳回，意见：" + opinion + "。请修改后重新提交。",
                resultKey(request.getId(), round.getRoundNo(), request.getApplicantUserName()),
                "/demands/my-requests?requestId=" + request.getId())));
    }

    /**
     * 操作人不在当前节点的审批人里时，再看是不是他在这轮里当过审批人的某个节点已经结束：
     * 节点已通过而他没点过同意，是或签被别人先处理了；他自己处理过的节点不能再来一次。
     * 这一步排在状态判断之前，因为两个人同时点时，后一个等到锁后节点已经通过、整轮甚至已经结束，
     * 只看状态会说成「不在审批中」，看不出到底怎么回事。
     */
    private void assertNoStaleDecision(String userName, List<IntakeRequestNodeEntity> nodes,
                                       Map<Long, List<String>> approvers, List<IntakeRequestDecisionEntity> decisions) {
        for (IntakeRequestNodeEntity node : nodes) {
            boolean approved = IntakeRequestNodeEntity.STATUS_APPROVED.equals(node.getStatus());
            boolean ended = approved || IntakeRequestNodeEntity.STATUS_REJECTED.equals(node.getStatus());
            if (!ended || !approvers.getOrDefault(node.getId(), List.of()).contains(userName)) {
                continue;
            }
            boolean acted = decisions.stream().anyMatch(decision -> node.getId().equals(decision.getNodeId())
                    && userName.equals(decision.getUserName()));
            if (acted) {
                throw new IllegalArgumentException("你已处理过该节点");
            }
            if (approved) {
                // 通过了的节点至少有一条同意；取第一条，即第一个同意的人。
                String firstApprover = decisions.stream()
                        .filter(decision -> node.getId().equals(decision.getNodeId())
                                && ACTION_APPROVE.equals(decision.getAction()))
                        .map(IntakeRequestDecisionEntity::getUserName)
                        .findFirst()
                        .orElseThrow();
                throw new IllegalArgumentException("该节点已由" + displayName(firstApprover) + "处理");
            }
        }
    }

    // ---- 创建与重新提交的共用部分 ----

    /** 表单里的需求类型：研发需求、数据提取/运维两个中文值，也接受类型码 DEVELOPMENT、OPERATIONS。 */
    static String resolveType(String value) {
        String raw = trimToNull(value);
        if (raw == null) {
            throw new IllegalArgumentException("请选择需求类型");
        }
        if (IntakeFlowEntity.TYPE_DEVELOPMENT.equals(raw) || IntakeFlowEntity.TYPE_OPERATIONS.equals(raw)) {
            return raw;
        }
        String type = IntakeFlowService.typeNameOf(raw);
        if (type == null) {
            throw new IllegalArgumentException("需求类型不支持：" + raw);
        }
        return type;
    }

    /** 按需求类型校验必填项与长度，再核对业务线和两个负责人。返回去空白后的内容。 */
    private Content validate(IntakeRequestForm form, String type) {
        boolean operations = IntakeFlowEntity.TYPE_OPERATIONS.equals(type);
        String summaryLabel = operations ? "需求描述" : "需求简介";
        String title = trimToNull(form.title());
        if (title == null) {
            throw new IllegalArgumentException("请填写需求名称");
        }
        String summary = trimToNull(form.summary());
        if (summary == null) {
            throw new IllegalArgumentException(operations ? "请填写需求描述" : "请填写需求简介");
        }
        String subsidiary = trimToNull(form.subsidiary());
        if (subsidiary == null) {
            throw new IllegalArgumentException("请填写业务归属子公司");
        }
        String businessLineCode = trimToNull(form.businessLineCode());
        if (businessLineCode == null) {
            throw new IllegalArgumentException("请选择业务线");
        }
        String devOwner = trimToNull(form.devOwnerUserName());
        if (devOwner == null) {
            throw new IllegalArgumentException("请选择开发负责人");
        }
        requireLength(title, TITLE_LIMIT, "需求名称");
        requireLength(summary, SUMMARY_LIMIT, summaryLabel);
        requireLength(subsidiary, SUBSIDIARY_LIMIT, "业务归属子公司");
        String qualityOwner = trimToNull(form.qualityOwnerUserName());
        String estimatedEffort = trimToNull(form.estimatedEffort());
        requireLength(estimatedEffort, EFFORT_LIMIT, "预估工时");
        String remark = trimToNull(form.remark());
        requireLength(remark, REMARK_LIMIT, "备注");

        requireEnabledBusinessLine(businessLineCode);
        List<String> candidates = ownerOptions().stream().map(IntakeUserRef::userName).toList();
        if (!candidates.contains(devOwner)) {
            throw new IllegalArgumentException("开发负责人「" + devOwner + "」不在候选范围，请重新选择");
        }
        if (qualityOwner != null && !candidates.contains(qualityOwner)) {
            throw new IllegalArgumentException("质量负责人「" + qualityOwner + "」不在候选范围，请重新选择");
        }
        // 是否属 ETC 业务只对数据提取/运维有意义，其余类型即使传了也不存。
        return new Content(title, summary, subsidiary, businessLineCode, devOwner, qualityOwner, form.expectedDate(),
                estimatedEffort, operations ? form.etcBusiness() : null, remark);
    }

    private void requireEnabledBusinessLine(String businessLineCode) {
        BusinessLineEntity line = businessLineMapper.findByCode(businessLineCode);
        if (line == null) {
            throw new IllegalArgumentException("业务线不存在，请重新选择");
        }
        if (!Boolean.TRUE.equals(line.getEnabled())) {
            throw new IllegalArgumentException("业务线已停用，无法收录，请联系管理员");
        }
    }

    /**
     * 附件个数与大小：最多 6 个，单个不超过 20 MB，合计不超过 50 MB。空文件不计（保存时本来就会跳过）。
     *
     * @param keptCount 重新提交时保留下来的旧附件个数；创建时为 0
     * @param keptBytes 保留的旧附件字节数；创建时为 0
     * @return 非空的新文件
     */
    private static List<MultipartFile> checkFiles(long keptCount, long keptBytes, List<MultipartFile> files) {
        List<MultipartFile> uploads = new ArrayList<>();
        if (files != null) {
            for (MultipartFile file : files) {
                if (file != null && !file.isEmpty()) {
                    uploads.add(file);
                }
            }
        }
        if (keptCount + uploads.size() > MAX_FILES) {
            throw new IllegalArgumentException("附件最多 6 个");
        }
        long total = keptBytes;
        for (MultipartFile file : uploads) {
            if (file.getSize() > FILE_BYTES) {
                throw new IllegalArgumentException("单个附件不能超过 20 MB");
            }
            total += file.getSize();
        }
        if (total > TOTAL_BYTES) {
            throw new IllegalArgumentException("附件总大小不能超过 50 MB");
        }
        return uploads;
    }

    /** 出单号：XQ + 年月 + 4 位序号。序号按年月一行，先锁再加分，同一月并发取号不会重号。 */
    private String nextRequestNo(LocalDateTime now) {
        String period = now.format(PERIOD);
        requestMapper.insertSeq(period);
        Integer last = requestMapper.lockSeq(period);
        int next = (last == null ? 0 : last) + 1;
        if (next > 9999) {
            throw new IllegalArgumentException("本月需求单号已达上限，请联系管理员");
        }
        requestMapper.updateSeq(period, next);
        return "XQ" + period + String.format("%04d", next);
    }

    /** 读该类型启用的流程；没有就不能提新单。需求单这边只从这里读流程。 */
    private IntakeFlowService.EnabledFlow requireEnabledFlow(String type) {
        IntakeFlowService.EnabledFlow flow = flowService.findEnabledFlow(type);
        if (flow == null || flow.nodes() == null || flow.nodes().isEmpty()) {
            throw new IllegalArgumentException("该需求类型尚未配置审批流程，请联系管理员");
        }
        return flow;
    }

    /**
     * 建一轮审批：把流程的节点复制成快照，审批人也复制成快照。审批人取「这张单的开发负责人」的节点，
     * 审批人就是这张单这次提交时填的开发负责人。节点 1 直接进入审批中。
     */
    private Long openRound(IntakeRequestEntity request, IntakeFlowService.EnabledFlow flow, int roundNo,
                           LocalDateTime now) {
        IntakeRequestRoundEntity round = new IntakeRequestRoundEntity();
        round.setRequestId(request.getId());
        round.setRoundNo(roundNo);
        round.setFlowId(flow.flowId());
        round.setStatus(IntakeRequestRoundEntity.STATUS_APPROVING);
        round.setCurrentNodeSeq(1);
        round.setSubmittedAt(now);
        requestMapper.insertRound(round);

        for (IntakeFlowService.EnabledNode node : flow.nodes()) {
            IntakeRequestNodeEntity snapshot = new IntakeRequestNodeEntity();
            snapshot.setRoundId(round.getId());
            snapshot.setSeq(node.seq());
            snapshot.setName(node.name());
            snapshot.setApproveMode(node.approveMode());
            snapshot.setApproverSource(node.approverSource());
            snapshot.setStatus(Integer.valueOf(1).equals(node.seq())
                    ? IntakeRequestNodeEntity.STATUS_APPROVING : IntakeRequestNodeEntity.STATUS_WAITING);
            requestMapper.insertNode(snapshot);
            List<String> approvers = approversOf(node, request);
            if (!approvers.isEmpty()) {
                requestMapper.insertNodeApprovers(snapshot.getId(), approvers);
            }
            if (Integer.valueOf(1).equals(node.seq())) {
                requestMapper.startNode(snapshot.getId(), IntakeRequestNodeEntity.STATUS_APPROVING, now);
            }
        }
        return round.getId();
    }

    /** 流程节点在这一轮里的审批人：开发负责人节点取这张单的开发负责人，其余照配置复制。 */
    private static List<String> approversOf(IntakeFlowService.EnabledNode node, IntakeRequestEntity request) {
        if (IntakeFlowNodeEntity.SOURCE_DEV_OWNER.equals(node.approverSource())) {
            return List.of(request.getDevOwnerUserName());
        }
        return node.approvers() == null ? List.of() : node.approvers();
    }

    /** 流程的第一个节点。调用前已确认流程有节点（requireEnabledFlow）。 */
    private static IntakeFlowService.EnabledNode firstNode(IntakeFlowService.EnabledFlow flow) {
        return flow.nodes().get(0);
    }

    private void record(Long roundId, Long nodeId, String userName, String action, String opinion) {
        IntakeRequestDecisionEntity decision = new IntakeRequestDecisionEntity();
        decision.setRoundId(roundId);
        decision.setNodeId(nodeId);
        decision.setUserName(userName);
        decision.setAction(action);
        decision.setOpinion(opinion);
        requestMapper.insertDecision(decision);
    }

    /** 轮次结束（通过、驳回、撤回）：不在审批中了，当前节点号清空；停在哪一个节点由各节点自己的状态说明。 */
    private void finishRound(IntakeRequestRoundEntity round, String status, LocalDateTime now) {
        IntakeRequestRoundEntity finished = new IntakeRequestRoundEntity();
        finished.setId(round.getId());
        finished.setStatus(status);
        finished.setFinishedAt(now);
        requestMapper.updateRound(finished);
    }

    private static IntakeRequestSource sourceOf(IntakeRequestEntity request, String applicantDisplayName) {
        return new IntakeRequestSource(request.getId(), request.getRequestNo(), request.getRequirementType(),
                request.getTitle(), request.getSummary(), request.getSubsidiary(), request.getBusinessLineCode(),
                request.getDevOwnerUserName(), request.getQualityOwnerUserName(), request.getExpectedDate(),
                request.getEstimatedEffort(), request.getEtcBusiness(), request.getRemark(),
                request.getApplicantUserName(), applicantDisplayName, request.getSubmittedAt());
    }

    // ---- 读取 ----

    private IntakeRequestEntity requireRequest(Long id) {
        IntakeRequestEntity request = id == null ? null : requestMapper.findById(id);
        if (request == null) {
            throw new IllegalArgumentException("需求单不存在");
        }
        return request;
    }

    /** 加锁读取：同意、驳回、撤回、重新提交前先锁住这一行，同一张单的处理串行执行。 */
    private IntakeRequestEntity lockRequest(Long id) {
        IntakeRequestEntity request = id == null ? null : requestMapper.lockById(id);
        if (request == null) {
            throw new IllegalArgumentException("需求单不存在");
        }
        return request;
    }

    /** 访问规则：提出人、任何一轮出现过的审批人、同意驳回过的人、有需求查看权限的人，四者之一。 */
    private void requireAccess(IntakeRequestEntity request, SysUserEntity user) {
        String userName = user.getUserName();
        if (userName.equals(request.getApplicantUserName())
                || requestMapper.existsApprover(request.getId(), userName)
                || requestMapper.existsHandler(request.getId(), userName)) {
            return;
        }
        requirePermission(userName, PERMISSION_RECORD_VIEW, ACCESS_DENIED);
    }

    private static String normalizeScope(String scope) {
        String normalized = trimToNull(scope);
        normalized = normalized == null ? SCOPE_MINE : normalized.toLowerCase(Locale.ROOT);
        if (!SCOPE_MINE.equals(normalized) && !SCOPE_PENDING.equals(normalized) && !SCOPE_HANDLED.equals(normalized)) {
            throw new IllegalArgumentException("需求单范围不支持：" + scope);
        }
        return normalized;
    }

    private static String scopeLabel(String scope) {
        return switch (scope) {
            case SCOPE_PENDING -> "待我审批";
            case SCOPE_HANDLED -> "我已处理的";
            default -> "我的需求单";
        };
    }

    private static String resultKey(Long requestId, int roundNo, String recipient) {
        return "INTAKE_REQUEST:RESULT:" + requestId + ":" + roundNo + ":" + recipient;
    }

    private List<IntakeRequestSummaryResponse> summaries(List<IntakeRequestEntity> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, String> names = displayNames();
        Map<String, String> lineNames = businessLineNames();
        List<Long> approvingIds = new ArrayList<>();
        Map<Long, IntakeRequestEntity> byId = new HashMap<>();
        for (IntakeRequestEntity row : rows) {
            byId.put(row.getId(), row);
            if (IntakeRequestEntity.STATUS_APPROVING.equals(row.getStatus())) {
                approvingIds.add(row.getId());
            }
        }
        Map<Long, Integer> currentSeqs = new HashMap<>();
        Map<Long, String> currentNames = new HashMap<>();
        if (!approvingIds.isEmpty()) {
            // 只有审批中的单才有「当前节点」：取当前轮（轮次号等于 roundCount）的当前节点名。
            List<Long> currentRoundIds = new ArrayList<>();
            Map<Long, IntakeRequestRoundEntity> currentRounds = new HashMap<>();
            for (IntakeRequestRoundEntity round : requestMapper.findRoundsByRequestIds(approvingIds)) {
                IntakeRequestEntity row = byId.get(round.getRequestId());
                if (row != null && Objects.equals(row.getRoundCount(), round.getRoundNo())) {
                    currentRounds.put(round.getRequestId(), round);
                    currentRoundIds.add(round.getId());
                }
            }
            Map<String, String> nodeNames = nodeNames(currentRoundIds);
            for (Long requestId : approvingIds) {
                IntakeRequestRoundEntity round = currentRounds.get(requestId);
                if (round == null || round.getCurrentNodeSeq() == null) {
                    continue;
                }
                currentSeqs.put(requestId, round.getCurrentNodeSeq());
                currentNames.put(requestId, nodeNames.get(round.getId() + ":" + round.getCurrentNodeSeq()));
            }
        }
        return rows.stream().map(row -> summaryOf(row, names,
                lineNames.getOrDefault(row.getBusinessLineCode(), row.getBusinessLineCode()),
                currentSeqs.get(row.getId()), currentNames.get(row.getId()))).toList();
    }

    /** 一页里各轮次各节点的名字，键是「轮次 ID:节点序号」。 */
    private Map<String, String> nodeNames(List<Long> roundIds) {
        if (roundIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new HashMap<>();
        for (IntakeRequestNodeEntity node : requestMapper.findNodesByRoundIds(roundIds)) {
            names.put(node.getRoundId() + ":" + node.getSeq(), node.getName());
        }
        return names;
    }

    private static IntakeRequestSummaryResponse summaryOf(IntakeRequestEntity row, Map<String, String> names,
                                                          String lineName, Integer currentNodeSeq,
                                                          String currentNodeName) {
        return new IntakeRequestSummaryResponse(
                row.getId(),
                row.getRequestNo(),
                row.getRequirementType(),
                row.getTitle(),
                row.getSubsidiary(),
                row.getBusinessLineCode(),
                lineName,
                row.getDevOwnerUserName(),
                names.get(row.getDevOwnerUserName()),
                row.getQualityOwnerUserName(),
                names.get(row.getQualityOwnerUserName()),
                row.getExpectedDate(),
                row.getEstimatedEffort(),
                row.getEtcBusiness(),
                row.getApplicantUserName(),
                names.get(row.getApplicantUserName()),
                row.getStatus(),
                row.getRoundCount(),
                currentNodeSeq,
                currentNodeName,
                row.getIntakeId(),
                row.getSubmittedAt(),
                row.getUpdatedAt());
    }

    private IntakeRequestDetailResponse detailOf(IntakeRequestEntity request, String userName) {
        Map<String, String> names = displayNames();
        String lineName = businessLineName(request.getBusinessLineCode());
        List<IntakeRequestRoundEntity> rounds = requestMapper.findRounds(request.getId());
        List<IntakeRequestNodeEntity> nodes = rounds.isEmpty() ? List.of()
                : requestMapper.findNodesByRoundIds(rounds.stream().map(IntakeRequestRoundEntity::getId).toList());
        Map<Long, List<String>> approvers = approversOf(nodes);
        Map<Long, IntakeRequestNodeEntity> nodeById = new HashMap<>();
        nodes.forEach(node -> nodeById.put(node.getId(), node));
        Map<Long, List<IntakeRequestDecisionEntity>> decisions = rounds.isEmpty() ? Map.of()
                : requestMapper.findDecisions(rounds.stream().map(IntakeRequestRoundEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(IntakeRequestDecisionEntity::getRoundId));

        IntakeRequestRoundEntity current = currentRoundOf(request, rounds);
        IntakeRequestNodeEntity currentNode = current == null || current.getCurrentNodeSeq() == null ? null
                : nodeOfSeq(nodes.stream().filter(node -> current.getId().equals(node.getRoundId())).toList(),
                current.getCurrentNodeSeq());
        boolean approving = IntakeRequestEntity.STATUS_APPROVING.equals(request.getStatus()) && current != null
                && IntakeRequestRoundEntity.STATUS_APPROVING.equals(current.getStatus()) && currentNode != null;
        IntakeRequestSummaryResponse summary = summaryOf(request, names, lineName,
                approving ? current.getCurrentNodeSeq() : null, approving ? currentNode.getName() : null);

        List<String> allowed = new ArrayList<>();
        boolean applicant = userName.equals(request.getApplicantUserName());
        if (applicant && IntakeRequestEntity.STATUS_APPROVING.equals(request.getStatus())) {
            allowed.add(ACTION_WITHDRAW);
        }
        if (applicant && RESUBMITTABLE.contains(request.getStatus())) {
            allowed.add(ACTION_RESUBMIT);
        }
        // 会签节点里已经同意过的人不再给同意、驳回按钮：节点还在等别人，但他在这个节点已经没有可做的了。
        boolean decidedCurrentNode = approving && decisions.getOrDefault(current.getId(), List.of()).stream()
                .anyMatch(decision -> currentNode.getId().equals(decision.getNodeId())
                        && userName.equals(decision.getUserName()));
        if (approving && !decidedCurrentNode
                && approvers.getOrDefault(currentNode.getId(), List.of()).contains(userName)) {
            allowed.add(ACTION_APPROVE);
            allowed.add(ACTION_REJECT);
        }

        return new IntakeRequestDetailResponse(
                summary.id(),
                summary.requestNo(),
                summary.requirementType(),
                summary.title(),
                request.getSummary(),
                summary.subsidiary(),
                summary.businessLineCode(),
                lineName,
                summary.devOwnerUserName(),
                summary.devOwnerName(),
                summary.qualityOwnerUserName(),
                summary.qualityOwnerName(),
                summary.expectedDate(),
                summary.estimatedEffort(),
                summary.etcBusiness(),
                request.getRemark(),
                summary.applicantUserName(),
                summary.applicantName(),
                summary.status(),
                summary.roundCount(),
                summary.currentNodeSeq(),
                summary.currentNodeName(),
                summary.intakeId(),
                summary.submittedAt(),
                summary.updatedAt(),
                attachmentsOf(request.getId()),
                rounds.stream()
                        .map(round -> roundOf(round, nodes, approvers, nodeById, names,
                                decisions.getOrDefault(round.getId(), List.of())))
                        .toList(),
                progressOf(request, names),
                List.copyOf(allowed));
    }

    private static IntakeRequestRoundResponse roundOf(IntakeRequestRoundEntity round, List<IntakeRequestNodeEntity> nodes,
                                                      Map<Long, List<String>> approvers,
                                                      Map<Long, IntakeRequestNodeEntity> nodeById,
                                                      Map<String, String> names,
                                                      List<IntakeRequestDecisionEntity> decisions) {
        return new IntakeRequestRoundResponse(
                round.getRoundNo(),
                round.getFlowId(),
                round.getStatus(),
                round.getCurrentNodeSeq(),
                round.getSubmittedAt(),
                round.getFinishedAt(),
                nodes.stream().filter(node -> round.getId().equals(node.getRoundId()))
                        .map(node -> new IntakeRequestNodeResponse(
                                node.getSeq(),
                                node.getName(),
                                node.getApproveMode(),
                                node.getApproverSource(),
                                node.getStatus(),
                                node.getStartedAt(),
                                node.getFinishedAt(),
                                approvers.getOrDefault(node.getId(), List.of()).stream()
                                        .map(userName -> new IntakeUserRef(userName, names.getOrDefault(userName, userName)))
                                        .toList()))
                        .toList(),
                decisions.stream().map(decision -> {
                    IntakeRequestNodeEntity node = decision.getNodeId() == null ? null : nodeById.get(decision.getNodeId());
                    return new IntakeRequestDecisionResponse(
                            decision.getId(),
                            node == null ? null : node.getSeq(),
                            node == null ? null : node.getName(),
                            decision.getUserName(),
                            names.getOrDefault(decision.getUserName(), decision.getUserName()),
                            decision.getAction(),
                            decision.getOpinion(),
                            decision.getCreatedAt());
                }).toList());
    }

    /** 附件清单。下载地址指向需求单自己的下载接口：通用附件接口要求需求查看权限，提出人没有。 */
    private List<AttachmentResponse> attachmentsOf(Long requestId) {
        return attachmentService.listIntakeRequestFiles(requestId).stream()
                .map(entity -> new AttachmentResponse(
                        entity.getId(),
                        "附件",
                        entity.getFileName(),
                        entity.getContentType(),
                        "/api/intake-requests/" + requestId + "/attachments/" + entity.getId(),
                        previewable(entity.getFileName(), entity.getContentType()),
                        entity.getCreatedAt()))
                .toList();
    }

    /**
     * 研发进度：审批通过并生成需求后才有，只取关联需求的过程信息，不带需求正文和别的附件。
     * 需求读不到（已删除等）时为空，不影响看需求单。
     */
    private IntakeRequestProgress progressOf(IntakeRequestEntity request, Map<String, String> names) {
        if (!IntakeRequestEntity.STATUS_APPROVED.equals(request.getStatus()) || request.getIntakeId() == null) {
            return null;
        }
        IntakeDetailResponse intake;
        try {
            intake = intakeService.detail(request.getIntakeId());
        } catch (RuntimeException ex) {
            // 异常信息里可能带需求内容，只记 ID 和异常类型。
            log.warn("研发进度读取失败，需求单 ID={}，需求 ID={}，异常={}", request.getId(), request.getIntakeId(),
                    ex.getClass().getSimpleName());
            return null;
        }
        if (intake == null) {
            return null;
        }
        IntakeProcessInfoResponse info = intake.processInfo();
        Map<String, String> values = info == null || info.values() == null ? Map.of() : info.values();
        IntakeStructuredData structured = intake.structuredData();
        return new IntakeRequestProgress(
                intake.demandStatus(),
                structured == null ? null : structured.requirementType(),
                structured == null ? null : structured.requirementName(),
                intake.developmentOwnerUserName(),
                names.get(intake.developmentOwnerUserName()),
                intake.testOwnerUserName(),
                names.get(intake.testOwnerUserName()),
                values.get("totalEstimatedEffort"),
                values.get("actualEffort"),
                values.get("developmentStartedDate"),
                values.get("actualCompletedTime"),
                values.get("releasedTime"));
    }

    /** 与附件服务判断能否预览的规则一致：图片和 PDF。那边是私有方法，这里只能照着写一份。 */
    private static boolean previewable(String fileName, String contentType) {
        String normalizedContentType = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (normalizedContentType.startsWith("image/") || normalizedContentType.equals("application/pdf")) {
            return true;
        }
        String normalizedFileName = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        return PREVIEWABLE.stream().anyMatch(normalizedFileName::endsWith);
    }

    // ---- 当前轮、当前节点 ----

    /** 当前轮：轮次号等于需求单上的 roundCount 的那一轮。 */
    private static IntakeRequestRoundEntity currentRoundOf(IntakeRequestEntity request,
                                                           List<IntakeRequestRoundEntity> rounds) {
        return rounds.stream().filter(round -> Objects.equals(request.getRoundCount(), round.getRoundNo())).findFirst()
                .orElse(null);
    }

    private static IntakeRequestNodeEntity nodeOfSeq(List<IntakeRequestNodeEntity> nodes, Integer seq) {
        return seq == null ? null : nodes.stream().filter(node -> seq.equals(node.getSeq())).findFirst().orElse(null);
    }

    /** 节点 ID → 审批人账号，保持入库顺序。没有节点时不查库：IN () 不是合法 SQL。 */
    private Map<Long, List<String>> approversOf(List<IntakeRequestNodeEntity> nodes) {
        if (nodes.isEmpty()) {
            return Map.of();
        }
        return requestMapper.findNodeApprovers(nodes.stream().map(IntakeRequestNodeEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(IntakeRequestNodeApproverEntity::getNodeId, LinkedHashMap::new,
                        Collectors.mapping(IntakeRequestNodeApproverEntity::getUserName, Collectors.toList())));
    }

    // ---- 站内信 ----

    /** 进入某个节点时，给这个节点的全部审批人各发一条站内信，跳到「待我审批」并定位这张单。 */
    private static List<Notice> nodeNotices(IntakeRequestEntity request, int roundNo, Integer seq, String nodeName,
                                            List<String> approvers) {
        String content = "需求单 " + request.getRequestNo() + "「" + abbreviate(request.getTitle()) + "」当前在节点「"
                + nodeName + "」，等你审批。";
        return approvers.stream().distinct().map(approver -> new Notice(
                request.getId(),
                approver,
                "需求单 " + request.getRequestNo() + " 待你审批",
                content,
                "INTAKE_REQUEST:" + request.getId() + ":" + roundNo + ":" + seq + ":" + approver,
                "/demands/pending-approvals?requestId=" + request.getId())).toList();
    }

    /**
     * 站内信登记到事务提交之后才发：回滚了就不发，避免「审批没成功却收到待办」。
     * 没有事务时（被别的代码直接调用）立刻发。
     */
    private void notifyAfterCommit(String businessLineCode, List<Notice> notices) {
        if (notices.isEmpty()) {
            return;
        }
        Runnable send = () -> notices.forEach(notice -> send(notice, businessLineCode));
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send.run();
            }
        });
    }

    /**
     * 一条发失败不影响其他条，也不向调用方抛：主流程已经提交了。
     * 提交后原事务的连接还没归还，写站内信用新事务，不沿用已提交事务的连接。日志里不写需求单内容和接收人。
     */
    private void send(Notice notice, String businessLineCode) {
        try {
            noticeTransaction.executeWithoutResult(status -> notificationService.createSystemNotification(
                    notice.recipient(), NOTIFICATION_TYPE, notice.title(), notice.content(), businessLineCode, null,
                    notice.dedupeKey(), notice.targetPath()));
        } catch (RuntimeException ex) {
            log.warn("需求单站内信发送失败，需求单 ID={}，异常={}", notice.requestId(), ex.getClass().getSimpleName());
        }
    }

    // ---- 账号、业务线、权限 ----

    /** 登录人必须是启用账号。鉴权过滤器每个请求都查过一次，这里再确认一次，是为了不依赖调用入口。 */
    private SysUserEntity requireUser(String operator) {
        String userName = trimToNull(operator);
        if (userName == null) {
            throw new IllegalArgumentException("用户不能为空");
        }
        SysUserEntity user = permissions.requireActiveUser(userName);
        if (user == null || trimToNull(user.getUserName()) == null) {
            throw new IllegalArgumentException("用户不存在");
        }
        return user;
    }

    private void requirePermission(String userName, String permissionCode, String deniedMessage) {
        SysUserEntity user = permissions.requireActiveUser(userName);
        List<String> codes = user == null ? List.of() : permissions.permissionCodes(user.getId());
        if (codes == null || !codes.contains(permissionCode)) {
            throw new AccessDeniedException(deniedMessage);
        }
    }

    /** 启用账号的显示名，按账号名索引。没有显示名的用账号本身。 */
    private Map<String, String> displayNames() {
        Map<String, String> names = new HashMap<>();
        for (UserOptionResponse user : userMapper.findActiveUsers()) {
            if (user.userName() != null) {
                names.putIfAbsent(user.userName(), displayNameOf(user));
            }
        }
        return names;
    }

    private static String displayNameOf(UserOptionResponse user) {
        String displayName = trimToNull(user.displayName());
        return displayName == null ? user.userName() : displayName;
    }

    /** 「该节点已由某某处理」里的姓名：只在报错时查一次账号表，查不到用账号本身。 */
    private String displayName(String userName) {
        return userMapper.findActiveUsers().stream()
                .filter(user -> userName.equals(user.userName()))
                .map(IntakeRequestService::displayNameOf)
                .findFirst().orElse(userName);
    }

    /** 列表用：业务线编码 → 名称，一次查全（含已停用的，旧需求单上还要显示名称）。 */
    private Map<String, String> businessLineNames() {
        Map<String, String> names = new HashMap<>();
        for (BusinessLineEntity line : businessLineMapper.findAll(null)) {
            if (line.getBusinessLineCode() != null && trimToNull(line.getBusinessLineName()) != null) {
                names.putIfAbsent(line.getBusinessLineCode(), line.getBusinessLineName().trim());
            }
        }
        return names;
    }

    /** 详情用：只查这一条；没有名称时显示编码。 */
    private String businessLineName(String code) {
        BusinessLineEntity line = code == null ? null : businessLineMapper.findByCode(code);
        return line != null && trimToNull(line.getBusinessLineName()) != null ? line.getBusinessLineName().trim() : code;
    }

    private static void requireLength(String value, int limit, String label) {
        if (value != null && value.length() > limit) {
            throw new IllegalArgumentException(label + "不能超过 " + limit + " 字");
        }
    }

    /** 站内信标题和内容有长度上限，需求名称过长时截断；完整名称在需求单里看。 */
    private static String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > NAME_LIMIT ? value.substring(0, NAME_LIMIT) + "…" : value;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
