package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 审批编号待人工核对时不进入业务阶段的状态规则测试。
 */
class IntakeDemandStatusRulesUnverifiedTest {

    @Test
    void resolveShouldNotEnterBusinessStageWhileApprovalCodeIsUnverified() {
        IntakeRecordEntity held = new IntakeRecordEntity();
        held.setEnrichmentStatus(IntakeEnrichmentStatus.UNVERIFIED);
        assertNull(IntakeDemandStatusRules.resolve(held, recognized()));

        held.setDemandStatus("已收录");
        assertNull(IntakeDemandStatusRules.resolve(held, recognized()));
    }

    @Test
    void resolveShouldKeepLaterStagesWhileApprovalCodeIsUnverified() {
        IntakeRecordEntity held = new IntakeRecordEntity();
        held.setEnrichmentStatus(IntakeEnrichmentStatus.UNVERIFIED);
        held.setDemandStatus("待评估");
        assertEquals("待评估", IntakeDemandStatusRules.resolve(held, recognized()));
    }

    @Test
    void resolveAfterEnrichmentShouldNotRecordDemandForUnverifiedResult() {
        assertNull(IntakeDemandStatusRules.resolveAfterEnrichment(null, IntakeEnrichmentStatus.UNVERIFIED, recognized()));
        assertEquals("待评估",
                IntakeDemandStatusRules.resolveAfterEnrichment("待评估", IntakeEnrichmentStatus.UNVERIFIED, recognized()));
    }

    @Test
    void stageActionShouldBeRejectedWhileApprovalCodeIsUnverified() {
        IntakeRecordEntity held = new IntakeRecordEntity();
        held.setEnrichmentStatus(IntakeEnrichmentStatus.UNVERIFIED);
        String demandStatus = IntakeDemandStatusRules.resolve(held, recognized());

        assertNull(demandStatus);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> IntakeDemandStatusRules.resolveNextStatus(demandStatus, "研发需求", "CONFIRM_RECORDED"));
        assertEquals("需求尚未进入业务生命周期", error.getMessage());
    }

    private static IntakeStructuredData recognized() {
        return new ObjectMapper().readValue("""
                {"category":"需求审批","approvalTitle":"国胜项目","proposerName":"张三","requirementType":"研发需求","fields":[],"attachmentSummaries":[]}
                """, IntakeStructuredData.class);
    }
}
