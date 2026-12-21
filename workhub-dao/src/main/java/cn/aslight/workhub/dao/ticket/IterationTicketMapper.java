package cn.aslight.workhub.dao.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.Map;

/** 迭代工单主表 Mapper（REQ-2c66af44）。 */
@Mapper
public interface IterationTicketMapper {
    String COLUMNS = """
            id, ticket_no, title, severity, status, business_line_code, environment_code, system_name,
            source_type, source_agent_id, source_agent_name, source_conversation_id, source_run_id, source_report_id,
            signature, problem_summary, evidence_summary, root_cause, fix_suggestion,
            occurrence_count, last_seen_at, introducer_json,
            dev_owner, test_owner, acceptance_owner, release_owner,
            auto_dev_enabled, repo_name, branch_name, commit_sha, mr_url, dev_summary,
            dev_agent_id, dev_conversation_id, dev_ai_status, dev_completed_at,
            test_env_code, auto_test_review_enabled, ai_review_status, ai_review_summary, ai_review_findings_json,
            auto_zentao_enabled, zentao_test_task_no, zentao_test_task_url,
            auto_jenkins_enabled, jenkins_job_name, jenkins_build_url, jenkins_build_status,
            test_result, test_summary, tested_at,
            auto_acceptance_enabled, acceptance_agent_id, acceptance_conversation_id,
            acceptance_result, acceptance_summary, accepted_at,
            auto_release_check_enabled, release_version, release_summary, released_at,
            release_check_agent_id, release_check_conversation_id,
            closed_reason, created_by, version, created_at, updated_at,
            acknowledged_at, acknowledged_by, respond_due_at, resolve_due_at,
            escalation_level, last_escalated_at, closed_at
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE id = #{id}")
    IterationTicketEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE id = #{id} FOR UPDATE")
    IterationTicketEntity lockById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE dev_conversation_id = #{conversationId} ORDER BY id DESC LIMIT 1")
    IterationTicketEntity findByDevConversationId(@Param("conversationId") String conversationId);

    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{businessLineCode}
              AND signature = #{signature}
              AND status NOT IN ('RELEASED', 'CLOSED')
            ORDER BY id DESC LIMIT 1
            """)
    IterationTicketEntity findActiveBySignature(@Param("businessLineCode") String businessLineCode,
                                                @Param("signature") String signature);

    /** 同业务线同签名最近的一张工单（含已上线与已关闭），供巡检自动建单判断是否重复、是否重建。 */
    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{businessLineCode}
              AND signature = #{signature}
            ORDER BY id DESC LIMIT 1
            """)
    IterationTicketEntity findLatestBySignature(@Param("businessLineCode") String businessLineCode,
                                                @Param("signature") String signature);

    /** 巡检再次发现同一问题：未完结工单只累加发现次数并刷新最近发现时间与来源，不写轨迹、不通知。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET occurrence_count = occurrence_count + 1,
                   last_seen_at = #{lastSeenAt},
                   source_run_id = #{sourceRunId},
                   source_report_id = #{sourceReportId},
                   updated_at = #{lastSeenAt}
             WHERE id = #{id}
            """)
    int bumpOccurrence(@Param("id") Long id,
                       @Param("lastSeenAt") java.time.LocalDateTime lastSeenAt,
                       @Param("sourceRunId") String sourceRunId,
                       @Param("sourceReportId") String sourceReportId);

    /** 信号归并时已知问题又有新信号：只累加发现次数并刷新最近发现时间，不改来源轮次（REQ-8537152e）。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET occurrence_count = occurrence_count + 1,
                   last_seen_at = #{lastSeenAt},
                   updated_at = #{lastSeenAt}
             WHERE id = #{id}
            """)
    int bumpSignalOccurrence(@Param("id") Long id, @Param("lastSeenAt") java.time.LocalDateTime lastSeenAt);

    @Select("SELECT MAX(ticket_no) FROM pm_iteration_ticket WHERE ticket_no LIKE CONCAT(#{prefix}, '%')")
    String findMaxTicketNoByPrefix(@Param("prefix") String prefix);

    @Select("""
            <script>
            SELECT COUNT(*) FROM pm_iteration_ticket
            <where>
              <if test="status != null and status != ''"> AND status = #{status}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="systemName != null and systemName != ''"> AND system_name = #{systemName}</if>
              <if test="severity != null and severity != ''"> AND severity = #{severity}</if>
              <if test="sourceType != null and sourceType != ''"> AND source_type = #{sourceType}</if>
              <if test="owner != null and owner != ''">
                AND (dev_owner = #{owner} OR test_owner = #{owner} OR acceptance_owner = #{owner} OR release_owner = #{owner} OR created_by = #{owner})
              </if>
              <if test="keyword != null and keyword != ''">
                AND (ticket_no LIKE CONCAT('%', #{keyword}, '%') OR title LIKE CONCAT('%', #{keyword}, '%') OR branch_name LIKE CONCAT('%', #{keyword}, '%') OR system_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
              <if test="devOwner != null and devOwner != ''"> AND dev_owner = #{devOwner}</if>
              <if test="devUnassigned"> AND dev_owner IS NULL</if>
            </where>
            </script>
            """)
    long count(@Param("status") String status,
               @Param("businessLineCode") String businessLineCode,
               @Param("environmentCode") String environmentCode,
               @Param("systemName") String systemName,
               @Param("severity") String severity,
               @Param("sourceType") String sourceType,
               @Param("owner") String owner,
               @Param("keyword") String keyword, @Param("devOwner") String devOwner, @Param("devUnassigned") boolean devUnassigned);

    @Select("<script>SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            <where>
              <if test="status != null and status != ''"> AND status = #{status}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="systemName != null and systemName != ''"> AND system_name = #{systemName}</if>
              <if test="severity != null and severity != ''"> AND severity = #{severity}</if>
              <if test="sourceType != null and sourceType != ''"> AND source_type = #{sourceType}</if>
              <if test="owner != null and owner != ''">
                AND (dev_owner = #{owner} OR test_owner = #{owner} OR acceptance_owner = #{owner} OR release_owner = #{owner} OR created_by = #{owner})
              </if>
              <if test="keyword != null and keyword != ''">
                AND (ticket_no LIKE CONCAT('%', #{keyword}, '%') OR title LIKE CONCAT('%', #{keyword}, '%') OR branch_name LIKE CONCAT('%', #{keyword}, '%') OR system_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
              <if test="devOwner != null and devOwner != ''"> AND dev_owner = #{devOwner}</if>
              <if test="devUnassigned"> AND dev_owner IS NULL</if>
            </where>
            ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, updated_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<IterationTicketEntity> list(@Param("status") String status,
                                     @Param("businessLineCode") String businessLineCode,
                                     @Param("environmentCode") String environmentCode,
                                     @Param("systemName") String systemName,
                                     @Param("severity") String severity,
                                     @Param("sourceType") String sourceType,
                                     @Param("owner") String owner,
                                     @Param("keyword") String keyword,
                                     @Param("devOwner") String devOwner,
                                     @Param("devUnassigned") boolean devUnassigned,
                                     @Param("offset") int offset,
                                     @Param("limit") int limit);

    /** 状态聚合统计行（避免 Map 键名在 H2/MySQL 间的大小写差异）。 */
    record StatusCount(String status, long cnt) { }

    @Select("""
            <script>
            SELECT status, COUNT(*) AS cnt FROM pm_iteration_ticket
            <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="systemName != null and systemName != ''"> AND system_name = #{systemName}</if>
              <if test="severity != null and severity != ''"> AND severity = #{severity}</if>
              <if test="sourceType != null and sourceType != ''"> AND source_type = #{sourceType}</if>
              <if test="owner != null and owner != ''">
                AND (dev_owner = #{owner} OR test_owner = #{owner} OR acceptance_owner = #{owner} OR release_owner = #{owner} OR created_by = #{owner})
              </if>
              <if test="keyword != null and keyword != ''">
                AND (ticket_no LIKE CONCAT('%', #{keyword}, '%') OR title LIKE CONCAT('%', #{keyword}, '%') OR branch_name LIKE CONCAT('%', #{keyword}, '%') OR system_name LIKE CONCAT('%', #{keyword}, '%'))
              </if>
              <if test="devOwner != null and devOwner != ''"> AND dev_owner = #{devOwner}</if>
              <if test="devUnassigned"> AND dev_owner IS NULL</if>
            </where>
            GROUP BY status
            </script>
            """)
    List<StatusCount> countByStatus(@Param("businessLineCode") String businessLineCode,
                                    @Param("environmentCode") String environmentCode,
                                    @Param("systemName") String systemName,
                                    @Param("severity") String severity,
                                    @Param("sourceType") String sourceType,
                                    @Param("owner") String owner,
                                    @Param("keyword") String keyword, @Param("devOwner") String devOwner, @Param("devUnassigned") boolean devUnassigned);

    @Select("<script>SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            <where>
              <if test="sourceAgentId != null and sourceAgentId != ''"> AND source_agent_id = #{sourceAgentId}</if>
              <if test="sourceConversationId != null and sourceConversationId != ''"> AND source_conversation_id = #{sourceConversationId}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
            </where>
            ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, updated_at DESC, id DESC
            LIMIT #{limit}
            </script>
            """)
    List<IterationTicketEntity> listForAgent(@Param("sourceAgentId") String sourceAgentId,
                                             @Param("sourceConversationId") String sourceConversationId,
                                             @Param("businessLineCode") String businessLineCode,
                                             @Param("status") String status,
                                             @Param("limit") int limit);

    @Insert("""
            INSERT INTO pm_iteration_ticket(
              ticket_no, title, severity, status, business_line_code, environment_code, system_name,
              source_type, source_agent_id, source_agent_name, source_conversation_id, source_run_id, source_report_id,
              signature, problem_summary, evidence_summary, root_cause, fix_suggestion,
              occurrence_count, last_seen_at, introducer_json,
              dev_owner, test_owner, acceptance_owner, release_owner,
              auto_dev_enabled, repo_name, branch_name, commit_sha, mr_url, dev_summary,
              dev_agent_id, dev_conversation_id, dev_ai_status, dev_completed_at,
              test_env_code, auto_test_review_enabled, ai_review_status, ai_review_summary, ai_review_findings_json,
              auto_zentao_enabled, zentao_test_task_no, zentao_test_task_url,
              auto_jenkins_enabled, jenkins_job_name, jenkins_build_url, jenkins_build_status,
              test_result, test_summary, tested_at,
              auto_acceptance_enabled, acceptance_agent_id, acceptance_conversation_id,
              acceptance_result, acceptance_summary, accepted_at,
              auto_release_check_enabled, release_version, release_summary, released_at,
              release_check_agent_id, release_check_conversation_id,
              closed_reason, created_by, version, created_at, updated_at,
              acknowledged_at, acknowledged_by, respond_due_at, resolve_due_at,
              escalation_level, last_escalated_at, closed_at
            ) VALUES (
              #{ticketNo}, #{title}, #{severity}, #{status}, #{businessLineCode}, #{environmentCode}, #{systemName},
              #{sourceType}, #{sourceAgentId}, #{sourceAgentName}, #{sourceConversationId}, #{sourceRunId}, #{sourceReportId},
              #{signature}, #{problemSummary}, #{evidenceSummary}, #{rootCause}, #{fixSuggestion},
              #{occurrenceCount}, #{lastSeenAt}, #{introducerJson},
              #{devOwner}, #{testOwner}, #{acceptanceOwner}, #{releaseOwner},
              #{autoDevEnabled}, #{repoName}, #{branchName}, #{commitSha}, #{mrUrl}, #{devSummary},
              #{devAgentId}, #{devConversationId}, #{devAiStatus}, #{devCompletedAt},
              #{testEnvCode}, #{autoTestReviewEnabled}, #{aiReviewStatus}, #{aiReviewSummary}, #{aiReviewFindingsJson},
              #{autoZentaoEnabled}, #{zentaoTestTaskNo}, #{zentaoTestTaskUrl},
              #{autoJenkinsEnabled}, #{jenkinsJobName}, #{jenkinsBuildUrl}, #{jenkinsBuildStatus},
              #{testResult}, #{testSummary}, #{testedAt},
              #{autoAcceptanceEnabled}, #{acceptanceAgentId}, #{acceptanceConversationId},
              #{acceptanceResult}, #{acceptanceSummary}, #{acceptedAt},
              #{autoReleaseCheckEnabled}, #{releaseVersion}, #{releaseSummary}, #{releasedAt},
              #{releaseCheckAgentId}, #{releaseCheckConversationId},
              #{closedReason}, #{createdBy}, #{version}, #{createdAt}, #{updatedAt},
              #{acknowledgedAt}, #{acknowledgedBy}, #{respondDueAt}, #{resolveDueAt},
              #{escalationLevel}, #{lastEscalatedAt}, #{closedAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(IterationTicketEntity entity);

    @Update("""
            UPDATE pm_iteration_ticket SET
              title = #{title}, severity = #{severity}, status = #{status}, environment_code = #{environmentCode},
              system_name = #{systemName},
              problem_summary = #{problemSummary}, evidence_summary = #{evidenceSummary},
              root_cause = #{rootCause}, fix_suggestion = #{fixSuggestion},
              occurrence_count = #{occurrenceCount}, last_seen_at = #{lastSeenAt}, introducer_json = #{introducerJson},
              dev_owner = #{devOwner}, test_owner = #{testOwner},
              acceptance_owner = #{acceptanceOwner}, release_owner = #{releaseOwner},
              auto_dev_enabled = #{autoDevEnabled}, repo_name = #{repoName}, branch_name = #{branchName},
              commit_sha = #{commitSha}, mr_url = #{mrUrl}, dev_summary = #{devSummary},
              dev_agent_id = #{devAgentId}, dev_conversation_id = #{devConversationId},
              dev_ai_status = #{devAiStatus}, dev_completed_at = #{devCompletedAt},
              test_env_code = #{testEnvCode}, auto_test_review_enabled = #{autoTestReviewEnabled},
              ai_review_status = #{aiReviewStatus}, ai_review_summary = #{aiReviewSummary},
              ai_review_findings_json = #{aiReviewFindingsJson},
              auto_zentao_enabled = #{autoZentaoEnabled}, zentao_test_task_no = #{zentaoTestTaskNo},
              zentao_test_task_url = #{zentaoTestTaskUrl},
              auto_jenkins_enabled = #{autoJenkinsEnabled}, jenkins_job_name = #{jenkinsJobName},
              jenkins_build_url = #{jenkinsBuildUrl}, jenkins_build_status = #{jenkinsBuildStatus},
              test_result = #{testResult}, test_summary = #{testSummary}, tested_at = #{testedAt},
              auto_acceptance_enabled = #{autoAcceptanceEnabled}, acceptance_agent_id = #{acceptanceAgentId},
              acceptance_conversation_id = #{acceptanceConversationId},
              acceptance_result = #{acceptanceResult}, acceptance_summary = #{acceptanceSummary},
              accepted_at = #{acceptedAt},
              auto_release_check_enabled = #{autoReleaseCheckEnabled}, release_version = #{releaseVersion},
              release_summary = #{releaseSummary}, released_at = #{releasedAt},
              release_check_agent_id = #{releaseCheckAgentId},
              release_check_conversation_id = #{releaseCheckConversationId},
              closed_reason = #{closedReason},
              acknowledged_at = #{acknowledgedAt}, acknowledged_by = #{acknowledgedBy},
              respond_due_at = #{respondDueAt}, resolve_due_at = #{resolveDueAt}, closed_at = #{closedAt},
              version = version + 1, updated_at = #{updatedAt}
            WHERE id = #{id} AND version = #{version}
            """)
    int updateWithVersion(IterationTicketEntity entity);

    // REQ-8537152e 闭环。升级级别与升级时间只由看门狗维护，不走带版本号的整行更新，
    // 避免页面拿着旧版本实体流转时把刚升级的级别冲回去。

    /** REQ-8537152e：某业务线某环境下未关闭的工单数，供巡检负责人的对账视图用。 */
    @Select("SELECT COUNT(*) FROM pm_iteration_ticket WHERE business_line_code = #{line} AND environment_code = #{environment} AND status NOT IN ('RELEASED', 'CLOSED')")
    long countOpenByScope(@Param("line") String line, @Param("environment") String environment);

    /** 升级看门狗的候选工单：未上线、未关闭、未到最高升级级别，且响应或解决已到期。 */
    @Select("""
            <script>
            SELECT id FROM pm_iteration_ticket
             WHERE status NOT IN ('RELEASED', 'CLOSED')
               AND escalation_level &lt; 2
               AND ((acknowledged_at IS NULL AND respond_due_at IS NOT NULL AND respond_due_at &lt;= #{now})
                    OR (resolve_due_at IS NOT NULL AND resolve_due_at &lt;= #{now}))
             ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, resolve_due_at, id
             LIMIT #{limit}
            </script>
            """)
    List<Long> listEscalationCandidates(@Param("now") java.time.LocalDateTime now, @Param("limit") int limit);

    /** 只在当前级别低于目标级别时生效，同一级别只升级一次。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET escalation_level = #{level}, last_escalated_at = #{escalatedAt}, updated_at = #{escalatedAt}
             WHERE id = #{id} AND escalation_level < #{level}
            """)
    int markEscalated(@Param("id") Long id, @Param("level") int level,
                      @Param("escalatedAt") java.time.LocalDateTime escalatedAt);

    /** 重新打开工单时清掉升级记录，到期时间随整行更新重算。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET escalation_level = 0, last_escalated_at = NULL
             WHERE id = #{id}
            """)
    int resetEscalation(@Param("id") Long id);

    /** REQ-8537152e 巡检中心：按级别统计当前未关闭的工单数，以及其中响应超时、解决超时的数量。 */
    record SeveritySlaCount(String severity, long openCount, long respondOverdue, long resolveOverdue) { }

    @Select("""
            <script>
            SELECT severity, COUNT(*) AS openCount,
                   SUM(CASE WHEN acknowledged_at IS NULL AND respond_due_at IS NOT NULL AND respond_due_at &lt;= #{now}
                             AND status NOT IN ('RELEASED', 'CLOSED') THEN 1 ELSE 0 END) AS respondOverdue,
                   SUM(CASE WHEN resolve_due_at IS NOT NULL AND resolve_due_at &lt;= #{now}
                             AND status NOT IN ('RELEASED', 'CLOSED') THEN 1 ELSE 0 END) AS resolveOverdue
              FROM pm_iteration_ticket
             WHERE status != 'CLOSED'
              <if test="!includeReleased"> AND status != 'RELEASED'</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="sourceType != null and sourceType != ''"> AND source_type = #{sourceType}</if>
             GROUP BY severity
            </script>
            """)
    List<SeveritySlaCount> countOpenBySeverity(@Param("now") java.time.LocalDateTime now,
                                               @Param("includeReleased") boolean includeReleased,
                                               @Param("businessLineCode") String businessLineCode,
                                               @Param("environmentCode") String environmentCode,
                                               @Param("sourceType") String sourceType);

    /** REQ-8537152e 趋势：时间窗内创建过或关闭过的工单，只取画趋势需要的列。 */
    record TrendRow(String severity, java.time.LocalDateTime createdAt, java.time.LocalDateTime closedAt) { }

    @Select("""
            <script>
            SELECT severity, created_at, closed_at FROM pm_iteration_ticket
             WHERE created_at &lt; #{until}
               AND (closed_at IS NULL OR closed_at &gt;= #{since})
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="sourceType != null and sourceType != ''"> AND source_type = #{sourceType}</if>
             ORDER BY id
            </script>
            """)
    List<TrendRow> listForTrend(@Param("since") java.time.LocalDateTime since,
                                @Param("until") java.time.LocalDateTime until,
                                @Param("businessLineCode") String businessLineCode,
                                @Param("environmentCode") String environmentCode,
                                @Param("sourceType") String sourceType);
}
