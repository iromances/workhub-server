package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestModuleEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 测试模块树（REQ-e28a2785）。业务线编码和系统名只和参数比较，不和其他表的字符列连接。
 *
 * <p>节点的 {@code path} 只含祖先、不含自己：顶层是 {@code /}，顶层节点 5 的下级是 {@code /5/}。
 * 取某个节点的全部下级用 {@code path LIKE 节点.path + 节点.id + "/%" }。</p>
 */
@Mapper
public interface TestModuleMapper {

    String COLUMNS = """
            id, business_line_code, system_name, parent_id, module_name, path, depth, sort_order, status,
            created_by, created_at, updated_at, version
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_test_module WHERE business_line_code = #{businessLineCode}"
            + " ORDER BY system_name, depth, sort_order, id")
    List<TestModuleEntity> findByBusinessLineCode(@Param("businessLineCode") String businessLineCode);

    @Select("SELECT " + COLUMNS + " FROM pm_test_module"
            + " WHERE business_line_code = #{businessLineCode} AND system_name = #{systemName}"
            + " ORDER BY depth, sort_order, id")
    List<TestModuleEntity> findByOwner(@Param("businessLineCode") String businessLineCode,
                                       @Param("systemName") String systemName);

    @Select("SELECT " + COLUMNS + " FROM pm_test_module WHERE id = #{id}")
    TestModuleEntity findById(@Param("id") Long id);

    /** 同一棵树里、同一个父节点下的同名启用节点。新建和改名前用它查重。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_module"
            + " WHERE business_line_code = #{businessLineCode} AND system_name = #{systemName}"
            + "   AND parent_id = #{parentId} AND status = 'ENABLED' AND module_name = #{moduleName}")
    List<TestModuleEntity> findEnabledSiblingsByName(@Param("businessLineCode") String businessLineCode,
                                                     @Param("systemName") String systemName,
                                                     @Param("parentId") Long parentId,
                                                     @Param("moduleName") String moduleName);

    /** 业务线下、给定系统里的同名启用模块，层级深的优先（更具体）。AI 生成确认时按用例里的模块名找归属用。 */
    @Select("""
            <script>
            SELECT
            """ + COLUMNS + """
            FROM pm_test_module
            WHERE business_line_code = #{businessLineCode} AND module_name = #{moduleName} AND status = 'ENABLED'
              AND system_name IN
              <foreach collection="systemNames" item="name" open="(" separator="," close=")">#{name}</foreach>
            ORDER BY depth DESC, id LIMIT 1
            </script>
            """)
    TestModuleEntity findEnabledByNameInSystems(@Param("businessLineCode") String businessLineCode,
                                                @Param("systemNames") List<String> systemNames,
                                                @Param("moduleName") String moduleName);

    /** {@code prefix} 是「节点.path + 节点.id + /」，查出来的是它的全部下级。 */
    @Select("SELECT " + COLUMNS + " FROM pm_test_module"
            + " WHERE business_line_code = #{businessLineCode} AND system_name = #{systemName}"
            + "   AND path LIKE CONCAT(#{prefix}, '%')"
            + " ORDER BY depth, sort_order, id")
    List<TestModuleEntity> findDescendants(@Param("businessLineCode") String businessLineCode,
                                           @Param("systemName") String systemName,
                                           @Param("prefix") String prefix);

    @Select("SELECT COUNT(*) FROM pm_test_module WHERE parent_id = #{id} AND status = 'ENABLED'")
    long countEnabledChildren(@Param("id") Long id);

    /** 某个业务线下已经建过模块的系统，供用例库左边的「系统」一列和涉及系统目录合并。 */
    @Select("SELECT DISTINCT system_name FROM pm_test_module WHERE business_line_code = #{businessLineCode} ORDER BY system_name")
    List<String> findSystemNames(@Param("businessLineCode") String businessLineCode);

    @Insert("""
            INSERT INTO pm_test_module (business_line_code, system_name, parent_id, module_name, path, depth,
                sort_order, status, created_by)
            VALUES (#{businessLineCode}, #{systemName}, #{parentId}, #{moduleName}, #{path}, #{depth},
                #{sortOrder}, #{status}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestModuleEntity entity);

    @Update("""
            UPDATE pm_test_module
            SET module_name = #{moduleName}, sort_order = #{sortOrder}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int rename(@Param("id") Long id,
               @Param("moduleName") String moduleName,
               @Param("sortOrder") Integer sortOrder,
               @Param("expectedVersion") Long expectedVersion);

    @Update("""
            UPDATE pm_test_module
            SET status = #{status}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateStatus(@Param("id") Long id,
                     @Param("status") String status,
                     @Param("expectedVersion") Long expectedVersion);

    /** 移动节点自己：改父编号、路径和层级。下级的路径和层级由 {@link #shiftDescendants} 统一改。 */
    @Update("""
            UPDATE pm_test_module
            SET parent_id = #{parentId}, path = #{path}, depth = #{depth}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int move(@Param("id") Long id,
             @Param("parentId") Long parentId,
             @Param("path") String path,
             @Param("depth") int depth,
             @Param("expectedVersion") Long expectedVersion);

    /** 把下级的路径前缀整体换掉，层级加减 {@code depthDelta}。 */
    @Update("""
            UPDATE pm_test_module
            SET path = CONCAT(#{newPrefix}, SUBSTRING(path, LENGTH(#{oldPrefix}) + 1)),
                depth = depth + #{depthDelta}
            WHERE business_line_code = #{businessLineCode} AND system_name = #{systemName}
              AND path LIKE CONCAT(#{oldPrefix}, '%')
            """)
    int shiftDescendants(@Param("businessLineCode") String businessLineCode,
                         @Param("systemName") String systemName,
                         @Param("oldPrefix") String oldPrefix,
                         @Param("newPrefix") String newPrefix,
                         @Param("depthDelta") int depthDelta);
}
