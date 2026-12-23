package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;

import java.io.IOException;

/** 启动环境必须与本次尝试同寿命。关闭时先撤销网络访问能力。 */
interface AgentCliLauncher {
    @FunctionalInterface
    interface Starter { Process start() throws IOException; }

    record Prepared(CliTaskLaunch launch, Runnable release, Starter starter) implements AutoCloseable {
        Prepared(CliTaskLaunch launch, Runnable release) { this(launch, release, launch.builder()::start); }
        Process start() throws IOException { return starter.start(); }
        @Override public void close() { release.run(); }
    }

    Prepared prepare(AgentCliProtocol protocol, AiProviderConfigEntity provider, AgentToolContext context,
                     AgentMemoryRuntime.Turn turn, String resumeSessionId, String message,
                     String mcpUrl, String token, ChatConversation.Listener listener)
            throws IOException, InterruptedException;
}
