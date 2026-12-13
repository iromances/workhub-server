package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpRiskRuleEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * MCP 硬性风控拦截规则数据访问接口。
 */
@Mapper
public interface McpRiskRuleMapper {

    @Select("""
            SELECT id, rule_code, rule_name, enabled, priority, tool_pattern,
                   environment_pattern, client_tier, argument_regex, action,
                   approval_mode, reason_template, created_at, updated_at
            FROM mcp_risk_rule
            ORDER BY priority ASC, id ASC
            """)
    List<McpRiskRuleEntity> findAll();

    @Select("""
            SELECT id, rule_code, rule_name, enabled, priority, tool_pattern,
                   environment_pattern, client_tier, argument_regex, action,
                   approval_mode, reason_template, created_at, updated_at
            FROM mcp_risk_rule
            WHERE enabled = 1
            ORDER BY priority ASC, id ASC
            """)
    List<McpRiskRuleEntity> findEnabled();

    @Select("""
            SELECT id, rule_code, rule_name, enabled, priority, tool_pattern,
                   environment_pattern, client_tier, argument_regex, action,
                   approval_mode, reason_template, created_at, updated_at
            FROM mcp_risk_rule
            WHERE id = #{id}
            """)
    McpRiskRuleEntity findById(@Param("id") Long id);

    @Select("""
            SELECT id, rule_code, rule_name, enabled, priority, tool_pattern,
                   environment_pattern, client_tier, argument_regex, action,
                   approval_mode, reason_template, created_at, updated_at
            FROM mcp_risk_rule
            WHERE rule_code = #{ruleCode}
            """)
    McpRiskRuleEntity findByCode(@Param("ruleCode") String ruleCode);

    @Insert("""
            INSERT INTO mcp_risk_rule (
              rule_code, rule_name, enabled, priority, tool_pattern,
              environment_pattern, client_tier, argument_regex, action,
              approval_mode, reason_template
            ) VALUES (
              #{ruleCode}, #{ruleName}, #{enabled}, #{priority}, #{toolPattern},
              #{environmentPattern}, #{clientTier}, #{argumentRegex}, #{action},
              #{approvalMode}, #{reasonTemplate}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(McpRiskRuleEntity entity);

    @Update("""
            UPDATE mcp_risk_rule
            SET rule_name = #{ruleName},
                enabled = #{enabled},
                priority = #{priority},
                tool_pattern = #{toolPattern},
                environment_pattern = #{environmentPattern},
                client_tier = #{clientTier},
                argument_regex = #{argumentRegex},
                action = #{action},
                approval_mode = #{approvalMode},
                reason_template = #{reasonTemplate},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int update(McpRiskRuleEntity entity);

    @Delete("DELETE FROM mcp_risk_rule WHERE id = #{id}")
    int deleteById(@Param("id") Long id);
}
