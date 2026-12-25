package cn.aslight.workhub.dao.test;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 轮次编号按月计数（REQ-e28a2785），照抄用例编号的做法：先 {@link #insertSeq}，再 {@link #lockSeq} 锁行，最后 {@link #updateSeq}。
 */
@Mapper
public interface TestRoundSeqMapper {

    @Insert("INSERT IGNORE INTO pm_test_round_seq (period, last_no) VALUES (#{period}, 0)")
    int insertSeq(@Param("period") String period);

    @Select("SELECT last_no FROM pm_test_round_seq WHERE period = #{period} FOR UPDATE")
    Integer lockSeq(@Param("period") String period);

    @Update("UPDATE pm_test_round_seq SET last_no = #{next} WHERE period = #{period}")
    int updateSeq(@Param("period") String period, @Param("next") int next);
}
