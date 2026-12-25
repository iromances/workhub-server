package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.NameCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseFilter;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 用例库（REQ-e28a2785）。和别的表只用数字主键关联；业务线编码、系统名只和参数比较。
 */
@Mapper
public interface TestCaseMapper {

    String COLUMNS = """
            id, case_no, business_line_code, system_name, module_id, title, preconditions, steps_json, expected_result,
            data_requirements, priority, case_type, status, source, origin, owner_user_name, created_by, created_at,
            updated_by, updated_at, version
            """;

    String LIST_WHERE = """
             WHERE business_line_code = #{query.businessLineCode}
            <if test="query.systemName != null and !query.leafLevel">
                AND system_name = #{query.systemName}
            </if>
            <if test="query.leafLevel">
                <choose>
                    <when test="query.systemName != null">AND system_name = #{query.systemName} AND module_id = 0</when>
                    <otherwise>AND system_name = '' AND module_id = 0</otherwise>
                </choose>
            </if>
            <if test="query.hasModuleIds()">
                AND module_id IN
                <foreach collection="query.moduleIds" item="moduleId" open="(" separator="," close=")">#{moduleId}</foreach>
            </if>
            <if test="query.intakeId != null">
                AND EXISTS (SELECT 1 FROM pm_test_case_link l WHERE l.case_id = pm_test_case.id AND l.intake_id = #{query.intakeId})
            </if>
            <if test="query.status != null">AND status = #{query.status}</if>
            <if test="query.priority != null">AND priority = #{query.priority}</if>
            <if test="query.caseType != null">AND case_type = #{query.caseType}</if>
            <if test="query.keyword != null">AND title LIKE CONCAT('%', #{query.keyword}, '%')</if>
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_case WHERE id = #{id}")
    TestCaseEntity findById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT
            """ + COLUMNS + """
            FROM pm_test_case WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<TestCaseEntity> findByIds(@Param("ids") List<Long> ids);

    /** 已经在库里的来源编号。TestHub 桥接导入按 {@code origin} 去重用。 */
    @Select("""
            <script>
            SELECT origin FROM pm_test_case WHERE origin IN
            <foreach collection="origins" item="origin" open="(" separator="," close=")">#{origin}</foreach>
            </script>
            """)
    List<String> findOrigins(@Param("origins") List<String> origins);

    // 文本块会去掉行尾空格：SELECT 后面必须跟换行，否则会和列名粘成 SELECTid
    @Select("<script>SELECT\n" + COLUMNS + "FROM pm_test_case" + LIST_WHERE + " ORDER BY id DESC"
            + " LIMIT #{query.limit} OFFSET #{query.offset}</script>")
    List<TestCaseEntity> findPage(@Param("query") TestCaseFilter query);

    @Select("<script>SELECT COUNT(*) FROM pm_test_case\n" + LIST_WHERE + "</script>")
    long count(@Param("query") TestCaseFilter query);

    /** 需求下挂着的全部用例（新写和复用），按挂接顺序。 */
    @Select("SELECT c.id, c.case_no, c.business_line_code, c.system_name, c.module_id, c.title, c.preconditions,"
            + " c.steps_json, c.expected_result, c.data_requirements, c.priority, c.case_type, c.status, c.source,"
            + " c.origin, c.owner_user_name, c.created_by, c.created_at, c.updated_by, c.updated_at, c.version"
            + " FROM pm_test_case c JOIN pm_test_case_link l ON l.case_id = c.id"
            + " WHERE l.intake_id = #{intakeId} ORDER BY l.id")
    List<TestCaseEntity> findByIntakeId(@Param("intakeId") Long intakeId);

    /** 直接挂在这些模块下的在用用例数（不含下级，不含已废弃）。 */
    @Select("""
            <script>
            SELECT module_id AS id, COUNT(*) AS total
            FROM pm_test_case
            WHERE status &lt;&gt; 'DEPRECATED' AND module_id IN
            <foreach collection="moduleIds" item="moduleId" open="(" separator="," close=")">#{moduleId}</foreach>
            GROUP BY module_id
            </script>
            """)
    List<IdCount> countActiveByModuleIds(@Param("moduleIds") List<Long> moduleIds);

    /** 直接挂在这些模块下的回归集用例数（P0、P1，不含已废弃）。 */
    @Select("""
            <script>
            SELECT module_id AS id, COUNT(*) AS total
            FROM pm_test_case
            WHERE status &lt;&gt; 'DEPRECATED' AND priority IN ('P0', 'P1') AND module_id IN
            <foreach collection="moduleIds" item="moduleId" open="(" separator="," close=")">#{moduleId}</foreach>
            GROUP BY module_id
            </script>
            """)
    List<IdCount> countRegressionByModuleIds(@Param("moduleIds") List<Long> moduleIds);

    @Select("""
            SELECT COUNT(*) FROM pm_test_case
            WHERE business_line_code = #{businessLineCode} AND system_name = #{systemName} AND module_id = 0
              AND status <> 'DEPRECATED'
            """)
    long countActiveAtSystemLevel(@Param("businessLineCode") String businessLineCode,
                                  @Param("systemName") String systemName);

    @Select("SELECT DISTINCT system_name FROM pm_test_case WHERE business_line_code = #{businessLineCode}"
            + " AND system_name <> '' ORDER BY system_name")
    List<String> findSystemNames(@Param("businessLineCode") String businessLineCode);

    /** 直接挂在业务线级和系统级的在用用例数，按系统名分组；系统名为空串的是业务线级。 */
    @Select("SELECT system_name AS name, COUNT(*) AS total FROM pm_test_case"
            + " WHERE business_line_code = #{businessLineCode} AND module_id = 0 AND status <> 'DEPRECATED'"
            + " GROUP BY system_name")
    List<NameCount> countActiveAtLeafLevel(@Param("businessLineCode") String businessLineCode);

    @Insert("""
            INSERT INTO pm_test_case (case_no, business_line_code, system_name, module_id, title, preconditions,
                steps_json, expected_result, data_requirements, priority, case_type, status, source, origin,
                owner_user_name, created_by)
            VALUES (#{caseNo}, #{businessLineCode}, #{systemName}, #{moduleId}, #{title}, #{preconditions},
                #{stepsJson}, #{expectedResult}, #{dataRequirements}, #{priority}, #{caseType}, #{status}, #{source},
                #{origin}, #{ownerUserName}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestCaseEntity entity);

    @Update("""
            UPDATE pm_test_case
            SET business_line_code = #{businessLineCode}, system_name = #{systemName}, module_id = #{moduleId},
                title = #{title}, preconditions = #{preconditions}, steps_json = #{stepsJson},
                expected_result = #{expectedResult}, data_requirements = #{dataRequirements}, priority = #{priority},
                case_type = #{caseType}, status = #{status}, owner_user_name = #{ownerUserName},
                updated_by = #{updatedBy}, version = version + 1
            WHERE id = #{id} AND version = #{version}
            """)
    int update(TestCaseEntity entity);

    @Update("UPDATE pm_test_case SET status = #{status}, updated_by = #{operator}, version = version + 1"
            + " WHERE id = #{id} AND version = #{expectedVersion}")
    int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("operator") String operator,
                     @Param("expectedVersion") Long expectedVersion);

    /** 评审结束时批量流转用例状态，跳过版本检查（评审本身就锁定了这批用例）。 */
    @Update("""
            <script>
            UPDATE pm_test_case SET status = #{status}, updated_by = #{operator}, version = version + 1
            WHERE status &lt;&gt; #{status} AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int updateStatusBatch(@Param("ids") List<Long> ids, @Param("status") String status, @Param("operator") String operator);
}
