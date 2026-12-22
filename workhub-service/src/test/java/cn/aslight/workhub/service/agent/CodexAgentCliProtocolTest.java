package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
import cn.aslight.workhub.service.runtime.HostTools;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 仅检查生成的命令和内存中的协议事件，不启动 CLI。 */
class CodexAgentCliProtocolTest {
    private static final Path WORKSPACE = Path.of("agent workspace").toAbsolutePath();
    private static final String SESSION = "00000000-0000-0000-0000-000000000001";
    private static final String MESSAGE = "本轮消息\n保留第二行和空格 ";
    private final ObjectMapper json = new ObjectMapper();
    private final CodexAgentCliProtocol protocol = new CodexAgentCliProtocol(json);

    private CliTaskLaunch prepare(String sessionId, String effort, String mcpUrl, String token) {
        var provider = new AiProviderConfigEntity();
        // 使用当前 JDK 的程序路径通过本地文件检查，测试环境无需安装 Codex。
        provider.setCliCommand(Path.of(System.getProperty("java.home"), "bin", HostTools.windows() ? "java.exe" : "java").toString());
        provider.setDefaultReasoningLevel("medium");
        return protocol.prepareChat(provider, "CaseModel", effort, WORKSPACE, WORKSPACE.resolve("turn"),
                sessionId, MESSAGE, mcpUrl, token, null);
    }

    @Test
    void firstTurnAndBlankSessionUsePlainExecAndProviderDefault() throws IOException {
        var launch = prepare(null, null, null, null);
        var command = launch.builder().command();
        assertEquals(List.of("exec", "--skip-git-repo-check", "--sandbox", "workspace-write",
                "--json", "--color", "never", "-C", WORKSPACE.resolve("work").toString(), "--model", "CaseModel",
                "-c", "approval_policy=\"never\"", "-c", "web_search=\"disabled\"",
                "-c", "model_reasoning_effort=\"medium\"", "-"), command.subList(1, command.size()));
        assertEquals(command, prepare("  ", " ", null, null).builder().command());
        assertFalse(launch.builder().environment().containsKey("WORKHUB_AGENT_RUN_TOKEN"));
        assertStdin(launch);
    }

    @Test
    void resumeFollowsAllExecOptionsAndKeepsTurnSettings() throws IOException {
        String url = "http://127.0.0.1:8080/test-mcp";
        String token = "test-token";
        var first = prepare(null, "ultra", url, token).builder().command();
        var launch = prepare(SESSION, "ultra", url, token);
        var command = launch.builder().command();
        int resume = command.indexOf("resume");
        assertEquals(command.size() - 3, resume);
        assertEquals(first.subList(0, first.size() - 1), command.subList(0, resume));
        assertEquals(List.of("resume", SESSION, "-"), command.subList(resume, command.size()));
        assertTrue(command.contains("model_reasoning_effort=\"ultra\""));
        assertTrue(command.contains("mcp_servers.workhub_task.url=\"" + url + "\""));
        assertTrue(command.contains("mcp_servers.workhub_task.bearer_token_env_var=\"WORKHUB_AGENT_RUN_TOKEN\""));
        assertTrue(command.contains("mcp_servers.workhub_task.required=true"));
        assertEquals(token, launch.builder().environment().get("WORKHUB_AGENT_RUN_TOKEN"));
        assertTrue(command.stream().noneMatch(arg -> arg.contains(token)));
        assertStdin(launch);
    }

    @Test
    void failureAfterToolActivityDoesNotRequestReplay() throws IOException {
        var chat = (ChatConversation) prepare(SESSION, null, null, null).conversation();
        chat.accept(json.createObjectNode().put("type", "thread.started").put("thread_id", SESSION));
        chat.accept(json.readTree("""
                {"type":"item.completed","item":{"type":"mcp_tool_call"}}
                """));
        chat.accept(json.createObjectNode().put("type", "turn.failed"));
        assertEquals(SESSION, chat.sessionId());
        assertFalse(chat.resumeFailed());
        assertThrows(IllegalStateException.class, chat::resultText);
    }

    @Test
    void publicItemsSeparateProgressFromFinalAnswerAndIgnoreDuplicateWorkhubTools() {
        var received = new java.util.ArrayList<String>();
        var chat = new CodexAgentCliProtocol.CodexChatConversation("test", new ChatConversation.Listener() {
            @Override public void delta(String text) { received.add("body:" + text); }
            @Override public void activity(String kind, String label, String detail) { }
            @Override public void publicSummary(String id, String text) { received.add(id + ":" + text); }
            @Override public void operation(String id, String parent, String name, String state) {
                received.add(id + ":" + parent + ":" + name + ":" + state);
            }
        });
        for (String line : """
                {"type":"item.updated","item":{"id":"s","type":"reasoning","text":"private"}}
                {"type":"item.completed","item":{"id":"s","type":"reasoning","text":"核实口径","content":"private"}}
                {"type":"item.started","item":{"id":"a","type":"command_execution","command":"private"}}
                {"type":"item.completed","item":{"id":"b","type":"web_search","parent_id":"a","query":"private"}}
                {"type":"item.completed","item":{"id":"c","type":"mcp_tool_call","server":"workhub_task"}}
                {"type":"item.completed","item":{"id":"a","type":"command_execution","exit_code":1,"aggregated_output":"private"}}
                {"type":"item.completed","item":{"type":"agent_message","phase":"commentary","id":"m","text":"已取得范围"}}
                {"type":"item.completed","item":{"type":"agent_message","phase":"partial_answer","text":"先说结论"}}
                """.lines().toList()) chat.accept(json.readTree(line));
        assertThrows(IllegalStateException.class, chat::resultText);
        chat.accept(json.readTree("""
                {"type":"item.completed","item":{"type":"agent_message","phase":"final_answer","text":"完整回复"}}
                """));
        assertEquals(List.of("s:核实口径", "a::command_execution:RUNNING", "b:a:web_search:SUCCEEDED",
                "a::command_execution:FAILED", "m:已取得范围", "body:先说结论"), received);
        assertEquals("完整回复", chat.resultText());
    }

    private static void assertStdin(CliTaskLaunch launch) throws IOException {
        assertEquals(WORKSPACE.resolve("work").toFile(), launch.builder().directory());
        assertEquals(ProcessBuilder.Redirect.DISCARD, launch.builder().redirectError());
        assertTrue(launch.builder().command().stream().noneMatch(arg -> arg.contains(MESSAGE)));
        var input = new ByteArrayOutputStream();
        launch.conversation().start(input);
        assertArrayEquals(MESSAGE.getBytes(StandardCharsets.UTF_8), input.toByteArray());
    }
}
