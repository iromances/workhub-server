package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeAnalysisRun;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 修改与分析排队先锁同一需求，再读取最新轮次，互不阻塞其他需求。 */
final class IntakeAnalysisGuard {
    static final String CLARIFICATION = "CLARIFICATION";
    static final String DEVELOPMENT = "DEVELOPMENT";

    private IntakeAnalysisGuard() {
    }

    static void lockForEdit(IntakeMapper mapper, Long id) {
        if (mapper.lockProcessInfo(id) == null) {
            throw new IllegalArgumentException("需求不存在");
        }
        requireIdle(mapper.findAnalysisPhase(id));
    }

    static boolean expired(IntakeAnalysisRun run) {
        return run.getUpdatedAt() == null
                || run.getUpdatedAt().plusMinutes(IntakeMapper.ANALYSIS_TIMEOUT_MINUTES).isBefore(LocalDateTime.now());
    }

    /** 只在排队、开始和发布结果的短事务中持锁，模型调用期间不占用事务。 */
    static <T extends IntakeAnalysisRun> boolean transition(TransactionTemplate transaction, IntakeMapper mapper,
                                                           Long intakeId, Long runId, String expected,
                                                           Supplier<T> latest, Consumer<T> write) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            if (mapper.lockProcessInfo(intakeId) == null) {
                return false;
            }
            T run = latest.get();
            if (run == null || !runId.equals(run.getId()) || !expected.equals(run.getAnalysisStatus()) || expired(run)) {
                return false;
            }
            write.accept(run);
            return true;
        }));
    }

    static void requireIdle(String phase) {
        if (phase != null) {
            String label = CLARIFICATION.equals(phase) ? "需求澄清中" : "任务拆解中";
            throw new IllegalArgumentException(label + "，请等待分析结束后再操作");
        }
    }
}
