package cn.aslight.workhub.dao.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketFilter;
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
            occurrence_count, first_seen_at, first_seen_source, initial_severity, peak_severity, assessment_id, last_seen_at, introducer_json,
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

    /** 只为本页受管单批量计算是否允许另行关闭交付，常规工单查询无需关联处置表。 */
    @Select("""
            <script>SELECT ticket_id FROM ops_patrol_assessment
             WHERE active_key != 0 AND handling_status IN ('CLOSED', 'TERMINATED', 'OBSERVED')
              AND ticket_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Long> finishedAssessments(@Param("ids") List<Long> ids);

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE id = #{id}")
    IterationTicketEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE id = #{id} FOR UPDATE")
    IterationTicketEntity lockById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_iteration_ticket WHERE dev_conversation_id = #{conversationId} ORDER BY id DESC LIMIT 1")
    IterationTicketEntity findByDevConversationId(@Param("conversationId") String conversationId);

    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{businessLineCode}
              AND environment_code = #{environmentCode} AND signature = #{signature}
              AND status NOT IN ('RELEASED', 'CLOSED')
            ORDER BY id DESC LIMIT 1
            """)
    IterationTicketEntity findActiveBySignature(@Param("businessLineCode") String businessLineCode,
                                                @Param("environmentCode") String environmentCode,
                                                @Param("signature") String signature);

    /** 同业务线、环境和签名最近的一张工单（含已上线与已关闭），供巡检自动建单判断是否重复、是否重建。 */
    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{businessLineCode}
              AND environment_code = #{environmentCode} AND signature = #{signature}
            ORDER BY id DESC LIMIT 1
            """)
    IterationTicketEntity findLatestBySignature(@Param("businessLineCode") String businessLineCode,
                                                @Param("environmentCode") String environmentCode,
                                                @Param("signature") String signature);

    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{line} AND environment_code = #{environment}
              AND signature = #{signature} AND source_type = 'AGENT_PATROL'
              AND status NOT IN ('RELEASED', 'CLOSED')
            ORDER BY id DESC LIMIT 1
            """)
    IterationTicketEntity findActivePatrol(@Param("line") String line, @Param("environment") String environment,
                                            @Param("signature") String signature);

    /** 同范围优先锁定活动巡检单，其次取最近的历史单。手工或对话单不参加自动升档。 */
    @Select("SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            WHERE business_line_code = #{line} AND environment_code = #{environment}
              AND signature = #{signature} AND source_type = 'AGENT_PATROL'
            ORDER BY CASE WHEN status IN ('RELEASED', 'CLOSED') THEN 1 ELSE 0 END, id DESC
            LIMIT 1 FOR UPDATE
            """)
    IterationTicketEntity lockPatrolBySignature(@Param("line") String line, @Param("environment") String environment,
                                                @Param("signature") String signature);

    /** 受管单与处置同步提交，只更新巡检字段，绝不改写研发和交付状态。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET assessment_id = #{assessmentId}, severity = #{severity}, initial_severity = #{initialSeverity},
                   peak_severity = #{peakSeverity}, first_seen_at = #{firstSeenAt}, first_seen_source = #{firstSeenSource},
                   occurrence_count = #{occurrenceCount}, last_seen_at = #{lastSeenAt},
                   source_run_id = #{sourceRunId}, source_report_id = #{sourceReportId},
                   dev_owner = COALESCE(dev_owner, #{devOwner}), introducer_json = #{introducerJson},
                   repo_name = COALESCE(repo_name, #{repoName}),
                   evidence_summary = #{evidenceSummary}, acknowledged_at = #{acknowledgedAt},
                   acknowledged_by = #{acknowledgedBy}, respond_due_at = #{respondDueAt}, resolve_due_at = #{resolveDueAt},
                   updated_at = #{updatedAt}, version = version + 1
             WHERE id = #{id} AND version = #{version} AND source_type = 'AGENT_PATROL'
               AND (assessment_id IS NULL OR assessment_id = #{assessmentId})
            """)
    int projectAssessment(IterationTicketEntity ticket);

    /** 已锁行的同次发现只更新巡检投影，保留负责人、接手、升级和交付记录。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET occurrence_count = occurrence_count + #{increment}, last_seen_at = #{ticket.lastSeenAt},
                   first_seen_at = #{ticket.firstSeenAt}, first_seen_source = #{ticket.firstSeenSource},
                   source_run_id = #{ticket.sourceRunId}, source_report_id = #{ticket.sourceReportId},
                   severity = #{ticket.severity}, peak_severity = #{ticket.peakSeverity},
                   dev_owner = COALESCE(dev_owner, #{ticket.devOwner}), introducer_json = #{ticket.introducerJson},
                   repo_name = COALESCE(repo_name, #{ticket.repoName}),
                   evidence_summary = #{ticket.evidenceSummary}, respond_due_at = #{ticket.respondDueAt},
                   resolve_due_at = #{ticket.resolveDueAt}, updated_at = #{ticket.updatedAt},
                   version = version + 1
             WHERE id = #{ticket.id} AND version = #{ticket.version} AND source_type = 'AGENT_PATROL' AND assessment_id IS NULL
               AND status NOT IN ('RELEASED', 'CLOSED')
            """)
    int mergePatrolFinding(@Param("ticket") IterationTicketEntity ticket, @Param("increment") int increment);

    /** 信号归并时已知问题又有新信号：只累加发现次数并刷新最近发现时间，不改来源轮次（REQ-8537152e）。 */
    @Update("""
            UPDATE pm_iteration_ticket
               SET occurrence_count = occurrence_count + 1,
                   last_seen_at = CASE WHEN last_seen_at IS NULL OR last_seen_at < #{lastSeenAt}
                                       THEN #{lastSeenAt} ELSE last_seen_at END,
                   updated_at = #{lastSeenAt}
             WHERE id = #{id} AND assessment_id IS NULL AND status NOT IN ('RELEASED', 'CLOSED')
            """)
    int bumpSignalOccurrence(@Param("id") Long id, @Param("lastSeenAt") java.time.LocalDateTime lastSeenAt);

    @Select("SELECT MAX(ticket_no) FROM pm_iteration_ticket WHERE ticket_no LIKE CONCAT(#{prefix}, '%')")
    String findMaxTicketNoByPrefix(@Param("prefix") String prefix);

    /** 概览、清单和页签计数都拼入这段条件，只有分页清单和总数额外应用选中状态。ticketId 是信号事件等入口的精确跳转。 */
    String FILTER = """
            <if test="ticketId != null"> AND id = #{ticketId}</if>
            <if test="filter.businessLineCode != null"> AND business_line_code = #{filter.businessLineCode}</if>
            <if test="filter.environmentCode != null"> AND environment_code = #{filter.environmentCode}</if>
            <if test="filter.systemName != null"> AND system_name = #{filter.systemName}</if>
            <if test="filter.severity != null"> AND severity = #{filter.severity}</if>
            <if test="filter.sourceType != null"> AND source_type = #{filter.sourceType}</if>
            <if test="filter.owner != null">
              AND (dev_owner = #{filter.owner} OR test_owner = #{filter.owner} OR acceptance_owner = #{filter.owner}
                   OR release_owner = #{filter.owner} OR created_by = #{filter.owner})
            </if>
            <if test="filter.keyword != null">
              AND (ticket_no LIKE CONCAT('%', #{filter.keyword}, '%') OR title LIKE CONCAT('%', #{filter.keyword}, '%')
                   OR branch_name LIKE CONCAT('%', #{filter.keyword}, '%') OR system_name LIKE CONCAT('%', #{filter.keyword}, '%'))
            </if>
            <if test="filter.devOwner != null"> AND dev_owner = #{filter.devOwner}</if>
            <if test="filter.devUnassigned"> AND dev_owner IS NULL</if>
            <if test="filter.nature != null or filter.handlingStatus != null or filter.overdue">
              AND EXISTS (SELECT 1 FROM ops_patrol_assessment a WHERE a.id = pm_iteration_ticket.assessment_id
                <if test="filter.nature != null"> AND a.nature = #{filter.nature}</if>
                <if test="filter.handlingStatus != null">
                  <choose>
                    <when test="filter.handlingStatus == 'NEEDS_VERIFICATION'">AND a.needs_verification = 1</when>
                    <otherwise>AND a.handling_status = #{filter.handlingStatus}</otherwise>
                  </choose>
                </if>
                <if test="filter.overdue">
                  AND (a.response_overdue = 1 OR a.remediation_overdue = 1 OR a.action_overdue = 1
                    OR (a.active_key = 0 AND a.started_at IS NULL AND a.start_due_at &lt;= #{filter.asOf})
                    OR (a.active_key = 0 AND a.acknowledged_at IS NULL AND a.calendar_missing = 0
                        AND a.respond_due_at &lt;= #{filter.asOf}))
                </if>
              )
            </if>
            <if test="filter.asOf != null"> AND created_at &lt;= #{filter.asOf}</if>
            <if test="filter.openOnly">
              AND status != 'CLOSED'
              <if test="!filter.includeReleased"> AND status != 'RELEASED'</if>
            </if>
            """;
    String PAGE_FILTER = "<where>" + FILTER + "<if test='status != null'> AND status = #{status}</if></where>";

    @Select("<script>SELECT COUNT(*) FROM pm_iteration_ticket " + PAGE_FILTER + "</script>")
    long count(@Param("status") String status, @Param("filter") IterationTicketFilter filter,
               @Param("ticketId") Long ticketId);

    @Select("<script>SELECT " + COLUMNS + " FROM pm_iteration_ticket " + PAGE_FILTER + """
             ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END, updated_at DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<IterationTicketEntity> list(@Param("status") String status, @Param("filter") IterationTicketFilter filter,
                                     @Param("ticketId") Long ticketId, @Param("offset") long offset, @Param("limit") int limit);

    /** 状态聚合统计行，避免 Map 键名在 H2/MySQL 间的大小写差异。 */
    record StatusCount(String status, long cnt) { }

    @Select("<script>SELECT status, COUNT(*) AS cnt FROM pm_iteration_ticket <where>" + FILTER
            + "</where> GROUP BY status</script>")
    List<StatusCount> countByStatus(@Param("filter") IterationTicketFilter filter, @Param("ticketId") Long ticketId);

    @Select("<script>SELECT " + COLUMNS + """
             FROM pm_iteration_ticket
            <where>
              <if test="sourceAgentId != null and sourceAgentId != ''"> AND source_agent_id = #{sourceAgentId}</if>
              <if test="sourceConversationId != null and sourceConversationId != ''"> AND source_conversation_id = #{sourceConversationId}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
            </where>
            ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END, updated_at DESC, id DESC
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
              occurrence_count, first_seen_at, first_seen_source, initial_severity, peak_severity, assessment_id, last_seen_at, introducer_json,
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
              #{occurrenceCount}, #{firstSeenAt}, #{firstSeenSource}, #{initialSeverity}, #{peakSeverity}, #{assessmentId}, #{lastSeenAt}, #{introducerJson},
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

    /**
     * REQ-e28a2785：给测试缺陷工单记下来源（需求、测试轮次、轮次用例）。这四列由 V20261225_010300 加，
     * 只在提测试缺陷时写；通用的 INSERT 和列清单不动，其他来源的工单不受影响。
     */
    @Update("UPDATE pm_iteration_ticket SET intake_id = #{intakeId}, test_round_id = #{testRoundId}, test_case_id = #{testRoundCaseId}"
            + " WHERE id = #{id}")
    int linkTestSource(@Param("id") Long id, @Param("intakeId") Long intakeId,
                       @Param("testRoundId") Long testRoundId, @Param("testRoundCaseId") Long testRoundCaseId);

    @Update("""
            UPDATE pm_iteration_ticket SET
              title = #{title}, severity = #{severity}, status = #{status}, environment_code = #{environmentCode},
              system_name = #{systemName},
              problem_summary = #{problemSummary}, evidence_summary = #{evidenceSummary},
              root_cause = #{rootCause}, fix_suggestion = #{fixSuggestion},
              peak_severity = #{peakSeverity},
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
               AND assessment_id IS NULL
               AND escalation_level &lt; 2
               AND ((acknowledged_at IS NULL AND respond_due_at IS NOT NULL AND respond_due_at &lt;= #{now})
                    OR (resolve_due_at IS NOT NULL AND resolve_due_at &lt;= #{now}))
             ORDER BY CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END, resolve_due_at, id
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
                             AND status NOT IN ('RELEASED', 'CLOSED') AND (assessment_id IS NULL OR EXISTS
                                (SELECT 1 FROM ops_patrol_assessment a WHERE a.id = pm_iteration_ticket.assessment_id
                                 AND a.calendar_missing = 0 AND a.active_key = 0)) THEN 1 ELSE 0 END) AS respondOverdue,
                   SUM(CASE WHEN resolve_due_at IS NOT NULL AND resolve_due_at &lt;= #{now}
                             AND status NOT IN ('RELEASED', 'CLOSED') AND (assessment_id IS NULL OR EXISTS
                                (SELECT 1 FROM ops_patrol_assessment a WHERE a.id = pm_iteration_ticket.assessment_id
                                 AND a.active_key = 0)) THEN 1 ELSE 0 END) AS resolveOverdue
              FROM pm_iteration_ticket
            """ + "<where>" + FILTER + "</where> GROUP BY severity</script>")
    List<SeveritySlaCount> countOpenBySeverity(@Param("now") java.time.LocalDateTime now,
                                               @Param("filter") IterationTicketFilter filter,
                                               @Param("ticketId") Long ticketId);

    /** 工单变更按写入时间和日志 ID 排序。老单未记录快照时按建单、关闭和上线时间近似还原。 */
    record TrendRow(Long id, String severity, String status, String initialSeverity,
                    java.time.LocalDateTime createdAt, java.time.LocalDateTime closedAt, java.time.LocalDateTime releasedAt,
                    String action, String grade, String delivery, java.time.LocalDateTime changedAt) { }

    @Select("""
            <script>
            SELECT t.id, t.severity, t.status, t.initial_severity, t.created_at, t.closed_at, t.released_at,
                   l.action_type AS action, l.severity_snapshot AS grade, l.status_snapshot AS delivery, l.created_at AS changed_at
              FROM (SELECT id, severity, status, initial_severity, created_at, closed_at, released_at
                      FROM pm_iteration_ticket WHERE created_at &lt;= #{until}
                        AND (closed_at IS NULL OR closed_at &gt;= #{since})
            """ + FILTER + """
                   ) t
              LEFT JOIN pm_iteration_ticket_log l ON l.ticket_id = t.id AND l.severity_snapshot IS NOT NULL
                    AND l.created_at &lt;= #{until}
             ORDER BY t.id, l.created_at, l.id
            </script>
            """)
    List<TrendRow> listForTrend(@Param("since") java.time.LocalDateTime since,
                                @Param("until") java.time.LocalDateTime until,
                                @Param("filter") IterationTicketFilter filter,
                                @Param("ticketId") Long ticketId);

    @Select("SELECT MIN(created_at) FROM pm_iteration_ticket_log WHERE action_type = 'PATROL_BASELINE'")
    java.time.LocalDateTime historyCutover();
}
