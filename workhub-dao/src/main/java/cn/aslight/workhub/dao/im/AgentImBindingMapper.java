package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.AgentImBindingEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 数字员工与接入平台上 Agent 的绑定（REQ-f28567e3）。可维护字段以 version 做乐观锁；
 * 心跳和轮询是运行字段，不带版本，不和页面上的修改互相挤掉。
 *
 * <p>列名是中性的 platform_*（V20261224_235900 改名）。实体属性还沿用 getImXxx/setImXxx 的名字，内部重命名单独一批做；
 * 与属性名对不上的列在查询里显式起别名，交给 MyBatis 的自动映射。
 */
@Mapper
public interface AgentImBindingMapper {

    String COLUMNS = "id, agent_id, platform_agent_id AS imAgentId, platform_agent_name AS imAgentName, "
            + "platform_gateway AS imGateway, platform_token_encrypted AS imTokenEncrypted, run_mode, status, "
            + "platform_online AS imOnline, last_heartbeat_at, next_poll_at, created_by, created_at, updated_at, version";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding WHERE id=#{id}")
    AgentImBindingEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding WHERE id=#{id} FOR UPDATE")
    AgentImBindingEntity lockById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding WHERE agent_id=#{agentId}")
    AgentImBindingEntity findByAgentId(@Param("agentId") String agentId);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding WHERE platform_agent_id=#{imAgentId}")
    AgentImBindingEntity findByImAgentId(@Param("imAgentId") String imAgentId);

    /** 全部绑定，新的在前（Agent 接入管理页的列表）。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding ORDER BY created_at DESC, id DESC")
    List<AgentImBindingEntity> findAll();

    /** 连接器每一轮要处理的绑定：启用且由服务器运行。心跳和轮询的节流由调用方按 lastHeartbeatAt、nextPollAt 判断。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_binding WHERE status='ACTIVE' AND run_mode='SERVER' ORDER BY id")
    List<AgentImBindingEntity> listConnectorBindings();

    @Insert("""
            INSERT INTO pm_agent_integration_binding(agent_id,platform_agent_id,platform_agent_name,platform_gateway,
              platform_token_encrypted,run_mode,status,platform_online,last_heartbeat_at,next_poll_at,created_by,created_at,
              updated_at,version)
            VALUES (#{agentId},#{imAgentId},#{imAgentName},#{imGateway},#{imTokenEncrypted},#{runMode},#{status},
              #{imOnline},#{lastHeartbeatAt},#{nextPollAt},#{createdBy},#{createdAt},#{updatedAt},#{version})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AgentImBindingEntity entity);

    /** 保存可维护的字段（显示名、网关、密钥密文、运行方式、状态），以 version 做乐观锁；心跳和轮询字段不动。 */
    @Update("""
            UPDATE pm_agent_integration_binding SET platform_agent_name=#{imAgentName},platform_gateway=#{imGateway},
              platform_token_encrypted=#{imTokenEncrypted},run_mode=#{runMode},status=#{status},version=version+1,
              updated_at=#{updatedAt}
            WHERE id=#{id} AND version=#{version}
            """)
    int update(AgentImBindingEntity entity);

    /** 心跳成功：记为在线并写下最近心跳时间。只对仍启用的绑定生效，不动 updated_at。 */
    @Update("UPDATE pm_agent_integration_binding SET platform_online=1,last_heartbeat_at=#{heartbeatAt} "
            + "WHERE id=#{id} AND status='ACTIVE'")
    int markOnline(@Param("id") Long id, @Param("heartbeatAt") LocalDateTime heartbeatAt);

    @Update("UPDATE pm_agent_integration_binding SET platform_online=0 WHERE id=#{id} AND platform_online=1")
    int markOffline(@Param("id") Long id);

    /** 轮询节流：下一次可以拉任务的时间。 */
    @Update("UPDATE pm_agent_integration_binding SET next_poll_at=#{nextPollAt} WHERE id=#{id}")
    int scheduleNextPoll(@Param("id") Long id, @Param("nextPollAt") LocalDateTime nextPollAt);

    /** 密钥失效（平台返回 401 或 403）：只在绑定仍启用时生效一次，同时置为离线，连接器不再为它发心跳和轮询。 */
    @Update("UPDATE pm_agent_integration_binding SET status='TOKEN_INVALID',platform_online=0,version=version+1,updated_at=#{now} "
            + "WHERE id=#{id} AND status='ACTIVE'")
    int markTokenInvalid(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 删除同步：停心跳和轮询。已是 REMOVED 的绑定不重复生效。 */
    @Update("UPDATE pm_agent_integration_binding SET status='REMOVED',platform_online=0,version=version+1,updated_at=#{now} "
            + "WHERE id=#{id} AND status<>'REMOVED'")
    int markRemoved(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 重新启用一条已有的绑定（T-05）：密钥失效后换新密钥，或删除同步之后重新接入。换平台 Agent 编号、显示名、网关、密钥和运行方式，
     * 回到启用并清掉心跳与轮询状态，连接器下一轮就为它发心跳。platform_agent_id 仍受唯一索引约束：这个编号还被别的绑定行占着时插入失败。
     */
    @Update("""
            UPDATE pm_agent_integration_binding SET platform_agent_id=#{imAgentId},platform_agent_name=#{imAgentName},
              platform_gateway=#{imGateway},platform_token_encrypted=#{imTokenEncrypted},run_mode=#{runMode},status='ACTIVE',
              platform_online=0,last_heartbeat_at=NULL,next_poll_at=NULL,version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version}
            """)
    int reactivate(@Param("id") Long id, @Param("imAgentId") String imAgentId, @Param("imAgentName") String imAgentName,
                   @Param("imGateway") String imGateway, @Param("imTokenEncrypted") String imTokenEncrypted,
                   @Param("runMode") String runMode, @Param("version") long version, @Param("now") LocalDateTime now);

    /**
     * 更新接入密钥（T-21）：换网关和密钥密文，密钥失效的绑定回到启用。只在绑定仍存在、且没有随删除同步作废时生效；
     * 传入与现有相同的值也照常成功（幂等）。不换平台 Agent 编号、显示名和运行方式。
     */
    @Update("""
            UPDATE pm_agent_integration_binding SET platform_gateway=#{imGateway},platform_token_encrypted=#{imTokenEncrypted},
              status=CASE WHEN status='TOKEN_INVALID' THEN 'ACTIVE' ELSE status END,
              version=version+1,updated_at=#{now}
            WHERE id=#{id} AND status<>'REMOVED'
            """)
    int updateAccess(@Param("id") Long id, @Param("imGateway") String imGateway, @Param("imTokenEncrypted") String imTokenEncrypted,
                     @Param("now") LocalDateTime now);

    /**
     * 在线状态按时间收口：最近一次心跳早于 before 的启用中的绑定记为离线。连接器停掉或平台调不通时不会再有心跳来改它，
     * 靠这一条让库里的标记不会一直停在上次的结果。
     */
    @Update("UPDATE pm_agent_integration_binding SET platform_online=0 "
            + "WHERE status='ACTIVE' AND platform_online=1 AND (last_heartbeat_at IS NULL OR last_heartbeat_at<#{before})")
    int markOfflineBefore(@Param("before") LocalDateTime before);
}
