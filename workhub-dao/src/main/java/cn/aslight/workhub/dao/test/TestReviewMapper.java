package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.TestReviewModels;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 用例评审主记录（REQ-e28a2785）。 */
@Mapper
public interface TestReviewMapper {

    String COLUMNS = "id, review_no, title, status, reviewers_json, closed_by, closed_at, created_by, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM pm_test_review WHERE id = #{id}")
    TestReviewModels.Review findById(@Param("id") Long id);

    // 文本块的内容从下一行开始、第一行不带回车：单行的 COLUMNS 后面要自己补换行，否则会粘成 updated_atFROM
    @Select("""
            <script>
            SELECT
            """ + COLUMNS + "\n" + """
            FROM pm_test_review
            <where>
              <if test="keyword != null">AND title LIKE CONCAT('%', #{keyword}, '%')</if>
              <if test="status != null">AND status = #{status}</if>
            </where>
            ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<TestReviewModels.Review> findPage(@Param("keyword") String keyword, @Param("status") String status,
                                           @Param("limit") int limit, @Param("offset") long offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM pm_test_review
            <where>
              <if test="keyword != null">AND title LIKE CONCAT('%', #{keyword}, '%')</if>
              <if test="status != null">AND status = #{status}</if>
            </where>
            </script>
            """)
    long count(@Param("keyword") String keyword, @Param("status") String status);

    @Insert("INSERT INTO pm_test_review (review_no, title, status, reviewers_json, created_by)"
            + " VALUES (#{reviewNo}, #{title}, #{status}, #{reviewersJson}, #{createdBy})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestReviewModels.Review review);

    /** 只有进行中的评审能结束；返回 0 说明已经被别人结束了。 */
    @Update("UPDATE pm_test_review SET status = 'CLOSED', closed_by = #{closedBy}, closed_at = #{closedAt}"
            + " WHERE id = #{id} AND status = 'OPEN'")
    int close(@Param("id") Long id, @Param("closedBy") String closedBy, @Param("closedAt") LocalDateTime closedAt);
}
