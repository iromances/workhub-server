package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.ai.AiUseCaseConfigEntity;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.AiPromptTemplateRenderer;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.AiUseCaseConfigService;
import cn.aslight.workhub.service.ai.DefaultAiGatewayClient;
import cn.aslight.workhub.service.ai.OpenAiChatClient;
import cn.aslight.workhub.service.ai.OpenAiResponsesClient;
import cn.aslight.workhub.service.ai.ZCodeCliClient;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-5b04afad 真机实测：用真实的 ZCode CLI 进程和真实模型跑需求结构化提取，量出审批编号的读对次数。
 * 只读截图文件，不连数据库，不改任何配置；结果写到报告文件，不对单条识别结果断言。
 * 门控（全部显式指定才运行，产生真实模型调用）：
 *   -Dworkhub.test.intake.realmodel=true
 *   -Dworkhub.test.zcode.command=D:/zcode/resources/glm/zcode.cjs
 *   -Dworkhub.test.zcode.node=D:/nodejs/node.exe
 *   -Dworkhub.test.zcode.builtin=D:/zcode/resources/config/provider/zcode-builtin.json
 *   -Dworkhub.test.intake.realmodel.personal=C:/Users/shihao/.zcode/v2/provider_config.json
 *   -Dworkhub.test.intake.realmodel.model=glm-5.4
 *   -Dworkhub.test.intake.realmodel.reasoning=max
 *   -Dworkhub.test.intake.realmodel.prompt=<场景提示词文件，UTF-8>
 *   -Dworkhub.test.intake.realmodel.cases=<用例文件>  每行：需求ID\t预期审批编号\t截图路径\t原始说明（换行写成\n）
 *   -Dworkhub.test.intake.realmodel.runs=3
 *   -Dworkhub.test.intake.realmodel.report=<报告输出文件>
 */
@EnabledIfSystemProperty(named = "workhub.test.intake.realmodel", matches = "true")
class IntakeStructuredExtractRealModelTest {
    private static final long PROVIDER_ID = 3L;
    private static final int CALL_TIMEOUT_SECONDS = 300;
    private static final String USE_CASE = "intake.structured.extract";

    private final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();

    @Test
    void readsApprovalCodesFromScreenshots() throws Exception {
        String model = requiredProperty("workhub.test.intake.realmodel.model");
        String reasoning = requiredProperty("workhub.test.intake.realmodel.reasoning");
        int runs = Integer.parseInt(System.getProperty("workhub.test.intake.realmodel.runs", "1"));
        String prompt = Files.readString(Path.of(requiredProperty("workhub.test.intake.realmodel.prompt")), StandardCharsets.UTF_8);
        List<String[]> cases = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(requiredProperty("workhub.test.intake.realmodel.cases")), StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\t", -1);
            assertTrue(parts.length >= 4, "用例行应有四列: " + parts[0]);
            cases.add(parts);
        }
        assertFalse(cases.isEmpty(), "没有用例");

        var providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(PROVIDER_ID);
        provider.setProviderCode("realmodel-probe");
        provider.setEnabled(true);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setCliCommand(requiredProperty("workhub.test.zcode.command"));
        provider.setCliRuntimeCommand(requiredProperty("workhub.test.zcode.node"));
        provider.setCliBuiltinConfigPath(requiredProperty("workhub.test.zcode.builtin"));
        provider.setCliPersonalConfigPath(requiredProperty("workhub.test.intake.realmodel.personal"));
        provider.setDefaultModel(model);
        provider.setDefaultReasoningLevel(reasoning);
        provider.setDefaultSpeedMode("STANDARD");
        provider.setCallTimeoutSeconds(CALL_TIMEOUT_SECONDS);
        when(providers.requireExisting(PROVIDER_ID)).thenReturn(provider);

        var useCases = mock(AiUseCaseConfigService.class);
        var useCase = new AiUseCaseConfigEntity();
        useCase.setId(1L);
        useCase.setUseCaseCode(USE_CASE);
        useCase.setProviderConfigId(PROVIDER_ID);
        useCase.setModel(model);
        useCase.setReasoningLevel(reasoning);
        useCase.setSpeedMode("STANDARD");
        useCase.setJsonSchemaEnabled(true);
        useCase.setTimeoutSeconds(CALL_TIMEOUT_SECONDS);
        useCase.setPromptTemplate(prompt);
        when(useCases.requireEnabledByCode(USE_CASE)).thenReturn(useCase);

        @SuppressWarnings("unchecked")
        ObjectProvider<cn.aslight.workhub.service.mcp.McpRuntimeService> mcpRuntime = mock(ObjectProvider.class);
        var gateway = new DefaultAiGatewayClient(useCases, providers, mock(CodexCliClient.class), new ZCodeCliClient(json),
                mock(OpenAiResponsesClient.class), mock(OpenAiChatClient.class), new AiPromptTemplateRenderer(json), json,
                mcpRuntime, new McpProperties(), "", "8080", "");
        var extractor = new CodexCliStructuredExtractor(gateway, json);
        assertTrue(gateway.isConfigured(USE_CASE), "场景未就绪");

        StringBuilder report = new StringBuilder();
        report.append("model=").append(model).append(" reasoning=").append(reasoning).append(" runs=").append(runs).append('\n');
        report.append("intake\texpected\trun\tread\tverdict\tseconds\tfailure\tissue\n");
        int correct = 0;
        int total = 0;
        String dumpDirectory = System.getProperty("workhub.test.intake.realmodel.dump");
        if (dumpDirectory != null && !dumpDirectory.isBlank()) {
            Files.createDirectories(Path.of(dumpDirectory.trim()));
            dumpDirectory = dumpDirectory.trim();
        } else {
            dumpDirectory = null;
        }
        for (String[] parts : cases) {
            for (int run = 1; run <= runs; run++) {
                var attachments = List.of(new AttachmentService.AttachmentFileContext(1L, "截图", "image.png", parts[2],
                        "image/png", null, null, null));
                long startedAt = System.nanoTime();
                CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入",
                        parts[3].replace("\\n", "\n"), attachments, List.of());
                long seconds = (System.nanoTime() - startedAt) / 1_000_000_000L;
                String read = result.structuredData() == null ? null : result.structuredData().approvalCode();
                String failure = result.failureSummary() == null ? "" : result.failureSummary().replace('\t', ' ').replace('\n', ' ');
                // 规则拦截后提取结果里的审批编号已被置空，模型原始读数只能从拦截原因里看。
                String issue = result.approvalCodeIssue() == null ? "" : result.approvalCodeIssue().replace('\t', ' ').replace('\n', ' ');
                total++;
                boolean ok = parts[1].equals(read);
                if (ok) correct++;
                System.out.println("REALMODEL intake=" + parts[0] + " run=" + run + " expected=" + parts[1] + " read=" + read
                        + (ok ? " OK" : " WRONG") + " seconds=" + seconds + (failure.isEmpty() ? "" : " failure=" + failure)
                        + (issue.isEmpty() ? "" : " issue=" + issue));
                report.append(parts[0]).append('\t').append(parts[1]).append('\t').append(run).append('\t').append(read)
                        .append('\t').append(ok ? "OK" : "WRONG").append('\t').append(seconds).append('\t').append(failure)
                        .append('\t').append(issue).append('\n');
                // 指定了转储目录时，把每次的结构化结果落盘，用来查“没读出编号”时模型到底返回了什么。
                if (dumpDirectory != null && result.structuredData() != null) {
                    Files.writeString(Path.of(dumpDirectory, "intake-" + parts[0] + "-run-" + run + ".json"),
                            json.writerWithDefaultPrettyPrinter().writeValueAsString(result.structuredData()),
                            StandardCharsets.UTF_8);
                }
            }
        }
        report.append("correct=").append(correct).append(" total=").append(total).append('\n');
        Path reportFile = Path.of(System.getProperty("workhub.test.intake.realmodel.report",
                System.getProperty("java.io.tmpdir") + "/intake-realmodel-report.tsv"));
        Files.writeString(reportFile, report.toString(), StandardCharsets.UTF_8);
        System.out.println("REALMODEL report=" + reportFile + " correct=" + correct + "/" + total);
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        assertTrue(value != null && !value.isBlank(), "缺少系统属性 " + name);
        return value.trim();
    }
}
