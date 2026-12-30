package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 测试轮次（REQ-e28a2785）。改开关、启动、关闭都带版本号；收口只认还在「执行中」的轮次，重跑不会重复改。
 * 查工单只按数字外键和常量筛，不和工单表的字符列做等值比较（共享库排序规则不统一）。
 */
@Mapper
public interface TestRoundMapper {

    String COLUMNS = """
            id, round_no, intake_id, seq_no, title, round_type, environment_code, status, auto_execute_enabled, execute_agent_id,
            execute_status, execute_run_id, execute_summary, skill_ids_json, report_json, waiver_reason, waived_by, waived_at,
            closed_by, closed_at, created_by, created_at, updated_at, version
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE id = #{id}")
    TestRoundEntity findById(@Param("id") Long id);

    /** 某个需求的全部轮次，新的在前。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE intake_id = #{intakeId} ORDER BY seq_no DESC")
    List<TestRoundEntity> findByIntakeId(@Param("intakeId") Long intakeId);

    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE intake_id = #{intakeId} ORDER BY seq_no DESC LIMIT 1")
    TestRoundEntity findLatest(@Param("intakeId") Long intakeId);

    @Select("SELECT COALESCE(MAX(seq_no), 0) FROM pm_test_round WHERE intake_id = #{intakeId}")
    int findMaxSeqNo(@Param("intakeId") Long intakeId);

    /** 执行状态还是「执行中」的轮次：对账时找它们补收口。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE execute_status = 'RUNNING' ORDER BY id")
    List<TestRoundEntity> findExecuting();

    /** 某次员工运行对应的轮次。运行结束收口时用。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE execute_run_id = #{runId} ORDER BY id DESC LIMIT 1")
    TestRoundEntity findByExecuteRunId(@Param("runId") String runId);

    /** 按轮次编号取。运行来源引用是轮次编号，员工运行解析技能时用。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_round WHERE round_no = #{roundNo}")
    TestRoundEntity findByRoundNo(@Param("roundNo") String roundNo);

    @Insert("""
            INSERT INTO pm_test_round (round_no, intake_id, seq_no, title, round_type, environment_code, status, auto_execute_enabled, created_by)
            VALUES (#{roundNo}, #{intakeId}, #{seqNo}, #{title}, #{roundType}, #{environmentCode}, #{status}, #{autoExecuteEnabled}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestRoundEntity entity);

    @Update("UPDATE pm_test_round SET auto_execute_enabled = #{enabled}, version = version + 1"
            + " WHERE id = #{id} AND version = #{expectedVersion}")
    int updateSwitch(@Param("id") Long id, @Param("enabled") boolean enabled, @Param("expectedVersion") Long expectedVersion);

    /** 启动一次执行：记下员工、这次加选的技能和运行编号。带版本号，同一轮不能同时启动两次。 */
    @Update("""
            UPDATE pm_test_round
            SET execute_agent_id = #{agentId}, execute_run_id = #{runId}, execute_status = 'RUNNING',
                execute_summary = NULL, skill_ids_json = #{skillIdsJson}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int startExecution(@Param("id") Long id, @Param("agentId") String agentId, @Param("runId") String runId,
                       @Param("skillIdsJson") String skillIdsJson, @Param("expectedVersion") Long expectedVersion);

    /** 收口：只改还在「执行中」的，重跑不影响已收口的结果。 */
    @Update("UPDATE pm_test_round SET execute_status = #{status}, execute_summary = #{summary}, version = version + 1"
            + " WHERE id = #{id} AND execute_status = 'RUNNING'")
    int finishExecution(@Param("id") Long id, @Param("status") String status, @Param("summary") String summary);

    /** 收口后补一句汇总（回写了几条、几条没回写）。 */
    @Update("UPDATE pm_test_round SET execute_summary = #{summary} WHERE id = #{id}")
    int updateExecutionSummary(@Param("id") Long id, @Param("summary") String summary);

    /** 门禁放行理由记在最近一轮上。 */
    @Update("UPDATE pm_test_round SET waiver_reason = #{reason}, waived_by = #{operator}, waived_at = NOW(), version = version + 1"
            + " WHERE id = #{id}")
    int recordWaiver(@Param("id") Long id, @Param("reason") String reason, @Param("operator") String operator);

    @Update("""
            UPDATE pm_test_round
            SET status = 'CLOSED', closed_by = #{operator}, closed_at = NOW(), report_json = #{reportJson}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion} AND status = 'OPEN'
            """)
    int close(@Param("id") Long id, @Param("reportJson") String reportJson, @Param("operator") String operator,
              @Param("expectedVersion") Long expectedVersion);

    /** 这个需求下来源是测试缺陷、严重程度 P0 或 P1、还没关闭的工单。门禁用。 */
    @Select("""
            SELECT id, ticket_no, severity, status FROM pm_iteration_ticket
            WHERE intake_id = #{intakeId} AND source_type = 'TEST_BUG' AND severity IN ('P0', 'P1') AND status <> 'CLOSED'
            ORDER BY id
            """)
    List<TestRoundModels.TicketRef> findBlockingTickets(@Param("intakeId") Long intakeId);

    /** 这一轮提出来的全部缺陷。出报告用。 */
    @Select("SELECT id, ticket_no, severity, status FROM pm_iteration_ticket WHERE test_round_id = #{roundId} ORDER BY id")
    List<TestRoundModels.TicketRef> findTicketsOfRound(@Param("roundId") Long roundId);
}
