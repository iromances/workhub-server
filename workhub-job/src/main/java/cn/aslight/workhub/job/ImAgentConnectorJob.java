package cn.aslight.workhub.job;

import cn.aslight.workhub.service.im.ImTaskService;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.springframework.stereotype.Component;

/**
 * REQ-f28567e3：平台 Agent 连接器。每一轮替所有启用且由服务器运行的绑定发心跳、拉任务、接单，并对一次账。
 * 平台给任务的接单窗口只有 5 分钟，所以每秒一轮；用独立调度线程，不占公共线程池。
 * 总开关 agent.integration.enabled 关着时每一轮直接返回，不产生任何对外请求。
 * 只处理已经建立的绑定，不建绑定、不改数字员工的配置。
 */
@Component
public class ImAgentConnectorJob implements WorkhubJob {
    public static final String CODE = "AGENT_CONNECTOR";

    private final ImTaskService taskService;

    public ImAgentConnectorJob(ImTaskService taskService) {
        this.taskService = taskService;
    }

    @Override
    public String code() {
        return CODE;
    }

    @Override
    public String name() {
        return "平台 Agent 连接器";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.FIXED_DELAY;
    }

    @Override
    public String defaultScheduleValue() {
        return "1000";
    }

    @Override
    public boolean requiresDedicatedScheduler() {
        return true;
    }

    @Override
    public String paramDescription() {
        return "无参数；手动触发即执行一轮心跳、拉任务、接单与对账（受 agent.integration.enabled 控制，幂等）";
    }

    @Override
    public void run(String params) {
        taskService.tick();
    }
}
