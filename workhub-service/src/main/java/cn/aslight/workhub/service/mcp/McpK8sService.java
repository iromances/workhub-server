package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpK8sClusterMapper;
import cn.aslight.workhub.dao.mcp.McpK8sTargetMapper;
import cn.aslight.workhub.dao.mcp.McpResourceMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.kubernetes.KubernetesConnection;
import cn.aslight.workhub.mcp.kubernetes.KubernetesDiagnosticService;
import cn.aslight.workhub.model.mcp.McpK8sClusterConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sClusterEntity;
import cn.aslight.workhub.model.mcp.McpK8sClusterResponse;
import cn.aslight.workhub.model.mcp.McpK8sClusterSaveRequest;
import cn.aslight.workhub.model.mcp.McpK8sConnectionTestResponse;
import cn.aslight.workhub.model.mcp.McpK8sProfile;
import cn.aslight.workhub.model.mcp.McpK8sTargetConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sTargetEntity;
import cn.aslight.workhub.model.mcp.McpK8sTargetResponse;
import cn.aslight.workhub.model.mcp.McpK8sTargetSaveRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.service.system.SystemAuditService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * K8s 只读诊断的目标管理：集群保存 API 入口与只读令牌，目标把一个命名空间里登记的工作负载绑定到业务线和环境。
 * 令牌只写不读；目录里不带令牌，调用时按 clusterId 解密。
 */
@Service
public class McpK8sService {
    static final String DEFAULT_PROFILE_KEY = "diagnostic";
    private static final Pattern ENVIRONMENT_CODE_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");
    private static final int TARGET_KEY_MAX_LENGTH = 128;
    private static final Pattern TARGET_KEY_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0," + (TARGET_KEY_MAX_LENGTH - 1) + "}");
    private static final Pattern PROFILE_KEY_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,31}");
    private static final int MAX_WORKLOADS = 200;
    private static final int MAX_TOKEN_CHARS = 8192;
    private static final String CLUSTER = "MCP_K8S_CLUSTER";
    private static final String TARGET = "MCP_K8S_TARGET";

    private final McpK8sClusterMapper clusters;
    private final McpK8sTargetMapper targets;
    private final McpResourceMapper resources;
    private final BusinessLineMapper lines;
    private final McpCryptoService crypto;
    private final SystemAuditService audit;
    private final KubernetesDiagnosticService diagnostics;
    private final ObjectMapper json = new ObjectMapper();
    /** 由 McpResourceService 绑定：目标增删改后在事务提交后失效目录缓存。 */
    private volatile Runnable catalogInvalidator;

    @Autowired
    public McpK8sService(McpK8sClusterMapper clusters, McpK8sTargetMapper targets, McpResourceMapper resources,
                         BusinessLineMapper lines, McpCryptoService crypto, SystemAuditService audit) {
        this(clusters, targets, resources, lines, crypto, audit,
                new KubernetesDiagnosticService(McpAuditLogger.defaultLogger(new ObjectMapper())));
    }

    public McpK8sService(McpK8sClusterMapper clusters, McpK8sTargetMapper targets, McpResourceMapper resources,
                         BusinessLineMapper lines, McpCryptoService crypto, SystemAuditService audit,
                         KubernetesDiagnosticService diagnostics) {
        this.clusters = clusters;
        this.targets = targets;
        this.resources = resources;
        this.lines = lines;
        this.crypto = crypto;
        this.audit = audit;
        this.diagnostics = diagnostics;
    }

    void bindCatalogInvalidator(Runnable invalidator) {
        this.catalogInvalidator = invalidator;
    }

    // ================= 集群 =================

    public List<McpK8sClusterResponse> listClusters() {
        return clusters.findAll(false).stream().map(this::toClusterResponse).toList();
    }

    @Transactional
    public McpK8sClusterResponse createCluster(McpK8sClusterSaveRequest request, String operator, String ip) {
        McpK8sClusterEntity entity = toClusterEntity(new McpK8sClusterEntity(), request, true);
        ensureClusterNameAvailable(entity.getName(), null);
        clusters.insert(entity);
        McpK8sClusterEntity saved = requireCluster(entity.getId());
        audit("CREATE", CLUSTER, null, clusterSnapshot(saved), saved.getId(), operator, ip);
        invalidate();
        return toClusterResponse(saved);
    }

    @Transactional
    public McpK8sClusterResponse updateCluster(Long id, McpK8sClusterSaveRequest request, String operator, String ip) {
        McpK8sClusterEntity existing = requireCluster(id);
        // toClusterEntity 原地修改 existing，改动前的快照要先留好
        String before = clusterSnapshot(existing);
        McpK8sClusterEntity entity = toClusterEntity(existing, request, false);
        entity.setId(id);
        ensureClusterNameAvailable(entity.getName(), id);
        if (clusters.update(entity) == 0) throw new IllegalArgumentException("K8s 集群不存在");
        McpK8sClusterEntity saved = requireCluster(id);
        audit("UPDATE", CLUSTER, before, clusterSnapshot(saved), saved.getId(), operator, ip);
        invalidate();
        return toClusterResponse(saved);
    }

    /** 仍有目标引用的集群不能删除，避免目标悄悄失去连接。 */
    @Transactional
    public void deleteCluster(Long id, String operator, String ip) {
        McpK8sClusterEntity existing = requireCluster(id);
        if (clusters.countTargets(id) > 0) throw new IllegalArgumentException("K8s 集群已被目标引用，先删除或改绑目标");
        clusters.deleteById(id);
        audit("DELETE", CLUSTER, clusterSnapshot(existing), null, id, operator, ip);
        invalidate();
    }

    /** 保存前的连通性测试：只读版本信息。id 存在、入口地址没变而 token 为空时沿用已保存的令牌与 CA。 */
    public McpK8sConnectionTestResponse testClusterConnection(McpK8sClusterConnectionTestRequest request, String operator, String ip) {
        if (request == null) throw new IllegalArgumentException("K8s 连接测试参数不能为空");
        McpK8sClusterEntity existing = request.getId() == null ? null : requireCluster(request.getId());
        // 沿用已保存令牌与 CA 的前提是入口地址没变：换了地址就必须重新提供令牌，不把保存的令牌发往别处
        boolean reuse = existing != null && sameBaseUrl(request.getApiBaseUrl(), existing.getApiBaseUrl());
        String token = trimToNull(request.getToken());
        if (token == null && reuse) token = crypto.decrypt(existing.getTokenEncrypted());
        String caCertPem = trimToNull(request.getCaCertPem());
        if (caCertPem == null && reuse) caCertPem = trimToNull(existing.getCaCertPem());
        KubernetesConnection connection = connection(KubernetesConnection.normalizeBaseUrl(request.getApiBaseUrl()), caCertPem, token);
        return test(CLUSTER, request.getId(), () -> {
            Map<String, Object> version = diagnostics.probe(connection);
            String gitVersion = Objects.toString(version.get("gitVersion"), "");
            return List.of("集群版本 " + (gitVersion.isBlank() ? "未知" : gitVersion));
        }, operator, ip);
    }

    /** K8s 只读诊断：运行时的工具与连通性测试共用同一个实例（同一份限流与审计）。 */
    public KubernetesDiagnosticService diagnostics() {
        return diagnostics;
    }

    /** 运行时调用：按集群解密令牌。集群停用或令牌缺失时拒绝。 */
    public KubernetesConnection connection(Long clusterId) {
        McpK8sClusterEntity cluster = requireCluster(clusterId);
        if (!Boolean.TRUE.equals(cluster.getEnabled())) throw new IllegalArgumentException("K8s 集群已停用");
        return connection(cluster.getApiBaseUrl(), cluster.getCaCertPem(), crypto.decrypt(cluster.getTokenEncrypted()));
    }

    // ================= 目标 =================

    public List<McpK8sTargetResponse> listTargets(String businessLineCode, String environmentCode, boolean enabledOnly) {
        String environment = trimToNull(environmentCode);
        return targets.findAll(trimToNull(businessLineCode), environment == null ? null : environment.toUpperCase(Locale.ROOT),
                enabledOnly).stream().map(this::toTargetResponse).toList();
    }

    @Transactional
    public McpK8sTargetResponse createTarget(McpK8sTargetSaveRequest request, String operator, String ip) {
        TargetDraft draft = toTargetEntity(new McpK8sTargetEntity(), request, true);
        targets.insert(draft.entity());
        replaceBindings(draft.entity().getId(), draft.businessLineCodes());
        McpK8sTargetEntity saved = requireTarget(draft.entity().getId());
        audit("CREATE", TARGET, null, targetSnapshot(saved), saved.getId(), operator, ip);
        invalidate();
        return toTargetResponse(saved);
    }

    @Transactional
    public McpK8sTargetResponse updateTarget(Long id, McpK8sTargetSaveRequest request, String operator, String ip) {
        McpK8sTargetEntity existing = requireTarget(id);
        String before = targetSnapshot(existing);
        String previousKey = existing.getTargetKey();
        TargetDraft draft = toTargetEntity(existing, request, false);
        McpK8sTargetEntity entity = draft.entity();
        entity.setId(id);
        if (!previousKey.equals(entity.getTargetKey())) ensureTargetKeyAvailable(entity.getTargetKey());
        if (targets.update(entity) == 0) throw new IllegalArgumentException("K8s 目标不存在");
        replaceBindings(id, draft.businessLineCodes());
        McpK8sTargetEntity saved = requireTarget(id);
        audit("UPDATE", TARGET, before, targetSnapshot(saved), saved.getId(), operator, ip);
        invalidate();
        return toTargetResponse(saved);
    }

    @Transactional
    public void deleteTarget(Long id, String operator, String ip) {
        McpK8sTargetEntity existing = requireTarget(id);
        // 业务线绑定随目标一起删，快照要在删除前取
        String before = targetSnapshot(existing);
        targets.deleteBusinessLineBindings(id);
        targets.deleteById(id);
        audit("DELETE", TARGET, before, null, id, operator, ip);
        invalidate();
    }

    /** 已保存目标的只读探测：核对命名空间可读，并逐个核对已登记的工作负载。 */
    public McpK8sConnectionTestResponse testTargetConnection(McpK8sTargetConnectionTestRequest request, String operator, String ip) {
        if (request == null || request.getTargetId() == null) throw new IllegalArgumentException("请选择要测试的 K8s 目标");
        McpK8sTargetEntity target = requireTarget(request.getTargetId());
        List<String> workloads = readList(target.getWorkloadsJson());
        KubernetesConnection connection = connection(target.getClusterId());
        return test(TARGET, target.getId(), () -> {
            List<String> missing = diagnostics.missingWorkloads(connection, target.getNamespace(), workloads);
            if (!missing.isEmpty()) throw new IllegalArgumentException("命名空间可读，但找不到工作负载：" + String.join("、", missing));
            return List.of("命名空间 " + target.getNamespace() + " 可读，已核对 " + workloads.size() + " 个工作负载");
        }, operator, ip);
    }

    /** MCP 目录里的 K8s 目标：目标与集群都启用才出现；不带令牌。 */
    public List<Map<String, Object>> catalogTargets() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (McpK8sTargetEntity target : targets.findAll(null, null, true)) {
            McpK8sClusterEntity cluster = target.getClusterId() == null ? null : clusters.findById(target.getClusterId());
            if (cluster == null || !Boolean.TRUE.equals(cluster.getEnabled())) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", target.getTargetKey());
            item.put("clusterId", cluster.getId());
            item.put("clusterName", cluster.getName());
            item.put("businessLineCodes", businessLineCodes(target));
            item.put("environmentCode", target.getEnvironmentCode());
            item.put("name", target.getName());
            item.put("namespace", target.getNamespace());
            item.put("apiBaseUrl", cluster.getApiBaseUrl());
            item.put("caCertPem", trimToNull(cluster.getCaCertPem()));
            item.put("workloads", readList(target.getWorkloadsJson()));
            item.put("profiles", readProfiles(target.getProfilesJson()).stream().map(profile -> Map.of(
                    "key", profile.key(), "maxLines", profile.maxLines(), "timeoutSeconds", profile.timeoutSeconds(),
                    "maxBytes", profile.maxBytes(), "maxEvents", profile.maxEvents())).toList());
            result.add(item);
        }
        return result;
    }

    // ================= 内部 =================

    private static boolean sameBaseUrl(String left, String right) {
        if (left == null || right == null) return false;
        try {
            return KubernetesConnection.normalizeBaseUrl(left).equals(KubernetesConnection.normalizeBaseUrl(right));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private McpK8sClusterEntity toClusterEntity(McpK8sClusterEntity entity, McpK8sClusterSaveRequest request,
                                                boolean create) {
        if (request == null) throw new IllegalArgumentException("K8s 集群参数不能为空");
        String name = trimToNull(request.getName());
        if (name == null) throw new IllegalArgumentException("K8s 集群名称不能为空");
        if (name.length() > 128) throw new IllegalArgumentException("K8s 集群名称过长");
        entity.setName(name);
        entity.setApiBaseUrl(KubernetesConnection.normalizeBaseUrl(request.getApiBaseUrl()));
        String certificate = trimToNull(request.getCaCertPem());
        if (certificate != null && !parsableCertificate(certificate)) throw new IllegalArgumentException("K8s CA 证书无法解析");
        if (certificate == null && Boolean.TRUE.equals(request.getClearCaCert())) {
            // 明确要求不校验服务端证书
            certificate = null;
        } else if (certificate == null && !create) {
            // 修改时留空表示沿用，避免只改名称就把 CA 弄丢
            certificate = entity.getCaCertPem();
        }
        entity.setCaCertPem(certificate);
        String token = trimToNull(request.getToken());
        if (token != null) {
            if (token.length() > MAX_TOKEN_CHARS || token.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("K8s 访问令牌非法");
            }
            entity.setTokenEncrypted(crypto.encrypt(token));
        }
        // 新建必须给令牌；修改时留空表示沿用已保存的令牌
        if (trimToNull(entity.getTokenEncrypted()) == null) throw new IllegalArgumentException("K8s 访问令牌不能为空");
        entity.setEnabled(request.getEnabled() == null || request.getEnabled());
        entity.setRemark(trimToNull(request.getRemark()));
        return entity;
    }

    /** 校验后的目标及其业务线：业务线存在单独的绑定表里，不随实体落库。 */
    private record TargetDraft(McpK8sTargetEntity entity, List<String> businessLineCodes) {
    }

    private TargetDraft toTargetEntity(McpK8sTargetEntity entity, McpK8sTargetSaveRequest request, boolean create) {
        if (request == null) throw new IllegalArgumentException("K8s 目标参数不能为空");
        McpK8sClusterEntity cluster = request.getClusterId() == null ? null : clusters.findById(request.getClusterId());
        if (cluster == null) throw new IllegalArgumentException("K8s 集群不存在");
        List<String> businessLineCodes = new ArrayList<>();
        if (request.getBusinessLineCodes() != null) {
            for (String code : request.getBusinessLineCodes()) {
                String normalized = trimToNull(code);
                if (normalized != null && !businessLineCodes.contains(normalized)) businessLineCodes.add(normalized);
            }
        }
        if (businessLineCodes.isEmpty()) throw new IllegalArgumentException("业务线不能为空");
        for (String code : businessLineCodes) {
            if (lines.findByCode(code) == null) throw new IllegalArgumentException("业务线不存在：" + code);
        }
        String environment = trimToNull(request.getEnvironmentCode());
        if (environment == null) throw new IllegalArgumentException("环境不能为空");
        environment = environment.toUpperCase(Locale.ROOT);
        if (!ENVIRONMENT_CODE_PATTERN.matcher(environment).matches()) throw new IllegalArgumentException("环境编码不合法：" + environment);
        for (String code : businessLineCodes) {
            BusinessLineEntity line = lines.findByCode(code);
            if (line.getSupportedEnvironments() == null) continue;
            List<String> supported = Arrays.stream(line.getSupportedEnvironments().split(",")).map(String::trim)
                    .filter(supportedCode -> !supportedCode.isEmpty()).toList();
            if (!supported.isEmpty() && !supported.contains(environment)) {
                throw new IllegalArgumentException("环境 " + environment + " 不在业务线支持环境内：" + code);
            }
        }
        if (trimToNull(request.getNamespace()) == null) throw new IllegalArgumentException("命名空间不能为空");
        KubernetesDiagnosticService.requireLabel(request.getNamespace().trim(), "命名空间");
        List<String> workloads = new ArrayList<>();
        if (request.getWorkloads() != null) {
            for (String workload : request.getWorkloads()) {
                String normalized = trimToNull(workload);
                if (normalized == null) continue;
                KubernetesDiagnosticService.requireWorkload(normalized);
                if (!workloads.contains(normalized)) workloads.add(normalized);
            }
        }
        if (workloads.isEmpty()) throw new IllegalArgumentException("至少登记一个工作负载，不支持通配");
        if (workloads.size() > MAX_WORKLOADS) throw new IllegalArgumentException("工作负载不能超过 " + MAX_WORKLOADS + " 个");
        entity.setClusterId(cluster.getId());
        entity.setEnvironmentCode(environment);
        entity.setNamespace(request.getNamespace().trim());
        entity.setWorkloadsJson(writeJson(workloads));
        entity.setProfilesJson(writeJson(normalizeProfiles(request.getProfiles())));
        entity.setEnabled(request.getEnabled() == null || request.getEnabled());
        entity.setRemark(trimToNull(request.getRemark()));
        String key = trimToNull(request.getTargetKey());
        if (key == null) {
            // 修改时不传 key 表示沿用；自动生成只在新建时发生，否则每次保存都会换一个带序号的 key
            key = create ? generateTargetKey(businessLineCodes.getFirst(), environment, entity.getNamespace())
                    : entity.getTargetKey();
        } else {
            key = key.toLowerCase(Locale.ROOT);
            if (!TARGET_KEY_PATTERN.matcher(key).matches()) throw new IllegalArgumentException("目标 key 只能使用小写字母、数字、中划线");
            if (create) ensureTargetKeyAvailable(key);
        }
        entity.setTargetKey(key);
        // 修改时不传名称表示沿用
        String name = trimToNull(request.getName());
        if (name == null && !create) name = entity.getName();
        entity.setName(name != null ? name
                : BusinessLineLabels.format(businessLineCodes.getFirst(), businessLineName(businessLineCodes.getFirst()))
                + " " + environment + " K8s 目标 " + entity.getNamespace());
        return new TargetDraft(entity, businessLineCodes);
    }

    static List<McpK8sProfile> normalizeProfiles(List<McpK8sProfile> profiles) {
        List<McpK8sProfile> result = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (McpK8sProfile profile : profiles == null ? List.<McpK8sProfile>of() : profiles) {
            if (profile == null) continue;
            String key = trimToNull(profile.key());
            key = key == null ? DEFAULT_PROFILE_KEY : key;
            if (!PROFILE_KEY_PATTERN.matcher(key).matches()) throw new IllegalArgumentException("K8s 目标 profile 名称非法：" + key);
            if (!keys.add(key)) throw new IllegalArgumentException("K8s 目标 profile 名称重复：" + key);
            result.add(new McpK8sProfile(key,
                    clamp(profile.maxLines(), KubernetesDiagnosticService.DEFAULT_MAX_LINES, KubernetesDiagnosticService.MAX_LINES, "日志行数上限"),
                    clamp(profile.timeoutSeconds(), KubernetesDiagnosticService.DEFAULT_TIMEOUT_SECONDS, KubernetesDiagnosticService.MAX_TIMEOUT_SECONDS, "超时秒数"),
                    clamp(profile.maxBytes(), KubernetesDiagnosticService.DEFAULT_MAX_BYTES, KubernetesDiagnosticService.MAX_BYTES, "日志字节上限"),
                    clamp(profile.maxEvents(), KubernetesDiagnosticService.DEFAULT_MAX_EVENTS, KubernetesDiagnosticService.MAX_EVENTS, "事件条数上限")));
        }
        if (result.isEmpty()) {
            result.add(new McpK8sProfile(DEFAULT_PROFILE_KEY, KubernetesDiagnosticService.DEFAULT_MAX_LINES,
                    KubernetesDiagnosticService.DEFAULT_TIMEOUT_SECONDS, KubernetesDiagnosticService.DEFAULT_MAX_BYTES,
                    KubernetesDiagnosticService.DEFAULT_MAX_EVENTS));
        }
        return result;
    }

    private static int clamp(Integer value, int fallback, int max, String field) {
        if (value == null) return fallback;
        if (value <= 0) throw new IllegalArgumentException(field + "必须大于 0");
        return Math.min(value, max);
    }

    private String generateTargetKey(String businessLineCode, String environment, String namespace) {
        String owner = businessLineCode.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        String base = String.join("-", owner, environment.toLowerCase(Locale.ROOT), "k8s", namespace);
        // 列宽 128；真实的环境编码和命名空间远用不到，超长时让管理员手工指定而不是悄悄截断
        if (base.length() > TARGET_KEY_MAX_LENGTH) {
            throw new IllegalArgumentException("自动生成的目标 key 超过 " + TARGET_KEY_MAX_LENGTH + " 个字符，请手工指定 targetKey");
        }
        for (int index = 1; index <= 1000; index++) {
            String candidate = index == 1 ? base : base + "-" + index;
            if (targets.countByTargetKey(candidate) == 0 && resources.findByTargetKey(candidate) == null) return candidate;
        }
        throw new IllegalArgumentException("自动生成目标 key 失败：可用序号已用尽");
    }

    /** targetKey 在各工具间通用，不能与数据库、服务器目标重名。 */
    private void ensureTargetKeyAvailable(String targetKey) {
        if (targets.countByTargetKey(targetKey) > 0 || resources.findByTargetKey(targetKey) != null) {
            throw new IllegalArgumentException("目标 key 已存在：" + targetKey);
        }
    }

    private void ensureClusterNameAvailable(String name, Long currentId) {
        McpK8sClusterEntity duplicate = clusters.findByName(name);
        if (duplicate != null && !duplicate.getId().equals(currentId)) throw new IllegalArgumentException("K8s 集群名称已存在");
    }

    private void replaceBindings(Long targetId, List<String> businessLineCodes) {
        targets.deleteBusinessLineBindings(targetId);
        for (String code : businessLineCodes) targets.insertBusinessLineBinding(targetId, code);
    }

    private McpK8sClusterEntity requireCluster(Long id) {
        if (id == null) throw new IllegalArgumentException("K8s 集群不能为空");
        McpK8sClusterEntity entity = clusters.findById(id);
        if (entity == null) throw new IllegalArgumentException("K8s 集群不存在");
        return entity;
    }

    private McpK8sTargetEntity requireTarget(Long id) {
        if (id == null) throw new IllegalArgumentException("K8s 目标不能为空");
        McpK8sTargetEntity entity = targets.findById(id);
        if (entity == null) throw new IllegalArgumentException("K8s 目标不存在");
        return entity;
    }

    private KubernetesConnection connection(String apiBaseUrl, String caCertPem, String token) {
        try {
            return new KubernetesConnection(apiBaseUrl, caCertPem, token);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(trimToNull(token) == null ? "K8s 访问令牌不能为空" : ex.getMessage());
        }
    }

    private McpK8sConnectionTestResponse test(String targetType, Long id, Supplier<List<String>> action,
                                              String operator, String ip) {
        long startedAt = System.currentTimeMillis();
        String message;
        List<String> observations;
        String result;
        try {
            observations = action.get();
            result = "SUCCESS";
            message = "连接成功";
        } catch (RuntimeException ex) {
            observations = List.of();
            result = "FAILURE";
            message = ex.getMessage() == null ? "连接失败" : ex.getMessage();
        }
        long durationMs = System.currentTimeMillis() - startedAt;
        if (audit != null) {
            audit.operation(operator, id == null ? "ops:mcp-resource:create" : "ops:mcp-resource:update", "TEST_CONNECTION",
                    targetType, id == null ? null : String.valueOf(id), null, "observations=" + observations, result,
                    "SUCCESS".equals(result) ? null : message, ip);
        }
        return new McpK8sConnectionTestResponse("SUCCESS".equals(result), durationMs, message, observations, LocalDateTime.now());
    }

    private McpK8sClusterResponse toClusterResponse(McpK8sClusterEntity entity) {
        return new McpK8sClusterResponse(entity.getId(), entity.getName(), entity.getApiBaseUrl(),
                trimToNull(entity.getCaCertPem()) != null, trimToNull(entity.getTokenEncrypted()) != null,
                Boolean.TRUE.equals(entity.getEnabled()), entity.getId() == null ? 0 : clusters.countTargets(entity.getId()),
                entity.getRemark(), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private McpK8sTargetResponse toTargetResponse(McpK8sTargetEntity entity) {
        McpK8sClusterEntity cluster = entity.getClusterId() == null ? null : clusters.findById(entity.getClusterId());
        List<String> codes = businessLineCodes(entity);
        List<String> labels = codes.stream().map(code -> BusinessLineLabels.format(code, businessLineName(code))).toList();
        return new McpK8sTargetResponse(entity.getId(), entity.getTargetKey(), entity.getClusterId(),
                cluster == null ? null : cluster.getName(), entity.getName(), codes, labels, entity.getEnvironmentCode(),
                entity.getNamespace(), readList(entity.getWorkloadsJson()), readProfiles(entity.getProfilesJson()),
                Boolean.TRUE.equals(entity.getEnabled()), entity.getRemark(), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private List<String> businessLineCodes(McpK8sTargetEntity entity) {
        if (entity.getId() == null) return List.of();
        List<String> codes = targets.findBusinessLineCodes(entity.getId());
        return codes == null ? List.of() : codes;
    }

    private String businessLineName(String code) {
        BusinessLineEntity line = lines.findByCode(code);
        return line == null ? null : line.getBusinessLineName();
    }

    private void invalidate() {
        Runnable invalidator = catalogInvalidator;
        if (invalidator != null) invalidator.run();
    }

    private void audit(String action, String targetType, String before, String after, Long id, String operator, String ip) {
        if (audit == null) return;
        String permission = switch (action) {
            case "CREATE" -> "ops:mcp-resource:create";
            case "DELETE" -> "ops:mcp-resource:delete";
            default -> "ops:mcp-resource:update";
        };
        audit.operation(operator, permission, action, targetType, String.valueOf(id), before, after, "SUCCESS", null, ip);
    }

    private String clusterSnapshot(McpK8sClusterEntity entity) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("name", entity.getName());
        snapshot.put("apiBaseUrl", entity.getApiBaseUrl());
        snapshot.put("caCertConfigured", trimToNull(entity.getCaCertPem()) != null);
        snapshot.put("tokenConfigured", trimToNull(entity.getTokenEncrypted()) != null);
        snapshot.put("enabled", entity.getEnabled());
        snapshot.put("remark", entity.getRemark());
        return snapshot.toString();
    }

    private String targetSnapshot(McpK8sTargetEntity entity) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("targetKey", entity.getTargetKey());
        snapshot.put("clusterId", entity.getClusterId());
        snapshot.put("businessLineCodes", businessLineCodes(entity));
        snapshot.put("environmentCode", entity.getEnvironmentCode());
        snapshot.put("namespace", entity.getNamespace());
        snapshot.put("workloads", readList(entity.getWorkloadsJson()));
        snapshot.put("enabled", entity.getEnabled());
        snapshot.put("remark", entity.getRemark());
        return snapshot.toString();
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException ex) {
            throw new IllegalArgumentException("K8s 目标配置无法序列化", ex);
        }
    }

    private List<String> readList(String text) {
        if (text == null || text.isBlank()) return List.of();
        try {
            return json.readValue(text, new TypeReference<List<String>>() { });
        } catch (IOException ex) {
            throw new IllegalArgumentException("K8s 目标的工作负载配置无法解析", ex);
        }
    }

    private List<McpK8sProfile> readProfiles(String text) {
        if (text == null || text.isBlank()) return List.of();
        try {
            return json.readValue(text, new TypeReference<List<McpK8sProfile>>() { });
        } catch (IOException ex) {
            throw new IllegalArgumentException("K8s 目标的 profile 配置无法解析", ex);
        }
    }

    private static boolean parsableCertificate(String certificate) {
        try {
            return !CertificateFactory.getInstance("X.509").generateCertificates(
                    new ByteArrayInputStream(certificate.getBytes(StandardCharsets.UTF_8))).isEmpty();
        } catch (Exception ex) {
            return false;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
