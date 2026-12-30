package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ai.AiUseCaseConfigMapper;
import cn.aslight.workhub.dao.skill.SkillMapper;
import cn.aslight.workhub.dao.skill.SkillRefMapper;
import cn.aslight.workhub.dao.skill.SkillVersionMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ai.AiUseCaseConfigRow;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 技能中心（REQ-e28a2785，Design 3.4「技能」）。
 *
 * <p>谁能看、谁能改：私人技能只有作者能看能改；公开技能全员能看，只有作者和有「管理全部技能」权限的人能改、能停用。
 * 不做物理删除，只停用。每次改正文都生成一个新版本；只改名称或「什么时候用」不升版本。</p>
 */
@Service
public class SkillService {
    /** 管理全部技能的权限码。 */
    public static final String MANAGE = "skill:manage";
    /** 列表一次最多返回的条数。 */
    static final int MAX_LIST_ROWS = 1000;
    private static final int MAX_BODY_CHARS = 200_000;
    private static final int MAX_COPIES = 50;
    private static final String STALE = "这个技能刚被别人改过，请刷新后重试";
    private static final String NOT_VISIBLE = "技能不存在，或者你无权查看";
    private static final String CODE_TAKEN_BY_COMPANY = "公开技能里已经有目录名叫「%s」的技能。复制一份、换个目录名再发布";

    private final SkillMapper skills;
    private final SkillVersionMapper versions;
    private final SkillRefMapper refs;
    private final AiUseCaseConfigMapper scenes;
    private final AgentMapper agents;
    private final PermissionContextService permissions;

    public SkillService(SkillMapper skills, SkillVersionMapper versions, SkillRefMapper refs,
                        AiUseCaseConfigMapper scenes, AgentMapper agents, PermissionContextService permissions) {
        this.skills = skills;
        this.versions = versions;
        this.refs = refs;
        this.scenes = scenes;
        this.agents = agents;
        this.permissions = permissions;
    }

    public record Page(long total, List<SkillModels.Summary> items) {
    }

    /**
     * 列表。不传归属时返回「公开技能 + 这个人的私人技能」；{@code pageSize} 不传或不是正数时一次给完（最多一千条）。
     */
    @Transactional(readOnly = true)
    public Page page(String scope, String keyword, String status, Integer page, Integer pageSize, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        String scopeFilter = trimToNull(scope);
        if (scopeFilter != null) {
            scopeFilter = requireScope(scopeFilter);
        }
        String keywordFilter = trimToNull(keyword);
        String statusFilter = trimToNull(status);
        long total = skills.count(scopeFilter, operator, keywordFilter, statusFilter);
        if (total == 0) {
            return new Page(0, List.of());
        }
        int size = pageSize == null || pageSize <= 0 ? MAX_LIST_ROWS : Math.min(pageSize, MAX_LIST_ROWS);
        long offset = (long) (page == null || page <= 0 ? 0 : page - 1) * size;
        boolean manager = isManager(user);
        return new Page(total, summarize(skills.findPage(scopeFilter, operator, keywordFilter, statusFilter, size, offset), manager, operator));
    }

    @Transactional(readOnly = true)
    public SkillModels.Detail detail(Long id, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        SkillEntity skill = requireVisible(id, operator);
        SkillModels.Version body = currentBody(skill);
        List<SkillModels.Ref> links = refs.findBySkillId(id);
        return toDetail(skill, body == null ? "" : body.getBodyMd(), links, editableBy(skill, operator, isManager(user)));
    }

    /** 版本历史，新的在前。只给指纹不给正文，正文走 {@link #versionBody}。 */
    @Transactional(readOnly = true)
    public List<SkillModels.VersionResponse> listVersions(Long id, String operator) {
        permissions.requireActiveUser(operator);
        requireVisible(id, operator);
        return versions.findBySkillId(id).stream().map(SkillModels::of).toList();
    }

    /** 某一版的正文：回退前先看看那一版写的是什么。 */
    @Transactional(readOnly = true)
    public SkillModels.VersionBodyResponse versionBody(Long id, int versionNo, String operator) {
        permissions.requireActiveUser(operator);
        requireVisible(id, operator);
        SkillModels.Version version = versions.find(id, versionNo);
        if (version == null) {
            throw new IllegalArgumentException("这个技能没有第 " + versionNo + " 版");
        }
        return new SkillModels.VersionBodyResponse(version.getId(), version.getVersionNo(), version.getBodyMd(),
                version.getChangeNote(), version.getCreatedBy(), version.getCreatedAt());
    }

    @Transactional(readOnly = true)
    public List<SkillModels.RefResponse> listRefs(Long id, String operator) {
        permissions.requireActiveUser(operator);
        requireVisible(id, operator);
        return refs.findBySkillId(id).stream().map(SkillModels::of).toList();
    }

    /** 下载用的完整 SKILL.md。 */
    @Transactional(readOnly = true)
    public String export(Long id, String operator) {
        permissions.requireActiveUser(operator);
        SkillEntity skill = requireVisible(id, operator);
        SkillModels.Version body = currentBody(skill);
        return SkillMarkdown.render(skill.getSkillCode(), descriptionOrName(skill), body == null ? "" : body.getBodyMd());
    }

    @Transactional
    public SkillModels.Detail create(SkillModels.SaveRequest request, String operator) {
        permissions.requireActiveUser(operator);
        String scope = requireScope(request.scope());
        String code = requireCode(request.skillCode());
        Content content = Content.of(request.name(), request.description(), request.bodyMd());
        requireCodeFree(scope, operator, code);

        SkillEntity skill = new SkillEntity();
        skill.setSkillCode(code);
        skill.setName(content.name());
        skill.setDescription(content.description());
        skill.setScope(scope);
        skill.setOwnerKey(SkillEntity.SCOPE_PERSONAL.equals(scope) ? operator : "");
        skill.setStatus(SkillEntity.ENABLED);
        skill.setCurrentVersionNo(1);
        skill.setSource(content.fromHeader() ? SkillEntity.SOURCE_SKILL_MD : SkillEntity.SOURCE_MANUAL);
        skill.setCreatedBy(operator);
        skills.insert(skill);

        SkillModels.Version version = insertVersion(skill.getId(), 1, content.bodyMd(), blankToNull(request.changeNote()), operator);
        // 刚插入的技能版本号是数据库默认的 0
        requireUpdated(skills.updateWithCurrentVersion(skill.getId(), skill.getName(), skill.getDescription(),
                version.getId(), 1, 0L));
        return detail(skill.getId(), operator);
    }

    /** 修改：正文一个字没改就只更新名称和「什么时候用」；改了就生成新版本。 */
    @Transactional
    public SkillModels.Detail update(Long id, SkillModels.UpdateRequest request, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        SkillEntity skill = requireVisible(id, operator);
        requireEditable(skill, operator, isManager(user));
        Content content = Content.of(request.name(), request.description(), request.bodyMd());
        SkillModels.Version current = currentBody(skill);
        SkillModels.Version version = null;
        int nextVersionNo = 1;
        if (current != null && current.getVersionNo() != null) {
            nextVersionNo = current.getVersionNo() + 1;
        }
        if (current == null || !Objects.equals(current.getBodyHash(), SkillMarkdown.hash(content.bodyMd()))) {
            version = insertVersion(id, nextVersionNo, content.bodyMd(), blankToNull(request.changeNote()), operator);
        }
        int updated = version == null
                ? skills.update(id, content.name(), content.description(), request.expectedVersion())
                : skills.updateWithCurrentVersion(id, content.name(), content.description(), version.getId(), nextVersionNo,
                request.expectedVersion());
        // 没抢到就不是最新版本：刚插进去的版本行随事务一起撤回
        requireUpdated(updated);
        return detail(id, operator);
    }

    @Transactional
    public SkillModels.Detail setStatus(Long id, String status, Long expectedVersion, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!SkillEntity.ENABLED.equals(normalized) && !SkillEntity.DISABLED.equals(normalized)) {
            throw new IllegalArgumentException("状态只能是启用或停用");
        }
        SkillEntity skill = requireVisible(id, operator);
        requireEditable(skill, operator, isManager(user));
        if (normalized.equals(skill.getStatus())) {
            throw new IllegalArgumentException(SkillEntity.ENABLED.equals(normalized) ? "这个技能已经是启用状态" : "这个技能已经是停用状态");
        }
        requireUpdated(skills.updateStatus(id, normalized, expectedVersion));
        return detail(id, operator);
    }

    /** 私人技能发布为公开技能：全员可用。公开技能里已经有同目录名的技能时不让发，提示复制一份换目录名。 */
    @Transactional
    public SkillModels.Detail publish(Long id, Long expectedVersion, String operator) {
        permissions.requireActiveUser(operator);
        SkillEntity skill = requireVisible(id, operator);
        if (skill.company()) {
            throw new IllegalArgumentException("这个技能已经是公开技能");
        }
        requireCodeFree(SkillEntity.SCOPE_COMPANY, operator, skill.getSkillCode());
        requireUpdated(skills.publish(id, expectedVersion));
        return detail(id, operator);
    }

    /** 复制成自己的私人技能。目录名不传就沿用原目录名，自己已经占用时加 {@code -copy} 后缀。 */
    @Transactional
    public SkillModels.Detail copy(Long id, SkillModels.CopyRequest request, String operator) {
        permissions.requireActiveUser(operator);
        SkillEntity source = requireVisible(id, operator);
        SkillModels.Version body = currentBody(source);
        String code = request == null || blankToNull(request.skillCode()) == null
                ? freeCopyCode(source.getSkillCode(), operator) : requireCode(request.skillCode());
        String name = request == null || blankToNull(request.name()) == null ? source.getName() : request.name();
        Content content = Content.of(name, source.getDescription(), body == null ? "" : body.getBodyMd());
        SkillEntity skill = new SkillEntity();
        skill.setSkillCode(code);
        skill.setName(content.name());
        skill.setDescription(content.description());
        skill.setScope(SkillEntity.SCOPE_PERSONAL);
        skill.setOwnerKey(operator);
        skill.setStatus(SkillEntity.ENABLED);
        skill.setCurrentVersionNo(1);
        skill.setSource(source.getSource());
        skill.setSourceOrigin("复制自「" + source.getName() + "」");
        skill.setCreatedBy(operator);
        skills.insert(skill);

        SkillModels.Version version = insertVersion(skill.getId(), 1, content.bodyMd(), "复制自「" + source.getName() + "」", operator);
        requireUpdated(skills.updateWithCurrentVersion(skill.getId(), skill.getName(), skill.getDescription(),
                version.getId(), 1, 0L));
        return detail(skill.getId(), operator);
    }

    /** 回退不是删掉后面的版本，而是把那一版的正文再存成一个新版本。 */
    @Transactional
    public SkillModels.Detail rollback(Long id, SkillModels.RollbackRequest request, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        SkillEntity skill = requireVisible(id, operator);
        requireEditable(skill, operator, isManager(user));
        SkillModels.Version target = versions.find(id, request.versionNo());
        if (target == null) {
            throw new IllegalArgumentException("这个技能没有第 " + request.versionNo() + " 版");
        }
        SkillModels.Version current = currentBody(skill);
        if (current != null && Objects.equals(current.getBodyHash(), target.getBodyHash())) {
            throw new IllegalArgumentException("当前正文就是第 " + request.versionNo() + " 版的内容，不用回退");
        }
        int nextVersionNo = current == null || current.getVersionNo() == null ? 1 : current.getVersionNo() + 1;
        String note = blankToNull(request.changeNote());
        SkillModels.Version version = insertVersion(id, nextVersionNo, target.getBodyMd(),
                note == null ? "回退到第 " + request.versionNo() + " 版" : note, operator);
        requireUpdated(skills.updateWithCurrentVersion(id, skill.getName(), skill.getDescription(), version.getId(),
                nextVersionNo, request.expectedVersion()));
        return detail(id, operator);
    }

    /** 给公开技能加一个引用：绑定给一个 AI 场景或一个数字员工。私人技能要先发布，才能绑给别人用。 */
    @Transactional
    public List<SkillModels.RefResponse> addRef(Long id, SkillModels.RefRequest request, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        requireManager(user);
        SkillEntity skill = requireSkill(id);
        if (!skill.company()) {
            throw new IllegalArgumentException("私人技能不能绑定给 AI 场景或数字员工，先发布为公开技能");
        }
        String refType = request.refType() == null ? "" : request.refType().trim();
        String refKey = request.refKey() == null ? "" : request.refKey().trim();
        requireRefTarget(refType, refKey);
        if (refs.find(id, refType, refKey) != null) {
            throw new IllegalArgumentException("这个技能已经绑定给它了");
        }
        SkillModels.Ref ref = new SkillModels.Ref();
        ref.setSkillId(id);
        ref.setRefType(refType);
        ref.setRefKey(refKey);
        ref.setCreatedBy(operator);
        refs.insert(ref);
        return refs.findBySkillId(id).stream().map(SkillModels::of).toList();
    }

    @Transactional
    public List<SkillModels.RefResponse> removeRef(Long id, Long refId, String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        requireManager(user);
        requireSkill(id);
        refs.delete(refId, id);
        return refs.findBySkillId(id).stream().map(SkillModels::of).toList();
    }

    /** 可以被技能绑定的对象：全部 AI 场景和数字员工，带上各自已经绑定的技能。 */
    @Transactional(readOnly = true)
    public List<SkillModels.RefTargetResponse> refTargets(String operator) {
        SysUserEntity user = permissions.requireActiveUser(operator);
        requireManager(user);
        List<SkillModels.RefTargetResponse> targets = new ArrayList<>();
        List<AiUseCaseConfigRow> rows = scenes.findAll(null, null, null, null, null, null, null);
        Map<String, List<Long>> sceneRefs = groupByTarget(linksFor(SkillEntity.REF_AI_SCENE,
                rows.stream().map(AiUseCaseConfigRow::useCaseCode).toList()));
        for (AiUseCaseConfigRow row : rows) {
            String name = blankToNull(row.useCaseName()) == null ? row.useCaseCode() : row.useCaseName();
            targets.add(new SkillModels.RefTargetResponse(SkillEntity.REF_AI_SCENE, row.useCaseCode(), name + "（" + row.useCaseCode() + "）",
                    sceneRefs.getOrDefault(row.useCaseCode(), List.of())));
        }
        List<AgentDefinitionEntity> agentRows = agents.listAgents(null, 0, MAX_LIST_ROWS);
        Map<String, List<Long>> agentRefs = groupByTarget(linksFor(SkillEntity.REF_AGENT,
                agentRows.stream().map(AgentDefinitionEntity::id).toList()));
        for (AgentDefinitionEntity agent : agentRows) {
            targets.add(new SkillModels.RefTargetResponse(SkillEntity.REF_AGENT, agent.id(), agent.name() + "（" + agent.id() + "）",
                    agentRefs.getOrDefault(agent.id(), List.of())));
        }
        return targets;
    }

    /** 合并以后的技能内容。{@code fromHeader} 表示交上来的正文里原带着文件头。 */
    private record Content(String name, String description, String bodyMd, boolean fromHeader) {

        static Content of(String name, String description, String bodyMd) {
            if (bodyMd == null || bodyMd.isBlank()) {
                throw new IllegalArgumentException("请填写技能正文");
            }
            SkillMarkdown.Parsed parsed = SkillMarkdown.parse(bodyMd);
            String mergedName = blankToNull(name) == null ? "" : name.trim();
            if (mergedName.isEmpty()) {
                throw new IllegalArgumentException("请填写技能名称");
            }
            if (mergedName.length() > 128) {
                throw new IllegalArgumentException("技能名称最多 128 字");
            }
            String mergedDescription = blankToNull(description) == null ? parsed.description().trim() : description.trim();
            if (mergedDescription.length() > 1024) {
                throw new IllegalArgumentException("「什么时候用」最多 1024 字");
            }
            if (parsed.bodyMd().length() > MAX_BODY_CHARS) {
                throw new IllegalArgumentException("技能正文超过 20 万字");
            }
            return new Content(mergedName, mergedDescription, parsed.bodyMd(), parsed.hasHeader());
        }
    }

    private List<SkillModels.Summary> summarize(List<SkillEntity> rows, boolean manager, String operator) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Long> counts = new HashMap<>();
        for (SkillModels.Count count : refs.countBySkillIds(rows.stream().map(SkillEntity::getId).toList())) {
            counts.put(count.getId(), count.getTotal());
        }
        List<SkillModels.Summary> items = new ArrayList<>();
        for (SkillEntity row : rows) {
            items.add(SkillModels.summary(row, counts.getOrDefault(row.getId(), 0L), editableBy(row, operator, manager)));
        }
        return items;
    }

    private SkillModels.Detail toDetail(SkillEntity skill, String bodyMd, List<SkillModels.Ref> links, boolean editable) {
        return new SkillModels.Detail(skill.getId(), skill.getSkillCode(), skill.getName(), skill.getDescription(), skill.getScope(),
                skill.getCreatedBy(), skill.getStatus(), skill.getCurrentVersionNo(), skill.getSource(), skill.getSourceOrigin(),
                links.size(), skill.getVersion(), skill.getCreatedAt(), skill.getUpdatedAt(), editable, bodyMd,
                links.stream().map(SkillModels::of).toList());
    }

    private static boolean editableBy(SkillEntity skill, String operator, boolean manager) {
        return !skill.company() || manager || operator.equals(skill.getCreatedBy());
    }

    private boolean isManager(SysUserEntity user) {
        return permissions.permissionCodes(user.getId()).contains(MANAGE);
    }

    private void requireManager(SysUserEntity user) {
        if (!isManager(user)) {
            throw new AccessDeniedException("只有「管理全部技能」权限的人能做这个操作");
        }
    }

    private void requireEditable(SkillEntity skill, String operator, boolean manager) {
        if (!editableBy(skill, operator, manager)) {
            throw new AccessDeniedException("公开技能只有作者本人或有「管理全部技能」权限的人能改");
        }
    }

    private SkillEntity requireVisible(Long id, String operator) {
        SkillEntity skill = requireSkill(id);
        if (skill.company() || operator.equals(skill.getCreatedBy())) {
            return skill;
        }
        throw new IllegalArgumentException(NOT_VISIBLE);
    }

    private SkillEntity requireSkill(Long id) {
        SkillEntity skill = id == null ? null : skills.findById(id);
        if (skill == null) {
            throw new IllegalArgumentException(NOT_VISIBLE);
        }
        return skill;
    }

    private static String requireScope(String scope) {
        String normalized = scope.trim().toUpperCase(Locale.ROOT);
        if (!SkillEntity.SCOPE_COMPANY.equals(normalized) && !SkillEntity.SCOPE_PERSONAL.equals(normalized)) {
            throw new IllegalArgumentException("归属只能是公开技能或私人技能");
        }
        return normalized;
    }

    private static String requireCode(String skillCode) {
        String code = blankToNull(skillCode) == null ? "" : skillCode.trim().toLowerCase(Locale.ROOT);
        if (code.isEmpty()) {
            throw new IllegalArgumentException("请填写目录名");
        }
        if (code.length() > 64) {
            throw new IllegalArgumentException("目录名最多 64 个字符");
        }
        if (!SkillMarkdown.isValidCode(code)) {
            throw new IllegalArgumentException("目录名只能用小写字母、数字和连字符，例如 test-case-review");
        }
        return code;
    }

    /** 同一个归属下目录名不能重复：公开技能全局唯一，私人技能每个人各自唯一。 */
    private void requireCodeFree(String scope, String operator, String code) {
        SkillEntity taken = SkillEntity.SCOPE_COMPANY.equals(scope)
                ? skills.findCompanyByCode(code) : skills.findPersonalByCode(operator, code);
        if (taken != null) {
            throw new IllegalArgumentException(SkillEntity.SCOPE_COMPANY.equals(scope)
                    ? String.format(CODE_TAKEN_BY_COMPANY, code) : "你已经有一个目录名叫「" + code + "」的私人技能");
        }
    }

    private String freeCopyCode(String baseCode, String operator) {
        List<String> candidates = new ArrayList<>();
        for (int index = 0; index < MAX_COPIES; index++) {
            String suffix = index == 0 ? "" : "-copy" + (index == 1 ? "" : index);
            String head = baseCode.length() <= 64 - suffix.length() ? baseCode
                    : baseCode.substring(0, 64 - suffix.length()).replaceAll("-+$", "");
            candidates.add(head + suffix);
        }
        Set<String> taken = new HashSet<>(skills.findTakenCodes(SkillEntity.SCOPE_PERSONAL, operator, candidates));
        for (String candidate : candidates) {
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("同名副本太多了，请指定一个新的目录名");
    }

    private void requireRefTarget(String refType, String refKey) {
        if (refKey.isEmpty()) {
            throw new IllegalArgumentException("请选择要绑定的 AI 场景或数字员工");
        }
        if (SkillEntity.REF_AI_SCENE.equals(refType)) {
            if (scenes.findEntityByCode(refKey) == null) {
                throw new IllegalArgumentException("AI 场景不存在：" + refKey);
            }
        } else if (SkillEntity.REF_AGENT.equals(refType)) {
            if (agents.findAgent(refKey) == null) {
                throw new IllegalArgumentException("数字员工不存在：" + refKey);
            }
        } else {
            throw new IllegalArgumentException("引用类型只能是 AI 场景或数字员工");
        }
    }

    /** 这些场景或员工各自绑了哪些技能。没有对象时不查，空列表拼不出合法的 IN。 */
    private List<SkillModels.Ref> linksFor(String refType, List<String> refKeys) {
        return refKeys.isEmpty() ? List.of() : refs.findByTargets(refType, refKeys);
    }

    private static Map<String, List<Long>> groupByTarget(List<SkillModels.Ref> rows) {
        Map<String, List<Long>> grouped = new HashMap<>();
        for (SkillModels.Ref row : rows) {
            grouped.computeIfAbsent(row.getRefKey(), key -> new ArrayList<>()).add(row.getSkillId());
        }
        return grouped;
    }

    /** 当前版本；技能还没指向任何版本时退回到最新的那一版。 */
    private SkillModels.Version currentBody(SkillEntity skill) {
        if (skill.getCurrentVersionId() != null) {
            SkillModels.Version current = versions.findById(skill.getCurrentVersionId());
            if (current != null) {
                return current;
            }
        }
        List<SkillModels.Version> history = versions.findBySkillId(skill.getId());
        return history.isEmpty() ? null : history.get(0);
    }

    private SkillModels.Version insertVersion(Long skillId, int versionNo, String bodyMd, String changeNote, String operator) {
        if (changeNote != null && changeNote.length() > 500) {
            throw new IllegalArgumentException("修改说明最多 500 字");
        }
        SkillModels.Version version = new SkillModels.Version();
        version.setSkillId(skillId);
        version.setVersionNo(versionNo);
        version.setBodyMd(bodyMd);
        version.setBodyHash(SkillMarkdown.hash(bodyMd));
        version.setChangeNote(changeNote);
        version.setCreatedBy(operator);
        versions.insert(version);
        return version;
    }

    private static String descriptionOrName(SkillEntity skill) {
        return blankToNull(skill.getDescription()) == null ? skill.getName() : skill.getDescription();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 去掉首尾空白；全是空白当没传。 */
    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void requireUpdated(int updated) {
        if (updated != 1) {
            throw new IllegalArgumentException(STALE);
        }
    }
}
