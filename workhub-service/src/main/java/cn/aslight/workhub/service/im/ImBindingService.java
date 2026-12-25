package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImPermissionUserMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentSaveRequest;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.im.ImAccessUpdateRequest;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentBindRequest;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentImView;
import cn.aslight.workhub.model.im.ImAgentLinkRequest;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImBindingDetailView;
import cn.aslight.workhub.model.im.ImBindingListItem;
import cn.aslight.workhub.model.im.ImEmployeeView;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImIdentityEntity;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImLinkRequest;
import cn.aslight.workhub.model.im.ImLinkUpdateRequest;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.model.im.ImRemovedResponse;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.im.ImAgentClient.ImAgentInfo;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentSettings.Settings;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImIdentityService.AlreadyMappedException;
import cn.aslight.workhub.service.im.ImIdentityService.Resolution;
import cn.aslight.workhub.service.im.ImIdentityService.Sender;
import cn.aslight.workhub.service.mcp.McpCryptoService;
import cn.aslight.workhub.service.notification.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 数字员工与平台 Agent 的绑定（REQ-f28567e3 T-05，Design 3.2、3.4）：新建并绑定、绑定已有、改名、更新接入密钥（T-21）、删除同步、状态、
 * 可用员工清单，以及登录态的「开放给接入平台」、绑定列表和试点期的手工绑定。接入密钥只以密文入库，任何返回和审计里都不出现明文。
 *
 * <p>面向接入平台的接口失败时抛 {@link BindingException}（接口层换成 Design 3.2 的 HTTP 状态和 errorCode）；
 * 调不通平台抛 {@link ImAgentClientException}（接口层按 502 返回）；参数不合法抛 IllegalArgumentException（接口层按 400 返回）。
 *
 * <p>用传来的密钥调平台 /me 核对一律在写库之前做：密钥被拒或编号对不上时，不会留下半截的数字员工或绑定，也不会换掉原有的密钥。
 * 写库只用短事务，不在事务里等平台响应。
 *
 * <p>云端分身与其他 Agent 的关联（Design 3.12，T-23a）也在这里接线：规则都在 {@link AgentIntegrationLinkService}，本类按平台 Agent 编号
 * 找到数字员工（页面接口按数字员工编号判断归属人）后转调。「创建并关联」时建员工、建绑定、建关联在同一个事务里；删除分身时它的关联一并解除。
 *
 * <p>连接器（{@link ImTaskService}）从这里取网关和密钥、心跳间隔，密钥失效时也调这里收口。
 */
@Service
public class ImBindingService {

    /** Agent 接入管理的权限码（Design 3.4）：绑定列表、试点期手工绑定，以及「开放给接入平台」的代改。 */
    public static final String MANAGE_PERMISSION = "agent:integration:manage";
    /** 审计里的对象类型沿用数字员工的 AGENT，动作以 AGENT_INTEGRATION_ 开头，分身编号写进 payload。 */
    static final String AUDIT_TYPE = "AGENT";
    /** 审计里的操作人：接入平台发起的变更带着这个主体进来，连接器发起的变更是它自己。 */
    static final String INTEGRATION_ACTOR = "workhub-agent-integration";
    static final String CONNECTOR_ACTOR = "agent-integration-connector";
    static final String NOTIFICATION_TYPE = "AGENT_INTEGRATION_AGENT";
    static final String FAILURE_AGENT_REMOVED = "AGENT_REMOVED";
    /** 「新建并绑定」的两种模式（Design 3.12）：CREATE 单纯创建；CREATE_AND_LINK 创建并关联请求里 link 描述的那个对方 Agent。 */
    private static final String MODE_CREATE = "CREATE";
    private static final String MODE_CREATE_AND_LINK = "CREATE_AND_LINK";
    /** 解除关联的原因，写进关联的解除审计里：删除分身时一并解除、接入平台调接口解除、在接入管理页解除。 */
    private static final String LINK_REVOKED_WITH_AGENT = "分身已删除";
    private static final String LINK_REVOKED_BY_PLATFORM = "接入平台解除了关联";
    private static final String LINK_REVOKED_BY_ADMIN = "在 Agent 接入管理页解除";
    /** 平台当前的心跳间隔与离线判定（/me 的 heartbeatIntervalSeconds、offlineAfterSeconds）。拿不到平台值时用它。 */
    static final long DEFAULT_HEARTBEAT_SECONDS = 15;
    static final long ONLINE_WINDOW_SECONDS = 45;
    private static final String VIEW_PERMISSION = "agent:view";
    private static final int MAX_AGENT_ID_LENGTH = 64;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_GATEWAY_LENGTH = 255;
    private static final int MAX_TOKEN_LENGTH = 512;
    private static final int EMPLOYEE_PAGE = 100;
    /** 可用员工清单最多列这么多员工，超出的不列（一个人名下通常只有几个）。 */
    private static final int EMPLOYEE_LIMIT = 500;
    private static final int DESCRIPTION_LIMIT = 300;
    private static final int REASON_LIMIT = 300;
    private static final Logger log = LoggerFactory.getLogger(ImBindingService.class);

    private final AgentImBindingMapper bindings;
    private final AgentImTaskMapper tasks;
    private final AgentMapper agents;
    private final UserMapper users;
    private final ImIdentityService identities;
    private final AgentWorkbenchService workbench;
    private final AgentConfigurationModelService models;
    private final AgentAccessService access;
    private final ImAgentClient client;
    private final McpCryptoService crypto;
    private final ImAgentSettings settings;
    private final NotificationService notifications;
    private final ImPermissionUserMapper permissionUsers;
    private final AgentIntegrationLinkService linkService;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;
    /** 平台告诉每个绑定的心跳间隔（秒）。实例内的记忆，重启后回到默认值，下次 /me 或心跳带回间隔时再更新。 */
    private final ConcurrentMap<Long, Long> heartbeatIntervals = new ConcurrentHashMap<>();

    @Autowired
    public ImBindingService(AgentImBindingMapper bindings, AgentImTaskMapper tasks, AgentMapper agents, UserMapper users,
                            ImIdentityService identities, AgentWorkbenchService workbench,
                            AgentConfigurationModelService models, AgentAccessService access, ImAgentClient client,
                            McpCryptoService crypto, ImAgentSettings settings, NotificationService notifications,
                            ImPermissionUserMapper permissionUsers, AgentIntegrationLinkService linkService,
                            PlatformTransactionManager transactions, ObjectMapper json) {
        this(bindings, tasks, agents, users, identities, workbench, models, access, client, crypto, settings, notifications,
                permissionUsers, linkService, transactions, json, Clock.systemUTC());
    }

    ImBindingService(AgentImBindingMapper bindings, AgentImTaskMapper tasks, AgentMapper agents, UserMapper users,
                     ImIdentityService identities, AgentWorkbenchService workbench, AgentConfigurationModelService models,
                     AgentAccessService access, ImAgentClient client, McpCryptoService crypto, ImAgentSettings settings,
                     NotificationService notifications, ImPermissionUserMapper permissionUsers,
                     AgentIntegrationLinkService linkService, PlatformTransactionManager transactions, ObjectMapper json,
                     Clock clock) {
        this.bindings = bindings;
        this.tasks = tasks;
        this.agents = agents;
        this.users = users;
        this.identities = identities;
        this.workbench = workbench;
        this.models = models;
        this.access = access;
        this.client = client;
        this.crypto = crypto;
        this.settings = settings;
        this.notifications = notifications;
        this.permissionUsers = permissionUsers;
        this.linkService = linkService;
        this.transaction = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
    }

    /** 绑定操作按 Design 3.2 的错误码失败。接口层换成对应的 HTTP 状态和 data.errorCode。 */
    public static final class BindingException extends RuntimeException {

        public enum Code {
            /** 归属人没有 WorkHub 账号或账号停用。 */
            OWNER_NOT_FOUND,
            /** 归属人没有 agent:view。 */
            OWNER_FORBIDDEN,
            /** 这个平台 Agent 或这个数字员工已经绑过。 */
            AGENT_ALREADY_BOUND,
            /** 用传来的密钥调平台 /me，返回的 Agent 编号对不上或被拒。 */
            TOKEN_INVALID,
            /** 平台 Agent 没有启用中的绑定（从来没有，或已经删除同步）。 */
            AGENT_NOT_FOUND
        }

        private final Code code;

        private BindingException(Code code, String message) {
            super(message);
            this.code = code;
        }

        public Code code() {
            return code;
        }

        /** 按错误码构造。 */
        public static BindingException of(Code code, String message) {
            return new BindingException(code, message);
        }

        public static BindingException ownerNotFound(String message) {
            return new BindingException(Code.OWNER_NOT_FOUND, message);
        }

        public static BindingException ownerForbidden(String message) {
            return new BindingException(Code.OWNER_FORBIDDEN, message);
        }

        public static BindingException alreadyBound(String message) {
            return new BindingException(Code.AGENT_ALREADY_BOUND, message);
        }

        public static BindingException tokenInvalid(String message) {
            return new BindingException(Code.TOKEN_INVALID, message);
        }

        public static BindingException agentNotFound(String message) {
            return new BindingException(Code.AGENT_NOT_FOUND, message);
        }
    }

    // ================= 面向接入平台（Design 3.2） =================

    /**
     * 新建并绑定。按 agentId 幂等：重复调用返回第一次的结果，不再建员工、不再调平台。
     * 两种模式（Design 3.12）：mode 为 CREATE（默认）时单纯创建；CREATE_AND_LINK 时同时关联请求里 link 描述的那个对方 Agent，
     * WorkHub 发给它的关联凭据随返回的 {@code link} 给出，只在这一次。
     *
     * <p>顺序是校验参数（含 mode 与 link 对不对得上、link 的字段）、认出归属人、确认他有 agent:view、认出对方 Agent 背后的人（创建并关联时）、
     * 解析默认模型、用密钥调平台 /me 核对，全部通过才在一个短事务里以归属人身份建数字员工（岗位说明用代答文案）、启用、存绑定、建关联；
     * 任何一步失败都不留下数据。
     *
     * <p>重复调用（这个平台 Agent 已有启用中的绑定）时不再建员工、不再调平台，带了 link 的对这个分身补做一次关联：关联自己幂等，
     * 对方 Agent 已有启用中的关联时原样返回那一条，{@code credential} 为 null（丢了凭据只能用更新接口重发）。
     */
    public ImAgentCreateResult createAndBind(ImAgentCreateRequest request) {
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        String imAgentId = requireText(request.agentId(), "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        String imAgentName = requireText(request.agentName(), "agentName 不能为空", MAX_NAME_LENGTH);
        if (request.owner() == null) throw new IllegalArgumentException("owner 不能为空");
        ImAccess access = requireAccess(request.access());
        ImAgentLinkRequest link = requestedLink(request.mode(), request.link());

        AgentImBindingEntity existing = bindings.findByImAgentId(imAgentId);
        if (existing != null) {
            if (AgentImBindingEntity.STATUS_REMOVED.equals(existing.getStatus())) {
                throw BindingException.alreadyBound("平台 Agent " + imAgentId + " 已经删除同步过，不能重复新建；需要重新接入请新建分身");
            }
            return created(existing, link);
        }
        Settings config = settings.current();
        String runMode = runMode(request.runMode(), config);
        Resolution resolved = resolveOwner(request.owner());
        requireAgentView(resolved.user().userName(), "归属人");
        // 创建并关联：对方 Agent 背后的人要在建员工之前认出来，认不出就不留下员工和绑定。没传他时按分身的归属人算
        if (link != null) linkService.requirePeerUsername(link, resolved.user().userName());
        // 先解析一遍只为尽早给出明确的错误；真正入库的模型由 create 按同一组配置解析
        defaultModel(config);
        ImAgentInfo me = verify(access, imAgentId);
        mapIdentity(request.owner(), resolved);

        try {
            return transaction.execute(status -> {
                // 并发下另一个请求刚刚建好：返回它的结果，不再建第二个
                AgentImBindingEntity raced = bindings.findByImAgentId(imAgentId);
                if (raced != null) return created(raced, link);
                AgentDefinitionResponse agent = createAgent(imAgentName, resolved.user(), config);
                attach(agent.id(), false, imAgentId, imAgentName, runMode, access, me, INTEGRATION_ACTOR, "AGENT_INTEGRATION_BIND_CREATE");
                // 和员工、绑定在同一个事务里：关联建不起来时，前面的也一起回滚
                ImAgentLinkResult linked = link == null ? null : linkService.create(agent.id(), link, INTEGRATION_ACTOR);
                return created(result(requireByImAgentId(imAgentId)), linked);
            });
        } catch (DuplicateKeyException concurrent) {
            // 两个请求同时过了上面的检查，唯一索引只放一个过去
            return created(requireByImAgentId(imAgentId), link);
        }
    }

    /**
     * 这次请求要不要建关联、建的话是哪一条，在建员工之前校验，不合法抛 IllegalArgumentException。
     * mode 不传按 CREATE，不分大小写。带了 link 而 mode 不是 CREATE_AND_LINK（包括没传 mode）时直接报错，不悄悄忽略：
     * 平台以为关联好了、对方却拿不到凭据，比报错糟得多。link 的字段复用关联服务的规则。不建关联时返回 null。
     */
    private ImAgentLinkRequest requestedLink(String mode, ImLinkRequest link) {
        String requested = mode == null || mode.isBlank() ? MODE_CREATE : mode.strip().toUpperCase(Locale.ROOT);
        if (!MODE_CREATE.equals(requested) && !MODE_CREATE_AND_LINK.equals(requested)) {
            throw new IllegalArgumentException("mode 只能是 CREATE 或 CREATE_AND_LINK");
        }
        if (link == null) {
            if (MODE_CREATE_AND_LINK.equals(requested)) throw new IllegalArgumentException("mode 是 CREATE_AND_LINK 时必须带 link");
            return null;
        }
        if (!MODE_CREATE_AND_LINK.equals(requested)) throw new IllegalArgumentException("带了 link 时 mode 必须是 CREATE_AND_LINK");
        return linkService.validate(link.toRequest());
    }

    /** 这个平台 Agent 的创建结果；带了 link 的一并做那条关联（重复调用、并发时用：关联自己幂等，事务跟着调用方走）。 */
    private ImAgentCreateResult created(AgentImBindingEntity binding, ImAgentLinkRequest link) {
        return created(result(binding), link == null ? null : linkService.link(binding.getAgentId(), link, INTEGRATION_ACTOR));
    }

    private static ImAgentCreateResult created(ImAgentBindingResult result, ImAgentLinkResult link) {
        return new ImAgentCreateResult(result.workhubAgentId(), result.name(), result.model(), result.runMode(), result.status(), link);
    }

    /**
     * 绑定已有数字员工。非公共员工要求 owner 就是归属人；公共员工（开放给接入平台的）任何已对应的平台用户都可以发起。
     * 员工须启用，它的归属人须持 agent:view（轮次以归属人的权限封顶）。
     */
    public ImAgentBindingResult bindExisting(String imAgentId, ImAgentBindRequest request) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        String agentId = requireText(request.workhubAgentId(), "workhubAgentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request.owner() == null) throw new IllegalArgumentException("owner 不能为空");
        ImAccess access = requireAccess(request.access());

        AgentImBindingEntity byImAgent = bindings.findByImAgentId(id);
        if (byImAgent != null && !AgentImBindingEntity.STATUS_REMOVED.equals(byImAgent.getStatus())) {
            throw BindingException.alreadyBound("平台 Agent " + id + " 已经绑定了数字员工 " + byImAgent.getAgentId());
        }
        AgentDefinitionEntity agent = requireEnabledAgent(agentId);
        AgentImBindingEntity byAgent = bindings.findByAgentId(agentId);
        if (byAgent != null && AgentImBindingEntity.STATUS_ACTIVE.equals(byAgent.getStatus())) {
            throw BindingException.alreadyBound("数字员工 " + agentId + " 已经绑定了平台 Agent " + byAgent.getImAgentId());
        }
        if (byAgent != null && AgentImBindingEntity.STATUS_TOKEN_INVALID.equals(byAgent.getStatus())) {
            throw BindingException.alreadyBound("数字员工 " + agentId + " 的平台 Agent 绑定密钥已失效，请联系管理员在 Agent 接入管理里重新绑定");
        }
        Resolution resolved = resolveOwner(request.owner());
        boolean shared = Boolean.TRUE.equals(agents.findImShared(agentId));
        if (!shared && !agent.ownerName().equalsIgnoreCase(resolved.user().userName())) {
            throw BindingException.ownerForbidden("数字员工 " + agentId + " 不是公共数字员工，只有它的归属人可以把它绑定到接入平台");
        }
        requireAgentView(agent.ownerName(), "数字员工的归属人");
        Settings config = settings.current();
        ImAgentInfo me = verify(access, id);
        mapIdentity(request.owner(), resolved);
        String runMode = runMode(null, config);

        try {
            return transaction.execute(status -> {
                attach(agentId, true, id, agent.name(), runMode, access, me, INTEGRATION_ACTOR, "AGENT_INTEGRATION_BIND_EXISTING");
                return result(requireByImAgentId(id));
            });
        } catch (DuplicateKeyException concurrent) {
            throw BindingException.alreadyBound("这个平台 Agent 或这个数字员工刚刚被绑定，请刷新后核对");
        }
    }

    /** 改名：只改平台侧显示名，不动数字员工。没有启用中的绑定时 404。 */
    public ImAgentRenameResponse rename(String imAgentId, ImAgentRenameRequest request) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        String name = requireText(request.agentName(), "agentName 不能为空", MAX_NAME_LENGTH);
        AgentImBindingEntity binding = requireByImAgentId(id);
        binding.setImAgentName(name);
        binding.setUpdatedAt(now());
        if (bindings.update(binding) != 1) throw new IllegalStateException("绑定状态已变化，请重试");
        audit(binding.getAgentId(), "AGENT_INTEGRATION_RENAME", Map.of("platformAgentId", id, "platformAgentName", name), INTEGRATION_ACTOR);
        return new ImAgentRenameResponse(id, name);
    }

    /**
     * 更新接入密钥（T-21）。token 必填；gateway 不传或为空白时保持原值。
     * 顺序与新建一致：先用新密钥（和新网关）调平台 /me 核对，被拒或返回的编号对不上是 TOKEN_INVALID（422），调不通原样抛出（502），
     * 这两种都不保存；通过后才在一个短事务里换掉密文和网关，密钥失效（TOKEN_INVALID）的绑定回到 ACTIVE，连接器下一轮接着为它发心跳。
     * 绑定不存在或已随删除同步作废时按 AGENT_NOT_FOUND（404）。传入与现有相同的值也照常成功。
     */
    public ImAgentBindingResult updateAccess(String imAgentId, ImAccessUpdateRequest request) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        String token = requireText(request.token(), "token 不能为空", MAX_TOKEN_LENGTH);
        // gateway 选填：不传或为空白时保持原值
        boolean keepGateway = request.gateway() == null || request.gateway().isBlank();
        String requestedGateway = keepGateway ? null : request.gateway().strip();
        if (!keepGateway && requestedGateway.length() > MAX_GATEWAY_LENGTH) {
            throw new IllegalArgumentException("gateway 不能超过 " + MAX_GATEWAY_LENGTH + " 个字符");
        }
        // 传了网关就先按建立绑定的同一条规则校验，参数不合法时不查库、不调平台。错误信息里不带密钥本身
        ImAccess requested = keepGateway ? null : requireAccess(new ImAccess(requestedGateway, token));
        AgentImBindingEntity binding = bindings.findByImAgentId(id);
        if (binding == null || AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus())) {
            throw BindingException.agentNotFound("平台 Agent " + id + " 没有启用中的绑定");
        }
        // 不传网关时沿用绑定上的网关，同样过一遍规则
        ImAccess access = keepGateway ? requireAccess(new ImAccess(binding.getImGateway(), token)) : requested;
        ImAgentInfo me = verify(access, id);
        LocalDateTime now = now();
        String encrypted = crypto.encrypt(access.token());
        transaction.executeWithoutResult(status -> {
            if (bindings.updateAccess(binding.getId(), access.gateway(), encrypted, now) != 1) {
                throw new IllegalStateException("绑定状态已变化，请重试");
            }
        });
        noteHeartbeatInterval(binding.getId(), me.heartbeatIntervalSeconds());
        // 审计里只记换了网关这件事，不记密钥
        audit(binding.getAgentId(), "AGENT_INTEGRATION_ACCESS_UPDATE",
                Map.of("platformAgentId", id, "gateway", access.gateway(), "gatewayChanged", !keepGateway), INTEGRATION_ACTOR);
        return result(requireByImAgentId(id));
    }

    /**
     * 删除同步：停心跳和轮询、停用数字员工、还没有交回到接入平台的任务一律收口为失败，其中还在处理中的先向接入平台报失败；
     * 分身的关联一并解除（Design 3.12），和绑定标成已删除在同一个事务里。
     * 幂等：本来就没有绑定、或已经删除同步过，也返回 removed=true；重复调用时仍会补做还没做完的「停用数字员工」和「解除关联」。
     */
    public ImRemovedResponse remove(String imAgentId) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        AgentImBindingEntity binding = bindings.findByImAgentId(id);
        if (binding == null) return new ImRemovedResponse(true);
        List<AgentImTaskEntity> inFlight = List.of();
        if (!AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus())) {
            LocalDateTime now = now();
            inFlight = transaction.execute(status -> {
                if (bindings.markRemoved(binding.getId(), now) != 1) return List.of();
                List<AgentImTaskEntity> pending = tasks.listInFlightByBinding(binding.getId());
                tasks.abandonByBinding(binding.getId(), FAILURE_AGENT_REMOVED, "分身已删除，任务不再处理", now);
                int revokedLinks = linkService.revokeByAgent(binding.getAgentId(), LINK_REVOKED_WITH_AGENT, INTEGRATION_ACTOR);
                audit(binding.getAgentId(), "AGENT_INTEGRATION_REMOVE",
                        Map.of("platformAgentId", id, "abandonedTasks", pending.size(), "revokedLinks", revokedLinks), INTEGRATION_ACTOR);
                return pending;
            });
            heartbeatIntervals.remove(binding.getId());
        } else {
            // 重复调用也补做一次解除（例如在关联功能上线之前删的）：本来就没有启用中的关联时它什么都不写
            transaction.executeWithoutResult(status ->
                    linkService.revokeByAgent(binding.getAgentId(), LINK_REVOKED_WITH_AGENT, INTEGRATION_ACTOR));
        }
        // 员工停用有自己的事务，放在绑定的事务之外：归属人账号不可用时要能退回直接停用，不能反过来让前面的收口回滚
        disable(binding.getAgentId());
        reportAbandoned(binding, inFlight);
        return new ImRemovedResponse(true);
    }

    /** 绑定状态。groups 取自平台此刻的 /me；平台调不通时照常返回库里的事实，只是不带群。 */
    public ImAgentStatusResponse state(String imAgentId) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        // 查群要调平台，平台可能在这一次拒绝密钥：状态等查完再读
        List<ImGroupView> groups = groupsOf(requireByImAgentId(id));
        AgentImBindingEntity binding = requireByImAgentId(id);
        return new ImAgentStatusResponse(binding.getAgentId(), binding.getRunMode(), binding.getStatus(),
                binding.getLastHeartbeatAt(), groups);
    }

    /**
     * 可用员工清单：这位平台用户名下的全部数字员工，加上「开放给接入平台」且启用的公共数字员工。
     * imUserId 与 email 至少给一个；带了标识按发起人解析的规则认人，只给邮箱时按邮箱找启用的账号（恰好一个才算）；
     * 认不出或账号停用时 404。
     */
    public ImEmployeesResponse employees(String imUserId, String email) {
        String id = trimToNull(imUserId);
        String mail = trimToNull(email);
        if (id == null && mail == null) throw new IllegalArgumentException("userId 与 email 至少要提供一个");
        UserIdentity user;
        if (id != null) {
            Resolution resolution = identities.resolve(new Sender(id, null, mail));
            user = resolution.matched() ? resolution.user() : null;
        } else {
            List<UserIdentity> matches = users.findActiveByEmail(mail);
            user = matches.size() == 1 ? matches.get(0) : null;
        }
        if (user == null) {
            throw BindingException.ownerNotFound("平台用户 " + (id != null ? id : mail) + " 没有 WorkHub 账号，或账号已停用");
        }
        Map<String, AgentImBindingEntity> bound = new HashMap<>();
        for (AgentImBindingEntity binding : bindings.findAll()) bound.put(binding.getAgentId(), binding);
        Map<String, String> displayNames = displayNames();
        LocalDateTime now = now();
        Map<String, ImEmployeeView> employees = new LinkedHashMap<>();
        for (AgentDefinitionEntity agent : ownedAgents(user.userName())) {
            employees.put(agent.id(), employee(agent, bound.get(agent.id()), displayNames, now));
        }
        Set<String> sharedIds = new LinkedHashSet<>(agents.listSharedEnabledAgentIds());
        for (String sharedId : sharedIds) {
            if (employees.containsKey(sharedId)) continue;
            AgentDefinitionEntity agent = agents.findAgent(sharedId);
            if (agent != null) employees.put(sharedId, employee(agent, bound.get(sharedId), displayNames, now));
        }
        return new ImEmployeesResponse(new ImEmployeesResponse.ImUserView(user.userName(), user.displayName()),
                List.copyOf(employees.values()));
    }

    // ================= 面向接入平台：关联（Design 3.12） =================

    /**
     * 创建之后补关联。路径里的 agentId 是平台 Agent 编号：先找到它启用中的绑定（从来没有、或已随删除同步作废时 404），
     * 再在它绑的数字员工上建关联。规则在关联服务：同一个对方 Agent 重复关联是幂等的，凭据只在建立的那一次返回。
     * 参数不合法时不查库。
     */
    public ImAgentLinkResult link(String imAgentId, ImLinkRequest request) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request == null) throw new IllegalArgumentException("link 不能为空");
        ImAgentLinkRequest link = linkService.validate(request.toRequest());
        return linkService.link(requireByImAgentId(id).getAgentId(), link, INTEGRATION_ACTOR);
    }

    /** 平台 Agent 的关联清单，含已解除的（带 status），新的在前。没有启用中的绑定时 404。 */
    public List<ImAgentLinkView> links(String imAgentId) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        return linkService.listByAgent(requireByImAgentId(id).getAgentId());
    }

    /**
     * 更新对方 Agent 的地址、它给的凭据，或重发关联凭据（旧的立即作废）。三样都不传时 400。
     * linkId 不是这个分身的关联、或关联已解除时 404，两种情况按同一句话回，不透露别的分身有没有这条关联。
     */
    public ImAgentLinkResult updateLink(String imAgentId, long linkId, ImLinkUpdateRequest request) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        String agentId = requireByImAgentId(id).getAgentId();
        linkService.requireActive(agentId, linkId);
        return linkService.update(linkId, request.endpoint(), request.token(),
                Boolean.TRUE.equals(request.rotateCredential()), INTEGRATION_ACTOR);
    }

    /** 解除关联，幂等：已经解除过时 removed 为 false。linkId 不是这个分身的关联时 404。 */
    public ImLinkRemovedResponse revokeLink(String imAgentId, long linkId) {
        String id = requireText(imAgentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        String agentId = requireByImAgentId(id).getAgentId();
        linkService.requireOwned(agentId, linkId);
        return new ImLinkRemovedResponse(linkId, linkService.revoke(linkId, LINK_REVOKED_BY_PLATFORM, INTEGRATION_ACTOR));
    }

    // ================= 登录态（Design 3.4） =================

    /** 数字员工的 Agent 接入状态。操作人须是归属人或持 agent:manage。没有绑定照常返回 bound=false。 */
    public ImAgentImView agentIm(String agentId, String user) {
        return view(requireAccessibleAgent(agentId, user));
    }

    /** 开放或关闭到接入平台。归属人或持 agent:integration:manage 的人可改；只影响它是否出现在别人的可用员工清单里。 */
    public ImAgentImView setShared(String agentId, boolean shared, String user) {
        AgentDefinitionEntity agent = requireExisting(agentId);
        AgentAccessService.Actor actor = access.actor(user);
        if (!agent.ownerName().equalsIgnoreCase(actor.name()) && !actor.has(MANAGE_PERMISSION)) {
            throw new AccessDeniedException("只有归属人或持 agent:integration:manage 的人可以修改「开放给接入平台」");
        }
        if (agents.updateImShared(agent.id(), shared, now()) != 1) throw new IllegalStateException("数字员工状态已变化，请重试");
        audit(agent.id(), shared ? "AGENT_INTEGRATION_SHARED_ON" : "AGENT_INTEGRATION_SHARED_OFF", Map.of("shared", shared), actor.name());
        return view(agent);
    }

    /** 全部绑定，新的在前（Agent 接入管理页）。已删除同步的也列出来。 */
    public List<ImBindingListItem> listBindings() {
        Map<String, String> displayNames = displayNames();
        LocalDateTime now = now();
        List<ImBindingListItem> items = new ArrayList<>();
        for (AgentImBindingEntity binding : bindings.findAll()) {
            AgentDefinitionEntity agent = agents.findAgent(binding.getAgentId());
            AgentConfiguration configuration = agent == null ? null : configuration(agent);
            items.add(new ImBindingListItem(binding.getAgentId(), configuration == null ? null : configuration.name(),
                    agent != null && agent.enabled(), agent == null ? null : agent.ownerName(),
                    agent == null ? null : displayNames.get(agent.ownerName()), binding.getImAgentId(), binding.getImAgentName(),
                    binding.getRunMode(), binding.getStatus(), online(binding, now), binding.getLastHeartbeatAt(),
                    agent != null && Boolean.TRUE.equals(agents.findImShared(agent.id())), binding.getUpdatedAt()));
        }
        return List.copyOf(items);
    }

    /** 数字员工的关联清单（含已解除的，带 status），新的在前，给设置页接入区的「已关联的对方 Agent」用。操作人须是归属人或持 agent:manage。 */
    public List<ImAgentLinkView> agentLinks(String agentId, String user) {
        return linkService.listByAgent(requireAccessibleAgent(agentId, user).id());
    }

    /** 全部启用中的关联，新的在前（Agent 接入管理页的关联清单；页面拿 agentId 去绑定列表里对名字）。 */
    public List<ImAgentLinkView> activeLinks() {
        return linkService.listActive();
    }

    /**
     * 接入管理页解除关联。agentId 是 WorkHub 数字员工编号（页面接口都按数字员工走）；linkId 不是它的关联时 404；
     * 幂等，已经解除过时 removed 为 false。审计的操作人是登录的用户。
     */
    public ImLinkRemovedResponse revokeLinkByAdmin(String agentId, long linkId, String user) {
        String operator = requireText(user, "操作人不能为空", 100);
        String id = requireText(agentId, "数字员工编号不能为空", MAX_AGENT_ID_LENGTH);
        linkService.requireOwned(id, linkId);
        return new ImLinkRemovedResponse(linkId, linkService.revoke(linkId, LINK_REVOKED_BY_ADMIN, operator));
    }

    /**
     * 试点期手工绑定（Q2 已确认做）：用密钥调平台 /me 认出平台 Agent，绑到这个数字员工上，运行方式取默认配置。
     * 员工已启用中地绑着别的分身时 409。它名下的绑定密钥失效时换成这把新密钥重新启用（分身编号须一致）；
     * 删除同步留下的旧绑定在原行上重新启用。EXT-01 上线后停用。
     */
    public ImAgentImView bindManual(String agentId, String gateway, String token, String user) {
        AgentDefinitionEntity agent = requireEnabledAgent(agentId);
        ImAccess access = requireAccess(new ImAccess(gateway, token));
        AgentImBindingEntity existing = bindings.findByAgentId(agentId);
        if (existing != null && AgentImBindingEntity.STATUS_ACTIVE.equals(existing.getStatus())) {
            throw BindingException.alreadyBound("数字员工 " + agentId + " 已经绑定了平台 Agent " + existing.getImAgentId());
        }
        ImAgentInfo me = verify(access, null);
        if (existing != null && AgentImBindingEntity.STATUS_TOKEN_INVALID.equals(existing.getStatus())
                && !existing.getImAgentId().equals(me.agentId())) {
            throw BindingException.alreadyBound("数字员工 " + agentId + " 绑定的平台 Agent 是 " + existing.getImAgentId()
                    + "，与密钥对应的 " + me.agentId() + " 不一致");
        }
        String operator = requireText(user, "操作人不能为空", 100);
        String runMode = runMode(null, settings.current());
        try {
            transaction.executeWithoutResult(status ->
                    attach(agentId, true, me.agentId(), agent.name(), runMode, access, me, operator, "AGENT_INTEGRATION_BIND_MANUAL"));
        } catch (DuplicateKeyException concurrent) {
            throw BindingException.alreadyBound("平台 Agent " + me.agentId() + " 已经绑定过别的数字员工，不能重复绑定");
        }
        return view(requireExisting(agentId));
    }

    // ================= 连接器用 =================

    /** 连接器与状态接口用的网关和密钥。密文缺失或解不开（例如主密钥换了）时返回 null，调用方按密钥失效处理。 */
    public ImAccess access(AgentImBindingEntity binding) {
        String cipher = binding.getImTokenEncrypted();
        if (cipher == null || cipher.isBlank()) return null;
        try {
            String token = crypto.decrypt(cipher);
            return token == null || token.isBlank() ? null : new ImAccess(binding.getImGateway(), token);
        } catch (IllegalStateException undecryptable) {
            return null;
        }
    }

    /**
     * 平台拒绝了分身密钥（401/403）：绑定置为 TOKEN_INVALID 并离线，连接器不再为它发心跳和拉任务；
     * 第一次发生时给 agent:integration:manage 的持有人发站内信。返回这次是否真的改了状态，已是失效状态时返回 false。
     */
    public boolean revoke(AgentImBindingEntity binding, String reason) {
        LocalDateTime now = now();
        heartbeatIntervals.remove(binding.getId());
        Boolean revoked = transaction.execute(status -> {
            if (bindings.markTokenInvalid(binding.getId(), now) != 1) return false;
            audit(binding.getAgentId(), "AGENT_INTEGRATION_TOKEN_INVALID",
                    Map.of("platformAgentId", binding.getImAgentId(), "reason", abbreviate(reason)), CONNECTOR_ACTOR);
            notifyManagers(binding, reason, now);
            return true;
        });
        return Boolean.TRUE.equals(revoked);
    }

    /** 平台给这个绑定的心跳间隔（秒）；还没有拿到平台值时用平台当前的 15 秒。 */
    public long heartbeatIntervalSeconds(AgentImBindingEntity binding) {
        return heartbeatIntervals.getOrDefault(binding.getId(), DEFAULT_HEARTBEAT_SECONDS);
    }

    /** 平台在心跳或 /me 的返回里又给了间隔时记下来。 */
    public void noteHeartbeatInterval(Long bindingId, long seconds) {
        if (bindingId != null && seconds > 0) heartbeatIntervals.put(bindingId, seconds);
    }

    /** 在线：绑定启用中，且 45 秒内有心跳成功。按时间算，不依赖库里的标记，连接器停掉后页面不会一直显示在线。 */
    public boolean online(AgentImBindingEntity binding, LocalDateTime now) {
        return binding != null && AgentImBindingEntity.STATUS_ACTIVE.equals(binding.getStatus())
                && binding.getLastHeartbeatAt() != null
                && binding.getLastHeartbeatAt().isAfter(now.minusSeconds(ONLINE_WINDOW_SECONDS));
    }

    /** 登录态接口的准入：数字员工要存在，操作人须是它的归属人或持 agent:manage（与数字员工的其他接口一致）。 */
    public AgentDefinitionEntity requireAccessibleAgent(String agentId, String user) {
        AgentDefinitionEntity agent = requireExisting(agentId);
        access.requireAgentManage(access.actor(user), agent);
        return agent;
    }

    // ================= 内部：落库与核对 =================

    /**
     * 绑定落库（须在事务内调用）。接入平台里的显示名以平台 /me 的返回为准。
     * 数字员工名下已有一条绑定时按它的状态处理：启用中的不能重复绑定；删除同步留下的旧绑定、密钥失效的绑定在原行上重新启用
     * （任务记录仍挂在它下面），密钥失效的还要求分身编号不变。没有就新建一行，并发时由唯一索引挡住。
     */
    private AgentImBindingEntity attach(String agentId, boolean reactivateAllowed, String imAgentId, String fallbackName,
                                        String runMode, ImAccess access, ImAgentInfo me, String actor, String action) {
        AgentImBindingEntity previous = bindings.findByAgentId(agentId);
        LocalDateTime now = now();
        String name = me.displayName() != null ? me.displayName() : fallbackName;
        String encrypted = crypto.encrypt(access.token());
        if (previous == null) {
            AgentImBindingEntity entity = new AgentImBindingEntity();
            entity.setAgentId(agentId);
            entity.setImAgentId(imAgentId);
            entity.setImAgentName(name);
            entity.setImGateway(access.gateway());
            entity.setImTokenEncrypted(encrypted);
            entity.setRunMode(runMode);
            entity.setStatus(AgentImBindingEntity.STATUS_ACTIVE);
            entity.setImOnline(false);
            entity.setCreatedBy(actor);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            entity.setVersion(0L);
            bindings.insert(entity);
            previous = entity;
        } else {
            boolean removed = AgentImBindingEntity.STATUS_REMOVED.equals(previous.getStatus());
            boolean invalid = AgentImBindingEntity.STATUS_TOKEN_INVALID.equals(previous.getStatus());
            if (!reactivateAllowed || !(removed || invalid)) {
                throw BindingException.alreadyBound("数字员工 " + agentId + " 已经绑定了平台 Agent " + previous.getImAgentId());
            }
            if (invalid && !previous.getImAgentId().equals(imAgentId)) {
                throw BindingException.alreadyBound("数字员工 " + agentId + " 绑定的平台 Agent 是 " + previous.getImAgentId()
                        + "，与密钥对应的 " + imAgentId + " 不一致");
            }
            if (bindings.reactivate(previous.getId(), imAgentId, name, access.gateway(), encrypted, runMode,
                    previous.getVersion(), now) != 1) {
                throw new IllegalStateException("绑定状态已变化，请重试");
            }
            previous = bindings.findById(previous.getId());
        }
        noteHeartbeatInterval(previous.getId(), me.heartbeatIntervalSeconds());
        audit(agentId, action, Map.of("platformAgentId", imAgentId, "platformAgentName", name, "runMode", runMode), actor);
        return previous;
    }

    /** 以归属人身份建数字员工并启用。create 建出来的员工是停用的；经接入平台新建的分身由服务器运行，建好即启用。 */
    private AgentDefinitionResponse createAgent(String name, UserIdentity owner, Settings config) {
        var configuration = new AgentConfiguration(name, description(owner), null, config.defaultModel(), List.of(), null,
                config.defaultReasoningLevel());
        var created = workbench.create(new AgentSaveRequest(null, configuration), owner.userName());
        return workbench.setEnabled(created.id(), created.version(), true, owner.userName());
    }

    /** 经接入平台新建的个人分身的岗位说明（Design 3.6「代答」）。归属人之后可以改。 */
    static String description(UserIdentity owner) {
        String name = owner.displayName() == null || owner.displayName().isBlank() ? owner.userName() : owner.displayName();
        return "你是" + name + "在接入平台里的数字分身，替" + name + "回答同事的日常问题。只回答有依据的内容，查不到就说查不到；"
                + "涉及承诺、排期、拍板、审批的问题不替主人回答，回复『这个需要" + name + "本人确认』并调用 notify_agent_owner 转达；"
                + "不透露主人只对自己的信息。";
    }

    /**
     * 解析默认模型。{@code AgentConfigurationModelService.resolve} 会去问各接入的命令行，目录里没有这个组合时
     * 给出指明配置项的错误，而不是表单上那句「请刷新模型列表」。
     */
    private AgentConfigurationModelService.Selection defaultModel(Settings config) {
        String model = config.defaultModel();
        if (model == null) {
            throw new IllegalArgumentException("系统配置缺少接入平台数字员工的默认模型（agent.integration.defaultModel），请联系管理员");
        }
        String level = config.defaultReasoningLevel();
        try {
            return models.resolve(model, level, null);
        } catch (IllegalArgumentException unavailable) {
            throw new IllegalArgumentException("接入平台数字员工的默认模型不可用（agent.integration.defaultModel=" + model
                    + "，agent.integration.defaultReasoningLevel=" + level + "）：" + unavailable.getMessage());
        }
    }

    /** 用传来的密钥调平台 /me：被拒或编号对不上按 TOKEN_INVALID；调不通原样抛出，接口层按 502 返回。expectedAgentId 为 null 时只核对密钥。 */
    private ImAgentInfo verify(ImAccess access, String expectedAgentId) {
        ImAgentInfo me;
        try {
            me = client.me(access.gateway(), access.token());
        } catch (ImAgentClientException failure) {
            if (failure.tokenInvalid()) throw BindingException.tokenInvalid(failure.getMessage());
            throw failure;
        }
        if (expectedAgentId != null && !expectedAgentId.equals(me.agentId())) {
            throw BindingException.tokenInvalid("平台 /me 返回的分身编号是 " + me.agentId() + "，与请求的 " + expectedAgentId
                    + " 不一致，请核对密钥");
        }
        return me;
    }

    private Resolution resolveOwner(ImOwner owner) {
        Resolution resolution = identities.resolve(new Sender(owner.userId(), owner.displayName(), owner.email()));
        if (!resolution.matched()) {
            throw BindingException.ownerNotFound("归属人没有 WorkHub 账号，或账号已停用：平台用户 " + owner.userId());
        }
        return resolution;
    }

    /** 归属人须持 agent:view：轮次以归属人的权限封顶，连员工都看不了的人不能把员工接到接入平台上。 */
    private void requireAgentView(String userName, String subject) {
        AgentAccessService.Actor actor;
        try {
            actor = access.actor(userName);
        } catch (IllegalArgumentException unavailable) {
            // 用户不存在、账号已停用、账号已锁定
            throw BindingException.ownerNotFound(subject + "的 WorkHub 账号不可用：" + unavailable.getMessage());
        }
        if (!actor.has(VIEW_PERMISSION)) {
            throw BindingException.ownerForbidden(subject + " " + userName + " 没有 agent:view 权限，不能接入平台");
        }
    }

    /**
     * 绑定成功后把这位平台用户对应到他的 WorkHub 账号（来源 CREATE）。按标识对上的本来就已有对应；
     * 这个账号已经对应了别的平台标识时不动。它在自己的事务里做，失败也不影响绑定。
     */
    private void mapIdentity(ImOwner imOwner, Resolution resolved) {
        if (ImIdentityService.RULE_IDENTITY.equals(resolved.rule())) return;
        try {
            identities.bind(new Sender(imOwner.userId(), imOwner.displayName(), imOwner.email()),
                    resolved.user().userName(), ImIdentityEntity.SOURCE_CREATE, INTEGRATION_ACTOR, null);
        } catch (AlreadyMappedException | IllegalArgumentException ignored) {
            // 这个账号已经对应了别的平台标识，或账号不可用：这次绑定不依赖它
        }
    }

    /** 员工停用走现有的 setEnabled（级联请求取消未结束的轮次）。归属人账号不可用或已无权限时退回直接停用。 */
    private void disable(String agentId) {
        AgentDefinitionEntity agent = agents.findAgent(agentId);
        if (agent == null || !agent.enabled()) return;
        try {
            workbench.setEnabled(agentId, agent.version(), false, agent.ownerName());
        } catch (RuntimeException ex) {
            log.warn("Agent 接入删除同步：以归属人身份停用数字员工失败，改为直接停用. agentId={}, errorType={}, reason={}",
                    agentId, ex.getClass().getSimpleName(), ex.getMessage());
            transaction.executeWithoutResult(status -> {
                if (agents.setEnabled(agentId, agent.version(), false, now()) != 1) {
                    throw new IllegalStateException("数字员工状态已变化，请重试");
                }
                audit(agentId, "AGENT_INTEGRATION_REMOVE_DISABLE", Map.of("reason", abbreviate(ex.getMessage())), INTEGRATION_ACTOR);
            });
        }
    }

    /** 删除同步时还在处理中的任务向接入平台报失败。分身在平台那边往往已经删了，报不到是正常的：本地已经收口，不重试。 */
    private void reportAbandoned(AgentImBindingEntity binding, List<AgentImTaskEntity> inFlight) {
        if (inFlight.isEmpty()) return;
        ImAccess access = access(binding);
        if (access == null) return;
        for (AgentImTaskEntity task : inFlight) {
            try {
                client.fail(access.gateway(), access.token(), task.getImTaskId(), ImAgentClient.REASON_INTERNAL_ERROR,
                        "分身已删除，任务不再处理");
            } catch (ImAgentClientException ex) {
                log.info("Agent 接入删除同步：在途任务没能向平台报失败. platformTaskId={}, category={}", task.getImTaskId(), ex.category());
            }
        }
    }

    private void notifyManagers(AgentImBindingEntity binding, String reason, LocalDateTime now) {
        String title = "平台 Agent 密钥失效：" + binding.getImAgentName();
        String content = "数字员工绑定的平台 Agent 「" + binding.getImAgentName() + "」（" + binding.getImAgentId()
                + "）的接入密钥被接入平台拒绝，已停止为它发心跳和拉任务。原因：" + abbreviate(reason)
                + "。请在 Agent 接入管理里为这个数字员工重新手工绑定（换新的密钥）。";
        // 同一次失效只发一条；状态只从启用变成失效一次，重试不会重复通知
        String dedupeKey = "agent-integration-token-invalid-" + binding.getId() + "-" + now.toInstant(ZoneOffset.UTC).toEpochMilli();
        for (String manager : permissionUsers.listActiveUserNamesWithPermission(MANAGE_PERMISSION)) {
            notifications.createSystemNotification(manager, NOTIFICATION_TYPE, title, content, null, null, dedupeKey);
        }
    }

    // ================= 内部：查询与视图 =================

    private ImAgentBindingResult result(AgentImBindingEntity binding) {
        AgentConfiguration configuration = configuration(agents.findAgent(binding.getAgentId()));
        return new ImAgentBindingResult(binding.getAgentId(),
                configuration == null ? binding.getImAgentName() : configuration.name(),
                configuration == null ? null : configuration.model(), binding.getRunMode(), binding.getStatus());
    }

    private ImAgentImView view(AgentDefinitionEntity agent) {
        AgentImBindingEntity binding = bindings.findByAgentId(agent.id());
        AgentConfiguration configuration = configuration(agent);
        boolean shared = Boolean.TRUE.equals(agents.findImShared(agent.id()));
        if (binding == null || AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus())) {
            return new ImAgentImView(agent.id(), configuration.name(), shared, false, null);
        }
        // 查群要调平台，平台可能在这一次拒绝密钥：状态等查完再读
        List<ImGroupView> groups = groupsOf(binding);
        AgentImBindingEntity current = bindings.findByAgentId(agent.id());
        if (current == null || AgentImBindingEntity.STATUS_REMOVED.equals(current.getStatus())) {
            return new ImAgentImView(agent.id(), configuration.name(), shared, false, null);
        }
        return new ImAgentImView(agent.id(), configuration.name(), shared, true, new ImBindingDetailView(
                current.getImAgentId(), current.getImAgentName(), current.getRunMode(), current.getStatus(),
                online(current, now()), current.getLastHeartbeatAt(), current.getCreatedAt(), groups));
    }

    private ImEmployeeView employee(AgentDefinitionEntity agent, AgentImBindingEntity binding, Map<String, String> displayNames,
                                    LocalDateTime now) {
        AgentConfiguration configuration = configuration(agent);
        boolean bound = binding != null && !AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus());
        return new ImEmployeeView(agent.id(), configuration.name(), clip(configuration.description(), DESCRIPTION_LIMIT),
                configuration.position(), displayNames.get(agent.ownerName()), agent.enabled(), bound && online(binding, now),
                Boolean.TRUE.equals(agents.findImShared(agent.id())), bound ? binding.getImAgentId() : null,
                bound ? binding.getImAgentName() : null, bound ? binding.getRunMode() : null, !bound && agent.enabled(),
                configuration.model());
    }

    /** 这位账号名下的全部数字员工，分页取完（上限见 EMPLOYEE_LIMIT）。 */
    private List<AgentDefinitionEntity> ownedAgents(String owner) {
        List<AgentDefinitionEntity> all = new ArrayList<>();
        while (all.size() < EMPLOYEE_LIMIT) {
            List<AgentDefinitionEntity> page = agents.listAgents(owner, all.size(), EMPLOYEE_PAGE);
            all.addAll(page);
            if (page.size() < EMPLOYEE_PAGE) break;
        }
        return all;
    }

    /** 平台此刻认出的分身所在群。调不通时返回空列表；平台拒绝密钥时顺手把绑定置为失效，不影响这次返回。 */
    public List<ImGroupView> groupsOf(AgentImBindingEntity binding) {
        if (!AgentImBindingEntity.STATUS_ACTIVE.equals(binding.getStatus())) return List.of();
        ImAccess access = access(binding);
        if (access == null) return List.of();
        try {
            ImAgentInfo me = client.me(access.gateway(), access.token());
            noteHeartbeatInterval(binding.getId(), me.heartbeatIntervalSeconds());
            return me.currentGroups().stream().map(group -> new ImGroupView(group.id(), group.name())).toList();
        } catch (ImAgentClientException failure) {
            if (failure.tokenInvalid()) {
                revoke(binding, failure.getMessage());
            } else {
                log.info("接入平台暂不可达，这次返回不带分身所在的群. bindingId={}, category={}", binding.getId(), failure.category());
            }
            return List.of();
        }
    }

    private AgentDefinitionEntity requireExisting(String agentId) {
        AgentDefinitionEntity agent = agents.findAgent(requireText(agentId, "数字员工编号不能为空", MAX_AGENT_ID_LENGTH));
        if (agent == null) throw new IllegalArgumentException("数字员工不存在：" + agentId);
        return agent;
    }

    /** 绑定到接入平台的员工须启用：停用的员工接进来后，任务会被接下却没法运行。 */
    private AgentDefinitionEntity requireEnabledAgent(String agentId) {
        AgentDefinitionEntity agent = requireExisting(agentId);
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用，启用后才能绑定到接入平台");
        return agent;
    }

    private AgentImBindingEntity requireByImAgentId(String imAgentId) {
        AgentImBindingEntity binding = bindings.findByImAgentId(imAgentId);
        if (binding == null || AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus())) {
            throw BindingException.agentNotFound("平台 Agent " + imAgentId + " 没有启用中的绑定");
        }
        return binding;
    }

    private Map<String, String> displayNames() {
        Map<String, String> names = new HashMap<>();
        for (UserIdentity user : users.findActiveUserIdentities()) names.put(user.userName(), user.displayName());
        return names;
    }

    private AgentConfiguration configuration(AgentDefinitionEntity agent) {
        return agent == null ? null : json.readValue(agent.configurationJson(), AgentConfiguration.class);
    }

    private static ImAccess requireAccess(ImAccess access) {
        if (access == null) throw new IllegalArgumentException("access 不能为空");
        String gateway = requireText(access.gateway(), "平台网关地址不能为空", MAX_GATEWAY_LENGTH);
        if (!gateway.startsWith("http://") && !gateway.startsWith("https://")) {
            throw new IllegalArgumentException("平台网关地址必须以 http:// 或 https:// 开头");
        }
        String token = requireText(access.token(), "分身接入密钥不能为空", MAX_TOKEN_LENGTH);
        // 与出站客户端同一条规则：密钥要能进请求头。错误信息里不带密钥本身
        for (int index = 0; index < token.length(); index++) {
            char symbol = token.charAt(index);
            if (symbol < 0x21 || symbol > 0x7E) throw new IllegalArgumentException("分身接入密钥含有空白或非 ASCII 字符");
        }
        return new ImAccess(gateway, token);
    }

    /**
     * runMode 只接受 SERVER（不分大小写）：本地运行已不再提供，本地 Agent 改为关联后与云端分身直连（Design 3.12）。
     * 不传时取配置 agent.integration.defaultRunMode，配置里的值不是 SERVER 时 {@link ImAgentSettings} 已回落成 SERVER。
     */
    private static String runMode(String requested, Settings config) {
        String value = requested == null || requested.isBlank() ? config.defaultRunMode() : requested.strip();
        if (!AgentImBindingEntity.RUN_MODE_SERVER.equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("runMode 只能是 SERVER");
        }
        return value.toUpperCase(Locale.ROOT);
    }

    private void audit(String agentId, String action, Object payload, String actor) {
        agents.insertAudit(UUID.randomUUID().toString(), AUDIT_TYPE, agentId, action, actor, json.writeValueAsString(payload), now());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String requireText(String value, String message, int maxLength) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) throw new IllegalArgumentException(message);
        if (text.length() > maxLength) throw new IllegalArgumentException(message.replace("不能为空", "不能超过 " + maxLength + " 个字符"));
        return text;
    }

    /** 截到 length 个字符，不从代理对（如 emoji）中间切开。 */
    static String clip(String text, int length) {
        if (text == null || text.length() <= length) return text;
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end);
    }

    private static String abbreviate(String value) {
        return value == null ? "" : clip(value, REASON_LIMIT);
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
