package cn.aslight.workhub.dao.intake;

/**
 * H2 内存库（MySQL 模式）下替代 MySQL JSON 函数的静态实现，供 CREATE ALIAS 注册。
 * 仅服务于 mapper 测试：NULL 入参走 CASE 短路，不会真正解析 JSON。
 */
public final class H2MySqlJsonSupport {

    private H2MySqlJsonSupport() {
    }

    public static boolean jsonValid(String value) {
        return value != null && !value.isBlank() && value.trim().startsWith("{");
    }

    // 分页测试只使用未生成草稿的轮次，此处仅模拟空值的传递。
    public static String jsonExtract(String value, String path) {
        if (value != null) {
            throw new IllegalArgumentException("此测试仅支持空草稿");
        }
        return null;
    }

    public static String jsonUnquote(String value) {
        return value;
    }

    public static String jsonRemove(String value, String path) {
        return value;
    }

    public static String jsonSet(String value, String key, Object keyValue, String key2, Object keyValue2) {
        return value;
    }
}
