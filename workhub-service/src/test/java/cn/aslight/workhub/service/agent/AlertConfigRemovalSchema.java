package cn.aslight.workhub.service.agent;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * H2 函数别名（CREATE ALIAS）：迁移 {@code V20261222_110000__agent_employee_without_alert_config.sql} 用到的
 * MySQL 函数 JSON_VALID、JSON_CONTAINS_PATH、JSON_REMOVE（按迁移里的调用形态：三个路径），供迁移测试使用；
 * JSON 解析与重写交给 Jackson，键的顺序保持不变。真实 MySQL 上由 Flyway 直接执行迁移原文。
 */
public final class AlertConfigRemovalSchema {
    private static final ObjectMapper JSON = new ObjectMapper();

    private AlertConfigRemovalSchema() {
    }

    public static boolean jsonValid(String value) {
        if (value == null) return false;
        try {
            JSON.readTree(value);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** MySQL JSON_CONTAINS_PATH(json, 'one'|'all', path…)：任一或全部路径存在。 */
    public static boolean jsonContainsPath(String value, String oneOrAll, String path1, String path2, String path3) {
        var node = JSON.readTree(value);
        boolean any = false;
        for (String path : new String[]{path1, path2, path3}) {
            boolean present = node.has(key(path));
            if (present && "one".equalsIgnoreCase(oneOrAll)) return true;
            any |= present;
        }
        return !"one".equalsIgnoreCase(oneOrAll) && any;
    }

    /** MySQL JSON_REMOVE(json, path…)：去掉这些顶层键，其余键与值、顺序不变。 */
    public static String jsonRemove(String value, String path1, String path2, String path3) {
        var node = (ObjectNode) JSON.readTree(value);
        var result = JSON.createObjectNode();
        node.properties().forEach(entry -> {
            String key = entry.getKey();
            if (!key.equals(key(path1)) && !key.equals(key(path2)) && !key.equals(key(path3))) result.set(key, entry.getValue());
        });
        return JSON.writeValueAsString(result);
    }

    private static String key(String path) {
        return path.substring(path.indexOf('.') + 1);
    }
}
