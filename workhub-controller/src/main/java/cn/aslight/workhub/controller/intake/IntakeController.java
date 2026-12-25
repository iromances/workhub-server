package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisChatRequest;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisConfirmResponse;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisDraftUpdateRequest;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisOwnerUpdateRequest;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisResponse;
import cn.aslight.workhub.model.intake.DevelopmentZentaoSyncResponse;
import cn.aslight.workhub.model.intake.IntakeAiDevelopmentResponse;
import cn.aslight.workhub.model.intake.IntakeApprovalCodeUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeSubmitTestConfirmRequest;
import cn.aslight.workhub.model.intake.IntakeSubmitTestReviewResponse;
import cn.aslight.workhub.model.intake.IntakeBoardResponse;
import cn.aslight.workhub.model.intake.IntakeBusinessLineUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeAiAgentUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeDashboardResponse;
import cn.aslight.workhub.model.intake.IntakeDevelopmentBranchRequest;
import cn.aslight.workhub.model.intake.IntakeClarificationAnalysisResponse;
import cn.aslight.workhub.model.intake.IntakeClarificationReplyRequest;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeProcessInfoResponse;
import cn.aslight.workhub.model.intake.IntakeProcessInfoUpdateRequest;
import cn.aslight.workhub.model.intake.IntakePauseRequest;
import cn.aslight.workhub.model.intake.IntakePriorityUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeRequirementFolderResponse;
import cn.aslight.workhub.model.intake.IntakeRequirementTypeUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.model.intake.IntakeStageRollbackRequest;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeTodoCreateRequest;
import cn.aslight.workhub.model.intake.IntakeTodoResponse;
import cn.aslight.workhub.model.intake.IntakeTodoStatusRequest;
import cn.aslight.workhub.model.intake.IntakeTodoUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeUploadRequest;
import cn.aslight.workhub.model.intake.IntakeZentaoLinkRequest;
import cn.aslight.workhub.service.intake.DevelopmentAnalysisService;
import cn.aslight.workhub.service.intake.DevelopmentPlanFolderService;
import cn.aslight.workhub.service.intake.IntakeClarificationAnalysisService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.intake.IntakeTodoService;
import cn.aslight.workhub.service.intake.RequirementFolderService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import java.util.List;

/**
 * 待整理箱接口控制器。
 */
@RestController
@RequestMapping({"/api/intake-records", "/api/intake"})
public class IntakeController {

    @org.springframework.beans.factory.annotation.Value("${workhub.desktop.open-folder-enabled:false}")
    private boolean openFolderEnabled;

    @GetMapping("/desktop-capabilities")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<java.util.Map<String, Boolean>> desktopCapabilities() {
        return ApiResponse.success(java.util.Map.of("openFolderEnabled", openFolderEnabled));
    }

    private void requireDesktopAccess() {
        if (!openFolderEnabled) {
            throw new org.springframework.security.access.AccessDeniedException("当前部署未启用打开本机文件夹");
        }
    }

    private final IntakeService intakeService;
    private final DevelopmentAnalysisService developmentAnalysisService;
    private final IntakeClarificationAnalysisService intakeClarificationAnalysisService;
    private final RequirementFolderService requirementFolderService;
    private final DevelopmentPlanFolderService developmentPlanFolderService;
    private final IntakeTodoService intakeTodoService;
    private final cn.aslight.workhub.service.intake.IntakeAiDevelopmentService intakeAiDevelopmentService;
    private final cn.aslight.workhub.service.intake.IntakeSubmitTestReviewService intakeSubmitTestReviewService;

    @Autowired
    public IntakeController(IntakeService intakeService,
                            DevelopmentAnalysisService developmentAnalysisService,
                            IntakeClarificationAnalysisService intakeClarificationAnalysisService,
                            RequirementFolderService requirementFolderService,
                            DevelopmentPlanFolderService developmentPlanFolderService,
                            IntakeTodoService intakeTodoService,
                            cn.aslight.workhub.service.intake.IntakeAiDevelopmentService intakeAiDevelopmentService,
                            cn.aslight.workhub.service.intake.IntakeSubmitTestReviewService intakeSubmitTestReviewService) {
        this.intakeService = intakeService;
        this.developmentAnalysisService = developmentAnalysisService;
        this.intakeClarificationAnalysisService = intakeClarificationAnalysisService;
        this.requirementFolderService = requirementFolderService;
        this.developmentPlanFolderService = developmentPlanFolderService;
        this.intakeTodoService = intakeTodoService;
        this.intakeAiDevelopmentService = intakeAiDevelopmentService;
        this.intakeSubmitTestReviewService = intakeSubmitTestReviewService;
    }

    IntakeController(IntakeService intakeService,
                     DevelopmentAnalysisService developmentAnalysisService) {
        this(intakeService, developmentAnalysisService, null, null, null, null, null, null);
    }

    IntakeController(IntakeService intakeService,
                     DevelopmentAnalysisService developmentAnalysisService,
                     IntakeTodoService intakeTodoService) {
        this(intakeService, developmentAnalysisService, null, null, null, intakeTodoService, null, null);
    }

    /**
     * 查询列表数据。
     *
     * @return 列表结果
     */
    @GetMapping
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<PageResponse<IntakeSummaryResponse>> list(@RequestParam(required = false) String status,
                                                                 @RequestParam(required = false) String requirementName,
                                                                 @RequestParam(required = false) String approvalCode,
                                                                 @RequestParam(required = false) String proposerName,
                                                                 @RequestParam(required = false) String developmentOwnerUserName,
                                                                 @RequestParam(required = false) String businessLine,
                                                                 @RequestParam(required = false) String requirementType,
                                                                 @RequestParam(required = false) String demandStatus,
                                                                 @RequestParam(required = false) String releasedStartDate,
                                                                 @RequestParam(required = false) String releasedEndDate,
                                                                 @RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "10") int pageSize,
                                                                 @RequestParam(required = false) String keyword,
                                                                 Authentication authentication) {
        // 把当前登录人传进去，列表每一行才能带上 TA 能做哪些阶段动作（REQ-d4ba7da5）。
        var result = intakeService.page(status, requirementName, approvalCode, proposerName, developmentOwnerUserName,
                businessLine, requirementType, demandStatus, releasedStartDate, releasedEndDate, page, pageSize,
                authentication == null ? null : authentication.getName(), keyword);
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    /**
     * 查询工作台需求统计。
     *
     * @param demandType 业务线统计需求类型过滤
     * @return 工作台统计结果
     */
    @GetMapping("/dashboard")
    @PreAuthorize("hasAuthority('dashboard:view') or hasAuthority('intake:record:view')")
    public ApiResponse<IntakeDashboardResponse> dashboard(@RequestParam(required = false, defaultValue = "ALL") String demandType) {
        return ApiResponse.success(intakeService.dashboard(demandType));
    }

    /**
     * 查询需求看板：按负责人维度聚合在负责的需求。
     *
     * @param includeClosed 是否包含已完成、终止关闭的终态需求
     * @param groupBy 聚合维度：demandOwner（默认，按需求研发负责人）或 taskOwner（按任务项负责人）
     * @return 需求看板数据
     */
    @GetMapping("/board")
    @PreAuthorize("hasAuthority('intake:board:view')")
    public ApiResponse<IntakeBoardResponse> board(@RequestParam(required = false, defaultValue = "false") boolean includeClosed,
                                                  @RequestParam(required = false, defaultValue = "demandOwner") String groupBy) {
        return ApiResponse.success(intakeService.board(includeClosed, groupBy));
    }

    /**
     * 查询详情数据。
     *
     * @param id 业务 ID
     * @param recordView 是否记录查看历史
     * @param authentication 当前认证信息
     * @return 详情结果
     */
    @GetMapping("/{id}/process-info")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeProcessInfoResponse> processInfo(@PathVariable Long id) {
        return ApiResponse.success(intakeService.processInfo(id));
    }

    @PostMapping("/{id}/process-info")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeProcessInfoResponse> updateProcessInfo(@PathVariable Long id,
                                                                  @RequestBody IntakeProcessInfoUpdateRequest request,
                                                                  Authentication authentication) {
        return ApiResponse.success(intakeService.updateProcessInfo(id, request, authentication.getName()));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<IntakeDetailResponse> detail(@PathVariable Long id,
                                                    @RequestParam(defaultValue = "true") boolean recordView,
                                                    Authentication authentication) {
        return ApiResponse.success(intakeService.detail(id, authentication == null ? null : authentication.getName(), recordView));
    }

    /**
     * 暂停需求。
     *
     * @param id 需求 ID
     * @param request 暂停请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/pause")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeDetailResponse> pauseDemand(@PathVariable Long id,
                                                         @Valid @RequestBody IntakePauseRequest request,
                                                         Authentication authentication) {
        return ApiResponse.success(intakeService.pauseDemand(id, request, authentication.getName()));
    }

    /**
     * 恢复暂停中的需求。
     *
     * @param id 需求 ID
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/resume")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeDetailResponse> resumeDemand(@PathVariable Long id,
                                                          Authentication authentication) {
        return ApiResponse.success(intakeService.resumeDemand(id, authentication.getName()));
    }

    /**
     * 查询需求待办列表。
     *
     * @param id 需求 ID
     * @return 待办列表
     */
    @GetMapping("/{id}/todos")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<PageResponse<IntakeTodoResponse>> listTodos(@PathVariable Long id) {
        List<IntakeTodoResponse> items = intakeTodoService.list(id);
        return ApiResponse.success(new PageResponse<>(items.size(), items));
    }

    /**
     * 新增需求待办。
     *
     * @param id 需求 ID
     * @param request 新增请求
     * @param authentication 当前认证信息
     * @return 新增后的待办
     */
    @PostMapping("/{id}/todos")
    @PreAuthorize("hasAuthority('intake:todo:manage')")
    public ApiResponse<IntakeTodoResponse> createTodo(@PathVariable Long id,
                                                      @Valid @RequestBody IntakeTodoCreateRequest request,
                                                      Authentication authentication) {
        return ApiResponse.success(intakeTodoService.create(id, request, authentication.getName()));
    }

    /**
     * 更新需求待办内容。
     *
     * @param id 需求 ID
     * @param todoId 待办 ID
     * @param request 更新请求
     * @param authentication 当前认证信息
     * @return 更新后的待办
     */
    @PutMapping("/{id}/todos/{todoId}")
    @PreAuthorize("hasAuthority('intake:todo:manage')")
    public ApiResponse<IntakeTodoResponse> updateTodo(@PathVariable Long id,
                                                      @PathVariable Long todoId,
                                                      @Valid @RequestBody IntakeTodoUpdateRequest request,
                                                      Authentication authentication) {
        return ApiResponse.success(intakeTodoService.update(id, todoId, request, authentication.getName()));
    }

    /**
     * 更新需求待办处理状态和处理结果。
     *
     * @param id 需求 ID
     * @param todoId 待办 ID
     * @param request 状态请求
     * @param authentication 当前认证信息
     * @return 更新后的待办
     */
    @PostMapping("/{id}/todos/{todoId}/status")
    @PreAuthorize("hasAuthority('intake:todo:manage')")
    public ApiResponse<IntakeTodoResponse> updateTodoStatus(@PathVariable Long id,
                                                            @PathVariable Long todoId,
                                                            @Valid @RequestBody IntakeTodoStatusRequest request,
                                                            Authentication authentication) {
        return ApiResponse.success(intakeTodoService.updateStatus(id, todoId, request, authentication.getName()));
    }

    /**
     * 保存需求待办截图变更：删除指定截图并追加新截图。
     *
     * @param id 需求 ID
     * @param todoId 待办 ID
     * @param files 新增的截图，只接受图片
     * @param removedIds 要删除的截图附件 ID，必须都属于该待办
     * @param authentication 当前认证信息
     * @return 更新后的待办
     */
    @PostMapping(value = "/{id}/todos/{todoId}/screenshots", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('intake:todo:manage')")
    public ApiResponse<IntakeTodoResponse> saveTodoScreenshots(@PathVariable Long id,
                                                               @PathVariable Long todoId,
                                                               @RequestParam(name = "files", required = false) List<MultipartFile> files,
                                                               @RequestParam(name = "removedIds", required = false) List<Long> removedIds,
                                                               Authentication authentication) {
        return ApiResponse.success(intakeTodoService.saveScreenshots(
                id, todoId, files, removedIds, authentication.getName()));
    }

    /**
     * 删除需求待办。
     *
     * @param id 需求 ID
     * @param todoId 待办 ID
     * @param authentication 当前认证信息
     * @return 空响应
     */
    @DeleteMapping("/{id}/todos/{todoId}")
    @PreAuthorize("hasAuthority('intake:todo:manage')")
    public ApiResponse<Void> deleteTodo(@PathVariable Long id,
                                        @PathVariable Long todoId,
                                        Authentication authentication) {
        intakeTodoService.delete(id, todoId, authentication.getName());
        return ApiResponse.success(null);
    }

    /**
     * 创建并打开需求本地文件夹。
     *
     * @param id 待整理记录 ID
     * @return 文件夹路径
     */
    @PostMapping("/{id}/requirement-folder/open")
    @PreAuthorize("hasAuthority('intake:requirement-folder:open')")
    public ApiResponse<IntakeRequirementFolderResponse> openRequirementFolder(@PathVariable Long id) {
        requireDesktopAccess();
        return ApiResponse.success(requirementFolderService.open(id));
    }

    /**
     * 创建并打开知识库开发方案文件夹。
     *
     * @param id 待整理记录 ID
     * @return 文件夹路径
     */
    @PostMapping("/{id}/development-plan-folder/open")
    @PreAuthorize("hasAuthority('intake:development-plan-folder:open')")
    public ApiResponse<IntakeRequirementFolderResponse> openDevelopmentPlanFolder(@PathVariable Long id) {
        requireDesktopAccess();
        return ApiResponse.success(developmentPlanFolderService.open(id));
    }

    /**
     * 通过需求截图和需求附件录入待整理需求。
     *
     * @param request 上传表单
     * @param screenshots 需求截图文件
     * @param attachments 需求附件文件
     * @return 新建后的需求详情
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('intake:record:create')")
    public ApiResponse<IntakeDetailResponse> createUploaded(@Valid @ModelAttribute IntakeUploadRequest request,
                                                            @RequestParam(name = "screenshots", required = false) List<MultipartFile> screenshots,
                                                            @RequestParam(name = "attachments", required = false) List<MultipartFile> attachments) {
        return ApiResponse.success(intakeService.createUploaded(request, screenshots, attachments));
    }

    /**
     * 补充上传需求截图和需求附件。
     *
     * @param id 待整理记录 ID
     * @param screenshots 需求截图文件
     * @param attachments 需求附件文件
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping(value = "/{id}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('intake:attachment:manage') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> appendAttachments(@PathVariable Long id,
                                                               @RequestParam(name = "screenshots", required = false) List<MultipartFile> screenshots,
                                                               @RequestParam(name = "attachments", required = false) List<MultipartFile> attachments,
                                                               Authentication authentication) {
        return ApiResponse.success(intakeService.appendAttachments(id, screenshots, attachments, authentication.getName()));
    }

    /**
     * 删除需求截图或需求附件。
     *
     * @param id 待整理记录 ID
     * @param attachmentId 附件 ID
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @DeleteMapping("/{id}/attachments/{attachmentId}")
    @PreAuthorize("hasAuthority('intake:attachment:manage') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> deleteAttachment(@PathVariable Long id,
                                                              @PathVariable Long attachmentId,
                                                              Authentication authentication) {
        return ApiResponse.success(intakeService.deleteAttachment(id, attachmentId, authentication.getName()));
    }

    /**
     * 替换需求截图或需求附件。
     *
     * @param id 待整理记录 ID
     * @param attachmentId 附件 ID
     * @param file 新文件
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/attachments/{attachmentId}/replace")
    @PreAuthorize("hasAuthority('intake:attachment:manage') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> replaceAttachment(@PathVariable Long id,
                                                               @PathVariable Long attachmentId,
                                                               @RequestParam(name = "file") MultipartFile file,
                                                               Authentication authentication) {
        return ApiResponse.success(intakeService.replaceAttachment(id, attachmentId, file, authentication.getName()));
    }

    /**
     * 重新触发失败需求的截图和附件结构化识别。
     *
     * @param id 待整理记录 ID
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/enrichment/retry")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<IntakeDetailResponse> retryEnrichment(@PathVariable Long id,
                                                             Authentication authentication) {
        return ApiResponse.success(intakeService.retryEnrichment(id, authentication.getName()));
    }

    /**
     * 执行需求阶段动作。
     *
     * @param id 待整理记录 ID
     * @param request 阶段动作请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping(value = "/{id}/stage-actions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeDetailResponse> advanceStage(@PathVariable Long id,
                                                          @RequestBody IntakeStageActionRequest request,
                                                          Authentication authentication) {
        return ApiResponse.success(intakeService.advanceStage(id, request, authentication.getName()));
    }

    /** 阶段回退：退回上一阶段，必填原因写入历史；不触发阶段自动化。 */
    @PostMapping("/{id}/stage-rollback")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeDetailResponse> rollbackStage(@PathVariable Long id,
                                                           @Valid @RequestBody IntakeStageRollbackRequest request,
                                                           Authentication authentication) {
        return ApiResponse.success(intakeService.rollbackStage(id, request, authentication.getName()));
    }

    /**
     * 通过 multipart 执行需求阶段动作，并可选上传阶段产出数据文件。
     *
     * @param id 待整理记录 ID
     * @param request 阶段动作请求
     * @param dataFiles 数据文件
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping(value = "/{id}/stage-actions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeDetailResponse> advanceStageWithFiles(@PathVariable Long id,
                                                                   @ModelAttribute IntakeStageActionRequest request,
                                                                   @RequestParam(name = "dataFiles", required = false) List<MultipartFile> dataFiles,
                                                                   Authentication authentication) {
        return ApiResponse.success(intakeService.advanceStage(id, request, dataFiles, authentication.getName()));
    }

    /**
     * 关联或更新禅道地址。
     *
     * @param id 待整理记录 ID
     * @param request 禅道地址请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/zentao-link")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateZentaoLink(@PathVariable Long id,
                                                              @RequestBody IntakeZentaoLinkRequest request,
                                                              Authentication authentication) {
        return ApiResponse.success(intakeService.updateZentaoLink(id, request, authentication.getName()));
    }

    /**
     * 更新需求审核员（澄清阶段选择，任务负责人默认值）。
     *
    /**
     * 查询需求 AI 分支开发执行状态（设计完成后自动触发）。
     *
     * @param id 待整理记录 ID
     * @return AI 开发执行状态；未触发时 data 为空
     */
    @GetMapping("/{id}/ai-development")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<IntakeAiDevelopmentResponse> aiDevelopmentStatus(@PathVariable Long id) {
        return ApiResponse.success(intakeAiDevelopmentService.detail(id));
    }

    /**
     * 重试失败或尚未创建任务的待执行 AI 分支开发；开发中且无执行记录时视为手动首次启动。
     *
     * @param id 待整理记录 ID
     * @param authentication 当前认证信息
     * @return 重试或启动后的 AI 开发执行状态
     */
    @PostMapping("/{id}/ai-development/retry")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeAiDevelopmentResponse> retryAiDevelopment(@PathVariable Long id,
                                                                       Authentication authentication) {
        return ApiResponse.success(intakeAiDevelopmentService.retry(id, authentication.getName()));
    }

    /**
     * 查询提测 AI 审核状态。
     *
     * @param id 待整理记录 ID
     * @return 审核状态与缺陷清单；未审核时 data 为空
     */
    @GetMapping("/{id}/submit-test-review")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<IntakeSubmitTestReviewResponse> submitTestReviewStatus(@PathVariable Long id) {
        return ApiResponse.success(intakeSubmitTestReviewService.detail(id));
    }

    /**
     * 触发提测 AI 审核（异步执行，前端轮询状态）。
     *
     * @param id 待整理记录 ID
     * @param authentication 当前认证信息
     * @return 当前审核状态
     */
    @PostMapping("/{id}/submit-test-review")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeSubmitTestReviewResponse> startSubmitTestReview(@PathVariable Long id,
                                                                             Authentication authentication) {
        return ApiResponse.success(intakeSubmitTestReviewService.startReview(id, authentication.getName()));
    }

    /**
     * 确认提测：审核通过或人工强制确认后创建禅道测试单并触发测试环境 Jenkins 构建。
     *
     * @param id 待整理记录 ID
     * @param request 提测确认请求
     * @param authentication 当前认证信息
     * @return 提测回执（测试单与构建信息）
     */
    @PostMapping("/{id}/submit-test-review/confirm")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<IntakeSubmitTestReviewResponse> confirmSubmitTest(@PathVariable Long id,
                                                                         @Valid @RequestBody IntakeSubmitTestConfirmRequest request,
                                                                         Authentication authentication) {
        return ApiResponse.success(intakeSubmitTestReviewService.confirmAndSubmit(id, request, authentication.getName()));
    }

    /**
     * 更新研发分支名。
     *
     * @param id 待整理记录 ID
     * @param request 研发分支请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/development-branch")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateDevelopmentBranch(@PathVariable Long id,
                                                                     @RequestBody IntakeDevelopmentBranchRequest request,
                                                                     Authentication authentication) {
        return ApiResponse.success(intakeService.updateDevelopmentBranch(id, request, authentication.getName()));
    }

    /**
     * 修正需求的审批编号。
     *
     * @param id 待整理记录 ID
     * @param request 审批编号请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/approval-code")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateApprovalCode(@PathVariable Long id,
                                                                @RequestBody IntakeApprovalCodeUpdateRequest request,
                                                                Authentication authentication) {
        return ApiResponse.success(intakeService.updateApprovalCode(id, request, authentication.getName()));
    }

    /**
     * 修改需求业务线。
     *
     * @param id 待整理记录 ID
     * @param request 业务线请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    /** 设置或清除需求的开发数字员工（AI 分支开发执行者）。 */
    @PostMapping("/{id}/ai-agent")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateAiAgent(@PathVariable Long id,
                                                           @Valid @RequestBody IntakeAiAgentUpdateRequest request,
                                                           Authentication authentication) {
        return ApiResponse.success(intakeService.updateAiAgent(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/business-line")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateBusinessLine(@PathVariable Long id,
                                                                @Valid @RequestBody IntakeBusinessLineUpdateRequest request,
                                                                Authentication authentication) {
        return ApiResponse.success(intakeService.updateBusinessLine(id, request, authentication.getName()));
    }

    /**
     * 修改需求优先级。
     *
     * @param id 待整理记录 ID
     * @param request 优先级请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/priority")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updatePriority(@PathVariable Long id,
                                                            @RequestBody IntakePriorityUpdateRequest request,
                                                            Authentication authentication) {
        return ApiResponse.success(intakeService.updatePriority(id, request, authentication.getName()));
    }

    /**
     * 修改需求类型。
     *
     * @param id 待整理记录 ID
     * @param request 需求类型请求
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/requirement-type")
    @PreAuthorize("hasAuthority('intake:metadata:update') or hasAuthority('intake:record:update')")
    public ApiResponse<IntakeDetailResponse> updateRequirementType(@PathVariable Long id,
                                                                   @RequestBody IntakeRequirementTypeUpdateRequest request,
                                                                   Authentication authentication) {
        return ApiResponse.success(intakeService.updateRequirementType(id, request, authentication.getName()));
    }

    /**
     * 为数据提取/运维类需求生成 SQL 草稿。
     *
     * <p>接口只生成草稿并保存，不连接数据库、不执行 SQL。</p>
     *
     * @param id 待整理记录 ID
     * @param authentication 当前认证信息
     * @return 更新后的需求详情
     */
    @PostMapping("/{id}/sql-draft")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<IntakeDetailResponse> generateSqlDraft(@PathVariable Long id,
                                                              Authentication authentication) {
        return ApiResponse.success(intakeService.generateSqlDraft(id, authentication.getName()));
    }

    @GetMapping("/{id}/clarification-analysis")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<IntakeClarificationAnalysisResponse> clarificationAnalysis(@PathVariable Long id) {
        return ApiResponse.success(intakeClarificationAnalysisService.detail(id));
    }

    @GetMapping("/{id}/clarification-analysis/history")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<List<IntakeClarificationAnalysisResponse>> clarificationAnalysisHistory(@PathVariable Long id) {
        return ApiResponse.success(intakeClarificationAnalysisService.history(id));
    }

    @PostMapping("/{id}/clarification-analysis")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<IntakeClarificationAnalysisResponse> analyzeClarification(@PathVariable Long id,
                                                                                 Authentication authentication) {
        return ApiResponse.success(intakeClarificationAnalysisService.analyze(id, authentication.getName()));
    }

    @PostMapping("/{id}/clarification-analysis/items/reply")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<IntakeClarificationAnalysisResponse> replyClarificationItem(@PathVariable Long id,
                                                                                  @Valid @RequestBody IntakeClarificationReplyRequest request,
                                                                                  Authentication authentication) {
        return ApiResponse.success(intakeClarificationAnalysisService.reply(id, request, authentication.getName()));
    }

    @GetMapping("/{id}/development-analysis")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<DevelopmentAnalysisResponse> developmentAnalysis(@PathVariable Long id) {
        return ApiResponse.success(developmentAnalysisService.detail(id));
    }

    @GetMapping("/{id}/development-analysis/history")
    @PreAuthorize("hasAuthority('intake:record:view')")
    public ApiResponse<List<DevelopmentAnalysisResponse>> developmentAnalysisHistory(@PathVariable Long id) {
        return ApiResponse.success(developmentAnalysisService.history(id));
    }

    @PostMapping("/{id}/development-analysis")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisResponse> analyzeDevelopment(@PathVariable Long id,
                                                                       @RequestParam(required = false) String businessLine,
                                                                       Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.analyze(id, businessLine, authentication.getName()));
    }

    /** 研发任务同步禅道（独立按钮）：新建/更新/取消，可重复执行；不依赖评估确认状态。 */
    @PostMapping("/{id}/development-analysis/zentao-sync")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentZentaoSyncResponse> syncDevelopmentZentao(@PathVariable Long id,
                                                                            Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.syncZentaoTasks(id, authentication.getName()));
    }

    @PostMapping("/{id}/development-analysis/chat")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisResponse> chatDevelopmentAnalysis(@PathVariable Long id,
                                                                           @Valid @RequestBody DevelopmentAnalysisChatRequest request,
                                                                           Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.chat(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/development-analysis/owners")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisResponse> updateDevelopmentAnalysisOwners(@PathVariable Long id,
                                                                                   @Valid @RequestBody DevelopmentAnalysisOwnerUpdateRequest request,
                                                                                   Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.updateOwners(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/development-analysis/draft")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisResponse> updateDevelopmentAnalysisDraft(@PathVariable Long id,
                                                                                  @Valid @RequestBody DevelopmentAnalysisDraftUpdateRequest request,
                                                                                  Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.updateDraft(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/development-analysis/confirm")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisConfirmResponse> confirmDevelopmentAnalysis(@PathVariable Long id,
                                                                                     Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.confirm(id, authentication.getName()));
    }

    @PostMapping("/{id}/knowledge-archive")
    @PreAuthorize("hasAuthority('intake:ai:operate')")
    public ApiResponse<String> retryKnowledgeArchive(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.retryKnowledgeArchive(id, authentication.getName()));
    }

    @PostMapping("/{id}/zentao-sync")
    @PreAuthorize("hasAuthority('intake:zentao:sync') or hasAuthority('intake:ai:operate')")
    public ApiResponse<DevelopmentAnalysisConfirmResponse> syncZentao(@PathVariable Long id,
                                                                      Authentication authentication) {
        return ApiResponse.success(developmentAnalysisService.syncZentao(id, authentication.getName()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('intake:record:delete')")
    public ApiResponse<Void> delete(@PathVariable Long id, Authentication authentication) {
        intakeService.delete(id, authentication == null ? null : authentication.getName());
        return ApiResponse.success();
    }

}
