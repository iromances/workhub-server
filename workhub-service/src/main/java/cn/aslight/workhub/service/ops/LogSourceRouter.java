package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日志来源路由（REQ-ac608c0d）：按范围自己的来源类型给出读取实现。ELK 与华为云 LTS 的实现并存，
 * 切换来源只是改范围上的一个字段，不设全局一刀切的开关。
 */
@Service
public class LogSourceRouter {

    private final Map<String, SystemAlertLogSource> sources;

    public LogSourceRouter(List<SystemAlertLogSource> implementations) {
        Map<String, SystemAlertLogSource> byType = new LinkedHashMap<>();
        for (SystemAlertLogSource implementation : implementations) {
            String type = implementation.sourceType();
            if (type == null || type.isBlank()) {
                throw new IllegalStateException("日志来源实现没有登记来源类型：" + implementation.getClass().getName());
            }
            if (byType.putIfAbsent(type, implementation) != null) {
                throw new IllegalStateException("日志来源重复登记：" + type);
            }
        }
        this.sources = Map.copyOf(byType);
    }

    /** 该来源没有实现时抛异常，不回退到别的来源。 */
    public SystemAlertLogSource source(SystemAlertLogSourceType type) {
        SystemAlertLogSource source = sources.get(type.name());
        if (source == null) {
            throw new IllegalStateException("日志来源未安装：" + type);
        }
        return source;
    }

    public SystemAlertLogSource source(SystemAlertScopeEntity scope) {
        return source(scope.source());
    }
}
