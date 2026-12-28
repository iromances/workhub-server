package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpK8sClusterEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Delete;

import java.util.List;

@Mapper
public interface McpK8sClusterMapper {

    String COLUMNS = """
            id, name, api_base_url AS apiBaseUrl, ca_cert_pem AS caCertPem,
            token_encrypted AS tokenEncrypted, enabled, remark,
            created_at AS createdAt, updated_at AS updatedAt
            """;

    @Select("""
            <script>
            SELECT id, name, api_base_url AS apiBaseUrl, ca_cert_pem AS caCertPem,
                   token_encrypted AS tokenEncrypted, enabled, remark,
                   created_at AS createdAt, updated_at AS updatedAt
            FROM mcp_k8s_cluster
            WHERE 1 = 1
            <if test="enabledOnly">
              AND enabled = 1
            </if>
            ORDER BY enabled DESC, name ASC, id ASC
            </script>
            """)
    List<McpK8sClusterEntity> findAll(@Param("enabledOnly") boolean enabledOnly);

    @Select("SELECT " + COLUMNS + " FROM mcp_k8s_cluster WHERE id = #{id}")
    McpK8sClusterEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM mcp_k8s_cluster WHERE name = #{name} LIMIT 1")
    McpK8sClusterEntity findByName(@Param("name") String name);

    @Insert("""
            INSERT INTO mcp_k8s_cluster (name, api_base_url, ca_cert_pem, token_encrypted, enabled, remark)
            VALUES (#{name}, #{apiBaseUrl}, #{caCertPem}, #{tokenEncrypted}, #{enabled}, #{remark})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insert(McpK8sClusterEntity entity);

    @Update("""
            UPDATE mcp_k8s_cluster
            SET name = #{name},
                api_base_url = #{apiBaseUrl},
                ca_cert_pem = #{caCertPem},
                token_encrypted = #{tokenEncrypted},
                enabled = #{enabled},
                remark = #{remark},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int update(McpK8sClusterEntity entity);

    @Delete("DELETE FROM mcp_k8s_cluster WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(1) FROM mcp_k8s_target WHERE cluster_id = #{clusterId}")
    int countTargets(@Param("clusterId") Long clusterId);
}
