package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentIntegrationLinkMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.im.AgentIntegrationLinkEntity;
import cn.aslight.workhub.model.im.ImAgentLinkRequest;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImIdentityService.Resolution;
import cn.aslight.workhub.service.im.ImIdentityService.Sender;
import cn.aslight.workhub.service.mcp.McpCryptoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 云端分身与其他 Agent 的关联（REQ-f28567e3 T-23a，Design 3.12）：建立、幂等返回、重新启用、更新、重发凭据、解除和清单，
 * 以及对方 Agent 调 /api/agent/peer 时按关联凭据认出是哪条关联、背后的哪个人（{@link #authenticate}）。
 *
 * <p>一条关联里有两把方向相反的凭据，都不以明文出这个类。WorkHub 发给对方 Agent 的关联凭据只在建立和重发的那一次
 * 随 {@link ImAgentLinkResult} 返回，库里只存它的 SHA-256 摘要；对方 Agent 给 WorkHub 的凭据（直连调它时带上）
 * 用 {@link McpCryptoService} 加密后存。审计的 payload 里两样都没有。
 *
 * <p>对方 Agent 背后是谁，就以谁的身份行事：peerUsername 是权限跟着走的那个人，必须是启用的 WorkHub 账号。
 * 他不是分身的归属人，这里不要求 agent:view（轮次以云端分身归属人的权限封顶）。
 *
 * <p>失败时抛 {@link BindingException}（与绑定服务同一套，接口层换成 HTTP 状态和 errorCode）：
 * 云端分身不存在、关联不存在或已解除是 AGENT_NOT_FOUND，背后的人对不上账号是 OWNER_NOT_FOUND；
 * 参数不合法抛 IllegalArgumentException（接口层按 400 返回）。
 *
 * <p>事务：{@link #create} 和 {@link #revokeByAgent} 自己不开事务，由调用方放进它的事务里（创建并关联、删除同步），
 * 审计和写入落在同一个事务；其余方法各开一个短事务。
 *
 * <p>给绑定服务接线用的几个入口都不写库：{@link #validate} 只校验参数，{@link #requirePeerUsername} 只认对方 Agent 背后的人
 * （创建并关联时在建员工之前调它们，认不出就不留下员工和绑定），{@link #requireOwned}、{@link #requireActive(String, long)}
 * 按云端分身编号认领一条关联（平台侧的更新、解除和接入管理页的解除都是拿分身编号进来的）。
 */
@Service
public class AgentIntegrationLinkService {

    /** 审计里的对象类型沿用数字员工的 AGENT，动作以 AGENT_INTEGRATION_ 开头，分身编号是审计对象，linkId 写进 payload。 */
    static final String AUDIT_TYPE = ImBindingService.AUDIT_TYPE;
    public static final String ACTION_CREATE = "AGENT_INTEGRATION_LINK_CREATE";
    /**
     * 已解除的关联在原行上重新启用。pm_agent_audit.action 只有 32 个字符，REACTIVATE 放不下，所以叫 REENABLE。
     */
    public static final String ACTION_REENABLE = "AGENT_INTEGRATION_LINK_REENABLE";
    public static final String ACTION_UPDATE = "AGENT_INTEGRATION_LINK_UPDATE";
    public static final String ACTION_ROTATE = "AGENT_INTEGRATION_LINK_ROTATE";
    public static final String ACTION_REVOKE = "AGENT_INTEGRATION_LINK_REVOKE";
    /** 关联凭据的前缀。后面的随机部分是 32 个字节的 Base64URL（不带填充），整张凭据共 47 个字符。 */
    static final String CREDENTIAL_PREFIX = "whp_";
    static final int CREDENTIAL_LENGTH = 47;
    private static final int CREDENTIAL_BYTES = 32;
    private static final Set<String> PEER_TYPES = Set.of(
            AgentIntegrationLinkEntity.PEER_LOCAL, AgentIntegrationLinkEntity.PEER_PLATFORM, AgentIntegrationLinkEntity.PEER_EXTERNAL);
    private static final int MAX_AGENT_ID_LENGTH = 64;
    private static final int MAX_PEER_AGENT_ID_LENGTH = 64;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_ENDPOINT_LENGTH = 255;
    private static final int MAX_TOKEN_LENGTH = 512;
    /** 审计的操作人和关联的 created_by 都是 100 个字符的列。 */
    private static final int MAX_ACTOR_LENGTH = 100;
    private static final int REASON_LIMIT = 300;
    /** 按分身编号认领不到关联时的话。不是这个分身的、已解除的都说同一句，见 {@link #requireActive(String, long)}。 */
    private static final String LINK_NOT_FOUND = "关联不存在：";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AgentIntegrationLinkMapper links;
    private final AgentMapper agents;
    private final UserMapper users;
    private final ImIdentityService identities;
    private final McpCryptoService crypto;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AgentIntegrationLinkService(AgentIntegrationLinkMapper links, AgentMapper agents, UserMapper users,
                                       ImIdentityService identities, McpCryptoService crypto,
                                       PlatformTransactionManager transactions, ObjectMapper json) {
        this(links, agents, users, identities, crypto, transactions, json, Clock.systemUTC());
    }

    AgentIntegrationLinkService(AgentIntegrationLinkMapper links, AgentMapper agents, UserMapper users,
                                ImIdentityService identities, McpCryptoService crypto,
                                PlatformTransactionManager transactions, ObjectMapper json, Clock clock) {
        this.links = links;
        this.agents = agents;
        this.users = users;
        this.identities = identities;
        this.crypto = crypto;
        this.transaction = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
    }

    // ================= 建立 =================

    /**
     * 建立关联，自己不开事务：调用方把它放进自己的事务里（创建并关联时分身和关联一起成功或一起回滚），审计也落在那个事务里。
     *
     * <p>幂等：这个云端分身和这个对方 Agent 已经有一条启用中的关联时原样返回它，不新建、不更新、不重发凭据
     * （{@code credential} 为 null；要换凭据用 {@link #update}）。已存在但解除过的在原行上重新启用：换上新凭据、地址、
     * 对方凭据的密文、名字和背后的人，主键不变。
     *
     * <p>顺序是校验参数、确认云端分身存在、看有没有那一条、认出背后的人，全部通过才生成凭据并写库，任何一步失败都不留下数据。
     * 并发下两个请求同时建同一条关联时，唯一键只放一个过去，另一个按幂等返回先建好的那一条。
     */
    public ImAgentLinkResult create(String agentId, ImAgentLinkRequest request, String actor) {
        String id = requireText(agentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        ImAgentLinkRequest link = validate(request);
        String operator = requireText(actor, "操作人不能为空", MAX_ACTOR_LENGTH);

        AgentDefinitionEntity agent = agents.findAgent(id);
        if (agent == null) throw BindingException.agentNotFound("数字员工不存在：" + id);
        AgentIntegrationLinkEntity existing = links.findByAgentAndPeer(id, link.peerType(), link.peerAgentId());
        if (existing != null && AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(existing.getStatus())) {
            return new ImAgentLinkResult(existing.getId(), null);
        }
        String peerUsername = peerUsername(link.owner(), "数字员工 " + id, agent.ownerName());
        LocalDateTime now = now();
        String credential = newCredential();
        String encrypted = crypto.encrypt(link.token());

        AgentIntegrationLinkEntity saved;
        String action;
        if (existing == null) {
            saved = new AgentIntegrationLinkEntity();
            saved.setAgentId(id);
            saved.setPeerType(link.peerType());
            saved.setPeerAgentId(link.peerAgentId());
            saved.setPeerAgentName(link.peerAgentName());
            saved.setPeerEndpoint(link.endpoint());
            saved.setPeerTokenEncrypted(encrypted);
            saved.setCredentialHash(digest(credential));
            saved.setPeerUsername(peerUsername);
            saved.setStatus(AgentIntegrationLinkEntity.STATUS_ACTIVE);
            saved.setCreatedBy(operator);
            saved.setCreatedAt(now);
            saved.setUpdatedAt(now);
            saved.setVersion(0L);
            try {
                links.insert(saved);
            } catch (DuplicateKeyException concurrent) {
                // 两个请求同时过了上面的检查，唯一键只放一个过去。先建好的那个带着凭据返回了，这里按幂等返回它那一条。
                // 用加锁读重读：事务里的普通读停在旧的快照上，可能还看不到刚提交的那一行
                AgentIntegrationLinkEntity raced = links.lockByAgentAndPeer(id, link.peerType(), link.peerAgentId());
                if (raced == null || !AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(raced.getStatus())) throw concurrent;
                return new ImAgentLinkResult(raced.getId(), null);
            }
            action = ACTION_CREATE;
        } else {
            if (links.reactivate(existing.getId(), link.peerAgentName(), link.endpoint(), encrypted, digest(credential), peerUsername,
                    existing.getVersion(), now) != 1) {
                throw new IllegalStateException("关联状态已变化，请重试");
            }
            // 审计要记换上之后的名字和背后的人，重读一次
            saved = links.findById(existing.getId());
            action = ACTION_REENABLE;
        }
        audit(saved, action, null, operator, now);
        return new ImAgentLinkResult(saved.getId(), credential);
    }

    /** 创建之后补关联的入口：自己开一个短事务调 {@link #create}。 */
    public ImAgentLinkResult link(String agentId, ImAgentLinkRequest request, String actor) {
        return transaction.execute(status -> create(agentId, request, actor));
    }

    /**
     * 只校验、不写库：建立关联的参数合不合规则（编号、名称、类型、地址、对方凭据的格式与长度），不合法抛 IllegalArgumentException。
     * 返回规范化后的请求：文本去掉首尾空白，类型规范成大写。「创建并关联」在建员工之前调它，{@link #create} 内部也用它，两处是同一套规则。
     */
    public ImAgentLinkRequest validate(ImAgentLinkRequest request) {
        if (request == null) throw new IllegalArgumentException("请求体不能为空");
        return new ImAgentLinkRequest(
                requireText(request.peerAgentId(), "对方 Agent 编号不能为空", MAX_PEER_AGENT_ID_LENGTH),
                requireText(request.peerAgentName(), "对方 Agent 名称不能为空", MAX_NAME_LENGTH),
                requirePeerType(request.peerType()),
                requireEndpoint(request.endpoint()),
                requireToken(request.token()),
                request.owner());
    }

    /**
     * 先认人、不写库：对方 Agent 背后的人对到哪个启用的 WorkHub 账号，返回账号名；对不上按 OWNER_NOT_FOUND 失败。
     * 「创建并关联」在建员工之前调它，那时分身还不存在，所以不给分身编号、给它将来的归属人账号名 ownerUserName：没传背后的人时按他算。
     * 这里只为了尽早失败，真正写进关联的仍是 {@link #create} 里认出来的那个。
     */
    public String requirePeerUsername(ImAgentLinkRequest request, String ownerUserName) {
        return peerUsername(request == null ? null : request.owner(), "云端分身", ownerUserName);
    }

    // ================= 更新、重发、解除 =================

    /**
     * 更新对方 Agent 的地址或它给的凭据：传空值表示保持原值，两者至少改一样（只重发凭据时可以都不传）。
     * rotateCredential 为 true 时重发一张新的关联凭据，旧的立即作废（摘要换掉），返回里带新凭据，否则 credential 为 null。
     * 已解除的关联不能更新（AGENT_NOT_FOUND）。传入与现有相同的值也照常成功。
     */
    public ImAgentLinkResult update(long linkId, String endpoint, String token, boolean rotateCredential, String actor) {
        String operator = requireText(actor, "操作人不能为空", MAX_ACTOR_LENGTH);
        String requestedEndpoint = optional(endpoint);
        String requestedToken = optional(token);
        if (requestedEndpoint == null && requestedToken == null && !rotateCredential) {
            throw new IllegalArgumentException("endpoint 与 token 至少要提供一个");
        }
        // 参数不合法时不查库、不加密。错误信息里不带凭据本身
        String newEndpoint = requestedEndpoint == null ? null : requireEndpoint(requestedEndpoint);
        String newToken = requestedToken == null ? null : requireToken(requestedToken);
        AgentIntegrationLinkEntity link = requireActive(linkId);
        LocalDateTime now = now();
        String encrypted = newToken == null ? null : crypto.encrypt(newToken);
        String credential = rotateCredential ? newCredential() : null;
        transaction.executeWithoutResult(status -> {
            long version = link.getVersion();
            if (newEndpoint != null || newToken != null) {
                link.setPeerEndpoint(newEndpoint == null ? link.getPeerEndpoint() : newEndpoint);
                link.setPeerTokenEncrypted(newToken == null ? link.getPeerTokenEncrypted() : encrypted);
                link.setUpdatedAt(now);
                if (links.update(link) != 1) throw new IllegalStateException("关联状态已变化，请重试");
                version++;
                audit(link, ACTION_UPDATE, null, operator, now);
            }
            if (rotateCredential) {
                // 摘要换掉之后，旧凭据按摘要查不到这条关联，立即作废
                if (links.replaceCredential(link.getId(), digest(credential), version, now) != 1) {
                    throw new IllegalStateException("关联状态已变化，请重试");
                }
                audit(link, ACTION_ROTATE, null, operator, now);
            }
        });
        return new ImAgentLinkResult(link.getId(), credential);
    }

    /** 解除关联，幂等：本来就没有、或已经解除过时返回 false，也不再写审计。已解除的行保留，重新关联时在原行上启用。 */
    public boolean revoke(long linkId, String reason, String actor) {
        String operator = requireText(actor, "操作人不能为空", MAX_ACTOR_LENGTH);
        Boolean revoked = transaction.execute(status -> {
            AgentIntegrationLinkEntity link = links.findById(linkId);
            if (link == null || !AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(link.getStatus())) return false;
            LocalDateTime now = now();
            if (links.revoke(link.getId(), link.getVersion(), now) != 1) throw new IllegalStateException("关联状态已变化，请重试");
            audit(link, ACTION_REVOKE, reason, operator, now);
            return true;
        });
        return Boolean.TRUE.equals(revoked);
    }

    /**
     * 解除一个云端分身的全部关联（删除分身时用），自己不开事务：调用方在自己的事务里调，审计和写入落在同一个事务。
     * 返回这次解除的条数；没有启用中的关联时返回 0，也不写审计。
     */
    public int revokeByAgent(String agentId, String reason, String actor) {
        String id = requireText(agentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        String operator = requireText(actor, "操作人不能为空", MAX_ACTOR_LENGTH);
        LocalDateTime now = now();
        // 下面一条语句把这个分身启用中的关联全部解除；审计按条写，所以先记下此刻启用中的有哪几条
        List<AgentIntegrationLinkEntity> active = links.listByAgent(id).stream()
                .filter(link -> AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(link.getStatus())).toList();
        int revoked = links.revokeByAgent(id, now);
        if (revoked > 0) {
            for (AgentIntegrationLinkEntity link : active) audit(link, ACTION_REVOKE, reason, operator, now);
        }
        return revoked;
    }

    // ================= 查询、认凭据 =================

    /** 某个云端分身的全部关联，含已解除的，建立时间新的在前。不含凭据。 */
    public List<ImAgentLinkView> listByAgent(String agentId) {
        String id = requireText(agentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        return links.listByAgent(id).stream().map(AgentIntegrationLinkService::view).toList();
    }

    /** 全部启用中的关联，建立时间新的在前。不含凭据。 */
    public List<ImAgentLinkView> listActive() {
        return links.listActive().stream().map(AgentIntegrationLinkService::view).toList();
    }

    /**
     * 对方 Agent 调 WorkHub 时按关联凭据认人：凭据有效且关联启用中才返回那条关联，否则返回 null（接口层按 401 返回）。
     * 先按摘要查，查到后再按字节常量时间比较一次：库里的等值比较受排序规则影响，不拿它当最终的判据。
     */
    public AgentIntegrationLinkEntity authenticate(String credential) {
        if (credential == null || credential.isBlank()) return null;
        byte[] digest = sha256(credential);
        AgentIntegrationLinkEntity link = links.findByCredentialHash(HexFormat.of().withLowerCase().formatHex(digest));
        if (link == null || !MessageDigest.isEqual(digest, HexFormat.of().parseHex(link.getCredentialHash()))) return null;
        return link;
    }

    /** 一条启用中的关联。不存在或已解除时按 AGENT_NOT_FOUND（404）失败。 */
    public AgentIntegrationLinkEntity requireActive(long linkId) {
        AgentIntegrationLinkEntity link = links.findById(linkId);
        if (link == null || !AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(link.getStatus())) {
            throw BindingException.agentNotFound("关联 " + linkId + " 不存在或已解除");
        }
        return link;
    }

    /**
     * 某个云端分身名下的关联，不看状态：给按分身编号进来的解除用，已解除的也认（调用方按幂等返回 removed=false）。
     * 不是它的（别的分身的，或从来没有这条）按 AGENT_NOT_FOUND 失败。
     */
    public AgentIntegrationLinkEntity requireOwned(String agentId, long linkId) {
        String id = requireText(agentId, "agentId 不能为空", MAX_AGENT_ID_LENGTH);
        AgentIntegrationLinkEntity link = links.findById(linkId);
        if (link == null || !id.equals(link.getAgentId())) throw BindingException.agentNotFound(LINK_NOT_FOUND + linkId);
        return link;
    }

    /**
     * 某个云端分身名下启用中的一条关联，给按分身编号进来的更新用。不是它的、已解除的，一律按 AGENT_NOT_FOUND 失败，并且是同一句话：
     * 调用方拿的是自己那个分身的编号，不能让它从措辞上看出别的分身有没有这条关联、是不是已经解除。
     */
    public AgentIntegrationLinkEntity requireActive(String agentId, long linkId) {
        AgentIntegrationLinkEntity link = requireOwned(agentId, linkId);
        if (!AgentIntegrationLinkEntity.STATUS_ACTIVE.equals(link.getStatus())) {
            throw BindingException.agentNotFound(LINK_NOT_FOUND + linkId);
        }
        return link;
    }

    // ================= 内部 =================

    /**
     * 对方 Agent 背后的人：传了就按发起人解析的三条规则对账号（和创建分身一样），没传取这个云端分身的归属人（ownerUserName）。
     * 两种情况都要求是启用的 WorkHub 账号，否则 OWNER_NOT_FOUND。subject 只用在错误信息里：分身已存在时是「数字员工 x」，建员工之前是「云端分身」。
     */
    private String peerUsername(ImOwner owner, String subject, String ownerUserName) {
        UserIdentity user;
        if (owner == null) {
            user = users.findActiveByUserName(ownerUserName);
        } else {
            Resolution resolution = identities.resolve(new Sender(owner.userId(), owner.displayName(), owner.email()));
            user = resolution.matched() ? resolution.user() : null;
        }
        if (user == null) {
            throw BindingException.ownerNotFound(owner == null
                    ? subject + " 的归属人 " + ownerUserName + " 没有 WorkHub 账号，或账号已停用"
                    : "对方 Agent 背后的人没有 WorkHub 账号，或账号已停用：平台用户 " + owner.userId());
        }
        return user.userName();
    }

    /** 写审计，须与关联的写入在同一个事务里（由调用方保证）。payload 只记这条关联的身份和背后的人，解除时加原因；不含两把凭据。 */
    private void audit(AgentIntegrationLinkEntity link, String action, String reason, String actor, LocalDateTime now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("linkId", link.getId());
        payload.put("peerType", link.getPeerType());
        payload.put("peerAgentId", link.getPeerAgentId());
        payload.put("peerAgentName", link.getPeerAgentName());
        payload.put("peerUsername", link.getPeerUsername());
        if (reason != null) payload.put("reason", ImBindingService.clip(reason, REASON_LIMIT));
        agents.insertAudit(UUID.randomUUID().toString(), AUDIT_TYPE, link.getAgentId(), action, actor,
                json.writeValueAsString(payload), now);
    }

    private static ImAgentLinkView view(AgentIntegrationLinkEntity link) {
        return new ImAgentLinkView(link.getId(), link.getAgentId(), link.getPeerType(), link.getPeerAgentId(),
                link.getPeerAgentName(), link.getPeerEndpoint(), link.getPeerUsername(), link.getStatus(),
                link.getCreatedBy(), link.getCreatedAt(), link.getUpdatedAt());
    }

    /** 新的关联凭据：32 个随机字节足够（256 位），不带填充的 Base64URL 可以直接放进请求头。 */
    private static String newCredential() {
        byte[] bytes = new byte[CREDENTIAL_BYTES];
        RANDOM.nextBytes(bytes);
        return CREDENTIAL_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 关联凭据的 SHA-256，小写十六进制。库里只存它。 */
    static String digest(String credential) {
        return HexFormat.of().withLowerCase().formatHex(sha256(credential));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("JDK 缺少 SHA-256", missing);
        }
    }

    private static String requirePeerType(String peerType) {
        String value = peerType == null ? "" : peerType.strip().toUpperCase(Locale.ROOT);
        if (value.isEmpty()) throw new IllegalArgumentException("对方 Agent 类型不能为空");
        if (!PEER_TYPES.contains(value)) throw new IllegalArgumentException("对方 Agent 类型只能是 LOCAL、PLATFORM 或 EXTERNAL");
        return value;
    }

    private static String requireEndpoint(String endpoint) {
        String value = requireText(endpoint, "对方 Agent 的地址不能为空", MAX_ENDPOINT_LENGTH);
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            throw new IllegalArgumentException("对方 Agent 的地址必须以 http:// 或 https:// 开头");
        }
        return value;
    }

    private static String requireToken(String token) {
        String value = requireText(token, "对方 Agent 给的凭据不能为空", MAX_TOKEN_LENGTH);
        // 与绑定服务的接入密钥同一条规则：凭据要能进请求头。错误信息里不带凭据本身
        for (int index = 0; index < value.length(); index++) {
            char symbol = value.charAt(index);
            if (symbol < 0x21 || symbol > 0x7E) throw new IllegalArgumentException("对方 Agent 给的凭据含有空白或非 ASCII 字符");
        }
        return value;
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

    /** 选填的值：不传或为空白时为 null，调用方据此保持原值。 */
    private static String optional(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
