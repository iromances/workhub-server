package cn.aslight.workhub.mcp.config;

import java.util.List;
import java.util.Map;

/**
 * Resource catalog used by the standalone MCP process.
 */
public record McpResourceCatalog(List<BusinessLine> businessLines,
                                 List<Environment> environments,
                                 List<DatabaseTarget> databaseTargets,
                                 List<ServerTarget> serverTargets,
                                 Map<String, Object> knowledge,
                                 Map<String, Object> gitlab,
                                 List<KubernetesTarget> kubernetesTargets) {

    /** 没有登记 K8s 目标时的形式；独立 MCP 进程与既有调用方继续使用。 */
    public McpResourceCatalog(List<BusinessLine> businessLines,
                              List<Environment> environments,
                              List<DatabaseTarget> databaseTargets,
                              List<ServerTarget> serverTargets,
                              Map<String, Object> knowledge,
                              Map<String, Object> gitlab) {
        this(businessLines, environments, databaseTargets, serverTargets, knowledge, gitlab, List.of());
    }

    public List<BusinessLine> businessLines() {
        return businessLines == null ? List.of() : businessLines;
    }

    public List<Environment> environments() {
        return environments == null ? List.of() : environments;
    }

    public List<DatabaseTarget> databaseTargets() {
        return databaseTargets == null ? List.of() : databaseTargets;
    }

    public List<ServerTarget> serverTargets() {
        return serverTargets == null ? List.of() : serverTargets;
    }

    public List<KubernetesTarget> kubernetesTargets() {
        return kubernetesTargets == null ? List.of() : kubernetesTargets;
    }

    public Map<String, Object> knowledge() {
        return knowledge == null ? Map.of() : knowledge;
    }

    public Map<String, Object> gitlab() {
        return gitlab == null ? Map.of() : gitlab;
    }

    public KubernetesTarget requireKubernetesTarget(String targetKey) {
        return kubernetesTargets().stream()
                .filter(target -> target.key().equals(targetKey))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("K8s 目标不存在：" + targetKey));
    }

    /**
     * K8s 目标：一个命名空间里登记的工作负载。集群令牌不进目录，调用时由服务端按 clusterId 解密。
     */
    public record KubernetesTarget(String key,
                                   Long clusterId,
                                   String clusterName,
                                   List<String> businessLineCodes,
                                   String environmentCode,
                                   String name,
                                   String namespace,
                                   String apiBaseUrl,
                                   String caCertPem,
                                   List<String> workloads,
                                   List<KubernetesProfile> profiles) {
        public KubernetesTarget {
            businessLineCodes = businessLineCodes == null ? List.of() : List.copyOf(businessLineCodes);
            workloads = workloads == null ? List.of() : List.copyOf(workloads);
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
        }

        public List<KubernetesProfile> profiles() {
            return profiles == null ? List.of() : profiles;
        }

        public KubernetesProfile requireProfile(String profileKey) {
            String wanted = profileKey == null || profileKey.isBlank() ? "diagnostic" : profileKey.trim();
            return profiles().stream().filter(profile -> profile.key().equals(wanted)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("K8s 目标的权限 profile 不存在：" + key + "." + wanted));
        }
    }

    public record KubernetesProfile(String key, int maxLines, int timeoutSeconds, int maxBytes, int maxEvents) {
    }

    /**
     * 业务线写给人看的文字：名称（编码），如「保费分期（BL000001）」；目录里没有这条业务线或没有名称时是编码本身。
     * 与 workhub-model 的 BusinessLineLabels.format 是同一条规则（本模块不依赖它），两边的用例由 workhub-service 的单测对照。
     */
    public String businessLineLabel(String code) {
        if (code == null || code.isBlank()) return code;
        if ("*".equals(code)) return "全部业务线";
        BusinessLine line = businessLines().stream().filter(item -> code.equals(item.code())).findFirst().orElse(null);
        String name = line == null || line.name() == null ? "" : line.name().strip();
        return name.isEmpty() || name.equals(code) ? code : name + "（" + code + "）";
    }

    /** {@link #businessLineLabel(String)} 逐个作用于一组编码，顺序不变；入参为空时是空列表。 */
    public List<String> businessLineLabels(List<String> codes) {
        return codes == null ? List.of() : codes.stream().map(this::businessLineLabel).toList();
    }

    public DatabaseTarget requireDatabaseTarget(String targetKey) {
        return databaseTargets().stream()
                .filter(target -> target.key().equals(targetKey))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("数据库目标不存在：" + targetKey));
    }

    public DatabaseTarget.DatabaseProfile requireDatabaseProfile(String targetKey, String profileKey) {
        DatabaseTarget target = requireDatabaseTarget(targetKey);
        return target.profiles().stream()
                .filter(profile -> profile.key().equals(profileKey))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("数据库权限 profile 不存在：" + targetKey + "." + profileKey));
    }

    public ServerTarget requireServerTarget(String targetKey) {
        return serverTargets().stream()
                .filter(target -> target.key().equals(targetKey))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("服务器目标不存在：" + targetKey));
    }

    public ServerTarget.ServerProfile requireServerProfile(String targetKey, String profileKey) {
        ServerTarget target = requireServerTarget(targetKey);
        return target.profiles().stream()
                .filter(profile -> profile.key().equals(profileKey))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("服务器权限 profile 不存在：" + targetKey + "." + profileKey));
    }

    public record BusinessLine(String code,
                               String name,
                               String gitlabGroupName,
                               List<String> involvedSystems,
                               List<String> globalSystems,
                               boolean enabled) {
        public List<String> involvedSystems() {
            return involvedSystems == null ? List.of() : involvedSystems;
        }

        public List<String> globalSystems() {
            return globalSystems == null ? List.of() : globalSystems;
        }
    }

    public record Environment(String code, String name, boolean production, boolean enabled) {
    }

    public record DatabaseTarget(String key,
                                 boolean publicResource,
                                 List<String> featureTags,
                                 String businessLineCode,
                                 List<String> businessLineCodes,
                                 String environmentCode,
                                 String name,
                                 String systemName,
                                 List<String> systemNames,
                                 String host,
                                 int port,
                                 String schema,
                                 String username,
                                 String password,
                                 SshTunnel sshTunnel,
                                 List<DatabaseProfile> profiles) {
        public DatabaseTarget(String key,
                              String businessLineCode,
                              List<String> businessLineCodes,
                              String environmentCode,
                              String name,
                              String systemName,
                              List<String> systemNames,
                              String host,
                              int port,
                              String schema,
                              String username,
                              String password,
                              SshTunnel sshTunnel,
                              List<DatabaseProfile> profiles) {
            this(key, false, List.of(), businessLineCode, businessLineCodes, environmentCode, name,
                    systemName, systemNames, host, port, schema, username, password, sshTunnel, profiles);
        }

        public List<DatabaseProfile> profiles() {
            return profiles == null ? List.of() : profiles;
        }

        public List<String> businessLineCodes() {
            if (businessLineCodes != null && !businessLineCodes.isEmpty()) {
                return businessLineCodes;
            }
            return businessLineCode == null || businessLineCode.isBlank() ? List.of() : List.of(businessLineCode);
        }

        public List<String> featureTags() {
            return featureTags == null ? List.of() : featureTags;
        }

        public List<String> systemNames() {
            if (systemNames != null && !systemNames.isEmpty()) {
                return systemNames;
            }
            return systemName == null || systemName.isBlank() ? List.of() : List.of(systemName);
        }

        public record SshTunnel(String bastionHost,
                                int bastionPort,
                                String bastionUser,
                                String password,
                                String identityFile,
                                Long bastionId) {
            public SshTunnel(String bastionHost, int bastionPort, String bastionUser,
                             String password, String identityFile) {
                this(bastionHost, bastionPort, bastionUser, password, identityFile, null);
            }
        }

        public record DatabaseProfile(String key,
                                      int maxRows,
                                      int queryTimeoutSeconds,
                                      int maxResultBytes) {
        }
    }

    public record ServerTarget(String key,
                               boolean publicResource,
                               List<String> featureTags,
                               String businessLineCode,
                               List<String> businessLineCodes,
                               String environmentCode,
                               String name,
                               String systemName,
                               List<String> systemNames,
                               String host,
                               int port,
                               String username,
                               String password,
                               String identityFile,
                               DatabaseTarget.SshTunnel sshTunnel,
                               List<String> allowedServices,
                               List<String> allowedLogPaths,
                               List<ServerProfile> profiles) {
        public ServerTarget(String key,
                            String businessLineCode,
                            List<String> businessLineCodes,
                            String environmentCode,
                            String name,
                            String systemName,
                            List<String> systemNames,
                            String host,
                            int port,
                            String username,
                            String password,
                            String identityFile,
                            DatabaseTarget.SshTunnel sshTunnel,
                            List<String> allowedServices,
                            List<String> allowedLogPaths,
                            List<ServerProfile> profiles) {
            this(key, false, List.of(), businessLineCode, businessLineCodes, environmentCode, name,
                    systemName, systemNames, host, port, username, password, identityFile, sshTunnel,
                    allowedServices, allowedLogPaths, profiles);
        }

        public List<String> allowedServices() {
            return allowedServices == null ? List.of() : allowedServices;
        }

        public List<String> businessLineCodes() {
            if (businessLineCodes != null && !businessLineCodes.isEmpty()) {
                return businessLineCodes;
            }
            return businessLineCode == null || businessLineCode.isBlank() ? List.of() : List.of(businessLineCode);
        }

        public List<String> featureTags() {
            return featureTags == null ? List.of() : featureTags;
        }

        public List<String> systemNames() {
            if (systemNames != null && !systemNames.isEmpty()) {
                return systemNames;
            }
            return systemName == null || systemName.isBlank() ? List.of() : List.of(systemName);
        }

        public List<String> allowedLogPaths() {
            return allowedLogPaths == null ? List.of("/mnt") : allowedLogPaths;
        }

        public List<ServerProfile> profiles() {
            return profiles == null ? List.of() : profiles;
        }

        public record ServerProfile(String key,
                                    int maxOutputLines,
                                    int timeoutSeconds) {
        }
    }
}
