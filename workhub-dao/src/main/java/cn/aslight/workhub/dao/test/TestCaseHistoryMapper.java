package cn.aslight.workhub.dao.test;

import cn.aslight.workhub.model.test.TestCaseHistoryEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 用例的修改记录（REQ-e28a2785）。只增不改。 */
@Mapper
public interface TestCaseHistoryMapper {

    @Select("SELECT id, case_id, action_type, change_summary, detail_json, operator_user_name, created_at"
            + " FROM pm_test_case_history WHERE case_id = #{caseId} ORDER BY id DESC LIMIT #{limit}")
    List<TestCaseHistoryEntity> findByCaseId(@Param("caseId") Long caseId, @Param("limit") int limit);

    @Insert("INSERT INTO pm_test_case_history (case_id, action_type, change_summary, detail_json, operator_user_name)"
            + " VALUES (#{caseId}, #{actionType}, #{changeSummary}, #{detailJson}, #{operatorUserName})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TestCaseHistoryEntity entity);
}
