package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.security.ServerFilePolicy;
import cn.aslight.workhub.dao.mcp.McpResourceMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper;
import cn.aslight.workhub.model.mcp.McpAuditEntryResponse;
import cn.aslight.workhub.model.mcp.McpAuditPageResponse;
import cn.aslight.workhub.model.mcp.McpBastionEntity;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpResourceEntity;
import cn.aslight.workhub.model.mcp.McpResourceProfile;
import cn.aslight.workhub.model.mcp.McpResourceResponse;
import cn.aslight.workhub.model.mcp.McpResourceSaveRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.project.ProjectInvolvedSystemEntity;
import cn.aslight.workhub.service.intake.ProjectKnowledgeBaseService;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class McpResourceService {
    @org.springframework.beans.factory.annotation.Autowired
    private InstanceDirectories directories = InstanceDirectories.defaults();


    private static final String DATABASE = "DATABASE";
    private static final String SERVER = "SERVER";
    private static final Pattern ENVIRONMENT_CODE_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");

    private final McpResourceMapper mcpResourceMapper;
    private final McpCryptoService mcpCryptoService;
    private final McpBastionService mcpBastionService;
    private final BusinessLineMapper businessLineMapper;
    private final ProjectInvolvedSystemMapper involvedSystemMapper;
    private final SysConfigService sysConfigService;
    private final GitlabSettingsService gitlabSettings;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    /** K8s 只读目标；单测用旧构造时不接，目录里就没有 K8s 目标。 */
    private McpK8sService kubernetes;

    /** 目录缓存的兜底有效期（毫秒）。 */
    static final long CATALOG_TTL_MILLIS = 60_000;

    /** 不接 K8s 目标的构造：目录里没有 K8s 目标。单测与既有调用方继续使用。 */
    public McpResourceService(McpResourceMapper mapper, McpCryptoService crypto, McpBastionService bastion,
                              BusinessLineMapper lines, ProjectInvolvedSystemMapper systems,
                              SysConfigService configs, GitlabSettingsService gitlabSettings) {
        this(mapper, crypto, bastion, lines, systems, configs, Clock.systemUTC(), gitlabSettings);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public McpResourceService(McpResourceMapper mapper, McpCryptoService crypto, McpBastionService bastion,
                              BusinessLineMapper lines, ProjectInvolvedSystemMapper systems,
                              SysConfigService configs, GitlabSettingsService gitlabSettings,
                              McpK8sService kubernetes) {
        this(mapper, crypto, bastion, lines, systems, configs, Clock.systemUTC(), gitlabSettings);
        bindKubernetes(kubernetes);
    }

    public McpResourceService(McpResourceMapper mcpResourceMapper,
                              McpCryptoService mcpCryptoService,
                              McpBastionService mcpBastionService,
                              BusinessLineMapper businessLineMapper,
                              ProjectInvolvedSystemMapper involvedSystemMapper,
                              SysConfigService sysConfigService) {
        this(mcpResourceMapper, mcpCryptoService, mcpBastionService, businessLineMapper, involvedSystemMapper,
                sysConfigService, Clock.systemUTC());
    }

    /** K8s 目标与数据库、服务器目标共用这一份目录缓存：目标增删改后由 McpK8sService 在事务提交后失效。 */
    void bindKubernetes(McpK8sService service) {
        this.kubernetes = service;
        if (service != null) {
            service.bindCatalogInvalidator(this::invalidateCatalogAfterCommit);
        }
        invalidateCatalog();
    }

    McpResourceService(McpResourceMapper mcpResourceMapper,
                       McpCryptoService mcpCryptoService,
                       McpBastionService mcpBastionService,
                       BusinessLineMapper businessLineMapper,
                       ProjectInvolvedSystemMapper involvedSystemMapper,
                       SysConfigService sysConfigService,
                       Clock clock) {
        this(mcpResourceMapper, mcpCryptoService, mcpBastionService, businessLineMapper, involvedSystemMapper,
                sysConfigService, clock, new GitlabSettingsService(sysConfigService));
    }

    private McpResourceService(McpResourceMapper mcpResourceMapper, McpCryptoService mcpCryptoService,
                       McpBastionService mcpBastionService, BusinessLineMapper businessLineMapper,
                       ProjectInvolvedSystemMapper involvedSystemMapper, SysConfigService sysConfigService,
                       Clock clock, GitlabSettingsService gitlabSettings) {
        this.gitlabSettings = gitlabSettings;
        this.mcpResourceMapper = mcpResourceMapper;
        this.mcpCryptoService = mcpCryptoService;
        this.mcpBastionService = mcpBastionService;
        this.businessLineMapper = businessLineMapper;
        this.involvedSystemMapper = involvedSystemMapper;
        this.sysConfigService = sysConfigService;
        this.clock = clock;
        this.objectMapper = new ObjectMapper();
    }

    public List<McpResourceResponse> list(String resourceType,
                                          String businessLineCode,
                                          String environmentCode,
                                          String keyword,
                                          boolean enabledOnly) {
        return mcpResourceMapper.findAll(normalizeResourceTypeOrNull(resourceType),
                        trimToNull(businessLineCode),
                        trimToNull(environmentCode),
                        trimToNull(keyword),
                        enabledOnly)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public McpResourceResponse create(McpResourceSaveRequest request) {
        McpResourceEntity entity = toEntity(new McpResourceEntity(), request, true);
        mcpResourceMapper.insert(entity);
        replaceBusinessLineBindings(entity.getId(), normalizeBusinessLineCodes(request));
        McpResourceResponse response = toResponse(requireExisting(entity.getId()));
        invalidateCatalogAfterCommit();
        return response;
    }

    @Transactional
    public McpResourceResponse update(Long id, McpResourceSaveRequest request) {
        McpResourceEntity existing = requireExisting(id);
        McpResourceEntity entity = toEntity(existing, request, false);
        entity.setId(id);
        mcpResourceMapper.update(entity);
        replaceBusinessLineBindings(id, normalizeBusinessLineCodes(request));
        McpResourceResponse response = toResponse(requireExisting(id));
        invalidateCatalogAfterCommit();
        return response;
    }

    @Transactional
    public void delete(Long id) {
        mcpResourceMapper.deleteBusinessLineBindings(id);
        if (mcpResourceMapper.deleteById(id) == 0) {
            throw new IllegalArgumentException("MCP 资源不存在");
        }
        invalidateCatalogAfterCommit();
    }

    private record CachedCatalog(McpCatalogResponse catalog, long expiresAtMillis) {
    }

    private final Object catalogLock = new Object();
    /** 下面两个字段只在 catalogLock 内读写。 */
    private CachedCatalog cachedCatalog;
    private long catalogInvalidations;

    /** 资源目录在进程内缓存：资源变更在事务提交后失效，另有兜底有效期，其他地方修改配置时最迟这么久收敛。 */
    public McpCatalogResponse catalog() {
        long invalidations;
        synchronized (catalogLock) {
            CachedCatalog cached = cachedCatalog;
            long now = clock.millis();
            if (cached != null && now < cached.expiresAtMillis()) {
                return cached.catalog();
            }
            invalidations = catalogInvalidations;
        }
        McpCatalogResponse catalog = loadCatalog();
        synchronized (catalogLock) {
            // 加载期间有资源变更时不缓存，否则读到的旧目录会滞留到兜底有效期结束
            if (catalogInvalidations == invalidations) {
                cachedCatalog = new CachedCatalog(catalog, clock.millis() + CATALOG_TTL_MILLIS);
            }
        }
        return catalog;
    }

    /** 资源新增、修改、删除后调用。在事务内时等提交后再失效，避免提交前的读取把旧目录重新填回缓存。 */
    private void invalidateCatalogAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidateCatalog();
                }
            });
            return;
        }
        invalidateCatalog();
    }

    private void invalidateCatalog() {
        synchronized (catalogLock) {
            catalogInvalidations++;
            cachedCatalog = null;
        }
    }

    private McpCatalogResponse loadCatalog() {
        List<McpResourceResponse> resources = list(null, null, null, null, true);
        List<Map<String, Object>> kubernetesTargets = loadKubernetesTargets();
        Set<String> businessLineCodes = new LinkedHashSet<>();
        Set<String> environmentCodes = new LinkedHashSet<>();
        resources.forEach(resource -> {
            businessLineCodes.addAll(resource.businessLineCodes());
            environmentCodes.add(resource.environmentCode());
        });
        // K8s 目标的业务线与环境要并进目录的公共部分，授权和工具描述才能认出这些业务线与环境
        for (Map<String, Object> target : kubernetesTargets) {
            businessLineCodes.addAll(stringList(target.get("businessLineCodes")));
            String environmentCode = trimToNull((String) target.get("environmentCode"));
            if (environmentCode != null) {
                environmentCodes.add(environmentCode);
            }
        }
        List<Map<String, Object>> businessLines = businessLineCatalog(businessLineCodes);
        List<Map<String, Object>> environments = environmentCodes.stream()
                .map(code -> Map.<String, Object>of(
                        "code", code,
                        "name", code,
                        "production", "prod".equalsIgnoreCase(code),
                        "enabled", true
                ))
                .toList();
        List<Map<String, Object>> databaseTargets = resources.stream()
                .filter(resource -> DATABASE.equals(resource.resourceType()))
                .map(this::databaseCatalogTarget)
                .toList();
        List<Map<String, Object>> serverTargets = resources.stream()
                .filter(resource -> SERVER.equals(resource.resourceType()))
                .map(this::serverCatalogTarget)
                .toList();
        return new McpCatalogResponse(
                businessLines,
                environments,
                databaseTargets,
                serverTargets,
                knowledgeCatalog(),
                gitlabSettings.catalogSummary(),
                kubernetesTargets
        );
    }

    /** 没有登记 K8s 目标（或旧构造没有接入）时是空列表，目录里照常带这个字段。 */
    private List<Map<String, Object>> loadKubernetesTargets() {
        return kubernetes == null ? List.of() : kubernetes.catalogTargets();
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> items)) {
            return List.of();
        }
        return items.stream().filter(Objects::nonNull).map(String::valueOf).toList();
    }

    public McpAuditPageResponse auditEntries(int pageNum, int pageSize) {
        Path path = Path.of(HostTools.environment("WORKHUB_MCP_AUDIT_LOG", "logs/mcp-audit.jsonl"));
        return auditEntries(path, pageNum, pageSize);
    }

    McpAuditPageResponse auditEntries(Path path, int pageNum, int pageSize) {
        int normalizedPageNum = Math.max(pageNum, 1);
        int normalizedPageSize = Math.min(Math.max(pageSize, 1), 500);
        if (!Files.exists(path)) {
            return new McpAuditPageResponse(0, List.of());
        }
        try {
            List<String> lines = Files.readAllLines(path);
            long offset = (long) (normalizedPageNum - 1) * normalizedPageSize;
            long total = 0;
            List<McpAuditEntryResponse> entries = new ArrayList<>();
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) {
                    continue;
                }
                Map<String, Object> fields = objectMapper.readValue(line, new TypeReference<>() {
                });
                if (total >= offset && entries.size() < normalizedPageSize) {
                    entries.add(new McpAuditEntryResponse(fields));
                }
                total++;
            }
            return new McpAuditPageResponse(total, entries);
        } catch (IOException ex) {
            throw new IllegalArgumentException("读取 MCP 审计日志失败：" + ex.getMessage(), ex);
        }
    }

    private Map<String, Object> databaseCatalogTarget(McpResourceResponse resource) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("key", resource.targetKey());
        target.put("publicResource", resource.publicResource());
        target.put("featureTags", resource.featureTags());
        target.put("businessLineCode", resource.businessLineCode());
        target.put("businessLineCodes", resource.businessLineCodes());
        target.put("environmentCode", resource.environmentCode());
        target.put("name", resource.name());
        target.put("systemName", resource.systemName());
        target.put("systemNames", resource.systemNames());
        target.put("host", resource.host());
        target.put("port", resource.port());
        target.put("schema", resource.databaseSchema());
        target.put("username", resource.username());
        target.put("password", decryptDatabasePassword(resource));
        Map<String, Object> tunnel = sshTunnel(resource);
        if (!tunnel.isEmpty()) {
            target.put("sshTunnel", tunnel);
        }
        target.put("profiles", resource.profiles().stream()
                .map(profile -> Map.of(
                        "key", profile.key(),
                        "maxRows", defaultInt(profile.maxRows(), 100),
                        "queryTimeoutSeconds", defaultInt(profile.queryTimeoutSeconds(), 10),
                        "maxResultBytes", defaultInt(profile.maxResultBytes(), 65536)
                ))
                .toList());
        return target;
    }

    private List<Map<String, Object>> businessLineCatalog(Set<String> resourceBusinessLineCodes) {
        Map<String, BusinessLineEntity> configuredLines = new LinkedHashMap<>();
        List<BusinessLineEntity> businessLineEntities = businessLineMapper.findAll(null);
        if (businessLineEntities == null) {
            businessLineEntities = List.of();
        }
        for (BusinessLineEntity entity : businessLineEntities) {
            String code = trimToNull(entity.getBusinessLineCode());
            String name = trimToNull(entity.getBusinessLineName());
            if (code != null) {
                configuredLines.put(code, entity);
            } else if (name != null) {
                configuredLines.put(name, entity);
            }
        }
        List<ProjectInvolvedSystemEntity> foundSystems = involvedSystemMapper.findAll(null, null, true, null);
        List<ProjectInvolvedSystemEntity> systems = foundSystems == null ? List.of() : foundSystems;
        Set<String> allCodes = new LinkedHashSet<>(configuredLines.keySet());
        allCodes.addAll(resourceBusinessLineCodes);
        return allCodes.stream()
                .map(code -> businessLineCatalogItem(code, configuredLines.get(code), systems))
                .toList();
    }

    private Map<String, Object> businessLineCatalogItem(String code,
                                                        BusinessLineEntity entity,
                                                        List<ProjectInvolvedSystemEntity> systems) {
        Map<String, Object> item = new LinkedHashMap<>();
        String name = entity == null ? code : firstNonBlank(entity.getBusinessLineName(), code);
        item.put("code", code);
        item.put("name", name);
        item.put("gitlabGroupName", entity == null ? null : trimToNull(entity.getGitlabGroupName()));
        item.put("involvedSystems", systemsByScope(systems, "BUSINESS_LINE", code, name));
        item.put("globalSystems", systemsByScope(systems, "MIDDLE_PLATFORM", ""));
        item.put("enabled", entity == null || !Boolean.FALSE.equals(entity.getEnabled()));
        return item;
    }

    private List<String> systemsByScope(List<ProjectInvolvedSystemEntity> systems, String scope, String... businessLineAliases) {
        Set<String> aliases = new LinkedHashSet<>();
        if (businessLineAliases != null) {
            for (String alias : businessLineAliases) {
                String normalized = trimToNull(alias);
                if (normalized != null) {
                    aliases.add(normalized);
                }
            }
        }
        return systems.stream()
                .filter(item -> scope.equals(item.getSystemScope()))
                .filter(item -> aliases.isEmpty()
                        || aliases.contains(nullToEmpty(item.getBusinessLine()))
                        || aliases.contains(nullToEmpty(item.getBusinessLineCode())))
                .map(ProjectInvolvedSystemEntity::getSystemName)
                .map(this::trimToNull)
                .filter(value -> value != null)
                .distinct()
                .toList();
    }

    private Map<String, Object> knowledgeCatalog() {
        Map<String, Object> knowledge = new LinkedHashMap<>();
        knowledge.put("projectVaultPath", sysConfigService.findPlainValue(
                ProjectKnowledgeBaseService.CONFIG_GROUP,
                ProjectKnowledgeBaseService.CONFIG_KEY_VAULT_PATH
        ));
        Path documents = directories.documents;
        knowledge.put("repositoriesRoot", directories.repositories.toString());
        knowledge.put("standardsRoot", directories.standards.toString());
        knowledge.put("workhubDocsRoot", directories.documents.toString());
        knowledge.put("workhubDocumentSource", "database");
        knowledge.put("requirementMaterialsRoot", directories.documents.toString());
        knowledge.put("projectDocumentPath", documents.toString());
        Path playbook = directories.playbook(sysConfigService);
        knowledge.put("playbookRepositoryRoot", playbook.toString());
        knowledge.put("projectPlaybookPath", playbook.resolve("docs/业务线").toString());
        knowledge.put("requirementRawPathPattern", "需求目录下 原始材料/历史版本/{版本ID}/source.md 与 manifest.json（需求目录即 requirementWikiPathPattern 中 研发评估.md 所在目录）。"
                + "附件以数据库为准，用 get_intake_attachment 读取正文或 ZIP 目录及成员。经独立授权可用 download_intake_attachment 分块获取原件。");
        knowledge.put("requirementWikiPathPattern", "WorkHub 文档缓存 {业务线编码}-{业务线名称}/需求/{需求编号}-{需求名称}/研发评估.md（仅 WorkHub 平台 BL000000-工作台）；agents-playbook 仓库 docs/业务线/{业务线编码}-{业务线名称}/需求/{审批编号}-{需求名称}/研发评估.md（其余业务线）");
        knowledge.put("historyDirectory", "历史版本/{版本ID}/");
        knowledge.put("wikiPublishRule", "用户确认后 WorkHub 平台需求（BL000000-工作台）保存到数据库，按需导出到文档缓存 BL000000-工作台/需求，其余业务线发布到 agents-playbook 仓库 docs/业务线/{业务线编码}-{业务线名称}/需求/{审批编号}-{需求名称}，按同样结构归档；原始材料与输入版本随需求目录归档，附件以数据库为准，分析结果保存在数据库，知识库只读");
        return knowledge;
    }

    private Map<String, Object> serverCatalogTarget(McpResourceResponse resource) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("key", resource.targetKey());
        target.put("publicResource", resource.publicResource());
        target.put("featureTags", resource.featureTags());
        target.put("businessLineCode", resource.businessLineCode());
        target.put("businessLineCodes", resource.businessLineCodes());
        target.put("environmentCode", resource.environmentCode());
        target.put("name", resource.name());
        target.put("systemName", resource.systemName());
        target.put("systemNames", resource.systemNames());
        target.put("host", resource.host());
        target.put("port", resource.port());
        target.put("username", resource.username());
        target.put("password", decryptSshPassword(resource));
        target.put("identityFile", resource.sshIdentityFile());
        Map<String, Object> tunnel = sshTunnel(resource);
        if (!tunnel.isEmpty()) {
            target.put("sshTunnel", tunnel);
        }
        target.put("allowedServices", resource.allowedServices());
        target.put("allowedLogPaths", resource.allowedLogPaths());
        target.put("profiles", resource.profiles().stream()
                .map(profile -> Map.of(
                        "key", profile.key(),
                        "maxOutputLines", defaultInt(profile.maxOutputLines(), 500),
                        "timeoutSeconds", defaultInt(profile.timeoutSeconds(), 10)
                ))
                .toList());
        return target;
    }

    private Map<String, Object> sshTunnel(McpResourceResponse resource) {
        Map<String, Object> tunnel = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(resource.sshBastionEnabled()) && resource.sshBastionHost() != null) {
            tunnel.put("bastionId", resource.bastionId());
            tunnel.put("bastionHost", resource.sshBastionHost());
            tunnel.put("bastionPort", defaultInt(resource.sshBastionPort(), 22));
            tunnel.put("bastionUser", resource.sshBastionUser());
            tunnel.put("password", decryptSshBastionPassword(resource));
            tunnel.put("identityFile", resource.sshIdentityFile());
        }
        return tunnel;
    }

    private String normalizeEnvironmentCode(String environmentCode, String businessLineCode) {
        String normalized = trimToNull(environmentCode);
        if (normalized == null) {
            throw new IllegalArgumentException("环境不能为空");
        }
        normalized = normalized.toUpperCase(Locale.ROOT);
        if (!ENVIRONMENT_CODE_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("环境编码不合法：" + normalized);
        }
        if (trimToNull(businessLineCode) == null) {
            return normalized;
        }
        BusinessLineEntity businessLine = businessLineMapper.findByCode(businessLineCode);
        if (businessLine != null && businessLine.getSupportedEnvironments() != null) {
            List<String> supported = Arrays.stream(businessLine.getSupportedEnvironments().split(","))
                    .map(String::trim)
                    .filter(code -> !code.isEmpty())
                    .toList();
            if (!supported.isEmpty() && !supported.contains(normalized)) {
                throw new IllegalArgumentException("环境 " + normalized + " 不在业务线支持环境内");
            }
        }
        return normalized;
    }

    private McpResourceEntity requireExisting(Long id) {
        McpResourceEntity entity = mcpResourceMapper.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("MCP 资源不存在");
        }
        return entity;
    }

    private McpResourceEntity toEntity(McpResourceEntity entity, McpResourceSaveRequest request, boolean create) {
        String resourceType = normalizeResourceType(request.getResourceType());
        boolean publicResource = isPublicResource(request);
        List<String> businessLineCodes = normalizeBusinessLineCodes(request);
        validateByResourceType(resourceType, entity, request);
        GeneratedTarget generatedTarget = resolveTarget(resourceType, entity, request, create);
        entity.setResourceType(resourceType);
        entity.setTargetKey(generatedTarget.targetKey());
        entity.setPublicResource(publicResource);
        entity.setFeatureTagsJson(writeJson(normalizeFeatureTags(request.getFeatureTags())));
        entity.setBusinessLineCode(publicResource ? "" : businessLineCodes.getFirst());
        entity.setEnvironmentCode(normalizeEnvironmentCode(request.getEnvironmentCode(), entity.getBusinessLineCode()));
        entity.setName(generatedTarget.name());
        entity.setSystemName(writeJson(normalizeSystemNames(request)));
        entity.setHost(requireValue(request.getHost(), "目标主机不能为空"));
        entity.setPort(request.getPort());
        entity.setDatabaseSchema(trimToNull(request.getDatabaseSchema()));
        entity.setUsername(trimToNull(request.getUsername()));
        entity.setPasswordEncrypted(encryptOrKeep(firstNonBlank(request.getPassword(), request.getSecretRef()), entity.getPasswordEncrypted()));
        if (trimToNull(firstNonBlank(request.getPassword(), request.getSecretRef())) != null) {
            entity.setSecretRef(null);
        }
        entity.setSshPasswordEncrypted(encryptOrKeep(request.getSshPassword(), entity.getSshPasswordEncrypted()));
        entity.setSshBastionEnabled(Boolean.TRUE.equals(request.getSshBastionEnabled()));
        if (DATABASE.equals(resourceType)) {
            entity.setBastionId(resolveDatabaseBastionId(entity, request));
        } else {
            entity.setBastionId(null);
            entity.setSshBastionHost(trimToNull(request.getSshBastionHost()));
            entity.setSshBastionPort(request.getSshBastionPort());
            entity.setSshBastionUser(trimToNull(request.getSshBastionUser()));
            entity.setSshBastionPasswordEncrypted(encryptOrKeep(request.getSshBastionPassword(), entity.getSshBastionPasswordEncrypted()));
            entity.setSshIdentityFile(trimToNull(request.getSshIdentityFile()));
        }
        entity.setAllowedServicesJson(writeJson(request.getAllowedServices() == null ? List.of() : request.getAllowedServices()));
        if (!SERVER.equals(resourceType) || create || request.getAllowedLogPaths() != null) {
            entity.setAllowedLogPathsJson(writeJson(normalizeAllowedLogPaths(resourceType, request.getAllowedLogPaths())));
        }
        entity.setProfilesJson(writeJson(normalizeProfiles(request.getProfiles(), resourceType)));
        entity.setEnabled(request.getEnabled() == null || request.getEnabled());
        entity.setRemark(trimToNull(request.getRemark()));
        return entity;
    }

    private GeneratedTarget resolveTarget(String resourceType,
                                          McpResourceEntity existing,
                                          McpResourceSaveRequest request,
                                          boolean create) {
        String requestedTargetKey = trimToNull(request.getTargetKey());
        String targetKey;
        if (requestedTargetKey != null) {
            targetKey = requestedTargetKey;
            McpResourceEntity duplicate = mcpResourceMapper.findByTargetKey(targetKey);
            if (duplicate != null && (existing.getId() == null || !duplicate.getId().equals(existing.getId()))) {
                throw new IllegalArgumentException("目标 key 已存在");
            }
        } else if (!create && trimToNull(existing.getTargetKey()) != null) {
            targetKey = existing.getTargetKey();
        } else {
            targetKey = nextAvailableGeneratedTargetKey(resourceType, request);
        }
        String name = firstNonBlank(request.getName(), create ? null : existing.getName());
        if (name == null) {
            name = generateTargetName(resourceType, request);
        }
        return new GeneratedTarget(targetKey, name);
    }

    private String nextAvailableGeneratedTargetKey(String resourceType, McpResourceSaveRequest request) {
        String baseKey = generatedTargetKeyBase(resourceType, request);
        for (int index = 1; index <= 1000; index++) {
            String candidate = index == 1 ? baseKey : baseKey + "-" + index;
            if (mcpResourceMapper.findByTargetKey(candidate) == null) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("自动生成目标 key 失败：可用序号已用尽");
    }

    private String generatedTargetKeyBase(String resourceType, McpResourceSaveRequest request) {
        String ownerKey = resourceOwnerKey(request);
        String environmentCode = requireValue(request.getEnvironmentCode(), "环境不能为空");
        String host = requireValue(request.getHost(), "目标主机不能为空");
        Integer port = request.getPort();
        if (port == null || port <= 0) {
            throw new IllegalArgumentException("端口必须大于 0");
        }
        return String.join("-",
                sanitizeKeyPart(ownerKey),
                sanitizeKeyPart(environmentCode),
                DATABASE.equals(resourceType) ? "db" : "server",
                sanitizeKeyPart(host),
                String.valueOf(port)
        );
    }

    private String sanitizeKeyPart(String value) {
        String normalized = requireValue(value, "目标 key 组成字段不能为空")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        return normalized.isBlank() ? "target" : normalized;
    }

    private String generateTargetName(String resourceType, McpResourceSaveRequest request) {
        String ownerName = isPublicResource(request)
                ? "公共资源"
                : businessLineName(normalizeBusinessLineCodes(request).getFirst());
        String environmentCode = requireValue(request.getEnvironmentCode(), "环境不能为空");
        String host = requireValue(request.getHost(), "目标主机不能为空");
        Integer port = request.getPort();
        if (port == null || port <= 0) {
            throw new IllegalArgumentException("端口必须大于 0");
        }
        String typeName = DATABASE.equals(resourceType) ? "数据库目标" : "服务器目标";
        return ownerName + " " + environmentCode + " " + typeName + " " + host + ":" + port;
    }

    private String businessLineName(String businessLineCode) {
        BusinessLineEntity businessLine = businessLineMapper.findByCode(businessLineCode);
        if (businessLine == null || trimToNull(businessLine.getBusinessLineName()) == null) {
            return businessLineCode;
        }
        return businessLine.getBusinessLineName().trim();
    }

    private void validateByResourceType(String resourceType, McpResourceEntity existing, McpResourceSaveRequest request) {
        if (request.getPort() == null || request.getPort() <= 0) {
            throw new IllegalArgumentException("端口必须大于 0");
        }
        if (DATABASE.equals(resourceType)) {
            requireValue(request.getUsername(), "数据库用户名不能为空");
            if (!hasAnySecret(request.getPassword(), request.getSecretRef(), existing.getPasswordEncrypted(), existing.getSecretRef())) {
                throw new IllegalArgumentException("数据库密码不能为空");
            }
            resolveDatabaseBastionId(existing, request);
            return;
        }
        if (SERVER.equals(resourceType)) {
            requireValue(request.getUsername(), "服务器 SSH 用户不能为空");
            if (!hasAnySecret(request.getSshPassword(), existing.getSshPasswordEncrypted(), request.getSshIdentityFile(), existing.getSshIdentityFile())) {
                throw new IllegalArgumentException("服务器 SSH 密码或私钥文件不能为空");
            }
            validateLegacyBastionCredential(existing, request);
        }
    }

    private List<McpResourceProfile> normalizeProfiles(List<McpResourceProfile> profiles, String resourceType) {
        List<McpResourceProfile> normalized = profiles == null || profiles.isEmpty()
                ? List.of(defaultProfile(resourceType))
                : profiles;
        normalized.forEach(profile -> requireValue(profile.key(), "profile key 不能为空"));
        return normalized;
    }

    private List<String> normalizeBusinessLineCodes(McpResourceSaveRequest request) {
        if (isPublicResource(request)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        if (request.getBusinessLineCodes() != null) {
            request.getBusinessLineCodes().forEach(value -> {
                String normalized = trimToNull(value);
                if (normalized != null && !values.contains(normalized)) {
                    values.add(normalized);
                }
            });
        }
        String legacy = trimToNull(request.getBusinessLineCode());
        if (legacy != null && !values.contains(legacy)) {
            values.add(legacy);
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException("业务线不能为空");
        }
        return values;
    }

    private String resourceOwnerKey(McpResourceSaveRequest request) {
        return isPublicResource(request) ? "public" : normalizeBusinessLineCodes(request).getFirst();
    }

    private boolean isPublicResource(McpResourceSaveRequest request) {
        return Boolean.TRUE.equals(request.getPublicResource());
    }

    private List<String> normalizeFeatureTags(List<String> featureTags) {
        List<String> values = new ArrayList<>();
        if (featureTags != null) {
            featureTags.forEach(value -> addUnique(values, value));
        }
        return values;
    }

    private List<String> normalizeSystemNames(McpResourceSaveRequest request) {
        List<String> values = new ArrayList<>();
        if (request.getSystemNames() != null) {
            request.getSystemNames().forEach(value -> addUnique(values, value));
        }
        addUnique(values, request.getSystemName());
        return values;
    }

    private List<String> normalizeAllowedLogPaths(String resourceType, List<String> paths) {
        if (!SERVER.equals(resourceType)) {
            return List.of();
        }
        if (paths == null) {
            return List.of("/mnt");
        }
        return paths.stream().map(ServerFilePolicy::normalizeRoot).distinct().toList();
    }

    private void addUnique(List<String> values, String value) {
        String normalized = trimToNull(value);
        if (normalized != null && !values.contains(normalized)) {
            values.add(normalized);
        }
    }

    private void replaceBusinessLineBindings(Long resourceId, List<String> businessLineCodes) {
        mcpResourceMapper.deleteBusinessLineBindings(resourceId);
        businessLineCodes.forEach(code -> mcpResourceMapper.insertBusinessLineBinding(resourceId, code));
    }

    private McpResourceProfile defaultProfile(String resourceType) {
        if (DATABASE.equals(resourceType)) {
            return new McpResourceProfile("readonly", 100, 10, 65536, null, null);
        }
        return new McpResourceProfile("diagnostic", null, null, null, 500, 10);
    }

    private McpResourceResponse toResponse(McpResourceEntity entity) {
        List<String> systemNames = readSystemNames(entity.getSystemName());
        McpBastionEntity bastion = DATABASE.equals(entity.getResourceType()) && entity.getBastionId() != null
                ? mcpBastionService.requireExisting(entity.getBastionId())
                : null;
        return new McpResourceResponse(
                entity.getId(),
                entity.getResourceType(),
                entity.getTargetKey(),
                Boolean.TRUE.equals(entity.getPublicResource()),
                readStringList(entity.getFeatureTagsJson()),
                entity.getBusinessLineCode(),
                businessLineCodes(entity),
                entity.getEnvironmentCode(),
                entity.getName(),
                systemNames.isEmpty() ? null : systemNames.getFirst(),
                systemNames,
                entity.getHost(),
                entity.getPort(),
                entity.getDatabaseSchema(),
                entity.getUsername(),
                hasAnySecret(entity.getPasswordEncrypted(), entity.getSecretRef()),
                hasAnySecret(entity.getSshPasswordEncrypted()),
                Boolean.TRUE.equals(entity.getSshBastionEnabled()),
                entity.getBastionId(),
                bastion == null ? null : bastion.getName(),
                bastion == null ? entity.getSshBastionHost() : bastion.getHost(),
                bastion == null ? entity.getSshBastionPort() : bastion.getPort(),
                bastion == null ? entity.getSshBastionUser() : bastion.getUsername(),
                bastion == null
                        ? hasAnySecret(entity.getSshBastionPasswordEncrypted())
                        : hasAnySecret(bastion.getPasswordEncrypted()),
                bastion == null ? entity.getSshIdentityFile() : bastion.getIdentityFile(),
                readStringList(entity.getAllowedServicesJson()),
                readStringList(entity.getAllowedLogPathsJson()),
                readProfiles(entity.getProfilesJson()),
                entity.getEnabled(),
                entity.getRemark(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    private List<String> businessLineCodes(McpResourceEntity entity) {
        if (entity.getId() != null) {
            List<String> codes = mcpResourceMapper.findBusinessLineCodes(entity.getId());
            if (codes != null && !codes.isEmpty()) {
                return codes;
            }
        }
        String legacy = trimToNull(entity.getBusinessLineCode());
        return legacy == null ? List.of() : List.of(legacy);
    }

    private String normalizeResourceType(String resourceType) {
        String normalized = requireValue(resourceType, "资源类型不能为空").toUpperCase();
        if (!DATABASE.equals(normalized) && !SERVER.equals(normalized)) {
            throw new IllegalArgumentException("资源类型只支持 DATABASE 或 SERVER");
        }
        return normalized;
    }

    private String normalizeResourceTypeOrNull(String resourceType) {
        return resourceType == null || resourceType.isBlank() ? null : normalizeResourceType(resourceType);
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (IOException ex) {
            throw new IllegalArgumentException("MCP 白名单 JSON 格式错误", ex);
        }
    }

    private List<String> readSystemNames(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            return List.of();
        }
        if (!normalized.startsWith("[")) {
            return List.of(normalized);
        }
        try {
            List<String> parsed = objectMapper.readValue(normalized, new TypeReference<>() {
            });
            List<String> values = new ArrayList<>();
            parsed.forEach(item -> addUnique(values, item));
            return values;
        } catch (IOException ex) {
            return List.of(normalized);
        }
    }

    private List<McpResourceProfile> readProfiles(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (IOException ex) {
            throw new IllegalArgumentException("MCP profile JSON 格式错误", ex);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (IOException ex) {
            throw new IllegalArgumentException("MCP 配置无法序列化", ex);
        }
    }

    private int defaultInt(Integer value, int defaultValue) {
        return value == null || value <= 0 ? defaultValue : value;
    }

    private String decryptDatabasePassword(McpResourceResponse resource) {
        McpResourceEntity entity = requireExisting(resource.id());
        if (trimToNull(entity.getPasswordEncrypted()) != null) {
            return mcpCryptoService.decrypt(entity.getPasswordEncrypted());
        }
        return entity.getSecretRef();
    }

    private String decryptSshPassword(McpResourceResponse resource) {
        McpResourceEntity entity = requireExisting(resource.id());
        return mcpCryptoService.decrypt(entity.getSshPasswordEncrypted());
    }

    private String decryptSshBastionPassword(McpResourceResponse resource) {
        if (resource.bastionId() != null) {
            return mcpBastionService.decryptPassword(mcpBastionService.requireExisting(resource.bastionId()));
        }
        McpResourceEntity entity = requireExisting(resource.id());
        return mcpCryptoService.decrypt(entity.getSshBastionPasswordEncrypted());
    }

    private Long resolveDatabaseBastionId(McpResourceEntity existing, McpResourceSaveRequest request) {
        if (!Boolean.TRUE.equals(request.getSshBastionEnabled())) {
            return null;
        }
        Long bastionId = request.getBastionId();
        if (bastionId == null
                && Boolean.TRUE.equals(existing.getSshBastionEnabled())
                && existing.getBastionId() != null) {
            bastionId = existing.getBastionId();
        }
        mcpBastionService.requireEnabled(bastionId);
        return bastionId;
    }

    private void validateLegacyBastionCredential(McpResourceEntity existing, McpResourceSaveRequest request) {
        if (!Boolean.TRUE.equals(request.getSshBastionEnabled())) {
            return;
        }
        requireValue(request.getSshBastionHost(), "SSH 隧道主机不能为空");
        requireValue(request.getSshBastionUser(), "SSH 隧道用户不能为空");
        if (!hasAnySecret(request.getSshBastionPassword(), existing.getSshBastionPasswordEncrypted(), request.getSshIdentityFile(), existing.getSshIdentityFile())) {
            throw new IllegalArgumentException("SSH 隧道密码或私钥文件不能为空");
        }
    }

    private String encryptOrKeep(String plainText, String existingCipherText) {
        String normalized = trimToNull(plainText);
        if (normalized == null) {
            return existingCipherText;
        }
        return mcpCryptoService.encrypt(normalized);
    }

    private boolean hasAnySecret(String... values) {
        for (String value : values) {
            if (trimToNull(value) != null) {
                return true;
            }
        }
        return false;
    }

    private String firstNonBlank(String first, String second) {
        String normalizedFirst = trimToNull(first);
        return normalizedFirst == null ? trimToNull(second) : normalizedFirst;
    }

    private String requireValue(String value, String message) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record GeneratedTarget(String targetKey, String name) {
    }
}
