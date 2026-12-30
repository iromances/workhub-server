package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeTestDeploymentMapper;
import cn.aslight.workhub.dao.intake.IntakeTestDeploymentMapper.InputConfirmation;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Binding;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import cn.aslight.workhub.service.agent.AgentJenkinsClient;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.InputReceipt;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.InputStatus;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.ReleaseInput;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.Target;

import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 一个新登记的测试发布最多处理一次常规确认。确认结果独立于构建终态。 */
final class IntakeTestInputConfirmation {
    static final String RUNNING = "正在构建并发布测试环境";
    private static final String MANUAL = "Jenkins 等待人工处理，请查看原构建，未自动确认";
    private static final String UNAVAILABLE = "无法核实 Jenkins 确认节点或权限，请查看原构建，仍在跟踪进度";
    private static final String UNCERTAIN = "自动确认结果待核实，请查看原构建，WorkHub 不会重复确认";
    private static final String ACCEPTED = "已自动确认测试发布，正在跟踪原构建";
    private static final String CHECK_FAILED = "需求、测试绑定、版本或构建参数无法核实，未自动确认，请查看原构建";

    private final IntakeTestDeploymentMapper deployments;
    private final AgentJenkinsClient jenkins;

    IntakeTestInputConfirmation(IntakeTestDeploymentMapper deployments, AgentJenkinsClient jenkins) {
        this.deployments = deployments;
        this.jenkins = jenkins;
    }

    static boolean eligible(Binding binding) {
        return binding.enabled() && binding.environmentCode() != null
                && Set.of("TEST", "SIT").contains(binding.environmentCode().strip().toUpperCase(Locale.ROOT))
                && !IntakeTestDeploymentService.productionLike(binding.jobName())
                && !IntakeTestDeploymentService.productionLike(binding.deployTarget())
                && !IntakeTestDeploymentService.productionLike(binding.serverAddress());
    }

    String observe(Row row, Binding binding, Target target, BooleanSupplier recheck) {
        if (!eligible(binding)) return RUNNING;
        var decision = deployments.inputConfirmation(row.id());
        if (decision == null) return RUNNING;
        if ("UNAVAILABLE".equals(decision.reasonCode())) return UNAVAILABLE;

        ReleaseInput pending;
        try {
            pending = jenkins.pendingReleaseInput(target, row.buildNumber());
        } catch (AgentJenkinsClient.ClientFailure ex) {
            // 只读失败不终止正常构建跟踪，下一轮可以重查。
            return "ARMED".equals(decision.state()) ? "暂时无法查询 Jenkins 确认节点，稍后重查" : message(decision);
        }
        if (pending.status() == InputStatus.NONE) {
            if ("ARMED".equals(decision.state())) return RUNNING;
            if (!"CONTINUED".equals(decision.state())) deployments.inputContinued(row.id());
            return "ACCEPTED".equals(decision.reasonCode()) ? ACCEPTED : RUNNING;
        }
        if (!"ARMED".equals(decision.state())) {
            if (pending.status() == InputStatus.UNAVAILABLE) return UNAVAILABLE;
            if (pending.status() != InputStatus.READY || !pending.id().equals(decision.inputId())
                    || "CONTINUED".equals(decision.state())) return MANUAL;
            return message(decision);
        }
        if (pending.status() != InputStatus.READY) {
            deployments.decideInput(row, null, "MANUAL", pending.status().name());
            return pending.status() == InputStatus.UNAVAILABLE ? UNAVAILABLE : MANUAL;
        }
        boolean valid;
        try {
            valid = recheck.getAsBoolean();
        } catch (RuntimeException ex) {
            // 预检失败时禁止提交，不把远端异常内容带入用户消息。
            valid = false;
        }
        if (!valid) {
            deployments.decideInput(row, pending.id(), "MANUAL", "CHECK_FAILED");
            return CHECK_FAILED;
        }

        // watch 在事务外执行，条件更新在网络写入前已落库。进程崩溃后 SENDING 也只读观察。
        if (deployments.decideInput(row, pending.id(), "SENDING", "CLAIMED") != 1)
            return message(deployments.inputConfirmation(row.id()));
        InputReceipt receipt;
        try {
            receipt = jenkins.confirmTestRelease(target, row.buildNumber(), pending.id());
        } catch (AgentJenkinsClient.ClientFailure ex) {
            receipt = InputReceipt.UNCERTAIN;
        }
        String state = switch (receipt) {
            case ACCEPTED -> "ACCEPTED";
            case CHANGED, REJECTED -> "MANUAL";
            case UNCERTAIN -> "UNCERTAIN";
        };
        deployments.finishInput(row.id(), pending.id(), state, receipt.name());
        return message(new InputConfirmation(state, pending.id(), receipt.name()));
    }

    private static String message(InputConfirmation decision) {
        if (decision == null) return RUNNING;
        return switch (decision.state()) {
            case "SENDING", "UNCERTAIN" -> UNCERTAIN;
            case "ACCEPTED" -> ACCEPTED;
            case "MANUAL" -> switch (decision.reasonCode()) {
                case "REJECTED" -> "Jenkins 拒绝自动确认，请核对权限或在原构建中处理";
                case "CHECK_FAILED" -> CHECK_FAILED;
                case "UNAVAILABLE" -> UNAVAILABLE;
                case null, default -> MANUAL;
            };
            default -> RUNNING;
        };
    }
}
