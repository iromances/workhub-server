package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpK8sTargetEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface McpK8sTargetMapper {

    String COLUMNS = """
            id, target_key AS targetKey, cluster_id AS clusterId, name, environment_code AS environmentCode,
            namespace, workloads_json AS workloadsJson, profiles_json AS profilesJson, enabled, remark,
            created_at AS createdAt, updated_at AS updatedAt
            """;

    @Select("""
            <script>
            SELECT id, target_key AS targetKey, cluster_id AS clusterId, name, environment_code AS environmentCode,
                   namespace, workloads_json AS workloadsJson, profiles_json AS profilesJson, enabled, remark,
                   created_at AS createdAt, updated_at AS updatedAt
            FROM mcp_k8s_target
            WHERE 1 = 1
            <if test="environmentCode != null and environmentCode != ''">
              AND environment_code = #{environmentCode}
            </if>
            <if test="businessLineCode != null and businessLineCode != ''">
              AND EXISTS (
                SELECT 1 FROM mcp_k8s_target_business_line rel
                WHERE rel.target_id = mcp_k8s_target.id AND rel.business_line_code = #{businessLineCode}
              )
            </if>
            <if test="enabledOnly">
              AND enabled = 1
            </if>
            ORDER BY enabled DESC, environment_code ASC, namespace ASC, name ASC, id ASC
            </script>
            """)
    List<McpK8sTargetEntity> findAll(@Param("businessLineCode") String businessLineCode,
                                     @Param("environmentCode") String environmentCode,
                                     @Param("enabledOnly") boolean enabledOnly);

    @Select("SELECT " + COLUMNS + " FROM mcp_k8s_target WHERE id = #{id}")
    McpK8sTargetEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM mcp_k8s_target WHERE target_key = #{targetKey} LIMIT 1")
    McpK8sTargetEntity findByTargetKey(@Param("targetKey") String targetKey);

    @Select("SELECT COUNT(1) FROM mcp_k8s_target WHERE target_key = #{targetKey}")
    int countByTargetKey(@Param("targetKey") String targetKey);

    @Select("SELECT COUNT(1) FROM mcp_k8s_target WHERE cluster_id = #{clusterId}")
    int countByCluster(@Param("clusterId") Long clusterId);

    @Insert("""
            INSERT INTO mcp_k8s_target (target_key, cluster_id, name, environment_code, namespace,
                                        workloads_json, profiles_json, enabled, remark)
            VALUES (#{targetKey}, #{clusterId}, #{name}, #{environmentCode}, #{namespace},
                    #{workloadsJson}, #{profilesJson}, #{enabled}, #{remark})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insert(McpK8sTargetEntity entity);

    @Update("""
            UPDATE mcp_k8s_target
            SET target_key = #{targetKey},
                cluster_id = #{clusterId},
                name = #{name},
                environment_code = #{environmentCode},
                namespace = #{namespace},
                workloads_json = #{workloadsJson},
                profiles_json = #{profilesJson},
                enabled = #{enabled},
                remark = #{remark},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int update(McpK8sTargetEntity entity);

    @Delete("DELETE FROM mcp_k8s_target WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("""
            SELECT business_line_code
            FROM mcp_k8s_target_business_line
            WHERE target_id = #{targetId}
            ORDER BY id
            """)
    List<String> findBusinessLineCodes(@Param("targetId") Long targetId);

    @Insert("""
            INSERT INTO mcp_k8s_target_business_line (target_id, business_line_code)
            VALUES (#{targetId}, #{businessLineCode})
            """)
    int insertBusinessLineBinding(@Param("targetId") Long targetId,
                                  @Param("businessLineCode") String businessLineCode);

    @Delete("DELETE FROM mcp_k8s_target_business_line WHERE target_id = #{targetId}")
    int deleteBusinessLineBindings(@Param("targetId") Long targetId);
}
