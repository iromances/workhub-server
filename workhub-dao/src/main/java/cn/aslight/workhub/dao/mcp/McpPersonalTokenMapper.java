package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpPersonalTokenEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人访问令牌（PAT）数据访问接口。
 */
@Mapper
public interface McpPersonalTokenMapper {

    @Insert("""
            INSERT INTO mcp_personal_token (
              user_id, user_name, label, token_prefix, token_hash, client_tier, expires_at
            ) VALUES (
              #{userId}, #{userName}, #{label}, #{tokenPrefix}, #{tokenHash}, #{clientTier}, #{expiresAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(McpPersonalTokenEntity entity);

    @Select("""
            SELECT id, user_id, user_name, label, token_prefix, token_hash, client_tier,
                   expires_at, revoked_at, last_used_at, created_at
            FROM mcp_personal_token
            WHERE token_hash = #{tokenHash}
            """)
    McpPersonalTokenEntity findByTokenHash(@Param("tokenHash") String tokenHash);

    @Select("""
            SELECT id, user_id, user_name, label, token_prefix, client_tier,
                   expires_at, revoked_at, last_used_at, created_at
            FROM mcp_personal_token
            WHERE id = #{id}
            """)
    McpPersonalTokenEntity findById(@Param("id") Long id);

    @Select("SELECT EXISTS (SELECT 1 FROM mcp_personal_token WHERE user_id = #{userId})")
    boolean existsByUserId(@Param("userId") Long userId);

    @Select("""
            SELECT id, user_id, user_name, label, token_prefix, client_tier,
                   expires_at, revoked_at, last_used_at, created_at
            FROM mcp_personal_token
            WHERE user_id = #{userId}
            ORDER BY id DESC
            """)
    List<McpPersonalTokenEntity> findByUserId(@Param("userId") Long userId);

    @Update("""
            UPDATE mcp_personal_token
            SET last_used_at = #{lastUsedAt}
            WHERE id = #{id}
            """)
    int touch(@Param("id") Long id, @Param("lastUsedAt") LocalDateTime lastUsedAt);

    @Update("""
            UPDATE mcp_personal_token
            SET revoked_at = #{revokedAt}
            WHERE id = #{id}
              AND user_id = #{userId}
              AND revoked_at IS NULL
            """)
    int revokeById(@Param("id") Long id, @Param("userId") Long userId, @Param("revokedAt") LocalDateTime revokedAt);
}
