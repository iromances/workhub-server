package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeRequestDecisionEntity;
import cn.aslight.workhub.model.intake.IntakeRequestEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeApproverEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeEntity;
import cn.aslight.workhub.model.intake.IntakeRequestRoundEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 需求单与立项审批的数据访问接口（REQ-d4ba7da5）。
 *
 * <p>三个列表范围都在这里按范围过滤：「我提的」按提出人；「待我审批」按当前轮、当前节点的审批人；「我已处理的」按同意、驳回记录。</p>
 */
@Mapper
public interface IntakeRequestMapper {

    /** 单条记录的全部列，详情与加锁读取用。 */
    String REQUEST_COLUMNS = """
            id, request_no, requirement_type, title, summary, subsidiary, business_line_code, dev_owner_user_name,
            quality_owner_user_name, expected_date, estimated_effort, etc_business, remark, applicant_user_name, status,
            round_count, intake_id, submitted_at, updated_at
            """;

    /** 列表用的列，不带简介和备注。 */
    String LIST_COLUMNS = """
            id, request_no, requirement_type, title, subsidiary, business_line_code, dev_owner_user_name,
            quality_owner_user_name, expected_date, estimated_effort, etc_business, applicant_user_name, status,
            round_count, intake_id, submitted_at, updated_at
            """;

    String ROUND_COLUMNS = """
            id, request_id, round_no, flow_id, status, current_node_seq, submitted_at, finished_at
            """;

    String NODE_COLUMNS = """
            id, round_id, seq, name, approve_mode, approver_source, status, started_at, finished_at
            """;

    String DECISION_COLUMNS = """
            id, round_id, node_id, user_name, action, opinion, created_at
            """;

    @Select("SELECT " + REQUEST_COLUMNS + " FROM pm_intake_request WHERE id = #{id}")
    IntakeRequestEntity findById(@Param("id") Long id);

    /** 同意、驳回、撤回、重新提交前先锁住这一行，同一张单的处理串行执行。没有这一行时返回空。 */
    @Select("SELECT " + REQUEST_COLUMNS + " FROM pm_intake_request WHERE id = #{id} FOR UPDATE")
    IntakeRequestEntity lockById(@Param("id") Long id);

    @Insert("""
            INSERT INTO pm_intake_request (request_no, requirement_type, title, summary, subsidiary, business_line_code,
                dev_owner_user_name, quality_owner_user_name, expected_date, estimated_effort, etc_business, remark,
                applicant_user_name, status, round_count, submitted_at)
            VALUES (#{requestNo}, #{requirementType}, #{title}, #{summary}, #{subsidiary}, #{businessLineCode},
                #{devOwnerUserName}, #{qualityOwnerUserName}, #{expectedDate}, #{estimatedEffort}, #{etcBusiness}, #{remark},
                #{applicantUserName}, #{status}, #{roundCount}, #{submittedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(IntakeRequestEntity entity);

    /** 重新提交：内容整体替换，状态、轮次号、提交时间一并写回；单号、提出人、关联需求不变。 */
    @Update("""
            UPDATE pm_intake_request
               SET title = #{title},
                   summary = #{summary},
                   subsidiary = #{subsidiary},
                   business_line_code = #{businessLineCode},
                   dev_owner_user_name = #{devOwnerUserName},
                   quality_owner_user_name = #{qualityOwnerUserName},
                   expected_date = #{expectedDate},
                   estimated_effort = #{estimatedEffort},
                   etc_business = #{etcBusiness},
                   remark = #{remark},
                   status = #{status},
                   round_count = #{roundCount},
                   submitted_at = #{submittedAt}
             WHERE id = #{id}
            """)
    int updateForResubmit(IntakeRequestEntity entity);

    /** 改状态；intakeId 传了才写，没传保持原值。 */
    @Update("""
            UPDATE pm_intake_request
               SET status = #{status},
                   intake_id = COALESCE(#{intakeId}, intake_id)
             WHERE id = #{id}
            """)
    int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("intakeId") Long intakeId);

    String MINE_FILTER = """
            <where>
              applicant_user_name = #{applicantUserName}
              <if test='status != null and status != ""'>AND status = #{status}</if>
              <if test='from != null'>AND submitted_at &gt;= #{from}</if>
              <if test='to != null'>AND submitted_at &lt; #{to}</if>
            </where>
            """;

    @Select("<script>SELECT " + LIST_COLUMNS + " FROM pm_intake_request" + MINE_FILTER
            + " ORDER BY submitted_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<IntakeRequestEntity> findMine(@Param("applicantUserName") String applicantUserName,
                                       @Param("status") String status,
                                       @Param("from") LocalDateTime from,
                                       @Param("to") LocalDateTime to,
                                       @Param("offset") int offset,
                                       @Param("limit") int limit);

    @Select("<script>SELECT COUNT(*) FROM pm_intake_request" + MINE_FILTER + "</script>")
    long countMine(@Param("applicantUserName") String applicantUserName,
                   @Param("status") String status,
                   @Param("from") LocalDateTime from,
                   @Param("to") LocalDateTime to);

    /**
     * 审批中，且当前轮的当前节点审批人里有这个账号、他在这个节点还没有处理记录。
     * 会签节点里已经同意过的人不再挂着：否则单子停在「待我审批」里，点了也只会得到「你已处理过该节点」。
     * 开头带空格，直接拼在 FROM 子查询的别名后面。
     */
    String PENDING_FILTER = " WHERE r.status = 'APPROVING'"
            + " AND EXISTS (SELECT 1 FROM pm_intake_request_round rd"
            + " JOIN pm_intake_request_node n ON n.round_id = rd.id AND n.seq = rd.current_node_seq AND n.status = 'APPROVING'"
            + " JOIN pm_intake_request_node_approver na ON na.node_id = n.id"
            + " WHERE rd.request_id = r.id AND rd.round_no = r.round_count AND rd.status = 'APPROVING'"
            + " AND na.user_name = #{userName}"
            + " AND NOT EXISTS (SELECT 1 FROM pm_intake_request_decision d"
            + " WHERE d.round_id = rd.id AND d.node_id = n.id AND d.user_name = #{userName}))";

    @Select("<script>SELECT " + LIST_COLUMNS + " FROM pm_intake_request r" + PENDING_FILTER
            + " ORDER BY r.submitted_at DESC, r.id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<IntakeRequestEntity> findPending(@Param("userName") String userName,
                                          @Param("offset") int offset,
                                          @Param("limit") int limit);

    @Select("<script>SELECT COUNT(*) FROM pm_intake_request r" + PENDING_FILTER + "</script>")
    long countPending(@Param("userName") String userName);

    /** 这个账号同意或驳回过的需求单，按这个人最近一次处理的记录倒序（处理记录只追加，主键随时间递增）。 */
    String HANDLED_FILTER = " WHERE EXISTS (SELECT 1 FROM pm_intake_request_decision d"
            + " JOIN pm_intake_request_round rd ON rd.id = d.round_id"
            + " WHERE rd.request_id = r.id AND d.user_name = #{userName} AND d.action IN ('APPROVE', 'REJECT'))";
    String HANDLED_ORDER = " ORDER BY (SELECT MAX(d.id) FROM pm_intake_request_decision d"
            + " JOIN pm_intake_request_round rd ON rd.id = d.round_id"
            + " WHERE rd.request_id = r.id AND d.user_name = #{userName} AND d.action IN ('APPROVE', 'REJECT')) DESC,"
            + " r.id DESC";

    @Select("<script>SELECT " + LIST_COLUMNS + " FROM pm_intake_request r" + HANDLED_FILTER + HANDLED_ORDER
            + " LIMIT #{limit} OFFSET #{offset}</script>")
    List<IntakeRequestEntity> findHandled(@Param("userName") String userName,
                                          @Param("offset") int offset,
                                          @Param("limit") int limit);

    @Select("<script>SELECT COUNT(*) FROM pm_intake_request r" + HANDLED_FILTER + "</script>")
    long countHandled(@Param("userName") String userName);

    // 出单号：按年月一行，先锁再加分。
    @Select("SELECT last_no FROM pm_intake_request_seq WHERE period = #{period} FOR UPDATE")
    Integer lockSeq(@Param("period") String period);

    /** 这个年月第一次出号时建行；并发的另一个事务会在唯一键上等前一个提交，所以用 IGNORE。 */
    @Insert("INSERT IGNORE INTO pm_intake_request_seq (period, last_no) VALUES (#{period}, 0)")
    int insertSeq(@Param("period") String period);

    @Update("UPDATE pm_intake_request_seq SET last_no = #{lastNo} WHERE period = #{period}")
    int updateSeq(@Param("period") String period, @Param("lastNo") int lastNo);

    @Insert("""
            INSERT INTO pm_intake_request_round (request_id, round_no, flow_id, status, current_node_seq, submitted_at)
            VALUES (#{requestId}, #{roundNo}, #{flowId}, #{status}, #{currentNodeSeq}, #{submittedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertRound(IntakeRequestRoundEntity entity);

    @Select("SELECT " + ROUND_COLUMNS + " FROM pm_intake_request_round WHERE id = #{id}")
    IntakeRequestRoundEntity findRoundById(@Param("id") Long id);

    /** 一张需求单的全部轮次，新的在前。 */
    @Select("SELECT " + ROUND_COLUMNS + " FROM pm_intake_request_round WHERE request_id = #{requestId} ORDER BY round_no DESC")
    List<IntakeRequestRoundEntity> findRounds(@Param("requestId") Long requestId);

    /**
     * 多张需求单的全部轮次（REQ-d4ba7da5 列表里取「当前节点」用），按需求单、轮次号排。
     * 列表列里没有当前节点号，只能从轮次上取；一次查完整页，不必每行再查一次。
     * 传空列表时返回空：IN () 不是合法 SQL。
     */
    @Select("""
            <script>
            SELECT
            """ + ROUND_COLUMNS + """
            FROM pm_intake_request_round
            <choose>
              <when test="requestIds != null and requestIds.size() &gt; 0">
                WHERE request_id IN
                <foreach collection="requestIds" item="requestId" open="(" separator="," close=")">#{requestId}</foreach>
              </when>
              <otherwise>
                WHERE 1 = 0
              </otherwise>
            </choose>
            ORDER BY request_id ASC, round_no ASC
            </script>
            """)
    List<IntakeRequestRoundEntity> findRoundsByRequestIds(@Param("requestIds") List<Long> requestIds);

    @Update("""
            UPDATE pm_intake_request_round
               SET status = #{status},
                   current_node_seq = #{currentNodeSeq},
                   finished_at = #{finishedAt}
             WHERE id = #{id}
            """)
    int updateRound(IntakeRequestRoundEntity entity);

    @Insert("""
            INSERT INTO pm_intake_request_node (round_id, seq, name, approve_mode, approver_source, status)
            VALUES (#{roundId}, #{seq}, #{name}, #{approveMode}, #{approverSource}, #{status})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertNode(IntakeRequestNodeEntity node);

    /** 一轮的节点快照，按顺序。 */
    @Select("SELECT " + NODE_COLUMNS + " FROM pm_intake_request_node WHERE round_id = #{roundId} ORDER BY seq ASC")
    List<IntakeRequestNodeEntity> findNodes(@Param("roundId") Long roundId);

    @Select("""
            <script>
            SELECT
            """ + NODE_COLUMNS + """
            FROM pm_intake_request_node
            WHERE round_id IN
            <foreach collection="roundIds" item="roundId" open="(" separator="," close=")">#{roundId}</foreach>
            ORDER BY round_id ASC, seq ASC
            </script>
            """)
    List<IntakeRequestNodeEntity> findNodesByRoundIds(@Param("roundIds") List<Long> roundIds);

    /** 轮到这个节点：置为审批中并记开始时间。 */
    @Update("UPDATE pm_intake_request_node SET status = #{status}, started_at = #{startedAt} WHERE id = #{id}")
    int startNode(@Param("id") Long id, @Param("status") String status, @Param("startedAt") LocalDateTime startedAt);

    /** 节点结束（通过、驳回、取消）：置状态并记结束时间。 */
    @Update("UPDATE pm_intake_request_node SET status = #{status}, finished_at = #{finishedAt} WHERE id = #{id}")
    int finishNode(@Param("id") Long id, @Param("status") String status, @Param("finishedAt") LocalDateTime finishedAt);

    /** 轮到节点时把还没轮到的节点置为已取消（撤回、驳回时）。 */
    @Update("""
            UPDATE pm_intake_request_node
               SET status = 'CANCELLED', finished_at = #{finishedAt}
             WHERE round_id = #{roundId} AND status = 'WAITING'
            """)
    int cancelWaitingNodes(@Param("roundId") Long roundId, @Param("finishedAt") LocalDateTime finishedAt);

    /** 这一轮的节点审批人快照。 */
    @Insert("""
            <script>
            INSERT INTO pm_intake_request_node_approver (node_id, user_name)
            VALUES
            <foreach collection="userNames" item="userName" separator=",">
                (#{nodeId}, #{userName})
            </foreach>
            </script>
            """)
    int insertNodeApprovers(@Param("nodeId") Long nodeId, @Param("userNames") List<String> userNames);

    @Select("""
            <script>
            SELECT id, node_id, user_name
            FROM pm_intake_request_node_approver
            WHERE node_id IN
            <foreach collection="nodeIds" item="nodeId" open="(" separator="," close=")">#{nodeId}</foreach>
            ORDER BY id ASC
            </script>
            """)
    List<IntakeRequestNodeApproverEntity> findNodeApprovers(@Param("nodeIds") List<Long> nodeIds);

    /** 处理记录只追加。 */
    @Insert("""
            INSERT INTO pm_intake_request_decision (round_id, node_id, user_name, action, opinion)
            VALUES (#{roundId}, #{nodeId}, #{userName}, #{action}, #{opinion})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertDecision(IntakeRequestDecisionEntity entity);

    @Select("""
            <script>
            SELECT
            """ + DECISION_COLUMNS + """
            FROM pm_intake_request_decision
            WHERE round_id IN
            <foreach collection="roundIds" item="roundId" open="(" separator="," close=")">#{roundId}</foreach>
            ORDER BY id ASC
            </script>
            """)
    List<IntakeRequestDecisionEntity> findDecisions(@Param("roundIds") List<Long> roundIds);

    /** 这个账号在这张需求单的任何一轮里当过审批人（详情的访问规则用）。 */
    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM pm_intake_request_round rd
                JOIN pm_intake_request_node n ON n.round_id = rd.id
                JOIN pm_intake_request_node_approver na ON na.node_id = n.id
                WHERE rd.request_id = #{requestId}
                  AND na.user_name = #{userName})
            """)
    boolean existsApprover(@Param("requestId") Long requestId, @Param("userName") String userName);

    /** 这个账号在这张需求单里同意或驳回过（详情的访问规则用）。 */
    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM pm_intake_request_decision d
                JOIN pm_intake_request_round rd ON rd.id = d.round_id
                WHERE rd.request_id = #{requestId}
                  AND d.user_name = #{userName}
                  AND d.action IN ('APPROVE', 'REJECT'))
            """)
    boolean existsHandler(@Param("requestId") Long requestId, @Param("userName") String userName);
}
