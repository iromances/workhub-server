package cn.aslight.workhub.controller.skill;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.service.skill.SkillService;
import jakarta.validation.Valid;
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

import java.util.List;

/**
 * 技能中心（REQ-e28a2785，Design 3.3）。看要「技能中心」权限，增改要「维护自己的技能」权限，维护引用要「管理全部技能」权限。
 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {
    private static final String VIEW = "hasAuthority('skill:view')";
    private static final String EDIT = "hasAuthority('skill:edit')";
    private static final String MANAGE = "hasAuthority('skill:manage')";

    private final SkillService service;

    public SkillController(SkillService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize(VIEW)
    public ApiResponse<PageResponse<SkillModels.Summary>> list(@RequestParam(required = false) String scope,
                                                                @RequestParam(required = false) String keyword,
                                                                @RequestParam(required = false) String status,
                                                                @RequestParam(required = false) Integer page,
                                                                @RequestParam(required = false) Integer pageSize,
                                                                Authentication authentication) {
        SkillService.Page result = service.page(scope, keyword, status, page, pageSize, authentication.getName());
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    /** 可以被技能绑定的对象。路径里带固定的一段，写在 {@code /{id}} 前面避免被当成编号。 */
    @GetMapping("/ref-targets")
    @PreAuthorize(MANAGE)
    public ApiResponse<List<SkillModels.RefTargetResponse>> refTargets(Authentication authentication) {
        return ApiResponse.success(service.refTargets(authentication.getName()));
    }

    @GetMapping("/{id}")
    @PreAuthorize(VIEW)
    public ApiResponse<SkillModels.Detail> detail(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.detail(id, authentication.getName()));
    }

    @GetMapping("/{id}/versions")
    @PreAuthorize(VIEW)
    public ApiResponse<List<SkillModels.VersionResponse>> versions(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.listVersions(id, authentication.getName()));
    }

    @GetMapping("/{id}/versions/{versionNo}")
    @PreAuthorize(VIEW)
    public ApiResponse<SkillModels.VersionBodyResponse> versionBody(@PathVariable Long id, @PathVariable Integer versionNo,
                                                                     Authentication authentication) {
        return ApiResponse.success(service.versionBody(id, versionNo, authentication.getName()));
    }

    @GetMapping("/{id}/refs")
    @PreAuthorize(VIEW)
    public ApiResponse<List<SkillModels.RefResponse>> refs(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.listRefs(id, authentication.getName()));
    }

    /** 下载用的完整 SKILL.md。 */
    @GetMapping("/{id}/export")
    @PreAuthorize(VIEW)
    public ApiResponse<String> export(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.export(id, authentication.getName()));
    }

    @PostMapping
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> create(@Valid @RequestBody SkillModels.SaveRequest request, Authentication authentication) {
        return ApiResponse.success(service.create(request, authentication.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> update(@PathVariable Long id, @Valid @RequestBody SkillModels.UpdateRequest request,
                                                  Authentication authentication) {
        return ApiResponse.success(service.update(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> setStatus(@PathVariable Long id, @Valid @RequestBody SkillModels.StatusRequest request,
                                                      Authentication authentication) {
        return ApiResponse.success(service.setStatus(id, request.status(), request.expectedVersion(), authentication.getName()));
    }

    @PostMapping("/{id}/publish")
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> publish(@PathVariable Long id, @Valid @RequestBody SkillModels.VersionRequest request,
                                                   Authentication authentication) {
        return ApiResponse.success(service.publish(id, request.expectedVersion(), authentication.getName()));
    }

    @PostMapping("/{id}/copy")
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> copy(@PathVariable Long id,
                                                @Valid @RequestBody(required = false) SkillModels.CopyRequest request,
                                                Authentication authentication) {
        return ApiResponse.success(service.copy(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/rollback")
    @PreAuthorize(EDIT)
    public ApiResponse<SkillModels.Detail> rollback(@PathVariable Long id, @Valid @RequestBody SkillModels.RollbackRequest request,
                                                     Authentication authentication) {
        return ApiResponse.success(service.rollback(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/refs")
    @PreAuthorize(MANAGE)
    public ApiResponse<List<SkillModels.RefResponse>> addRef(@PathVariable Long id, @Valid @RequestBody SkillModels.RefRequest request,
                                                              Authentication authentication) {
        return ApiResponse.success(service.addRef(id, request, authentication.getName()));
    }

    @DeleteMapping("/{id}/refs/{refId}")
    @PreAuthorize(MANAGE)
    public ApiResponse<List<SkillModels.RefResponse>> removeRef(@PathVariable Long id, @PathVariable Long refId,
                                                                 Authentication authentication) {
        return ApiResponse.success(service.removeRef(id, refId, authentication.getName()));
    }
}
