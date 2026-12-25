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

/** 评审里每人对每条用例的结论（REQ-e28a2785）。 */
@Mapper
public interface TestReviewItemMapper {

    @Select("SELECT id, review_id, case_id, reviewer_user_name, conclusion, comment, reviewed_at"
            + " FROM pm_test_review_item WHERE review_id = #{reviewId} ORDER BY case_id, id")
    List<TestReviewModels.Item> findByReviewId(@Param("reviewId") Long reviewId);

    @Select("SELECT id, review_id, case_id, reviewer_user_name, conclusion, comment, reviewed_at"
            + " FROM pm_test_review_item WHERE review_id = #{reviewId} AND case_id = #{caseId} AND reviewer_user_name = #{reviewer}")
    TestReviewModels.Item find(@Param("reviewId") Long reviewId, @Param("caseId") Long caseId,
                               @Param("reviewer") String reviewer);

    @Insert("INSERT INTO pm_test_review_item (review_id, case_id, reviewer_user_name, conclusion)"
            + " VALUES (#{reviewId}, #{caseId}, #{reviewerUserName}, 'PENDING')")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestReviewModels.Item item);

    @Update("UPDATE pm_test_review_item SET conclusion = #{conclusion}, comment = #{comment}, reviewed_at = #{reviewedAt}"
            + " WHERE id = #{id}")
    int conclude(@Param("id") Long id, @Param("conclusion") String conclusion, @Param("comment") String comment,
                 @Param("reviewedAt") LocalDateTime reviewedAt);

    /** 每场评审的用例数（同一用例多人评只算一条）。 */
    @Select("""
            <script>
            SELECT review_id AS id, COUNT(DISTINCT case_id) AS total FROM pm_test_review_item WHERE review_id IN
            <foreach collection="reviewIds" item="reviewId" open="(" separator="," close=")">#{reviewId}</foreach>
            GROUP BY review_id
            </script>
            """)
    List<IdCount> countCasesByReview(@Param("reviewIds") List<Long> reviewIds);

    /** 每场评审里已经给出全部结论的用例数。 */
    @Select("""
            <script>
            SELECT review_id AS id, COUNT(*) AS total FROM (
              SELECT review_id, case_id FROM pm_test_review_item WHERE review_id IN
              <foreach collection="reviewIds" item="reviewId" open="(" separator="," close=")">#{reviewId}</foreach>
              GROUP BY review_id, case_id
              HAVING SUM(CASE WHEN conclusion = 'PENDING' THEN 1 ELSE 0 END) = 0
            ) concluded GROUP BY review_id
            </script>
            """)
    List<IdCount> countConcludedCasesByReview(@Param("reviewIds") List<Long> reviewIds);
}
