package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestReviewModels;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 用例评审的意见（REQ-e28a2785）。只增不删。 */
@Mapper
public interface TestReviewCommentMapper {

    @Select("SELECT id, review_id, case_id, author_user_name, content, created_at FROM pm_test_review_comment"
            + " WHERE review_id = #{reviewId} ORDER BY id")
    List<TestReviewModels.Comment> findByReviewId(@Param("reviewId") Long reviewId);

    @Insert("INSERT INTO pm_test_review_comment (review_id, case_id, author_user_name, content)"
            + " VALUES (#{reviewId}, #{caseId}, #{authorUserName}, #{content})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestReviewModels.Comment comment);
}
