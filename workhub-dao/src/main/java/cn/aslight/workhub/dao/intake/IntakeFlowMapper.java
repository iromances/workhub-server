package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeApproverEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeEntity;
import cn.aslight.workhub.model.intake.IntakeStageHandlerEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 立项审批流程与阶段处理人配置的数据访问接口（REQ-d4ba7da5）。
 *
 * <p>流程按需求类型分版本保存，每种类型至多一个启用版本；每次保存都是插入一个新版本，旧版本只停用不删除。</p>
 */
@Mapper
public interface IntakeFlowMapper {

    String FLOW_COLUMNS = """
            id, requirement_type, version, enabled, updated_by, updated_at
            """;

    String NODE_COLUMNS = """
            id, flow_id, seq, name, approve_mode, approver_source
            """;

    @Select("SELECT " + FLOW_COLUMNS + " FROM pm_intake_flow WHERE requirement_type = #{requirementType} AND enabled = 1 ORDER BY version DESC LIMIT 1")
    IntakeFlowEntity findEnabled(@Param("requirementType") String requirementType);

    @Select("SELECT " + FLOW_COLUMNS + " FROM pm_intake_flow WHERE id = #{id}")
    IntakeFlowEntity findById(@Param("id") Long id);

    /** 该类型最新的一个版本，不管是否启用（配置页用它区分「已停用」和「从未配置」）。 */
    @Select("SELECT " + FLOW_COLUMNS + " FROM pm_intake_flow WHERE requirement_type = #{requirementType} ORDER BY version DESC LIMIT 1")
    IntakeFlowEntity findLatest(@Param("requirementType") String requirementType);

    /** 该类型已有的最大版本号，没有时是 0。 */
    @Select("SELECT COALESCE(MAX(version), 0) FROM pm_intake_flow WHERE requirement_type = #{requirementType}")
    int findMaxVersion(@Param("requirementType") String requirementType);

    @Insert("""
            INSERT INTO pm_intake_flow (requirement_type, version, enabled, updated_by)
            VALUES (#{requirementType}, #{version}, #{enabled}, #{updatedBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(IntakeFlowEntity entity);

    /** 停用该类型的启用版本（保存新版本、或管理员手动停用时用）。 */
    @Update("UPDATE pm_intake_flow SET enabled = 0 WHERE requirement_type = #{requirementType} AND enabled = 1")
    int disableEnabled(@Param("requirementType") String requirementType);

    @Insert("""
            INSERT INTO pm_intake_flow_node (flow_id, seq, name, approve_mode, approver_source)
            VALUES (#{flowId}, #{seq}, #{name}, #{approveMode}, #{approverSource})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertNode(IntakeFlowNodeEntity node);

    /** 某个版本的节点，按顺序。 */
    @Select("SELECT " + NODE_COLUMNS + " FROM pm_intake_flow_node WHERE flow_id = #{flowId} ORDER BY seq ASC")
    List<IntakeFlowNodeEntity> findNodes(@Param("flowId") Long flowId);

    @Select("""
            <script>
            SELECT
            """ + NODE_COLUMNS + """
            FROM pm_intake_flow_node
            WHERE flow_id IN
            <foreach collection="flowIds" item="flowId" open="(" separator="," close=")">#{flowId}</foreach>
            ORDER BY flow_id ASC, seq ASC
            </script>
            """)
    List<IntakeFlowNodeEntity> findNodesByFlowIds(@Param("flowIds") List<Long> flowIds);

    /** 一个节点的固定审批人；审批人取「这张单的开发负责人」的节点没有行。 */
    @Insert("""
            <script>
            INSERT INTO pm_intake_flow_node_approver (node_id, user_name)
            VALUES
            <foreach collection="userNames" item="userName" separator=",">
                (#{nodeId}, #{userName})
            </foreach>
            </script>
            """)
    int insertNodeApprovers(@Param("nodeId") Long nodeId, @Param("userNames") List<String> userNames);

    @Select("""
            <script>
            SELECT id, node_id, user_name
            FROM pm_intake_flow_node_approver
            WHERE node_id IN
            <foreach collection="nodeIds" item="nodeId" open="(" separator="," close=")">#{nodeId}</foreach>
            ORDER BY id ASC
            </script>
            """)
    List<IntakeFlowNodeApproverEntity> findNodeApprovers(@Param("nodeIds") List<Long> nodeIds);

    @Select("""
            SELECT id, requirement_type, action_code, handler_role, updated_by, updated_at
            FROM pm_intake_stage_handler
            WHERE requirement_type = #{requirementType}
            ORDER BY id ASC
            """)
    List<IntakeStageHandlerEntity> findStageHandlers(@Param("requirementType") String requirementType);

    @Insert("""
            INSERT INTO pm_intake_stage_handler (requirement_type, action_code, handler_role, updated_by)
            VALUES (#{requirementType}, #{actionCode}, #{handlerRole}, #{updatedBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertStageHandler(IntakeStageHandlerEntity entity);

    /** 保存阶段处理人前先清掉该类型的旧行；与随后的批量插入在同一个事务里。 */
    @Delete("DELETE FROM pm_intake_stage_handler WHERE requirement_type = #{requirementType}")
    int deleteStageHandlers(@Param("requirementType") String requirementType);
}
