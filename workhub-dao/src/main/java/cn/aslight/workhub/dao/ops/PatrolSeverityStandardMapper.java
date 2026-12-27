package cn.aslight.workhub.dao.ops;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PatrolSeverityStandardMapper {
    record Version(int revision, String contentJson) {}

    @Select("SELECT revision, content_json FROM ops_patrol_severity_standard ORDER BY revision DESC LIMIT 1")
    Version latest();

    @Insert("""
            INSERT INTO ops_patrol_severity_standard (revision, content_json, created_by, created_at)
            VALUES (#{revision}, #{contentJson}, #{operator}, CURRENT_TIMESTAMP(3))
            """)
    int append(@Param("revision") int revision, @Param("contentJson") String contentJson,
               @Param("operator") String operator);
}
