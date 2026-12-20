package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 每条业务线的信号配置 Mapper（REQ-8537152e）。业务线与环境联合唯一；数值为空表示取全局默认。 */
@Mapper
public interface SignalConfigMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, enabled, agent_id, direct_notify_enabled, hard_signal_types,
            new_window_hours, spike_window_minutes, spike_threshold, recurrent_quiet_days, chronic_days, chronic_stable_ratio,
            stop_minutes, batch_window_seconds, batch_size, line_slots, redispatch_minutes, shift_hours, shift_max_batches,
            backlog_threshold, fallback_minutes, remark, created_by, updated_by, created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_signal_config ORDER BY business_line_code, environment_code")
    List<SignalConfigEntity> list();

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_signal_config WHERE id = #{id}")
    SignalConfigEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_signal_config
             WHERE business_line_code = #{line} AND environment_code = #{environment}
            """)
    SignalConfigEntity find(@Param("line") String line, @Param("environment") String environment);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_signal_config WHERE enabled = 1 ORDER BY business_line_code, environment_code")
    List<SignalConfigEntity> listEnabled();

    @Insert("""
            INSERT INTO ops_patrol_signal_config(business_line_code, environment_code, enabled, agent_id, direct_notify_enabled,
                hard_signal_types, new_window_hours, spike_window_minutes, spike_threshold, recurrent_quiet_days, chronic_days,
                chronic_stable_ratio, stop_minutes, batch_window_seconds, batch_size, line_slots, redispatch_minutes, shift_hours,
                shift_max_batches, backlog_threshold, fallback_minutes, remark, created_by, updated_by, created_at, updated_at)
            VALUES (#{businessLineCode}, #{environmentCode}, #{enabled}, #{agentId}, #{directNotifyEnabled},
                #{hardSignalTypes}, #{newWindowHours}, #{spikeWindowMinutes}, #{spikeThreshold}, #{recurrentQuietDays}, #{chronicDays},
                #{chronicStableRatio}, #{stopMinutes}, #{batchWindowSeconds}, #{batchSize}, #{lineSlots}, #{redispatchMinutes}, #{shiftHours},
                #{shiftMaxBatches}, #{backlogThreshold}, #{fallbackMinutes}, #{remark}, #{createdBy}, #{updatedBy}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalConfigEntity entity);

    /** 业务线、环境与其余字段都更新。业务线与环境联合唯一，改成与另一条配置都相同时由服务层先查一遍给出提示。 */
    @Update("""
            UPDATE ops_patrol_signal_config
               SET business_line_code = #{businessLineCode}, environment_code = #{environmentCode},
                   enabled = #{enabled}, agent_id = #{agentId}, direct_notify_enabled = #{directNotifyEnabled},
                   hard_signal_types = #{hardSignalTypes}, new_window_hours = #{newWindowHours},
                   spike_window_minutes = #{spikeWindowMinutes}, spike_threshold = #{spikeThreshold},
                   recurrent_quiet_days = #{recurrentQuietDays}, chronic_days = #{chronicDays},
                   chronic_stable_ratio = #{chronicStableRatio}, stop_minutes = #{stopMinutes},
                   batch_window_seconds = #{batchWindowSeconds}, batch_size = #{batchSize}, line_slots = #{lineSlots},
                   redispatch_minutes = #{redispatchMinutes}, shift_hours = #{shiftHours}, shift_max_batches = #{shiftMaxBatches},
                   backlog_threshold = #{backlogThreshold}, fallback_minutes = #{fallbackMinutes}, remark = #{remark},
                   updated_by = #{updatedBy}, updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int update(SignalConfigEntity entity);

    @org.apache.ibatis.annotations.Delete("DELETE FROM ops_patrol_signal_config WHERE id = #{id}")
    int delete(@Param("id") Long id);

    /** 最近更新时间，页面刷新与归并任务重读配置时用。 */
    @Select("SELECT MAX(updated_at) FROM ops_patrol_signal_config")
    LocalDateTime findLastUpdatedAt();
}
