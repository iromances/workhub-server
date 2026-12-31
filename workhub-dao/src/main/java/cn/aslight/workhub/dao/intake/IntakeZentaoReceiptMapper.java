package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.Receipt;
import org.apache.ibatis.annotations.*;

/** 禅道建单与发布记录隔离，不依赖外层提测事务提交。 */
@Mapper
public interface IntakeZentaoReceiptMapper {
    String RESOLVABLE = """
        (state='UNKNOWN' OR (state='SENDING' AND updated_at<TIMESTAMPADD(MINUTE,-30,CURRENT_TIMESTAMP)))
        """;
    String READ = "SELECT attempt_id,state,task_no,task_url,operator_name,note,updated_at," + RESOLVABLE
            + " AS can_reconcile FROM pm_intake_test_zentao_receipt WHERE intake_id=#{id}";

    @Select(READ)
    Receipt find(Long id);

    @Insert("""
        INSERT INTO pm_intake_test_zentao_receipt(intake_id,state,attempt_id,operator_name)
        VALUES(#{id},'RETRY',#{attempt},#{actor}) ON DUPLICATE KEY UPDATE intake_id=#{id}
        """)
    void ensure(@Param("id") Long id, @Param("attempt") String attempt, @Param("actor") String actor);

    @Select(READ + " FOR UPDATE")
    Receipt lock(Long id);

    @Update("""
        UPDATE pm_intake_test_zentao_receipt SET state='SENDING',attempt_id=#{attempt},operator_name=#{actor},
            note=NULL,updated_at=CURRENT_TIMESTAMP
        WHERE intake_id=#{id} AND state='RETRY'
        """)
    int begin(@Param("id") Long id, @Param("attempt") String attempt, @Param("actor") String actor);

    @Update("""
        UPDATE pm_intake_test_zentao_receipt SET state=#{state},task_no=#{no},task_url=#{url},updated_at=CURRENT_TIMESTAMP
        WHERE intake_id=#{id} AND attempt_id=#{attempt} AND state='SENDING'
        """)
    int finish(@Param("id") Long id, @Param("attempt") String attempt, @Param("state") String state,
               @Param("no") String no, @Param("url") String url);

    @Update("""
        UPDATE pm_intake_test_zentao_receipt SET state=#{state},task_no=#{no},task_url=#{url},
            operator_name=#{actor},note=#{note},updated_at=CURRENT_TIMESTAMP
        WHERE intake_id=#{id} AND attempt_id=#{attempt} AND
        """ + RESOLVABLE)
    int reconcile(@Param("id") Long id, @Param("attempt") String attempt, @Param("state") String state,
                  @Param("no") String no, @Param("url") String url, @Param("actor") String actor,
                  @Param("note") String note);

    @Insert("""
        INSERT INTO pm_intake_test_zentao_resolution(intake_id,attempt_id,task_no,operator_name,note)
        VALUES(#{id},#{attempt},#{no},#{actor},#{note})
        """)
    void audit(@Param("id") Long id, @Param("attempt") String attempt, @Param("no") String no,
               @Param("actor") String actor, @Param("note") String note);
}
