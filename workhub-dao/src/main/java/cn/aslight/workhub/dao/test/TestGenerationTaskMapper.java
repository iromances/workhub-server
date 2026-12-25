package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestGenerationTaskEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * AI 生成任务（REQ-e28a2785）。状态流转都带条件：同一个任务只会被执行一次、只收口一次、只确认一次。
 */
@Mapper
public interface TestGenerationTaskMapper {

    String COLUMNS = """
            id, intake_id, task_type, status, input_json, skill_ids_json, result_json, error_message, confirmed_count,
            confirmed_by, confirmed_at, created_by, created_at, updated_at, version
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_generation_task WHERE id = #{id}")
    TestGenerationTaskEntity findById(@Param("id") Long id);

    /** 某个需求某一类型最近的一次任务，页面接着上次看时用。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_generation_task WHERE intake_id = #{intakeId} AND task_type = #{taskType}"
            + " ORDER BY id DESC LIMIT 1")
    TestGenerationTaskEntity findLatest(@Param("intakeId") Long intakeId, @Param("taskType") String taskType);

    /** 还没结束的那一条；同一需求同一类型有它在就不重复发起。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_generation_task WHERE intake_id = #{intakeId} AND task_type = #{taskType}"
            + " AND status IN ('PENDING', 'RUNNING') ORDER BY id DESC LIMIT 1")
    TestGenerationTaskEntity findOpen(@Param("intakeId") Long intakeId, @Param("taskType") String taskType);

    @Insert("""
            INSERT INTO pm_test_generation_task (intake_id, task_type, status, input_json, created_by)
            VALUES (#{intakeId}, #{taskType}, #{status}, #{inputJson}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestGenerationTaskEntity entity);

    /** 开始执行：只认还在排队的。返回 0 表示已经被别人领走。 */
    @Update("UPDATE pm_test_generation_task SET status = 'RUNNING' WHERE id = #{id} AND status = 'PENDING'")
    int start(@Param("id") Long id);

    @Update("UPDATE pm_test_generation_task SET skill_ids_json = #{skillIdsJson} WHERE id = #{id}")
    int recordSkills(@Param("id") Long id, @Param("skillIdsJson") String skillIdsJson);

    @Update("UPDATE pm_test_generation_task SET status = 'SUCCESS', result_json = #{resultJson}, error_message = NULL"
            + " WHERE id = #{id} AND status = 'RUNNING'")
    int succeed(@Param("id") Long id, @Param("resultJson") String resultJson);

    @Update("UPDATE pm_test_generation_task SET status = 'FAILED', error_message = #{message}"
            + " WHERE id = #{id} AND status IN ('PENDING', 'RUNNING')")
    int fail(@Param("id") Long id, @Param("message") String message);

    /** 确认采用。只能对生成成功、还没确认过的任务做一次。 */
    @Update("""
            UPDATE pm_test_generation_task
            SET confirmed_count = #{count}, confirmed_by = #{operator}, confirmed_at = NOW(), version = version + 1
            WHERE id = #{id} AND status = 'SUCCESS' AND confirmed_count IS NULL
            """)
    int confirm(@Param("id") Long id, @Param("count") int count, @Param("operator") String operator);
}
