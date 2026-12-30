package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestCaseLinkRow;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 用例挂需求（REQ-e28a2785）。一条用例可以挂多个需求，同一个需求只挂一次。
 */
@Mapper
public interface TestCaseLinkMapper {

    String COLUMNS = "id, case_id, intake_id, link_type, created_by, created_at";

    @Select("SELECT " + COLUMNS + " FROM pm_test_case_link WHERE case_id = #{caseId} ORDER BY id")
    List<TestCaseLinkRow> findByCaseId(@Param("caseId") Long caseId);

    @Select("SELECT " + COLUMNS + " FROM pm_test_case_link WHERE intake_id = #{intakeId} ORDER BY id")
    List<TestCaseLinkRow> findByIntakeId(@Param("intakeId") Long intakeId);

    @Select("SELECT " + COLUMNS + " FROM pm_test_case_link WHERE case_id = #{caseId} AND intake_id = #{intakeId}")
    TestCaseLinkRow find(@Param("caseId") Long caseId, @Param("intakeId") Long intakeId);

    /** 这些用例里已经挂了这个需求的，批量挂接时用来跳过重复的。 */
    @Select("""
            <script>
            SELECT case_id FROM pm_test_case_link WHERE intake_id = #{intakeId} AND case_id IN
            <foreach collection="caseIds" item="caseId" open="(" separator="," close=")">#{caseId}</foreach>
            </script>
            """)
    List<Long> findLinkedCaseIds(@Param("intakeId") Long intakeId, @Param("caseIds") List<Long> caseIds);

    @Insert("INSERT INTO pm_test_case_link (case_id, intake_id, link_type, created_by)"
            + " VALUES (#{caseId}, #{intakeId}, #{linkType}, #{createdBy})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestCaseLinkRow row);

    @Delete("DELETE FROM pm_test_case_link WHERE case_id = #{caseId} AND intake_id = #{intakeId}")
    int delete(@Param("caseId") Long caseId, @Param("intakeId") Long intakeId);

    @Update("UPDATE pm_test_case_link SET link_type = #{linkType} WHERE case_id = #{caseId} AND intake_id = #{intakeId}")
    int updateLinkType(@Param("caseId") Long caseId, @Param("intakeId") Long intakeId,
                       @Param("linkType") String linkType);
}
