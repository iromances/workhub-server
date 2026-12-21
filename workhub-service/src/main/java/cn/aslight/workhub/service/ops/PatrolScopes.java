package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.project.BusinessLineLabels;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * 「全部业务线 / 全部环境」与四档范围的顺序（REQ-8537152e v1.4，Design §8.1）。
 * 值班与责任表、通报策略、应检清单、信号配置共用的查找口径：从具体到宽泛，取第一条命中的范围。
 */
public final class PatrolScopes {
    /** 表示「全部业务线」的业务线编码。 */
    public static final String ALL_BUSINESS_LINES = BusinessLineLabels.ALL_BUSINESS_LINES;
    /** 「全部业务线」在列表与下拉里显示的名称。 */
    public static final String ALL_BUSINESS_LINES_NAME = BusinessLineLabels.ALL_BUSINESS_LINES_NAME;

    /** 一个配置范围：业务线编码（可为 {@link #ALL_BUSINESS_LINES}）与环境编码（空串表示全部环境）。 */
    public record Scope(String line, String environment) {
    }

    private PatrolScopes() {
    }

    public static boolean isAllLine(String code) {
        return ALL_BUSINESS_LINES.equals(code);
    }

    /**
     * 从具体到宽泛的四档范围：(业务线, 环境) → (业务线, 全部环境) → (全部业务线, 环境) → (全部业务线, 全部环境)。
     * 业务线本身就是「全部业务线」或环境本身就是「全部环境」时，重复的档位只留第一个。环境大小写不敏感。
     */
    public static List<Scope> candidates(String businessLineCode, String environmentCode) {
        String environment = OncallRosterService.normalizeEnvironment(environmentCode);
        LinkedHashSet<Scope> scopes = new LinkedHashSet<>();
        if (!isAllLine(businessLineCode)) {
            scopes.add(new Scope(businessLineCode, environment));
            scopes.add(new Scope(businessLineCode, OncallRosterService.ALL_ENVIRONMENTS));
        }
        scopes.add(new Scope(ALL_BUSINESS_LINES, environment));
        scopes.add(new Scope(ALL_BUSINESS_LINES, OncallRosterService.ALL_ENVIRONMENTS));
        return List.copyOf(scopes);
    }

    /** 提示语里对这个范围的称呼：全部业务线，或「该业务线」。 */
    public static String label(String code) {
        return isAllLine(code) ? ALL_BUSINESS_LINES_NAME : "该业务线";
    }

    /** 业务线在列表与下拉里显示的名称：全部业务线、没取到名称时退回编码。 */
    public static String displayName(String code, String name) {
        if (isAllLine(code)) return ALL_BUSINESS_LINES_NAME;
        return name == null || name.isBlank() ? String.valueOf(code) : name;
    }
}
