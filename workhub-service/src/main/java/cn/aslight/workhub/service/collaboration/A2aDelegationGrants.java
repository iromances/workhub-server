package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.model.collaboration.A2a.*;
import cn.aslight.workhub.model.collaboration.Collaboration.Command;
import cn.aslight.workhub.model.collaboration.Collaboration.Result;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.CollaborationCommands.Target;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static cn.aslight.workhub.model.collaboration.A2a.TASK_SKILL;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/**
 * REQ-79894896（T-10）：「对端、员工」的委派授权。管理员为一名员工在某个对端上写明是否允许文本、是否允许结构化、
 * 技能清单、每日上限与有效期；对端自身还须打开“允许数字员工委派”（见 {@link PeerRegistry#save}）。
 * <ul>
 *   <li>只有协作管理员能建立、修改、删除与确认授权，受托的数字员工身份一律拒绝；持 agent:view 的登录用户可以查看。</li>
 *   <li>治理开启时，文本权限须经另一名管理员确认才生效：确认人不能是建立授权的人，也不能是最近一次保存文本权限的人。
 *     治理关闭时不需要确认。</li>
 *   <li>写入沿用协作命令收据（requestKey 幂等、expectedVersion 乐观锁）并记协作审计；建立、修改、确认、删除另写操作日志，日志里不含正文与令牌。</li>
 * </ul>
 */
@Service
public class A2aDelegationGrants {
    static final String AUDIT_PERMISSION = "agent:manage";
    static final String AUDIT_TYPE = "A2A_DELEGATION_GRANT";
    private static final Pattern SKILL = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final int SKILL_MAX = 50;
    private static final int DAILY_MIN = 1;
    private static final int DAILY_MAX = 1000;

    private final CollaborationCommands cmd;
    private final A2aStore store;
    private final CollaborationAccess acl;
    private final AgentMapper agents;
    private final PeerRegistry peers;
    private SystemAuditService audit;

    @Autowired
    public A2aDelegationGrants(CollaborationCommands cmd, A2aStore store, CollaborationAccess acl, AgentMapper agents,
                               PeerRegistry peers) {
        this.cmd = cmd;
        this.store = store;
        this.acl = acl;
        this.agents = agents;
        this.peers = peers;
    }

    @Autowired(required=false)
    public void setAudit(SystemAuditService audit) { if (audit != null) this.audit = audit; }

    /** 管理请求体：A2a 的输入不是协作命令，这里补上收据所需的两个键。 */
    private record GrantCommand(String requestKey, Long expectedVersion, GrantInput body) implements Command {}
    private record Key(String requestKey, Long expectedVersion) implements Command {}

    /** 某个对端上的全部委派授权。 */
    public List<GrantView> list(Subject who, String peerId) {
        if (who.delegated()) throw denied();
        acl.login(who, false);
        requireA2a();
        return store.grants(requirePeer(peerId).id()).stream().map(this::view).toList();
    }

    /** 建立或修改授权，返回该对端当前的授权清单。gid 为空表示新建；同一对端与员工只能有一条授权。 */
    public List<GrantView> save(Subject who, String peerId, String gid, GrantInput in) {
        boolean create = gid == null;
        var authorized = new AtomicReference<PeerRegistry.Peer>();
        cmd.run(who, create ? "A2A_GRANT_CREATE" : "A2A_GRANT_UPDATE", create ? "new:" + peerId : gid,
                new GrantCommand(in.requestKey(), in.expectedVersion(), in),
                () -> {
                    acl.admin(who);
                    requireA2a();
                    var peer = requirePeer(peerId);
                    acl.active(peer.teamId(), true);
                    authorized.set(peer);
                    return new Target(peer.teamId(), null);
                },
                trace -> {
                    var peer = authorized.get();
                    var agent = agents.findAgent(text(in.agentId(), 64));
                    if (agent == null) throw invalid("数字员工不存在");
                    Grant row = null;
                    if (create) {
                        if (store.grant(peer.id(), agent.id(), true) != null) throw conflict("该员工在此对端已有一条授权");
                    } else {
                        row = lock(gid, peer.id());
                        version(in.expectedVersion(), row.version());
                    }
                    List<String> skills = skills(in.skills(), peer);
                    if (!in.allowText() && !in.allowData()) throw invalid("至少允许一种模式：文本或结构化");
                    if (in.allowData() && skills.stream().noneMatch(skill -> !TASK_SKILL.equals(skill)))
                        throw invalid("允许结构化任务时须列出至少一个技能");
                    if (in.dailyLimit() < DAILY_MIN || in.dailyLimit() > DAILY_MAX)
                        throw invalid("每日上限须在 " + DAILY_MIN + " 至 " + DAILY_MAX + " 之间");
                    LocalDateTime validUntil = utc(in.validUntil());
                    if (!validUntil.isAfter(cmd.now())) throw invalid("有效期须晚于当前时间");
                    boolean enabled = in.enabled() == null ? create || row.enabled() : in.enabled();
                    // 关闭文本或重新启用文本都清除确认；文本保持开启时沿用已有确认。治理关闭时不需要确认，也不预置确认。
                    String confirmedBy = null;
                    LocalDateTime confirmedAt = null;
                    if (!create && in.allowText() && row.allowText()) {
                        confirmedBy = row.textConfirmedBy();
                        confirmedAt = row.textConfirmedAt();
                    }
                    LocalDateTime now = cmd.now();
                    String grantId = create ? id() : gid;
                    if (create) store.db.update("""
                        insert into pm_a2a_delegation_grant(id,peer_id,agent_id,allow_text,allow_data,skills_json,daily_limit,text_confirmed_by,
                            text_confirmed_at,valid_until,enabled,version,created_by,updated_by,created_at,updated_at)
                        values(?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?)
                        """, grantId, peer.id(), agent.id(), in.allowText(), in.allowData(), cmd.encode(skills), in.dailyLimit(), null, null,
                            validUntil, enabled, who.user(), who.user(), now, now);
                    else changed(store.db.update("""
                        update pm_a2a_delegation_grant set allow_text=?,allow_data=?,skills_json=?,daily_limit=?,text_confirmed_by=?,text_confirmed_at=?,
                            valid_until=?,enabled=?,version=version+1,updated_by=?,updated_at=? where id=?
                        """, in.allowText(), in.allowData(), cmd.encode(skills), in.dailyLimit(), confirmedBy, confirmedAt,
                            validUntil, enabled, who.user(), now, grantId));
                    var saved = store.grant(grantId, false);
                    operation(who, create ? "CREATE" : "UPDATE", grantId, create ? null : summary(row), summary(saved));
                    return new Result(grantId, saved.version(), create ? "CREATED" : "UPDATED", trace);
                });
        return list(who, peerId);
    }

    /** 删除授权。进行中的委派不受影响，之后不能再凭它发起。 */
    public List<GrantView> delete(Subject who, String peerId, String gid, VersionInput in) {
        cmd.run(who, "A2A_GRANT_DELETE", gid, new Key(in.requestKey(), in.expectedVersion()), () -> authorize(who, peerId),
                trace -> {
                    var row = lock(gid, peerId);
                    version(in.expectedVersion(), row.version());
                    changed(store.db.update("delete from pm_a2a_delegation_grant where id=?", gid));
                    operation(who, "DELETE", gid, summary(row), null);
                    return new Result(gid, row.version() + 1, "DELETED", trace);
                });
        return list(who, peerId);
    }

    /**
     * 确认文本权限（治理开启时）。确认人须是另一名协作管理员：不能是建立授权的人，也不能是最近一次保存文本权限的人。
     * 治理关闭时文本权限无需确认；授权没有开启文本或已确认时按冲突处理。
     */
    public List<GrantView> confirm(Subject who, String peerId, String gid, VersionInput in) {
        cmd.run(who, "A2A_GRANT_CONFIRM", gid, new Key(in.requestKey(), in.expectedVersion()), () -> authorize(who, peerId),
                trace -> {
                    var row = lock(gid, peerId);
                    version(in.expectedVersion(), row.version());
                    if (!cmd.switches.governance()) throw conflict("治理未开启，文本权限无需确认");
                    if (!row.allowText()) throw invalid("该授权没有开启文本权限");
                    if (row.textConfirmedAt() != null) throw conflict("文本权限已确认");
                    if (who.user().equals(row.createdBy())) throw new Rejected(403, "建立授权的管理员不能确认文本权限");
                    if (who.user().equals(row.updatedBy())) throw new Rejected(403, "启用文本权限的管理员不能确认文本权限");
                    changed(store.db.update("""
                        update pm_a2a_delegation_grant set text_confirmed_by=?,text_confirmed_at=?,version=version+1,updated_by=?,updated_at=?
                        where id=?
                        """, who.user(), cmd.now(), who.user(), cmd.now(), gid));
                    var confirmed = store.grant(gid, false);
                    operation(who, "CONFIRM", gid, summary(row), summary(confirmed));
                    return new Result(gid, confirmed.version(), "CONFIRMED", trace);
                });
        return list(who, peerId);
    }

    // ---- 内部 ----

    private void requireA2a() {
        if (!cmd.switches.a2a()) throw unavailable("A2A 连接未启用");
    }

    private PeerRegistry.Peer requirePeer(String peerId) {
        var peer = peers.peer(text(peerId, 36));
        if (peer == null) throw hidden();
        return peer;
    }

    private Target authorize(Subject who, String peerId) {
        acl.admin(who);
        requireA2a();
        var peer = requirePeer(peerId);
        acl.active(peer.teamId(), true);
        return new Target(peer.teamId(), null);
    }

    private Grant lock(String gid, String peerId) {
        var row = store.grant(text(gid, 36), true);
        if (row == null || !row.peerId().equals(peerId)) throw hidden();
        return row;
    }

    /** 技能标识：task 代表文本任务，其余须符合约定且不重复；对端已登记卡片技能时须在其清单里。 */
    private List<String> skills(List<String> requested, PeerRegistry.Peer peer) {
        require(requested != null && requested.size() <= SKILL_MAX, "技能清单最多 " + SKILL_MAX + " 项");
        var declared = EvidenceProtocol.skillIds(peer.skillsJson(), cmd.json);
        var result = new ArrayList<String>();
        for (String requestedSkill : requested) {
            String skill = text(requestedSkill, 64);
            if (!TASK_SKILL.equals(skill) && !SKILL.matcher(skill).matches())
                throw invalid("技能标识须是 task，或 1 至 64 位的小写字母、数字、下划线、连字符：" + skill);
            if (result.contains(skill)) throw invalid("技能清单不能重复：" + skill);
            if (!TASK_SKILL.equals(skill) && !declared.isEmpty() && !declared.contains(skill))
                throw invalid("技能 " + skill + " 不在对端卡片的技能清单里，请先核验对端");
            result.add(skill);
        }
        return List.copyOf(result);
    }

    private GrantView view(Grant grant) {
        var agent = agents.findAgent(grant.agentId());
        // 治理关闭时文本权限不需要确认，一律视为已生效。
        boolean confirmed = grant.textConfirmedAt() != null || !cmd.switches.governance();
        return new GrantView(grant.id(), grant.peerId(), grant.agentId(), agent == null ? null : agent.name(),
                grant.allowText(), grant.allowData(), A2aSupport.strings(cmd.json, grant.skillsJson()), grant.dailyLimit(),
                confirmed, grant.textConfirmedBy(), grant.textConfirmedAt(), grant.validUntil(), grant.enabled(), grant.version(),
                grant.createdBy(), grant.updatedBy(), grant.updatedAt());
    }

    /** 操作日志里的授权摘要：只有标识、开关与数量，没有正文与令牌。 */
    private static String summary(Grant grant) {
        if (grant == null) return null;
        return "peer=" + grant.peerId() + " agent=" + grant.agentId() + " text=" + grant.allowText() + " data=" + grant.allowData()
                + " skills=" + grant.skillsJson() + " dailyLimit=" + grant.dailyLimit() + " validUntil=" + grant.validUntil()
                + " enabled=" + grant.enabled() + " confirmed=" + (grant.textConfirmedAt() != null);
    }

    /** 协作管理员的操作日志（AC-12）。 */
    private void operation(Subject who, String action, String gid, String before, String after) {
        if (audit != null) audit.operation(who.user(), AUDIT_PERMISSION, action, AUDIT_TYPE, gid, before, after, "SUCCESS", null, null);
    }
}
