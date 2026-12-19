package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 归并特例 Mapper（REQ-8537152e）。规则变更写审计（由服务层完成）。 */
@Mapper
public interface SignalMergeRuleMapper {
    String COLUMNS = """
            id, match_type, match_value, extra_replacements, fixed_template, enabled, origin, remark, created_by, created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + " FROM ops_signal_merge_rule ORDER BY enabled DESC, id")
    List<SignalMergeRuleEntity> list();

    @Select("SELECT " + COLUMNS + " FROM ops_signal_merge_rule WHERE enabled = 1 ORDER BY id")
    List<SignalMergeRuleEntity> listEnabled();

    @Select("SELECT " + COLUMNS + " FROM ops_signal_merge_rule WHERE id = #{id}")
    SignalMergeRuleEntity findById(@Param("id") Long id);

    @Insert("""
            INSERT INTO ops_signal_merge_rule(match_type, match_value, extra_replacements, fixed_template, enabled, origin,
                                              remark, created_by, created_at, updated_at)
            VALUES (#{matchType}, #{matchValue}, #{extraReplacements}, #{fixedTemplate}, #{enabled}, #{origin},
                    #{remark}, #{createdBy}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalMergeRuleEntity entity);

    @Update("""
            UPDATE ops_signal_merge_rule
               SET match_type = #{matchType}, match_value = #{matchValue}, extra_replacements = #{extraReplacements},
                   fixed_template = #{fixedTemplate}, enabled = #{enabled}, remark = #{remark}, updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int update(SignalMergeRuleEntity entity);

    @Delete("DELETE FROM ops_signal_merge_rule WHERE id = #{id}")
    int delete(@Param("id") Long id);
}
