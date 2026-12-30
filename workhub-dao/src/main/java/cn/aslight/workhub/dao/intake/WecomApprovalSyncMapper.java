package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalApproverEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 企微审批同步表 Mapper（REQ-1a5980f6）：单据表、审批人表、同步状态表。参与逻辑比较的时间一律为 Unix 秒。 */
@Mapper
public interface WecomApprovalSyncMapper {

    String APPROVAL_COLUMNS = """
            id, corp_id, approval_code, template_id, template_type, template_name, apply_time, status,
            applicant_name, detail_hash, detail_synced_at, content_json, content_status
            """;

    /**
     * 收录判定与 IntakeMapper.existsApproval 相同：已删除的企微导入不占来源键，审批编号只比对有效记录。
     * pm_intake_record 建表时没声明字符集，排序规则随各环境库的默认值走（开发库是 utf8mb4_unicode_ci），
     * 与同步表的 utf8mb4_0900_ai_ci 不同，两列直接用等号比较会报 1267。编号只有 ASCII，
     * 两边都转成十六进制文本再比，只看字节是否一致，不受排序规则影响。
     */
    String IMPORTED = """
            EXISTS (SELECT 1 FROM pm_intake_record r
                     WHERE (HEX(r.external_message_id) = HEX(CONCAT('WECOM:', a.corp_id, ':', a.approval_code))
                            AND (r.deleted = 0 OR r.source_type != '企微审批导入'))
                        OR (HEX(r.approval_code) = HEX(a.approval_code) AND r.deleted = 0))
            """;

    String STATE_COLUMNS = """
            id, corp_id, history_since, history_covered_until, lease_owner, lease_until,
            last_started_at, last_finished_at, last_status, last_message
            """;

    @Select("SELECT " + APPROVAL_COLUMNS + " FROM pm_intake_wecom_approval WHERE corp_id = #{corpId} AND approval_code = #{approvalCode}")
    WecomApprovalRecordEntity findApproval(@Param("corpId") String corpId, @Param("approvalCode") String approvalCode);

    /** 按主键取同步单。MCP 附件工具用它由附件的业务 ID 找到所属的企微审批。 */
    @Select("SELECT " + APPROVAL_COLUMNS + " FROM pm_intake_wecom_approval WHERE id = #{id}")
    WecomApprovalRecordEntity findById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT approval_code FROM pm_intake_wecom_approval
             WHERE corp_id = #{corpId}
               AND approval_code IN
               <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach>
            </script>
            """)
    List<String> findExistingCodes(@Param("corpId") String corpId, @Param("codes") List<String> codes);

    @Insert("""
            INSERT INTO pm_intake_wecom_approval
                (corp_id, approval_code, template_id, template_type, template_name, apply_time, status,
                 applicant_name, detail_hash, detail_synced_at, content_json, content_status)
            VALUES (#{corpId}, #{approvalCode}, #{templateId}, #{templateType}, #{templateName}, #{applyTime}, #{status},
                    #{applicantName}, #{detailHash}, #{detailSyncedAt}, #{contentJson}, #{contentStatus})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertApproval(WecomApprovalRecordEntity entity);

    @Update("""
            UPDATE pm_intake_wecom_approval
               SET template_id = #{templateId}, template_type = #{templateType}, template_name = #{templateName},
                   apply_time = #{applyTime}, status = #{status}, applicant_name = #{applicantName},
                   detail_hash = #{detailHash}, detail_synced_at = #{detailSyncedAt},
                   content_json = #{contentJson}, content_status = #{contentStatus}
             WHERE id = #{id}
            """)
    int updateApproval(WecomApprovalRecordEntity entity);

    /** 详情摘要没变时只推进读取时间，审批人不重写。 */
    @Update("UPDATE pm_intake_wecom_approval SET detail_synced_at = #{syncedAt} WHERE id = #{id}")
    int touchApproval(@Param("id") Long id, @Param("syncedAt") long syncedAt);

    /**
     * 详情摘要没变时重写正文与同步状态并推进读取时间（REQ-47e72fa4 v1.2、v1.3）：
     * 加列前同步的存量行补正文，或附件同步失败后重试。审批人不重写。
     */
    @Update("""
            UPDATE pm_intake_wecom_approval
               SET content_json = #{contentJson}, content_status = #{contentStatus}, detail_synced_at = #{syncedAt}
             WHERE id = #{id}
            """)
    int fillContent(@Param("id") Long id, @Param("syncedAt") long syncedAt, @Param("contentJson") String contentJson,
                    @Param("contentStatus") int contentStatus);

    /**
     * 详情摘要没变，只是提出人或部门从待核实变成了具体值（REQ-c90e9b73）：重写提出人和正文并推进读取时间，
     * 审批人不重写。正文按本次解析结果重写，附件的进度在解析时已经沿用。
     */
    @Update("""
            UPDATE pm_intake_wecom_approval
               SET applicant_name = #{applicantName}, content_json = #{contentJson}, content_status = #{contentStatus},
                   detail_synced_at = #{syncedAt}
             WHERE id = #{id}
            """)
    int updateIdentity(@Param("id") Long id, @Param("applicantName") String applicantName,
                       @Param("contentJson") String contentJson, @Param("contentStatus") int contentStatus,
                       @Param("syncedAt") long syncedAt);

    /** 附件逐个入库后记进度（REQ-47e72fa4 v1.3）：只改正文与同步状态，读取时间不动。 */
    @Update("""
            UPDATE pm_intake_wecom_approval
               SET content_json = #{contentJson}, content_status = #{contentStatus}
             WHERE id = #{id}
            """)
    int updateContent(@Param("id") Long id, @Param("contentJson") String contentJson,
                      @Param("contentStatus") int contentStatus);

    /**
     * 状态跟进要重读的单：审批中且提单未满 30 天的每轮都读，其余近 31 天的每天读一次；
     * 正文或附件还没按当前口径同步的（REQ-47e72fa4 v1.3：加列前同步的存量行、上一轮没做完的）不限时间与状态立即读，
     * 正文解析失败的每天读一次，有附件同步失败的满 1 小时再试，
     * 提出人还是待核实的每天读一次（REQ-c90e9b73，解析出来后自动退出这一条）。上次读得最早的排在前面，数量受 limit 约束。
     */
    @Select("""
            <script>
            SELECT
            """ + APPROVAL_COLUMNS + """
              FROM pm_intake_wecom_approval
             WHERE corp_id = #{corpId}
               AND template_type IN
               <foreach collection="templateTypes" item="type" open="(" separator="," close=")">#{type}</foreach>
               AND (
                    (status = 1 AND (apply_time &gt;= #{inflightCutoff} OR detail_synced_at &lt;= #{staleBefore}))
                 OR (status &lt;&gt; 1 AND apply_time &gt;= #{endedCutoff} AND detail_synced_at &lt;= #{staleBefore})
                 OR content_status = 0
                 OR (content_status = 2 AND detail_synced_at &lt;= #{staleBefore})
                 OR (content_status = 3 AND detail_synced_at &lt;= #{retryBefore})
                 OR (applicant_name = #{unresolved} AND detail_synced_at &lt;= #{staleBefore})
               )
             ORDER BY detail_synced_at ASC, id ASC
             LIMIT #{limit}
            </script>
            """)
    List<WecomApprovalRecordEntity> findRefreshCandidates(@Param("corpId") String corpId,
                                                          @Param("templateTypes") List<String> templateTypes,
                                                          @Param("inflightCutoff") long inflightCutoff,
                                                          @Param("endedCutoff") long endedCutoff,
                                                          @Param("staleBefore") long staleBefore,
                                                          @Param("retryBefore") long retryBefore,
                                                          @Param("unresolved") String unresolved,
                                                          @Param("limit") int limit);

    /** 页面列表。approverUserid 为空表示不限审批人；alreadyImported 为空表示不限收录状态；游标为上一页最后一行的提单时间与 id。 */
    @Select("""
            <script>
            SELECT a.approval_code, a.template_type, a.template_name, a.apply_time, a.status, a.applicant_name,
                   """ + IMPORTED + """
                    AS already_imported, a.id
              FROM pm_intake_wecom_approval a
             WHERE a.corp_id = #{corpId}
               AND a.status IN (1, 2)
               AND a.apply_time BETWEEN #{startTime} AND #{endTime}
               AND a.template_type IN
               <foreach collection="templateTypes" item="type" open="(" separator="," close=")">#{type}</foreach>
            <if test="approverUserid != null">
               AND EXISTS (SELECT 1 FROM pm_intake_wecom_approval_approver ap
                            WHERE ap.approval_id = a.id AND ap.userid = #{approverUserid})
            </if>
            <if test="alreadyImported != null and alreadyImported">
               AND
               """ + IMPORTED + """
            </if>
            <if test="alreadyImported != null and !alreadyImported">
               AND NOT
               """ + IMPORTED + """
            </if>
            <if test="cursorApplyTime != null">
               AND (a.apply_time &lt; #{cursorApplyTime} OR (a.apply_time = #{cursorApplyTime} AND a.id &lt; #{cursorId}))
            </if>
             ORDER BY a.apply_time DESC, a.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<WecomApproval.Stored> search(@Param("corpId") String corpId,
                                      @Param("templateTypes") List<String> templateTypes,
                                      @Param("startTime") long startTime, @Param("endTime") long endTime,
                                      @Param("approverUserid") String approverUserid,
                                      @Param("alreadyImported") Boolean alreadyImported,
                                      @Param("cursorApplyTime") Long cursorApplyTime,
                                      @Param("cursorId") Long cursorId,
                                      @Param("limit") int limit);

    /** 当前范围内出现过的审批人及单数，单数多的在前。 */
    @Select("""
            <script>
            SELECT ap.userid, COUNT(DISTINCT a.id) AS approval_count
              FROM pm_intake_wecom_approval_approver ap
              JOIN pm_intake_wecom_approval a ON a.id = ap.approval_id
             WHERE a.corp_id = #{corpId}
               AND a.status IN (1, 2)
               AND a.apply_time BETWEEN #{startTime} AND #{endTime}
               AND a.template_type IN
               <foreach collection="templateTypes" item="type" open="(" separator="," close=")">#{type}</foreach>
             GROUP BY ap.userid
             ORDER BY approval_count DESC, ap.userid ASC
             LIMIT #{limit}
            </script>
            """)
    List<WecomApproval.ApproverCount> countApprovers(@Param("corpId") String corpId,
                                                      @Param("templateTypes") List<String> templateTypes,
                                                      @Param("startTime") long startTime, @Param("endTime") long endTime,
                                                      @Param("limit") int limit);

    @Delete("DELETE FROM pm_intake_wecom_approval_approver WHERE approval_id = #{approvalId}")
    int deleteApprovers(@Param("approvalId") Long approvalId);

    @Insert("""
            <script>
            INSERT INTO pm_intake_wecom_approval_approver (approval_id, userid, node_index, step_status, operated_at)
            VALUES
            <foreach collection="approvers" item="row" separator=",">
                (#{row.approvalId}, #{row.userid}, #{row.nodeIndex}, #{row.stepStatus}, #{row.operatedAt})
            </foreach>
            </script>
            """)
    int insertApprovers(@Param("approvers") List<WecomApprovalApproverEntity> approvers);

    @Select("SELECT " + STATE_COLUMNS + " FROM pm_intake_wecom_approval_sync_state WHERE corp_id = #{corpId}")
    WecomApprovalSyncStateEntity findState(@Param("corpId") String corpId);

    @Insert("""
            INSERT INTO pm_intake_wecom_approval_sync_state (corp_id, history_since, history_covered_until)
            VALUES (#{corpId}, #{historySince}, #{historyCoveredUntil})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertState(WecomApprovalSyncStateEntity entity);

    @Update("""
            UPDATE pm_intake_wecom_approval_sync_state
               SET history_since = #{historySince}, history_covered_until = #{historyCoveredUntil}
             WHERE corp_id = #{corpId}
            """)
    int updateHistory(WecomApprovalSyncStateEntity entity);

    /** 无主或过期的租约才能被抢占。返回 0 行表示别的实例正在同步。 */
    @Update("""
            UPDATE pm_intake_wecom_approval_sync_state
               SET lease_owner = #{owner}, lease_until = #{leaseUntil}
             WHERE corp_id = #{corpId}
               AND (lease_owner IS NULL OR lease_until <= #{now})
            """)
    int acquireLease(@Param("corpId") String corpId, @Param("owner") String owner,
                     @Param("leaseUntil") long leaseUntil, @Param("now") long now);

    @Update("""
            UPDATE pm_intake_wecom_approval_sync_state
               SET lease_until = #{leaseUntil}
             WHERE corp_id = #{corpId} AND lease_owner = #{owner}
            """)
    int renewLease(@Param("corpId") String corpId, @Param("owner") String owner, @Param("leaseUntil") long leaseUntil);

    @Update("""
            UPDATE pm_intake_wecom_approval_sync_state
               SET lease_owner = NULL, lease_until = NULL
             WHERE corp_id = #{corpId} AND lease_owner = #{owner}
            """)
    int releaseLease(@Param("corpId") String corpId, @Param("owner") String owner);

    @Update("UPDATE pm_intake_wecom_approval_sync_state SET last_started_at = #{startedAt} WHERE corp_id = #{corpId}")
    int markStarted(@Param("corpId") String corpId, @Param("startedAt") long startedAt);

    @Update("""
            UPDATE pm_intake_wecom_approval_sync_state
               SET last_finished_at = #{finishedAt}, last_status = #{status}, last_message = #{message}
             WHERE corp_id = #{corpId}
            """)
    int finishRun(@Param("corpId") String corpId, @Param("finishedAt") long finishedAt,
                  @Param("status") String status, @Param("message") String message);

    @Select("SELECT wecom_userid FROM sys_user WHERE user_name = #{userName} AND deleted = 0 ORDER BY id ASC LIMIT 1")
    String findWecomUserid(@Param("userName") String userName);

    @Select("""
            <script>
            SELECT wecom_userid, user_name, display_name
              FROM sys_user
             WHERE deleted = 0
               AND wecom_userid IN
               <foreach collection="userids" item="userid" open="(" separator="," close=")">#{userid}</foreach>
             ORDER BY id ASC
            </script>
            """)
    List<WecomApproval.WecomUser> findWecomUsers(@Param("userids") List<String> userids);

    /** 这张审批单的审批人表里有没有这个企微账号（REQ-d4ba7da5：没有录入权限的人只能看自己是审批人的单）。 */
    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM pm_intake_wecom_approval_approver ap
                JOIN pm_intake_wecom_approval a ON a.id = ap.approval_id
                WHERE a.corp_id = #{corpId}
                  AND a.approval_code = #{approvalCode}
                  AND ap.userid = #{userid})
            """)
    boolean existsApprover(@Param("corpId") String corpId,
                           @Param("approvalCode") String approvalCode,
                           @Param("userid") String userid);
}
