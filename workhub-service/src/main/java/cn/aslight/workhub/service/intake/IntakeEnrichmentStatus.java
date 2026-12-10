package cn.aslight.workhub.service.intake;

/**
 * 待整理增强状态常量。
 */
public final class IntakeEnrichmentStatus {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    /** 识别完成，但审批编号读得不准、未被采用，等人工核对。 */
    public static final String UNVERIFIED = "UNVERIFIED";

    private IntakeEnrichmentStatus() {
    }
}
