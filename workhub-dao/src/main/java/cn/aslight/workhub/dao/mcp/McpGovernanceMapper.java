package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * MCP 全局开放治理配置数据访问接口。
 */
@Mapper
public interface McpGovernanceMapper {

    @Select("""
            SELECT id,
                   external_mcp_enabled,
                   external_write_enabled,
                   pat_enabled,
                   identity_provider,
                   approval_channel,
                   public_base_url,
                   external_allowed_tools_json,
                   cloud_ai_allowed_tools_json,
                   force_mask_external,
                   extra_mask_patterns_json,
                   ai_risk_review_enabled,
                   ai_risk_review_timeout_seconds,
                   ai_risk_review_fallback,
                   ai_risk_review_policy,
                   approval_wait_seconds,
                   approval_ttl_seconds,
                   approval_mode,
                   approver_role_codes_json,
                   updated_by,
                   created_at,
                   updated_at
            FROM mcp_governance_config
            WHERE id = 1
            """)
    McpGovernanceConfigEntity findSingleton();

    @Insert("""
            INSERT INTO mcp_governance_config (
              id,
              external_mcp_enabled,
              external_write_enabled,
              pat_enabled,
              identity_provider,
              approval_channel,
              public_base_url,
              external_allowed_tools_json,
              cloud_ai_allowed_tools_json,
              force_mask_external,
              extra_mask_patterns_json,
              ai_risk_review_enabled,
              ai_risk_review_timeout_seconds,
              ai_risk_review_fallback,
              ai_risk_review_policy,
              approval_wait_seconds,
              approval_ttl_seconds,
              approval_mode,
              approver_role_codes_json,
              updated_by
            ) VALUES (
              1,
              #{externalMcpEnabled},
              #{externalWriteEnabled},
              #{patEnabled},
              #{identityProvider},
              #{approvalChannel},
              #{publicBaseUrl},
              #{externalAllowedToolsJson},
              #{cloudAiAllowedToolsJson},
              #{forceMaskExternal},
              #{extraMaskPatternsJson},
              #{aiRiskReviewEnabled},
              #{aiRiskReviewTimeoutSeconds},
              #{aiRiskReviewFallback},
              #{aiRiskReviewPolicy},
              #{approvalWaitSeconds},
              #{approvalTtlSeconds},
              #{approvalMode},
              #{approverRoleCodesJson},
              #{updatedBy}
            )
            """)
    int insertSingleton(McpGovernanceConfigEntity entity);

    @Update("""
            UPDATE mcp_governance_config
            SET external_mcp_enabled = #{externalMcpEnabled},
                external_write_enabled = #{externalWriteEnabled},
                pat_enabled = #{patEnabled},
                identity_provider = #{identityProvider},
                approval_channel = #{approvalChannel},
                public_base_url = #{publicBaseUrl},
                external_allowed_tools_json = #{externalAllowedToolsJson},
                cloud_ai_allowed_tools_json = #{cloudAiAllowedToolsJson},
                force_mask_external = #{forceMaskExternal},
                extra_mask_patterns_json = #{extraMaskPatternsJson},
                ai_risk_review_enabled = #{aiRiskReviewEnabled},
                ai_risk_review_timeout_seconds = #{aiRiskReviewTimeoutSeconds},
                ai_risk_review_fallback = #{aiRiskReviewFallback},
                ai_risk_review_policy = #{aiRiskReviewPolicy},
                approval_wait_seconds = #{approvalWaitSeconds},
                approval_ttl_seconds = #{approvalTtlSeconds},
                approval_mode = #{approvalMode},
                approver_role_codes_json = #{approverRoleCodesJson},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = 1
            """)
    int updateSingleton(McpGovernanceConfigEntity entity);
}
