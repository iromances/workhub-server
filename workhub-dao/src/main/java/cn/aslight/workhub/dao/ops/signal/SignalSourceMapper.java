package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalSourceEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 信号源登记 Mapper（REQ-8537152e）。 */
@Mapper
public interface SignalSourceMapper {
    String COLUMNS = """
            source_code, source_name, signal_type, collect_mode, default_interval_seconds, enabled, description, created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + " FROM ops_signal_source ORDER BY enabled DESC, source_code")
    List<SignalSourceEntity> list();

    @Select("SELECT " + COLUMNS + " FROM ops_signal_source WHERE enabled = 1 ORDER BY source_code")
    List<SignalSourceEntity> listEnabled();

    @Select("SELECT " + COLUMNS + " FROM ops_signal_source WHERE source_code = #{code}")
    SignalSourceEntity find(@Param("code") String code);

    @Insert("""
            INSERT INTO ops_signal_source(source_code, source_name, signal_type, collect_mode, default_interval_seconds,
                                          enabled, description, created_at, updated_at)
            VALUES (#{sourceCode}, #{sourceName}, #{signalType}, #{collectMode}, #{defaultIntervalSeconds},
                    #{enabled}, #{description}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = false)
    int insert(SignalSourceEntity entity);

    @Update("""
            UPDATE ops_signal_source
               SET source_name = #{sourceName}, signal_type = #{signalType}, collect_mode = #{collectMode},
                   default_interval_seconds = #{defaultIntervalSeconds}, enabled = #{enabled}, description = #{description},
                   updated_at = #{updatedAt}
             WHERE source_code = #{sourceCode}
            """)
    int update(SignalSourceEntity entity);

    @Delete("DELETE FROM ops_signal_source WHERE source_code = #{code}")
    int delete(@Param("code") String code);
}
