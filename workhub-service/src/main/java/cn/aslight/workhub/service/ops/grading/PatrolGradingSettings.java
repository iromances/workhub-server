package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** 显式启用且精确匹配业务线与环境才接管。暂停自动动作时仍可由授权人员接手已存在的处置。 */
@Component
public final class PatrolGradingSettings {
    public enum Mode { OFF, SHADOW, LIVE, PAUSED }
    private final Mode mode;
    private final Set<String> scopes;

    public PatrolGradingSettings(@Value("${workhub.patrol.grading.mode:OFF}") Mode mode,
                                 @Value("${workhub.patrol.grading.scopes:}") String scopes) {
        this.mode = mode;
        this.scopes = Arrays.stream(scopes.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .map(s -> {
                    String[] pair = s.split("/", -1);
                    if (pair.length != 2 || !PatrolRisk.scope(pair[0], 32) || !PatrolRisk.scope(pair[1], 64)) {
                        throw new IllegalArgumentException("巡检分级范围须为精确的业务线编码/环境编码");
                    }
                    return s.toUpperCase(Locale.ROOT);
                }).collect(Collectors.toUnmodifiableSet());
    }

    public Mode mode() { return mode; }

    /** 全局提示只报告是否存在启用范围，不向无关业务线暴露配置列表。 */
    public Mode effectiveMode() { return scopes.isEmpty() ? Mode.OFF : mode; }

    public Mode mode(String line, String env) {
        return line != null && env != null && scopes.contains((line + "/" + env).toUpperCase(Locale.ROOT)) ? mode : Mode.OFF;
    }

    public boolean managed(String line, String env) {
        var current = mode(line, env);
        return current == Mode.LIVE || current == Mode.PAUSED;
    }

    public boolean live(String line, String env) { return mode(line, env) == Mode.LIVE; }

    public boolean useV3(List<AgentScope> targets) {
        return !targets.isEmpty() && targets.stream().allMatch(s -> live(s.businessLineCode(), s.environmentCode()));
    }
}
