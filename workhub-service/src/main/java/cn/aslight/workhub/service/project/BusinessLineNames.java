package cn.aslight.workhub.service.project;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.project.BusinessLineLabels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 按业务线编码取名称，供后端拼给人看的文本（REQ-a4dda753，Design §2）。
 * 主数据（含停用的业务线）整份缓存一段时间，到期后下一次调用时重查；查询失败时沿用上一份并稍后再试，
 * {@link #label} 不向调用方抛异常，主数据不可用时业务线退回编码。
 */
@Component
public class BusinessLineNames {
    /** 对照表的有效期：业务线的增改停删最迟这么多时间后反映到展示文字里。 */
    static final Duration TTL = Duration.ofSeconds(60);
    /** 查询失败后多久再试。 */
    static final Duration RETRY_DELAY = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(BusinessLineNames.class);

    private record Snapshot(Map<String, String> names, long expiresAtMillis) {
    }

    private final BusinessLineMapper mapper;
    private final Clock clock;
    /** 固定对照表：{@link #none()}、{@link #fixed(Map)} 与单元测试用，不查库。 */
    private final Map<String, String> fixed;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), 0L);

    @Autowired
    public BusinessLineNames(BusinessLineMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    BusinessLineNames(BusinessLineMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
        this.fixed = null;
    }

    private BusinessLineNames(Map<String, String> fixed) {
        this.mapper = null;
        this.clock = null;
        this.fixed = fixed;
    }

    /** 不查名称的实例：任何编码都只得到编码本身。服务里没有注入解析组件时的默认值。 */
    public static BusinessLineNames none() {
        return new BusinessLineNames(Map.of());
    }

    /** 用一份固定的对照表，不查库也不过期。 */
    public static BusinessLineNames fixed(Map<String, String> names) {
        return new BusinessLineNames(Map.copyOf(names));
    }

    /** 业务线名称；编码为空或主数据里没有时为 null。 */
    public String nameOf(String code) {
        if (code == null || code.isBlank()) return null;
        if (fixed != null) return fixed.get(code);
        return current().names().get(code);
    }

    /** 业务线写给人看的文字：名称（编码），没有名称时是编码，「*」是「全部业务线」。 */
    public String label(String code) {
        return BusinessLineLabels.format(code, nameOf(code));
    }

    private Snapshot current() {
        Snapshot current = snapshot;
        long now = clock.millis();
        return now < current.expiresAtMillis() ? current : refresh(now);
    }

    /** 到期后重查；并发调用只有一个真正查库，其余沿用它刷新后的结果。 */
    private synchronized Snapshot refresh(long now) {
        Snapshot current = snapshot;
        if (now < current.expiresAtMillis()) return current;
        try {
            Map<String, String> names = mapper.findAll(null).stream()
                    .filter(line -> line.getBusinessLineCode() != null && !line.getBusinessLineCode().isBlank())
                    .filter(line -> line.getBusinessLineName() != null && !line.getBusinessLineName().isBlank())
                    .collect(Collectors.toMap(line -> line.getBusinessLineCode(), line -> line.getBusinessLineName().strip(),
                            (first, ignored) -> first, LinkedHashMap::new));
            snapshot = new Snapshot(Map.copyOf(names), now + TTL.toMillis());
        } catch (RuntimeException ex) {
            log.warn("Business line names could not be loaded; labels fall back to codes until the next retry. reason={}",
                    ex.getMessage());
            snapshot = new Snapshot(current.names(), now + RETRY_DELAY.toMillis());
        }
        return snapshot;
    }
}
