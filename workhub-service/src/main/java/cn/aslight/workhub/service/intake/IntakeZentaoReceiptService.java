package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeSubmitTestReviewMapper;
import cn.aslight.workhub.dao.intake.IntakeZentaoReceiptMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Receipt;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Reconciliation;
import cn.aslight.workhub.service.intake.ZentaoClient.ZentaoTestTask;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** 先持久化一次发送资格。发送、保存回执、主事务提交之间的任一中断都不会静默重发。 */
@Service
public class IntakeZentaoReceiptService {
    private final IntakeZentaoReceiptMapper receipts;
    private final IntakeMapper intakes;
    private final IntakeSubmitTestReviewMapper reviews;
    private final ZentaoClient client;
    private final TransactionTemplate independent;

    public IntakeZentaoReceiptService(IntakeZentaoReceiptMapper receipts, IntakeMapper intakes,
                                     IntakeSubmitTestReviewMapper reviews, ZentaoClient client,
                                     PlatformTransactionManager transactions) {
        this.receipts = receipts;
        this.intakes = intakes;
        this.reviews = reviews;
        this.client = client;
        independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Receipt detail(Long id) {
        requireIntake(id);
        var receipt = receipts.find(id);
        if (receipt != null) return receipt;
        var review = reviews.findByIntakeId(id);
        if (review == null || review.getZentaoTestTaskNo() == null || review.getZentaoTestTaskNo().isBlank()) return null;
        return new Receipt(null, "SUCCESS", review.getZentaoTestTaskNo(), review.getZentaoTestTaskUrl(),
                review.getUpdatedBy(), null, review.getUpdatedAt(), false);
    }

    /** 调用方已经检查并复用旧提测单。即使两次请求同时进入，也只能有一个发送者。 */
    public ZentaoTestTask createOrReuse(IntakeRecordEntity intake, String owner, String title, String actor) {
        Long id = intake.getId();
        String attempt = UUID.randomUUID().toString();
        var existing = independent.execute(tx -> {
            receipts.ensure(id, attempt, actor);
            var row = receipts.lock(id);
            if ("SUCCESS".equals(row.state())) return new ZentaoTestTask(row.taskNo(), row.taskUrl());
            if (!"RETRY".equals(row.state()) || receipts.begin(id, attempt, actor) != 1)
                throw new IllegalArgumentException("禅道测试单正在提交或结果待核实，请刷新回执，未重复建单");
            return null;
        });
        if (existing != null) return existing;
        ZentaoTestTask created;
        try {
            created = client.createTestTask(title, owner, intake.getBusinessLineCode(),
                    intake.getDevelopmentBranchName(), intake.getZentaoUrl());
            if (created == null || created.taskNo() == null || created.taskNo().isBlank()) throw new ZentaoClient.UncertainTestTask();
        } catch (ZentaoClient.UncertainTestTask ex) {
            finish(id, attempt, "UNKNOWN", null);
            throw new IllegalArgumentException(ex.getMessage());
        } catch (RuntimeException ex) {
            // 仅建单前失败及禅道明确拒绝可以再试。外部响应体不进入提测错误提示。
            finish(id, attempt, "RETRY", null);
            throw new IllegalArgumentException("禅道测试单未创建，请核对账号、项目映射及提测版本后重试");
        }
        finish(id, attempt, "SUCCESS", created);
        return created;
    }

    private void finish(Long id, String attempt, String state, ZentaoTestTask task) {
        independent.executeWithoutResult(tx -> {
            if (receipts.finish(id, attempt, state, task == null ? null : task.taskNo(), task == null ? null : task.url()) != 1)
                throw new IllegalStateException("禅道回执已变化，请核实原测试单");
        });
    }

    @Transactional
    public Receipt reconcile(Long id, Reconciliation request, String actor) {
        requireIntake(id);
        if (request == null || request.attemptId() == null || request.note() == null || request.note().isBlank()
                || request.note().length() > 1000) throw new IllegalArgumentException("请填写核实依据，最多 1000 字");
        String no = request.taskNo() == null || request.taskNo().isBlank() ? null : request.taskNo().trim();
        if (request.confirmedAbsent() != (no == null))
            throw new IllegalArgumentException("请填写已核实的原单编号，或明确确认未创建");
        String url = no == null ? null : client.testTaskUrl(no);
        if (receipts.reconcile(id, request.attemptId(), no == null ? "RETRY" : "SUCCESS",
                no, url, actor, request.note().trim()) != 1)
            throw new IllegalArgumentException("回执已更新或仍在发送，请刷新后再核实");
        receipts.audit(id, request.attemptId(), no, actor, request.note().trim());
        return receipts.find(id);
    }

    private void requireIntake(Long id) {
        if (id == null || intakes.findById(id) == null) throw new IllegalArgumentException("需求不存在");
    }
}
