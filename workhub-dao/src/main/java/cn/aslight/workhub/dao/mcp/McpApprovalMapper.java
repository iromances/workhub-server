package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MCP 二次授权审批单数据访问接口。
 */
@Mapper
public interface McpApprovalMapper {

    @Insert("""
            INSERT INTO mcp_approval_request (
              approval_no, status, requester_user_id, requester_user_name,
              client_id, client_name, client_tier, tool_name, capability_group,
              business_line_code, environment_code, arguments_json, arguments_sha256,
              risk_source, risk_level, risk_reason, approval_mode, approver_role_codes_json,
              expires_at
            ) VALUES (
              #{approvalNo}, #{status}, #{requesterUserId}, #{requesterUserName},
              #{clientId}, #{clientName}, #{clientTier}, #{toolName}, #{capabilityGroup},
              #{businessLineCode}, #{environmentCode}, #{argumentsJson}, #{argumentsSha256},
              #{riskSource}, #{riskLevel}, #{riskReason}, #{approvalMode}, #{approverRoleCodesJson},
              #{expiresAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(McpApprovalRequestEntity entity);

    @Select("""
            SELECT id, approval_no, status, requester_user_id, requester_user_name,
                   client_id, client_name, client_tier, tool_name, capability_group,
                   business_line_code, environment_code, arguments_json, arguments_sha256,
                   risk_source, risk_level, risk_reason, approval_mode, approver_role_codes_json,
                   decision_by, decision_comment, decision_at, result_json, error_message,
                   expires_at, created_at, updated_at
            FROM mcp_approval_request
            WHERE approval_no = #{approvalNo}
            """)
    McpApprovalRequestEntity findByApprovalNo(@Param("approvalNo") String approvalNo);

    @Select("""
            <script>
            SELECT id, approval_no, status, requester_user_id, requester_user_name,
                   client_id, client_name, client_tier, tool_name, capability_group,
                   business_line_code, environment_code, arguments_json, arguments_sha256,
                   risk_source, risk_level, risk_reason, approval_mode, approver_role_codes_json,
                   decision_by, decision_comment, decision_at, result_json, error_message,
                   expires_at, created_at, updated_at
            FROM mcp_approval_request
            <where>
              <if test="status != null and status != ''">
                AND status = #{status}
              </if>
              <if test="requesterUserName != null and requesterUserName != ''">
                AND requester_user_name = #{requesterUserName}
              </if>
            </where>
            ORDER BY id DESC
            LIMIT 200
            </script>
            """)
    List<McpApprovalRequestEntity> findList(@Param("status") String status,
                                            @Param("requesterUserName") String requesterUserName);

    @Update("""
            UPDATE mcp_approval_request
            SET status = 'APPROVED_EXECUTING',
                decision_by = #{decisionBy},
                decision_comment = #{decisionComment},
                decision_at = #{decisionAt},
                updated_at = CURRENT_TIMESTAMP
            WHERE approval_no = #{approvalNo}
              AND status = 'PENDING'
              AND expires_at > #{now}
            """)
    int claimForApproval(@Param("approvalNo") String approvalNo,
                         @Param("decisionBy") String decisionBy,
                         @Param("decisionComment") String decisionComment,
                         @Param("decisionAt") LocalDateTime decisionAt,
                         @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mcp_approval_request
            SET status = #{status},
                result_json = #{resultJson},
                error_message = #{errorMessage},
                updated_at = CURRENT_TIMESTAMP
            WHERE approval_no = #{approvalNo}
              AND status = 'APPROVED_EXECUTING'
            """)
    int finishExecution(@Param("approvalNo") String approvalNo,
                        @Param("status") String status,
                        @Param("resultJson") String resultJson,
                        @Param("errorMessage") String errorMessage);

    @Update("""
            UPDATE mcp_approval_request
            SET status = 'REJECTED',
                decision_by = #{decisionBy},
                decision_comment = #{decisionComment},
                decision_at = #{decisionAt},
                updated_at = CURRENT_TIMESTAMP
            WHERE approval_no = #{approvalNo}
              AND status = 'PENDING'
            """)
    int rejectPending(@Param("approvalNo") String approvalNo,
                      @Param("decisionBy") String decisionBy,
                      @Param("decisionComment") String decisionComment,
                      @Param("decisionAt") LocalDateTime decisionAt);

    @Update("""
            UPDATE mcp_approval_request
            SET status = 'EXPIRED',
                updated_at = CURRENT_TIMESTAMP
            WHERE status = 'PENDING'
              AND expires_at <= #{now}
            """)
    int expireOverdue(@Param("now") LocalDateTime now);
}
