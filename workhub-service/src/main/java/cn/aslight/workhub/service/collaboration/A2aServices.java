package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.Result;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.mcp.McpCryptoSupport;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import cn.aslight.workhub.service.system.SystemAuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/**
 * REQ-79894896：员工 A2A 服务的设置、结构化技能与调用凭据，以及对外入口的凭据校验与 Agent Card。
 * <ul>
 *   <li>每名员工最多一个服务。员工、范围、模式与工具都由服务配置决定，调用方只能凭被授权的凭据访问。</li>
 *   <li>凭据明文只在创建时返回一次，库里只存 SHA-256 与显示前缀；吊销与过期立即生效。</li>
 *   <li>服务启停、凭据签发与吊销、技能增删都写操作日志，日志里不含明文。</li>
 * </ul>
 */
@org.springframework.stereotype.Service
public class A2aServices {
    static final int SCHEMA_MAX_BYTES = 32 * 1024;
    static final int DEFAULT_EXPIRE_DAYS = 90;
    static final int DEFAULT_QUOTA = 100;
    static final int PREFIX_LENGTH = 14;
    private static final String AUDIT = "agent:manage";
    private static final String EVENT_SERVICE = "SERVICE";
    private static final CollaborationCommands.Target AGENT_ONLY = new CollaborationCommands.Target(null, null);
    private static final String CREDENTIALS = """
            select c.* from pm_a2a_credential c join pm_a2a_credential_service cs on cs.credential_id=c.id
            where cs.service_id=? order by c.created_at desc,c.id
            """;

    private final A2aStore store;
    private final CollaborationCommands cmd;
    private final AgentMapper agents;
    private final AgentAccessService access;
    private final A2aProperties properties;
    private SystemAuditService audit;
    private McpRuntimeService runtime;
    private A2aTasks tasks;

    @Autowired
    public A2aServices(A2aStore store, CollaborationCommands cmd, AgentMapper agents, AgentAccessService access,
                       A2aProperties properties) {
        this.store = store;
        this.cmd = cmd;
        this.agents = agents;
        this.access = access;
        this.properties = properties;
    }

    @Autowired(required = false)
    public void setAudit(SystemAuditService audit) { this.audit = audit; }

    @Autowired(required = false)
    @Lazy
    public void setRuntime(McpRuntimeService runtime) { this.runtime = runtime; }

    /** 延迟注入：任务服务经会话服务反向依赖运行时，不能成环。 */
    @Autowired(required = false)
    @Lazy
    public void setTasks(A2aTasks tasks) { this.tasks = tasks; }

    // ---- 服务设置 ----

    public ServiceView view(String agentId, String user, HttpServletRequest request) {
        var agent = agent(agentId, user);
        var service = store.serviceByAgent(agentId, false);
        if (service == null) {
            return new ServiceView(agentId, agent.name(), false, false, null, null, null, null, null, null,
                    false, false, List.of(), DEFAULT_BLOCKING_SECONDS, null, null, null, options(agent));
        }
        // 对外入口未打开时服务不可达，不给出服务地址和卡片（卡片里也带地址），页面据此不展示。
        boolean open = properties.a2aPublicOpen(cmd.switches);
        String url = open ? properties.baseUrl(request) + ROOT + "/" + service.serviceCode() : null;
        return new ServiceView(agentId, agent.name(), true, service.enabled(), service.serviceCode(), service.id(), url,
                open && service.enabled() ? card(service, agent, url) : null, service.operatorUser(), service.scope(),
                service.allowText(), service.allowData(), A2aSupport.strings(cmd.json, service.allowedToolsJson()),
                service.blockingWaitSeconds(), service.version(), service.updatedBy(), service.updatedAt(), options(agent));
    }

    /** 保存服务设置。首次保存生成服务码；已有服务时比较版本，有未结束的任务时不能改范围或经办人。 */
    public ServiceView save(String agentId, ServiceInput body, String user, HttpServletRequest request, String ip) {
        var agent = agent(agentId, user);
        String operator = text(body.operatorUser(), 100);
        List<String> tools = check(agent, operator, body.scope(), body.allowText(), body.allowData(), body.allowedTools());
        cmd.run(Subject.human(user), "A2A_SERVICE_SAVE", "agent/" + agentId, body, () -> AGENT_ONLY, key -> {
            LocalDateTime now = cmd.now();
            var current = store.serviceByAgent(agentId, true);
            if (current == null) {
                String id = id();
                store.db.update("""
                    insert into pm_a2a_service(id,agent_id,service_code,enabled,operator_user,line_code,env_code,
                        allow_text,allow_data,allowed_tools_json,blocking_wait_seconds,version,created_by,updated_by,created_at,updated_at)
                    values(?,?,?,false,?,?,?,?,?,?,?,1,?,?,?,?)
                    """, id, agentId, A2aSupport.serviceCode(), operator, body.scope().businessLineCode(), body.scope().environmentCode(),
                        body.allowText(), body.allowData(), cmd.encode(tools), body.blockingWaitSeconds(), user, user, now, now);
                operation(user, "A2A_SERVICE_SAVE", "A2A_SERVICE", id, "created operator=" + operator, ip);
                return new Result(id, 1, "SAVED", key);
            }
            version(body.expectedVersion(), current.version());
            boolean moved = !current.scope().equals(body.scope()) || !current.operatorUser().equals(operator);
            if (moved && store.count("select count(*) from pm_a2a_task where service_id=? and status in ('SUBMITTED','WORKING')",
                    current.id()) > 0) throw conflict("该服务还有未结束的任务，暂不能修改范围或经办人");
            changed(store.db.update("""
                update pm_a2a_service set operator_user=?,line_code=?,env_code=?,allow_text=?,allow_data=?,allowed_tools_json=?,
                    blocking_wait_seconds=?,version=version+1,updated_by=?,updated_at=? where id=? and version=?
                """, operator, body.scope().businessLineCode(), body.scope().environmentCode(), body.allowText(), body.allowData(),
                    cmd.encode(tools), body.blockingWaitSeconds(), user, now, current.id(), current.version()));
            operation(user, "A2A_SERVICE_SAVE", "A2A_SERVICE", current.id(),
                    "version=" + (current.version() + 1) + " operator=" + operator + " reason=" + body.reason(), ip);
            return new Result(current.id(), current.version() + 1, "SAVED", key);
        });
        return view(agentId, user, request);
    }

    /** 开启或停用。开启时按契约 §7 的六条逐项复核；停用后在途任务由任务服务按服务停用的规则收尾。 */
    public ServiceView setEnabled(String agentId, VersionInput body, boolean enabled, String user,
                                  HttpServletRequest request, String ip) {
        var agent = agent(agentId, user);
        var before = requireService(agentId, false);
        if (enabled) {
            if (!agent.enabled()) throw invalid("数字员工已停用，不能开启 A2A 服务");
            check(agent, before.operatorUser(), before.scope(), before.allowText(), before.allowData(),
                    A2aSupport.strings(cmd.json, before.allowedToolsJson()));
        }
        cmd.run(Subject.human(user), enabled ? "A2A_SERVICE_ENABLE" : "A2A_SERVICE_DISABLE", "agent/" + agentId, body,
                () -> AGENT_ONLY, key -> {
                    var current = store.service(before.id(), true);
                    version(body.expectedVersion(), current.version());
                    changed(store.db.update("""
                        update pm_a2a_service set enabled=?,version=version+1,updated_by=?,updated_at=? where id=? and version=?
                        """, enabled, user, cmd.now(), current.id(), current.version()));
                    A2aSupport.event(store.db, EVENT_SERVICE, current.id(), enabled ? "ENABLED" : "DISABLED", "user/" + user,
                            "reason=" + body.reason(), cmd.now());
                    operation(user, enabled ? "A2A_SERVICE_ENABLE" : "A2A_SERVICE_DISABLE", "A2A_SERVICE", current.id(),
                            "enabled=" + enabled + " reason=" + body.reason(), ip);
                    return new Result(current.id(), current.version() + 1, enabled ? "ENABLED" : "DISABLED", key);
                });
        if (!enabled && tasks != null) tasks.serviceDisabled(before.id());
        return view(agentId, user, request);
    }

    /** 对外入口用：按服务码找已启用的服务。 */
    public Service enabledService(String code) {
        if (code == null || !code.matches("[A-Za-z0-9_-]{16}")) throw A2aProtocol.serviceNotFound();
        var service = store.serviceByCode(code);
        if (service == null || !service.enabled()) throw A2aProtocol.serviceNotFound();
        return service;
    }

    /** Agent Card：公开，只含员工名称、描述、地址、认证声明与技能清单，不含内部标识、经办人和范围。 */
    public Map<String, Object> card(Service service, String baseUrl) {
        var agent = agents.findAgent(service.agentId());
        if (agent == null) throw A2aProtocol.serviceNotFound();
        return card(service, agent, baseUrl + ROOT + "/" + service.serviceCode());
    }

    // ---- 结构化技能 ----

    public List<SkillView> skills(String agentId, String user) {
        agent(agentId, user);
        return skillsOf(requireService(agentId, false).id());
    }

    /** 新建技能。标识不能用保留的 task；约定只接受契约 §6 的关键字子集。 */
    public List<SkillView> createSkill(String agentId, SkillInput body, String user, String ip) {
        return saveSkill(agentId, body, user, ip, true);
    }

    public List<SkillView> updateSkill(String agentId, String skillId, SkillInput body, String user, String ip) {
        if (body.skillId() != null && !body.skillId().isBlank() && !body.skillId().equals(skillId)) {
            throw invalid("技能标识不能修改");
        }
        return saveSkill(agentId, new SkillInput(body.requestKey(), body.expectedVersion(), skillId, body.name(), body.description(),
                body.inputSchema(), body.outputSchema(), body.maxInputBytes(), body.enabled()), user, ip, false);
    }

    public List<SkillView> deleteSkill(String agentId, String skillId, VersionInput body, String user, String ip) {
        agent(agentId, user);
        cmd.run(Subject.human(user), "A2A_SKILL_DELETE", "agent/" + agentId + "/skill/" + skillId, body, () -> AGENT_ONLY, key -> {
            var service = requireService(agentId, true);
            var current = store.skill(service.id(), skillId, true);
            if (current == null) throw hidden();
            version(body.expectedVersion(), current.version());
            changed(store.db.update("delete from pm_a2a_skill where id=?", current.id()));
            operation(user, "A2A_SKILL_DELETE", "A2A_SKILL", service.id() + "/" + skillId, "reason=" + body.reason(), ip);
            return new Result(current.id(), current.version() + 1, "DELETED", key);
        });
        return skills(agentId, user);
    }

    private List<SkillView> saveSkill(String agentId, SkillInput body, String user, String ip, boolean create) {
        agent(agentId, user);
        String skillId = body.skillId() == null ? "" : body.skillId().strip();
        if (!skillId.matches("[a-z0-9_-]{1,64}") || TASK_SKILL.equals(skillId)) {
            throw invalid("技能标识须匹配 [a-z0-9_-]{1,64}，且不能用保留的 task");
        }
        String name = text(body.name(), 100);
        String description = body.description() == null ? "" : body.description().strip();
        if (description.length() > 1000) throw invalid("技能说明不超过 1000 字符");
        String input = schema(body.inputSchema(), "输入约定");
        String output = schema(body.outputSchema(), "输出约定");
        int maxInput = body.maxInputBytes() == null ? A2aSupport.DEFAULT_INPUT_MAX : body.maxInputBytes();
        if (maxInput < 1024 || maxInput > A2aSupport.DEFAULT_INPUT_MAX * 4) throw invalid("输入大小上限须在 1024 到 262144 之间");
        cmd.run(Subject.human(user), create ? "A2A_SKILL_CREATE" : "A2A_SKILL_UPDATE", "agent/" + agentId + "/skill/" + skillId,
                body, () -> AGENT_ONLY, key -> {
                    var service = requireService(agentId, true);
                    var current = store.skill(service.id(), skillId, true);
                    LocalDateTime now = cmd.now();
                    if (create) {
                        if (current != null) throw conflict("技能已存在");
                        String id = id();
                        store.db.update("""
                            insert into pm_a2a_skill(id,service_id,skill_id,name,description,input_schema,output_schema,max_input_bytes,
                                enabled,version,created_by,updated_by,created_at,updated_at)
                            values(?,?,?,?,?,?,?,?,?,1,?,?,?,?)
                            """, id, service.id(), skillId, name, description, input, output, maxInput,
                                body.enabled() == null || body.enabled(), user, user, now, now);
                        operation(user, "A2A_SKILL_CREATE", "A2A_SKILL", service.id() + "/" + skillId, "name=" + name, ip);
                        return new Result(id, 1, "CREATED", key);
                    }
                    if (current == null) throw hidden();
                    version(body.expectedVersion(), current.version());
                    changed(store.db.update("""
                        update pm_a2a_skill set name=?,description=?,input_schema=?,output_schema=?,max_input_bytes=?,enabled=?,
                            version=version+1,updated_by=?,updated_at=? where id=? and version=?
                        """, name, description, input, output, maxInput, body.enabled() == null ? current.enabled() : body.enabled(),
                            user, now, current.id(), current.version()));
                    operation(user, "A2A_SKILL_UPDATE", "A2A_SKILL", service.id() + "/" + skillId, "version=" + (current.version() + 1), ip);
                    return new Result(current.id(), current.version() + 1, "UPDATED", key);
                });
        return skills(agentId, user);
    }

    /** 约定须是 JSON 对象、不超过 32 KiB，且只含支持的关键字；返回紧凑 JSON。 */
    private String schema(Map<String, Object> value, String label) {
        if (value == null || value.isEmpty()) throw invalid(label + "不能为空");
        String encoded = A2aSupport.compact(cmd.json, value);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > SCHEMA_MAX_BYTES) throw invalid(label + "序列化后不超过 32 KiB");
        try {
            JsonSchemaValidator.requireSupported(cmd.json.readTree(encoded));
        } catch (IllegalArgumentException ex) {
            throw invalid(label + "不合规：" + ex.getMessage());
        }
        return encoded;
    }

    // ---- 调用凭据 ----

    /** 可访问该员工服务的凭据。 */
    public List<CredentialView> credentials(String agentId, String user) {
        agent(agentId, user);
        return credentialViews(requireService(agentId, false).id());
    }

    /** 签发凭据。明文只在这一次返回；同一请求键重放时不再次返回明文。 */
    public CredentialCreated createCredential(String agentId, CredentialInput body, String user, String ip) {
        var owner = agent(agentId, user);
        String name = text(body.name(), 100);
        int expireDays = body.expireDays() == null ? DEFAULT_EXPIRE_DAYS : body.expireDays();
        int quota = body.dailyQuota() == null ? DEFAULT_QUOTA : body.dailyQuota();
        if (expireDays < 1 || expireDays > 365) throw invalid("有效期须在 1 到 365 天之间");
        if (quota < 1 || quota > 10000) throw invalid("每日任务配额须在 1 到 10000 之间");
        // 可访问的服务至少一个，且调用方须是各服务所属员工的归属人或持 agent:manage。
        Map<String, Service> granted = new LinkedHashMap<>();
        for (String serviceId : new LinkedHashSet<>(body.serviceIds())) {
            var service = store.service(serviceId, false);
            if (service == null) throw hidden();
            agent(service.agentId(), user);
            granted.put(service.id(), service);
        }
        if (granted.isEmpty()) throw invalid("可访问的服务至少选一个");
        String token = A2aSupport.credentialToken();
        String credentialId = id();
        cmd.run(Subject.human(user), "A2A_CREDENTIAL_CREATE", "agent/" + agentId, body, () -> AGENT_ONLY, key -> {
            LocalDateTime now = cmd.now();
            store.db.update("""
                insert into pm_a2a_credential(id,name,token_prefix,token_hash,daily_quota,expires_at,revoked_at,revoked_by,
                    last_used_at,created_by,created_at)
                values(?,?,?,?,?,?,null,null,null,?,?)
                """, credentialId, name, prefix(token), McpCryptoSupport.sha256Hex(token), quota, now.plusDays(expireDays), user, now);
            for (String serviceId : granted.keySet()) {
                store.db.update("insert into pm_a2a_credential_service(credential_id,service_id,granted_by,granted_at) values(?,?,?,?)",
                        credentialId, serviceId, user, now);
            }
            operation(user, "A2A_CREDENTIAL_CREATE", "A2A_CREDENTIAL", credentialId,
                    "name=" + name + " agent=" + owner.id() + " services=" + granted.keySet(), ip);
            return new Result(credentialId, 1, "CREATED", key);
        });
        // 重放同一请求键时不再返回明文：库里那一份的摘要与本次明文不同。
        var stored = store.credential(credentialId, false);
        if (stored == null || !stored.tokenHash().equals(McpCryptoSupport.sha256Hex(token))) {
            throw conflict("该请求键已创建过凭据，明文令牌只在首次创建时返回");
        }
        return new CredentialCreated(credentialView(stored), token);
    }

    /** 吊销凭据：立即失效，不可恢复。 */
    public List<CredentialView> revokeCredential(String agentId, String credentialId, KeyInput body, String user, String ip) {
        agent(agentId, user);
        var service = requireService(agentId, false);
        if (store.access(credentialId, service.id(), false) == null) throw hidden();
        cmd.run(Subject.human(user), "A2A_CREDENTIAL_REVOKE", "agent/" + agentId + "/credential/" + credentialId, body,
                () -> AGENT_ONLY, key -> {
                    var credential = store.credential(credentialId, true);
                    if (credential == null) throw hidden();
                    if (credential.revokedAt() == null) {
                        changed(store.db.update("update pm_a2a_credential set revoked_at=?,revoked_by=? where id=? and revoked_at is null",
                                cmd.now(), user, credential.id()));
                        operation(user, "A2A_CREDENTIAL_REVOKE", "A2A_CREDENTIAL", credential.id(), "agent=" + agentId, ip);
                    }
                    return new Result(credential.id(), 1, "REVOKED", key);
                });
        return credentials(agentId, user);
    }

    /** 对外入口用：按明文校验凭据。缺失、错误、过期或已吊销一律 401，不区分原因。 */
    public Caller authenticate(String token) {
        if (token == null || token.length() < 48 || !token.startsWith(A2aSupport.CREDENTIAL_PREFIX)) throw A2aProtocol.unauthenticated();
        var credential = store.credentialByHash(McpCryptoSupport.sha256Hex(token));
        if (credential == null || credential.revokedAt() != null || !credential.expiresAt().isAfter(cmd.now())) {
            throw A2aProtocol.unauthenticated();
        }
        return new Caller(credential.id(), credential.name(),
                Set.copyOf(store.list(String.class, "select service_id from pm_a2a_credential_service where credential_id=?", credential.id())),
                credential.dailyQuota());
    }

    // ---- 内部 ----

    /** 员工存在，且调用方是它的归属人或持 agent:manage。 */
    private AgentDefinitionEntity agent(String agentId, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var agent = agents.findAgent(agentId);
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        access.requireAgentManage(actor, agent);
        return agent;
    }

    /** 该员工的服务设置；调用方须能管理该员工（归属人或持 agent:manage）。 */
    public Service service(String agentId, String user) {
        agent(agentId, user);
        return requireService(agentId, false);
    }

    private Service requireService(String agentId, boolean lock) {
        var service = store.serviceByAgent(agentId, lock);
        if (service == null) throw invalid("请先保存该员工的 A2A 服务设置");
        return service;
    }

    /** 可选项：范围的候选项来自该员工的授权范围；只读工具清单与保存时的校验同源。 */
    private ServiceOptions options(AgentDefinitionEntity agent) {
        List<ToolOption> tools = runtime == null ? List.of() : runtime.a2aReadOnlyTools().stream()
                .map(tool -> new ToolOption(tool.get("name"), tool.get("description"))).toList();
        return new ServiceOptions(authorizedScopes(agent), tools, properties.a2aPublicOpen(cmd.switches),
                properties.a2aDelegationOpen(cmd.switches));
    }

    /** 员工未限定范围时与 /api/agents/options 同口径：全部启用的业务线及其已配置环境。 */
    private List<AgentScope> authorizedScopes(AgentDefinitionEntity agent) {
        var configuration = cmd.json.readValue(agent.configurationJson(), AgentConfiguration.class);
        return configuration.scopes() == null || configuration.scopes().isEmpty()
                ? access.allEnabledScopes() : configuration.scopes();
    }

    /**
     * 契约 §7「开启服务的校验」：经办人是在用用户并持 agent:task:operate；范围是一个业务线与环境，且在员工的授权范围内；
     * 至少开放一种模式；放行清单里的工具都存在且属于只读工具。
     */
    private List<String> check(AgentDefinitionEntity agent, String operator, AgentScope scope, boolean allowText,
                               boolean allowData, List<String> allowedTools) {
        access.actor(operator).require("agent:task:operate");
        scope(scope);
        if (!authorizedScopes(agent).contains(scope)) throw invalid("所选业务线与环境不在该员工的授权范围内");
        if (!allowText && !allowData) throw invalid("至少开放文本或结构化一种模式");
        List<String> tools = new ArrayList<>(new TreeSet<>(allowedTools == null ? List.of() : allowedTools));
        if (!tools.isEmpty()) {
            Set<String> readOnly = new HashSet<>();
            if (runtime != null) runtime.a2aReadOnlyTools().forEach(tool -> readOnly.add(tool.get("name")));
            for (String tool : tools) if (!readOnly.contains(tool)) throw invalid("放行清单里不是可放行的只读工具: " + tool);
        }
        return List.copyOf(tools);
    }

    private Map<String, Object> card(Service service, AgentDefinitionEntity agent, String url) {
        var skills = new ArrayList<Map<String, Object>>();
        if (service.allowText()) {
            skills.add(fields("id", TASK_SKILL, "name", "任务", "description", "用自然语言描述的任务", "tags", List.of("text")));
        }
        for (var skill : store.list(Skill.class, "select * from pm_a2a_skill where service_id=? and enabled=true order by skill_id",
                service.id())) {
            skills.add(fields("id", skill.skillId(), "name", skill.name(),
                    "description", skill.description() == null ? "" : skill.description(), "tags", List.of("structured")));
        }
        var configuration = cmd.json.readValue(agent.configurationJson(), AgentConfiguration.class);
        return fields("name", agent.name(), "description", A2aSupport.cut(configuration.description(), 500),
                "version", String.valueOf(service.version()),
                "supportedInterfaces", List.of(fields("url", url, "protocolBinding", "HTTP+JSON", "protocolVersion", VERSION)),
                "securitySchemes", Map.of("auth", Map.of("httpAuthSecurityScheme", Map.of("scheme", "bearer"))),
                "securityRequirements", List.of(Map.of("schemes", Map.of("auth", List.of()))),
                "capabilities", fields("streaming", false, "pushNotifications", false, "extendedAgentCard", false),
                "defaultInputModes", List.of("text/plain", "application/json"),
                "defaultOutputModes", List.of("text/plain", "application/json"),
                "skills", skills);
    }

    private List<SkillView> skillsOf(String serviceId) {
        return store.list(Skill.class, "select * from pm_a2a_skill where service_id=? order by skill_id", serviceId)
                .stream().map(skill -> new SkillView(skill.skillId(), skill.name(), skill.description(), map(skill.inputSchema()),
                        map(skill.outputSchema()), skill.maxInputBytes(), skill.enabled(), skill.version(), skill.updatedBy(),
                        skill.updatedAt())).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(String encoded) { return (Map<String, Object>) cmd.json.readValue(encoded, Object.class); }

    private List<CredentialView> credentialViews(String serviceId) {
        return store.list(Credential.class, CREDENTIALS, serviceId).stream().map(this::credentialView).toList();
    }

    private CredentialView credentialView(Credential credential) {
        var services = store.list(String.class, "select service_id from pm_a2a_credential_service where credential_id=? order by service_id",
                credential.id());
        return new CredentialView(credential.id(), credential.name(), credential.tokenPrefix(), services, credential.dailyQuota(),
                store.count("select count(*) from pm_a2a_task where credential_id=? and accepted_at>=?", credential.id(),
                        cmd.now().toLocalDate().atStartOfDay()),
                credential.expiresAt(), credential.revokedAt(), credential.revokedBy(), credential.lastUsedAt(), credential.createdAt());
    }

    private static String prefix(String token) { return token.substring(0, Math.min(PREFIX_LENGTH, token.length())) + "..."; }

    private void operation(String operator, String action, String type, String target, String after, String ip) {
        if (audit != null) audit.operation(operator, AUDIT, action, type, target, null, after, "SUCCESS", null, ip);
    }
}
