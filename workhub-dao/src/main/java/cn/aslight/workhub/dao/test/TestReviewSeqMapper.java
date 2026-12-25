package cn.aslight.workhub.dao.test;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 评审编号 TR 的按月计数（REQ-e28a2785），取号顺序和用例编号一样。 */
@Mapper
public interface TestReviewSeqMapper {

    @Insert("INSERT IGNORE INTO pm_test_review_seq (period, last_no) VALUES (#{period}, 0)")
    int insertSeq(@Param("period") String period);

    @Select("SELECT last_no FROM pm_test_review_seq WHERE period = #{period} FOR UPDATE")
    Integer lockSeq(@Param("period") String period);

    @Update("UPDATE pm_test_review_seq SET last_no = #{next} WHERE period = #{period}")
    int updateSeq(@Param("period") String period, @Param("next") int next);
}
