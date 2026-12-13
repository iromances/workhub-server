package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpOAuthAuthCodeEntity;
import cn.aslight.workhub.model.mcp.McpOAuthClientEntity;
import cn.aslight.workhub.model.mcp.McpOAuthTokenEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MCP OAuth 2.1 客户端、授权码与令牌数据访问接口。
 */
@Mapper
public interface McpOAuthMapper {

    @Select("""
            SELECT id, client_id, client_name, client_secret_hash, redirect_uris_json,
                   grant_types_json, token_endpoint_auth_method, client_tier,
                   registration_source, enabled, created_at, updated_at
            FROM mcp_oauth_client
            ORDER BY id ASC
            """)
    List<McpOAuthClientEntity> findAllClients();

    @Select("""
            SELECT id, client_id, client_name, client_secret_hash, redirect_uris_json,
                   grant_types_json, token_endpoint_auth_method, client_tier,
                   registration_source, enabled, created_at, updated_at
            FROM mcp_oauth_client
            WHERE id = #{id}
            """)
    McpOAuthClientEntity findClientById(@Param("id") Long id);

    @Select("""
            SELECT id, client_id, client_name, client_secret_hash, redirect_uris_json,
                   grant_types_json, token_endpoint_auth_method, client_tier,
                   registration_source, enabled, created_at, updated_at
            FROM mcp_oauth_client
            WHERE client_id = #{clientId}
            """)
    McpOAuthClientEntity findClientByClientId(@Param("clientId") String clientId);

    @Insert("""
            INSERT INTO mcp_oauth_client (
              client_id, client_name, client_secret_hash, redirect_uris_json,
              grant_types_json, token_endpoint_auth_method, client_tier,
              registration_source, enabled
            ) VALUES (
              #{clientId}, #{clientName}, #{clientSecretHash}, #{redirectUrisJson},
              #{grantTypesJson}, #{tokenEndpointAuthMethod}, #{clientTier},
              #{registrationSource}, #{enabled}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertClient(McpOAuthClientEntity entity);

    @Update("""
            UPDATE mcp_oauth_client
            SET client_name = #{clientName},
                client_tier = #{clientTier},
                enabled = #{enabled},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateClient(McpOAuthClientEntity entity);

    @Insert("""
            INSERT INTO mcp_oauth_auth_code (
              code_hash, client_id, user_id, user_name, redirect_uri,
              scope, code_challenge, code_challenge_method, resource, expires_at
            ) VALUES (
              #{codeHash}, #{clientId}, #{userId}, #{userName}, #{redirectUri},
              #{scope}, #{codeChallenge}, #{codeChallengeMethod}, #{resource}, #{expiresAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertAuthCode(McpOAuthAuthCodeEntity entity);

    @Select("""
            SELECT id, code_hash, client_id, user_id, user_name, redirect_uri,
                   scope, code_challenge, code_challenge_method, resource,
                   expires_at, consumed_at, created_at
            FROM mcp_oauth_auth_code
            WHERE code_hash = #{codeHash}
            """)
    McpOAuthAuthCodeEntity findAuthCodeByHash(@Param("codeHash") String codeHash);

    @Update("""
            UPDATE mcp_oauth_auth_code
            SET consumed_at = #{consumedAt}
            WHERE id = #{id}
              AND consumed_at IS NULL
            """)
    int consumeAuthCode(@Param("id") Long id, @Param("consumedAt") LocalDateTime consumedAt);

    @Insert("""
            INSERT INTO mcp_oauth_token (
              client_id, client_name, client_tier, user_id, user_name, scope,
              access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
              created_ip
            ) VALUES (
              #{clientId}, #{clientName}, #{clientTier}, #{userId}, #{userName}, #{scope},
              #{accessTokenHash}, #{refreshTokenHash}, #{accessExpiresAt}, #{refreshExpiresAt},
              #{createdIp}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertToken(McpOAuthTokenEntity entity);

    @Select("""
            SELECT id, client_id, client_name, client_tier, user_id, user_name, scope,
                   access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
                   revoked_at, last_used_at, created_ip, created_at
            FROM mcp_oauth_token
            WHERE access_token_hash = #{accessTokenHash}
            """)
    McpOAuthTokenEntity findTokenByAccessHash(@Param("accessTokenHash") String accessTokenHash);

    @Select("""
            SELECT id, client_id, client_name, client_tier, user_id, user_name, scope,
                   access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
                   revoked_at, last_used_at, created_ip, created_at
            FROM mcp_oauth_token
            WHERE refresh_token_hash = #{refreshTokenHash}
            """)
    McpOAuthTokenEntity findTokenByRefreshHash(@Param("refreshTokenHash") String refreshTokenHash);

    @Select("""
            SELECT id, client_id, client_name, client_tier, user_id, user_name, scope,
                   access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
                   revoked_at, last_used_at, created_ip, created_at
            FROM mcp_oauth_token
            WHERE id = #{id}
            """)
    McpOAuthTokenEntity findTokenById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT id, client_id, client_name, client_tier, user_id, user_name, scope,
                   access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at,
                   revoked_at, last_used_at, created_ip, created_at
            FROM mcp_oauth_token
            <where>
              <if test="userName != null and userName != ''">
                AND user_name = #{userName}
              </if>
              <if test="activeOnly">
                AND revoked_at IS NULL
                AND refresh_expires_at &gt; CURRENT_TIMESTAMP
              </if>
            </where>
            ORDER BY id DESC
            LIMIT 200
            </script>
            """)
    List<McpOAuthTokenEntity> findTokens(@Param("userName") String userName, @Param("activeOnly") boolean activeOnly);

    @Update("""
            UPDATE mcp_oauth_token
            SET last_used_at = #{lastUsedAt}
            WHERE id = #{id}
            """)
    int touchToken(@Param("id") Long id, @Param("lastUsedAt") LocalDateTime lastUsedAt);

    @Update("""
            UPDATE mcp_oauth_token
            SET revoked_at = #{revokedAt}
            WHERE id = #{id}
              AND revoked_at IS NULL
            """)
    int revokeTokenById(@Param("id") Long id, @Param("revokedAt") LocalDateTime revokedAt);

    @Update("""
            UPDATE mcp_oauth_token
            SET revoked_at = #{revokedAt}
            WHERE user_id = #{userId}
              AND revoked_at IS NULL
            """)
    int revokeAllTokensByUserId(@Param("userId") Long userId, @Param("revokedAt") LocalDateTime revokedAt);
}
