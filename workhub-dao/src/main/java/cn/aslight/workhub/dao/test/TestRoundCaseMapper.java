package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 测试轮次里的用例与结果（REQ-e28a2785）。人工记结果带版本号；员工回写和收口只认还没出结果的行，
 * 所以同一条用例在一轮里只会被回写一次。
 */
@Mapper
public interface TestRoundCaseMapper {

    String COLUMNS = """
            id, round_id, case_id, intake_id, assignee_user_name, result, result_source, ai_reason, agent_run_id, ticket_id, remark,
            tested_by, tested_at, created_by, created_at, updated_at, version
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_round_case WHERE id = #{id}")
    TestRoundCaseEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_test_round_case WHERE round_id = #{roundId} ORDER BY id")
    List<TestRoundCaseEntity> findByRoundId(@Param("roundId") Long roundId);

    @Select("SELECT " + COLUMNS + " FROM pm_test_round_case WHERE round_id = #{roundId} AND case_id = #{caseId}")
    TestRoundCaseEntity find(@Param("roundId") Long roundId, @Param("caseId") Long caseId);

    /** 每种结果的条数（列别名 {@code status}、{@code total}）。 */
    @Select("SELECT result AS status, COUNT(*) AS total FROM pm_test_round_case WHERE round_id = #{roundId} GROUP BY result")
    List<StatusCount> countByResult(@Param("roundId") Long roundId);

    @Select("SELECT COUNT(*) FROM pm_test_round_case WHERE round_id = #{roundId}")
    int countByRoundId(@Param("roundId") Long roundId);

    /** 这个需求第 {@code seqNo} 轮里结果不是通过的用例编号。回归轮带入上一轮用。 */
    @Select("""
            SELECT c.case_id FROM pm_test_round_case c
            JOIN pm_test_round r ON r.id = c.round_id
            WHERE r.intake_id = #{intakeId} AND r.seq_no = #{seqNo} AND c.result <> 'PASS'
            ORDER BY c.id
            """)
    List<Long> findCaseIdsNotPassed(@Param("intakeId") Long intakeId, @Param("seqNo") int seqNo);

    @Insert("INSERT INTO pm_test_round_case (round_id, case_id, intake_id, result, created_by)"
            + " VALUES (#{roundId}, #{caseId}, #{intakeId}, 'PENDING', #{createdBy})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestRoundCaseEntity entity);

    @Update("UPDATE pm_test_round_case SET assignee_user_name = #{assignee}, version = version + 1"
            + " WHERE id = #{id} AND version = #{expectedVersion}")
    int updateAssignee(@Param("id") Long id, @Param("assignee") String assignee, @Param("expectedVersion") Long expectedVersion);

    /** 人工记结果。来源变成人工；员工回写时给的理由不动。 */
    @Update("""
            UPDATE pm_test_round_case
            SET result = #{result}, result_source = 'HUMAN', remark = #{remark}, tested_by = #{operator}, tested_at = NOW(),
                version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateResult(@Param("id") Long id, @Param("result") String result, @Param("remark") String remark,
                     @Param("operator") String operator, @Param("expectedVersion") Long expectedVersion);

    /** 数字员工回写：只认还没出结果的，一条用例本轮只能回写一次。返回 0 表示已经被回写过。 */
    @Update("""
            UPDATE pm_test_round_case
            SET result = #{result}, result_source = 'AGENT', ai_reason = #{reason}, agent_run_id = #{runId},
                tested_by = #{operator}, tested_at = NOW(), version = version + 1
            WHERE id = #{id} AND result = 'PENDING'
            """)
    int reportByAgent(@Param("id") Long id, @Param("result") String result, @Param("reason") String reason,
                      @Param("runId") String runId, @Param("operator") String operator);

    /** 收口：运行结束了还没回写的用例标成执行出错，记下是哪次运行没回写。返回改了几条。 */
    @Update("""
            UPDATE pm_test_round_case
            SET result = 'ERROR', result_source = 'AGENT', ai_reason = #{reason}, agent_run_id = #{runId},
                tested_at = NOW(), version = version + 1
            WHERE round_id = #{roundId} AND result = 'PENDING'
            """)
    int markUnreportedError(@Param("roundId") Long roundId, @Param("runId") String runId, @Param("reason") String reason);

    /** 一条轮次用例只能提一张缺陷。返回 0 表示已经提过。 */
    @Update("UPDATE pm_test_round_case SET ticket_id = #{ticketId}, version = version + 1"
            + " WHERE id = #{id} AND ticket_id IS NULL")
    int setTicket(@Param("id") Long id, @Param("ticketId") Long ticketId);
}
