package cn.aslight.workhub.service.agent;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;

/**
 * REQ-79894896：在组织关系测试基座的 H2（MySQL 模式）上建出九张 pm_a2a_ 表。
 * 取迁移原文执行，只做两处 H2 不支持的适配：去掉 MySQL 的排序规则声明，不执行连接表的变更（基座里没有 pm_collab_peer）。
 * 迁移原文的语句由 {@code A2aMigrationTest} 逐条核对。
 */
/** 在任意 H2（MySQL 模式）连接上建出九张 pm_a2a_ 表，供本需求的各个测试共用。 */
public final class A2aTestSchema {
    private A2aTestSchema() {}

    public static void apply(Connection connection) throws Exception {
        String sql = Files.readString(Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql/",
                "V20261224_120000__agent_a2a_access.sql"), StandardCharsets.UTF_8);
        sql = sql.replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin", "").replace(" COLLATE=utf8mb4_bin", "");
        sql = sql.substring(0, sql.indexOf("ALTER TABLE pm_collab_peer"));
        ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
    }
}
