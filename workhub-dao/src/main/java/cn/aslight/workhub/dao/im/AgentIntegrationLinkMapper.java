package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.AgentIntegrationLinkEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 云端分身与其他 Agent 的关联（REQ-f28567e3 T-23a，V20261225_030000）。可维护字段以 version 做乐观锁。
 * 列名本来就是中性的 peer_*，下划线转驼峰后就是属性名，交给 MyBatis 的自动映射。
 *
 * <p>状态只在两种写法里变：解除走 revoke、revokeByAgent，启用走 reactivate，普通的 update 改不到已解除的行。
 * 已解除的行保留原来的 credential_hash：认凭据的查询只看启用中的关联，所以旧凭据认不出来，也不会撞唯一键；
 * 重新关联时才换成新凭据的摘要。
 */
@Mapper
public interface AgentIntegrationLinkMapper {

    String COLUMNS = "id, agent_id, peer_type, peer_agent_id, peer_agent_name, peer_endpoint, peer_token_encrypted, "
            + "credential_hash, peer_username, status, created_by, created_at, updated_at, version";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link WHERE id=#{id}")
    AgentIntegrationLinkEntity findById(@Param("id") Long id);

    /** 按关联凭据的摘要找关联。只查启用中的：已解除的行还留着原来的摘要，不能凭它进来。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link WHERE credential_hash=#{credentialHash} AND status='ACTIVE'")
    AgentIntegrationLinkEntity findByCredentialHash(@Param("credentialHash") String credentialHash);

    /** 云端分身与这个对方 Agent 的那一条关联，不看状态：已解除的行也要查得到（重新关联是在它上面启用）。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link "
            + "WHERE agent_id=#{agentId} AND peer_type=#{peerType} AND peer_agent_id=#{peerAgentId}")
    AgentIntegrationLinkEntity findByAgentAndPeer(@Param("agentId") String agentId, @Param("peerType") String peerType,
                                                   @Param("peerAgentId") String peerAgentId);

    /** 同上，加行锁。插入撞上唯一键之后用它重读：并发下另一个请求刚建好的那一行，事务里的普通读在旧的快照里可能还看不到。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link "
            + "WHERE agent_id=#{agentId} AND peer_type=#{peerType} AND peer_agent_id=#{peerAgentId} FOR UPDATE")
    AgentIntegrationLinkEntity lockByAgentAndPeer(@Param("agentId") String agentId, @Param("peerType") String peerType,
                                                  @Param("peerAgentId") String peerAgentId);

    /** 某个云端分身的全部关联，含已解除的。建立时间新的在前。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link WHERE agent_id=#{agentId} ORDER BY created_at DESC, id DESC")
    List<AgentIntegrationLinkEntity> listByAgent(@Param("agentId") String agentId);

    /** 全部启用中的关联，建立时间新的在前。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_link WHERE status='ACTIVE' ORDER BY created_at DESC, id DESC")
    List<AgentIntegrationLinkEntity> listActive();

    @Insert("""
            INSERT INTO pm_agent_integration_link(agent_id,peer_type,peer_agent_id,peer_agent_name,peer_endpoint,
              peer_token_encrypted,credential_hash,peer_username,status,created_by,created_at,updated_at,version)
            VALUES (#{agentId},#{peerType},#{peerAgentId},#{peerAgentName},#{peerEndpoint},#{peerTokenEncrypted},
              #{credentialHash},#{peerUsername},#{status},#{createdBy},#{createdAt},#{updatedAt},#{version})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AgentIntegrationLinkEntity entity);

    /** 保存可维护的字段（名字、地址、对方凭据的密文、背后的人），以 version 做乐观锁。只对启用中的关联生效，状态不在这里改。 */
    @Update("""
            UPDATE pm_agent_integration_link SET peer_agent_name=#{peerAgentName},peer_endpoint=#{peerEndpoint},
              peer_token_encrypted=#{peerTokenEncrypted},peer_username=#{peerUsername},version=version+1,updated_at=#{updatedAt}
            WHERE id=#{id} AND version=#{version} AND status='ACTIVE'
            """)
    int update(AgentIntegrationLinkEntity entity);

    /** 重发关联凭据：只换摘要，旧的凭据从此认不出。只对启用中的关联生效。 */
    @Update("UPDATE pm_agent_integration_link SET credential_hash=#{credentialHash},version=version+1,updated_at=#{now} "
            + "WHERE id=#{id} AND version=#{version} AND status='ACTIVE'")
    int replaceCredential(@Param("id") Long id, @Param("credentialHash") String credentialHash,
                          @Param("version") long version, @Param("now") LocalDateTime now);

    /** 解除。只对启用中的关联生效，摘要和密文原样保留。 */
    @Update("UPDATE pm_agent_integration_link SET status='REVOKED',version=version+1,updated_at=#{now} "
            + "WHERE id=#{id} AND version=#{version} AND status='ACTIVE'")
    int revoke(@Param("id") Long id, @Param("version") long version, @Param("now") LocalDateTime now);

    /** 解除一个云端分身的全部关联。只对启用中的行生效，返回解除的条数。 */
    @Update("UPDATE pm_agent_integration_link SET status='REVOKED',version=version+1,updated_at=#{now} "
            + "WHERE agent_id=#{agentId} AND status='ACTIVE'")
    int revokeByAgent(@Param("agentId") String agentId, @Param("now") LocalDateTime now);

    /**
     * 重新启用一条已解除的关联：换上新凭据的摘要、地址、对方凭据的密文、名字和背后的人，回到启用。
     * agent_id、peer_type、peer_agent_id 是这条关联的身份，不变；created_by、created_at 保留第一次建立时的。
     */
    @Update("""
            UPDATE pm_agent_integration_link SET peer_agent_name=#{peerAgentName},peer_endpoint=#{peerEndpoint},
              peer_token_encrypted=#{peerTokenEncrypted},credential_hash=#{credentialHash},peer_username=#{peerUsername},
              status='ACTIVE',version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status='REVOKED'
            """)
    int reactivate(@Param("id") Long id, @Param("peerAgentName") String peerAgentName,
                   @Param("peerEndpoint") String peerEndpoint, @Param("peerTokenEncrypted") String peerTokenEncrypted,
                   @Param("credentialHash") String credentialHash, @Param("peerUsername") String peerUsername,
                   @Param("version") long version, @Param("now") LocalDateTime now);
}
