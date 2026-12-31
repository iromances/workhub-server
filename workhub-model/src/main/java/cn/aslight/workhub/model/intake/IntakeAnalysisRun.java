package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/** 澄清与研发任务分析的共同轮次信息。 */
public interface IntakeAnalysisRun {
    Long getId();
    String getAnalysisStatus();
    LocalDateTime getUpdatedAt();
}
