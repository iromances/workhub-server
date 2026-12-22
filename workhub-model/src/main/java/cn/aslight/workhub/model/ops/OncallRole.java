package cn.aslight.workhub.model.ops;

/** 值班与责任表的角色（REQ-8537152e）。 */
public enum OncallRole {
    PRIMARY("主值班"),
    BACKUP("备值班"),
    DEV_OWNER("开发负责人"),
    BIZ_OWNER("业务负责人"),
    DUTY_LEAD("值班负责人"),
    FUND_OWNER("资金专项负责人"),
    DATA_OWNER("数据专项负责人");

    private final String label;

    OncallRole(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 按名称解析角色；大小写不敏感，不支持时抛出参数异常。 */
    public static OncallRole parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("值班角色不能为空");
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        for (OncallRole role : values()) {
            if (role.name().equals(normalized)) return role;
        }
        throw new IllegalArgumentException("不支持的值班角色: " + value);
    }
}
