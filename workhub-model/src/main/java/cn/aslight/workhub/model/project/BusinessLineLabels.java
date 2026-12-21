package cn.aslight.workhub.model.project;

/**
 * 业务线写给人看时的统一写法：名称（编码），如「工作台（BL000000）」（REQ-a4dda753，Design §2）。
 * 只用于展示；表字段、接口入参、去重 key、审计记录与目录名仍用编码。
 */
public final class BusinessLineLabels {
    /** 表示「全部业务线」的业务线编码。 */
    public static final String ALL_BUSINESS_LINES = "*";
    /** 「全部业务线」在文本里的写法。 */
    public static final String ALL_BUSINESS_LINES_NAME = "全部业务线";

    private BusinessLineLabels() {
    }

    /**
     * 名称（编码）。全部业务线、名称为空或与编码相同时只写编码或「全部业务线」；编码为空时原样返回。
     */
    public static String format(String code, String name) {
        if (code == null || code.isBlank()) return code;
        if (ALL_BUSINESS_LINES.equals(code)) return ALL_BUSINESS_LINES_NAME;
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty() || trimmed.equals(code)) return code;
        return trimmed + "（" + code + "）";
    }

    /**
     * 同上，但编码为空而名称存在时写名称：给编码可能缺失的历史数据用（需求结构化字段、项目快照）。
     */
    public static String of(String code, String name) {
        if (code == null || code.isBlank()) return name;
        return format(code, name);
    }
}
