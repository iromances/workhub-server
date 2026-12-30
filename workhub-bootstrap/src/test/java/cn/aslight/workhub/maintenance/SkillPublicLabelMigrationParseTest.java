package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 技能中心「公司技能」改叫「公开技能」：只验证 Flyway 的 MySQL 解析器能解析、改的只是三个技能权限点的备注。 */
class SkillPublicLabelMigrationParseTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261227_200000__rename_company_skill_to_public.sql";

    @Test
    void flywayMySqlParserAcceptsSingleRemarkUpdate() throws Exception {
        List<String> statements = MigrationScripts.statements(MIGRATION);
        assertEquals(1, statements.size(), "只改三个技能权限点的备注：" + statements);

        // 去掉首行注释后会剩一个前导空格
        String sql = MigrationScripts.normalized(statements.getFirst()).strip();
        assertTrue(sql.startsWith("UPDATE SYS_PERMISSION SET REMARK = CASE PERMISSION_CODE"), sql);
        assertTrue(sql.contains("WHERE PERMISSION_CODE IN ('SKILL:VIEW', 'SKILL:EDIT', 'SKILL:MANAGE')"), sql);
        assertFalse(sql.contains("公司技能"), "备注里不再出现旧叫法：" + sql);
        assertEquals(3, sql.split("公开技能", -1).length - 1, "三条备注都用新叫法：" + sql);
    }
}
