package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestPointEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 挂在需求上的测试点（REQ-e28a2785）。 */
@Mapper
public interface TestPointMapper {

    String COLUMNS = """
            id, intake_id, title, description, module_name, requirement_source, scene_type, risk_level, status, case_id,
            source, origin, sort_order, created_by, created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_point WHERE intake_id = #{intakeId} ORDER BY sort_order, id")
    List<TestPointEntity> findByIntakeId(@Param("intakeId") Long intakeId);

    @Select("SELECT status, COUNT(*) AS total FROM pm_test_point WHERE intake_id = #{intakeId} GROUP BY status")
    List<StatusCount> countByStatus(@Param("intakeId") Long intakeId);

    @Select("SELECT COUNT(*) FROM pm_test_point"
            + " WHERE intake_id = #{intakeId} AND status = 'CONFIRMED' AND case_id IS NOT NULL")
    long countCovered(@Param("intakeId") Long intakeId);

    @Select("SELECT " + COLUMNS + " FROM pm_test_point WHERE id = #{id}")
    TestPointEntity findById(@Param("id") Long id);

    @Select("SELECT COALESCE(MAX(sort_order), 0) FROM pm_test_point WHERE intake_id = #{intakeId}")
    int maxSortOrder(@Param("intakeId") Long intakeId);

    @Insert("""
            INSERT INTO pm_test_point (intake_id, title, description, module_name, requirement_source, scene_type,
                risk_level, status, case_id, source, origin, sort_order, created_by)
            VALUES (#{intakeId}, #{title}, #{description}, #{moduleName}, #{requirementSource}, #{sceneType},
                #{riskLevel}, #{status}, #{caseId}, #{source}, #{origin}, #{sortOrder}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestPointEntity entity);

    @Update("UPDATE pm_test_point SET status = #{status} WHERE id = #{id} AND intake_id = #{intakeId}")
    int updateStatus(@Param("id") Long id, @Param("intakeId") Long intakeId, @Param("status") String status);

    @Update("UPDATE pm_test_point SET case_id = #{caseId} WHERE id = #{id} AND intake_id = #{intakeId}")
    int updateCaseId(@Param("id") Long id, @Param("intakeId") Long intakeId, @Param("caseId") Long caseId);
}
