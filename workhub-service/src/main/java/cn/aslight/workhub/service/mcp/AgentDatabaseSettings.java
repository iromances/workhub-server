package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.mcp.db.AgentViewPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;

import static cn.aslight.workhub.mcp.db.AgentQueryException.Reason.MASKED_SOURCE_REQUIRED;

/**
 * 启动时绑定，配置只保存密码变量名。源头保护在资源标签和服务端映射任一侧出现时即生效，
 * 两侧不完整时停查，不把受限连接注册为另一个供运维选用的同环境目标。
 */
@Component
@ConfigurationProperties(prefix = "workhub.mcp.agent-database", ignoreUnknownFields = false)
public class AgentDatabaseSettings {
    static final String TAG = "agent-masked-view";
    private boolean requireViews;
    private List<Source> sources = List.of();

    public boolean isRequireViews() { return requireViews; }
    public void setRequireViews(boolean requireViews) { this.requireViews = requireViews; }
    public List<Source> getSources() { return sources; }
    public void setSources(List<Source> sources) {
        var keys = new HashSet<String>();
        if (sources.stream().anyMatch(source -> !keys.add(source.targetKey()))) {
            throw new IllegalArgumentException("同一数据库目标不能配置多个员工连接");
        }
        this.sources = List.copyOf(sources);
    }

    Source resolve(DatabaseTarget target) {
        Source source = sources.stream().filter(item -> item.targetKey().equals(target.key())).findFirst().orElse(null);
        boolean tagged = target.featureTags().stream().anyMatch(TAG::equalsIgnoreCase);
        if (!tagged && !requireViews && source == null) return null;
        if (source == null || !tagged && !requireViews
                || !source.environmentCode().equals(target.environmentCode())
                || !target.publicResource() && !target.businessLineCodes().contains(source.businessLineCode())
                || source.username().equalsIgnoreCase(target.username())) {
            throw new AgentQueryException(MASKED_SOURCE_REQUIRED);
        }
        return source;
    }

    public record Source(String targetKey, String businessLineCode, String environmentCode, String username,
                         String passwordEnv, AgentViewPolicy policy) {
        public Source {
            if (targetKey == null || targetKey.isBlank() || businessLineCode == null || businessLineCode.isBlank()
                    || environmentCode == null || environmentCode.isBlank() || username == null || username.isBlank()
                    || !username.equals(username.strip()) || passwordEnv == null
                    || !passwordEnv.matches("WORKHUB_AGENT_DB_[A-Z0-9_]+") || policy == null) {
                throw new IllegalArgumentException("受限视图连接配置无效");
            }
        }
    }
}
