package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.service.test.TestAutoExecuteService;
import cn.aslight.workhub.service.test.TestDefectService;
import cn.aslight.workhub.service.test.TestRoundGateService;
import cn.aslight.workhub.service.test.TestRoundService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 测试轮次（REQ-e28a2785，Design 3.3、3.4）。看轮次要「测试轮次查看」，建轮次、加用例、记结果、传截图、提缺陷要
 * 「测试轮次操作」，关闭出报告要「测试轮次关闭」，自动执行的开关和启动要「测试自动执行」。
 */
@RestController
@RequestMapping("/api/test")
public class TestRoundController {
    private static final String VIEW = "hasAuthority('test:round:view')";
    private static final String OPERATE = "hasAuthority('test:round:operate')";
    private static final String CLOSE = "hasAuthority('test:round:close')";
    private static final String AUTO_EXECUTE = "hasAuthority('test:auto-execute')";
    /** 门禁预检在需求列表点「测试通过」时用：能推进阶段的人不一定有测试权限。 */
    private static final String GATE = "hasAnyAuthority('test:round:view','intake:stage:operate')";

    private final TestRoundService rounds;
    private final TestAutoExecuteService autoExecute;
    private final TestDefectService defects;
    private final TestRoundGateService gate;

    public TestRoundController(TestRoundService rounds, TestAutoExecuteService autoExecute, TestDefectService defects,
                               TestRoundGateService gate) {
        this.rounds = rounds;
        this.autoExecute = autoExecute;
        this.defects = defects;
        this.gate = gate;
    }

    /** 某个需求的全部轮次，新的在前。 */
    @GetMapping("/rounds")
    @PreAuthorize(VIEW)
    public ApiResponse<List<TestRoundModels.Summary>> list(@RequestParam Long intakeId, Authentication authentication) {
        return ApiResponse.success(rounds.list(intakeId, authentication.getName()));
    }

    /** 「测试通过」门禁预检：现在能不能点，不能的话卡在哪、能不能填理由放行。 */
    @GetMapping("/intakes/{intakeId}/test-gate")
    @PreAuthorize(GATE)
    public ApiResponse<TestRoundModels.GateResult> testGate(@PathVariable Long intakeId) {
        return ApiResponse.success(gate.check(intakeId));
    }

    @GetMapping("/rounds/{id}")
    @PreAuthorize(VIEW)
    public ApiResponse<TestRoundModels.Detail> detail(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(rounds.detail(id, authentication.getName()));
    }

    @PostMapping("/rounds")
    @PreAuthorize(OPERATE)
    public ApiResponse<TestRoundModels.Summary> create(@Valid @RequestBody TestRoundModels.CreateRequest request,
                                                       Authentication authentication) {
        return ApiResponse.success(rounds.create(request, authentication.getName()));
    }

    /** 加用例，回归轮可以带入上一轮没通过的。返回实际加进去的条数。 */
    @PostMapping("/rounds/{id}/cases")
    @PreAuthorize(OPERATE)
    public ApiResponse<Integer> addCases(@PathVariable Long id, @Valid @RequestBody TestRoundModels.CaseAddRequest request,
                                         Authentication authentication) {
        return ApiResponse.success(rounds.addCases(id, request, authentication.getName()));
    }

    @PutMapping("/rounds/{id}/cases/{roundCaseId}/result")
    @PreAuthorize(OPERATE)
    public ApiResponse<TestRoundModels.RoundCase> setResult(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                             @Valid @RequestBody TestRoundModels.ResultRequest request,
                                                             Authentication authentication) {
        return ApiResponse.success(rounds.setResult(id, roundCaseId, request, authentication.getName()));
    }

    /** 指派；传空是取消指派。 */
    @PutMapping("/rounds/{id}/cases/{roundCaseId}/assignee")
    @PreAuthorize(OPERATE)
    public ApiResponse<TestRoundModels.RoundCase> setAssignee(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                               @Valid @RequestBody TestRoundModels.AssigneeRequest request,
                                                               Authentication authentication) {
        return ApiResponse.success(rounds.setAssignee(id, roundCaseId, request, authentication.getName()));
    }

    @GetMapping("/rounds/{id}/cases/{roundCaseId}/evidence")
    @PreAuthorize(VIEW)
    public ApiResponse<List<AttachmentResponse>> listEvidence(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                               Authentication authentication) {
        return ApiResponse.success(rounds.listEvidence(id, roundCaseId, authentication.getName()));
    }

    /** 传截图证据：一条用例最多 6 张，单张不超过 20MB。返回这条用例现在的全部证据。 */
    @PostMapping(value = "/rounds/{id}/cases/{roundCaseId}/evidence", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(OPERATE)
    public ApiResponse<List<AttachmentResponse>> uploadEvidence(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                                 @RequestParam("file") MultipartFile file,
                                                                 Authentication authentication) {
        return ApiResponse.success(rounds.uploadEvidence(id, roundCaseId, file, authentication.getName()));
    }

    @DeleteMapping("/rounds/{id}/cases/{roundCaseId}/evidence/{attachmentId}")
    @PreAuthorize(OPERATE)
    public ApiResponse<List<AttachmentResponse>> deleteEvidence(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                                 @PathVariable Long attachmentId,
                                                                 Authentication authentication) {
        return ApiResponse.success(rounds.deleteEvidence(id, roundCaseId, attachmentId, authentication.getName()));
    }

    /** 一键提缺陷：失败或阻塞的用例生成一张迭代工单，同一条用例只能提一张。 */
    @PostMapping("/rounds/{id}/cases/{roundCaseId}/defect")
    @PreAuthorize(OPERATE)
    public ApiResponse<TestRoundModels.DefectResponse> reportDefect(@PathVariable Long id, @PathVariable Long roundCaseId,
                                                                     Authentication authentication) {
        return ApiResponse.success(defects.report(id, roundCaseId, authentication.getName()));
    }

    /** 自动执行面板：进度、两个开关、能交给她的员工。 */
    @GetMapping("/rounds/{id}/execution")
    @PreAuthorize(VIEW)
    public ApiResponse<TestRoundModels.ExecutionProgress> execution(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(autoExecute.execution(id, authentication.getName()));
    }

    @PutMapping("/rounds/{id}/auto-execute-switch")
    @PreAuthorize(AUTO_EXECUTE)
    public ApiResponse<TestRoundModels.Summary> setSwitch(@PathVariable Long id,
                                                           @Valid @RequestBody TestRoundModels.AutoExecuteSwitchRequest request,
                                                           Authentication authentication) {
        return ApiResponse.success(autoExecute.setSwitch(id, request.enabled(), request.expectedVersion(), authentication.getName()));
    }

    /** 启动自动执行：把还没出结果的用例交给所选员工。 */
    @PostMapping("/rounds/{id}/auto-execute")
    @PreAuthorize(AUTO_EXECUTE)
    public ApiResponse<TestRoundModels.Summary> start(@PathVariable Long id,
                                                      @Valid @RequestBody TestRoundModels.AutoExecuteRequest request,
                                                      Authentication authentication) {
        return ApiResponse.success(autoExecute.start(id, request, authentication.getName()));
    }

    /** 关闭并出报告。关闭后结果和截图不能再改。 */
    @PostMapping("/rounds/{id}/close")
    @PreAuthorize(CLOSE)
    public ApiResponse<TestRoundModels.Detail> close(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(rounds.close(id, authentication.getName()));
    }
}
