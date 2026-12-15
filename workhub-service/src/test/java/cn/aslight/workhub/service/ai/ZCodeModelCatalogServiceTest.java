package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.ReasoningEffort;
import cn.aslight.workhub.model.ai.ZCodeModelCatalogRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ZCodeModelCatalogServiceTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    private static final String BUILTIN_FIXTURE = """
            {
              "schemaVersion": 1,
              "config": {
                "providerConfigRules": {
                  "templateRules": [
                    {
                      "templateId": "tpl-openai",
                      "config": {
                        "access": { "type": "api-key" },
                        "api": { "type": "openai-chat-completions", "baseUrl": "https://tpl.example.com/v1/" },
                        "builtinModelIds": ["tpl-a", "tpl-b"]
                      }
                    }
                  ],
                  "providerRules": [
                    {
                      "providerId": "account:bigmodel-plan",
                      "providerName": "BigModel Plan",
                      "config": {
                        "group": "bigmodel-family",
                        "access": { "type": "zhipu-account", "accountType": "bigmodel", "mode": "coding-plan", "entitled": false },
                        "api": { "type": "anthropic-messages", "baseUrl": "https://open.bigmodel.cn/api/anthropic" },
                        "builtinModelIds": ["glm-5.4"]
                      }
                    },
                    {
                      "providerId": "account:zai-plan",
                      "providerName": "Z.AI Plan",
                      "config": {
                        "group": "zai-family",
                        "access": { "type": "zhipu-account", "accountType": "zai", "mode": "coding-plan", "entitled": false },
                        "api": { "type": "anthropic-messages", "baseUrl": "https://api.z.ai/api/anthropic" },
                        "builtinModelIds": ["glm-5.4"]
                      }
                    }
                  ]
                },
                "modelConfigRules": {
                  "modelRules": [
                    {
                      "modelMatch": ".*",
                      "config": {
                        "enabled": true,
                        "optionSpecs": { "reasoningLevel": { "values": ["disabled", "enabled"] } }
                      }
                    },
                    {
                      "modelMatch": "(?:.*/)?glm[^/]*",
                      "config": {
                        "optionSpecs": { "reasoningLevel": { "values": ["low", "high", "max"] } }
                      }
                    }
                  ],
                  "modelApiRules": [
                    {
                      "modelMatch": ".*glm-5.*",
                      "apiTypeMatch": "anthropic-messages",
                      "config": {
                        "optionSpecs": { "reasoningLevel": { "map": "{}" } }
                      }
                    }
                  ],
                  "providerSiteRules": [
                    {
                      "modelMatch": "site-special",
                      "apiTypeMatch": "openai-chat-completions",
                      "baseUrlMatch": "https://site\\\\.example\\\\.com/v1/?",
                      "config": {
                        "optionSpecs": { "reasoningLevel": { "values": ["minimal", "high"] } }
                      }
                    }
                  ],
                  "templateModelRules": [
                    {
                      "templateId": "tpl-openai",
                      "modelId": "tpl-a",
                      "config": {
                        "optionSpecs": { "reasoningLevel": { "values": ["low", "medium"] } }
                      }
                    },
                    {
                      "templateId": "tpl-openai",
                      "modelId": "tpl-b",
                      "config": { "enabled": false }
                    }
                  ],
                  "builtinProviderModelRules": [
                    {
                      "providerId": "account:bigmodel-plan",
                      "modelId": "glm-5.4",
                      "config": { "enabled": true }
                    }
                  ]
                }
              }
            }
            """;

    @Test
    void resolvesPersonalProvidersTemplatesRulesAndOrderDirectlyFromLocalConfig() throws Exception {
        Path builtin = write("builtin.json", BUILTIN_FIXTURE);
        Path personal = write("provider_config.json", """
                {
                  "schemaVersion": 1,
                  "config": {
                    "providerOrder": ["custom-site", "from-tpl", "new-provider"],
                    "providerConfigRules": {
                      "providerRules": [
                        {
                          "providerId": "new-provider",
                          "config": {
                            "group": "standard-personal",
                            "access": { "type": "api-key", "apiKey": "sk-test-only" },
                            "api": { "type": "anthropic-messages", "baseUrl": "https://aiserver.example.com/v1" },
                            "personalModelIds": ["glm-5.4", "glm-5.3", "glm-5.3-flash", "disabled-model"],
                            "modelOrder": ["glm-5.3", "glm-5.4"]
                          }
                        },
                        {
                          "providerId": "from-tpl",
                          "templateId": "tpl-openai",
                          "config": {
                            "access": { "type": "api-key", "apiKey": "sk-tpl" },
                            "personalModelIds": ["tpl-custom"]
                          }
                        },
                        {
                          "providerId": "custom-site",
                          "config": {
                            "access": { "type": "api-key", "apiKey": "sk-site" },
                            "api": { "type": "openai-chat-completions", "baseUrl": "https://site.example.com/v1/" },
                            "personalModelIds": ["site-special", "manual-override", "manual-no-reasoning"]
                          }
                        },
                        {
                          "providerId": "disabled-provider",
                          "enabled": false,
                          "config": {
                            "access": { "type": "api-key", "apiKey": "sk-off" },
                            "api": { "type": "anthropic-messages", "baseUrl": "https://off.example.com/v1" },
                            "personalModelIds": ["glm-5.4"]
                          }
                        },
                        {
                          "providerId": "hidden-provider",
                          "config": {
                            "visibility": "hidden",
                            "access": { "type": "api-key", "apiKey": "sk-hide" },
                            "api": { "type": "anthropic-messages", "baseUrl": "https://hide.example.com/v1" },
                            "personalModelIds": ["glm-5.4"]
                          }
                        },
                        {
                          "providerId": "missing-key-provider",
                          "config": {
                            "access": { "type": "api-key", "apiKey": "  " },
                            "api": { "type": "anthropic-messages", "baseUrl": "https://nokey.example.com/v1" },
                            "personalModelIds": ["glm-5.4"]
                          }
                        }
                      ]
                    },
                    "modelConfigRules": {
                      "providerModelRules": [
                        { "providerId": "new-provider", "modelId": "disabled-model", "config": { "enabled": false } }
                      ],
                      "manualProviderModelRules": [
                        {
                          "providerId": "custom-site",
                          "modelId": "manual-override",
                          "config": {
                            "enabled": true,
                            "optionSpecs": { "reasoningLevel": { "values": ["xhigh"] } }
                          }
                        },
                        {
                          "providerId": "custom-site",
                          "modelId": "manual-no-reasoning",
                          "config": { "enabled": true }
                        }
                      ]
                    }
                  }
                }
                """);

        var service = new ZCodeModelCatalogService(new ZCodeCliClient(json), json);
        var response = service.query(new ZCodeModelCatalogRequest(null, null, builtin.toString(), personal.toString(), true));

        assertFalse(response.cached());
        assertEquals(List.of(
                        "custom-site/site-special",
                        "custom-site/manual-override",
                        "custom-site/manual-no-reasoning",
                        "from-tpl/tpl-a",
                        "from-tpl/tpl-custom",
                        "new-provider/glm-5.3",
                        "new-provider/glm-5.4",
                        "new-provider/glm-5.3-flash"),
                response.models().stream().map(m -> m.model()).toList());

        assertTrue(response.models().getFirst().isDefault());
        assertEquals(1, response.models().stream().filter(m -> m.isDefault()).count());

        // providerSiteRules 匹配归一化 baseUrl
        var siteSpecial = response.models().get(0);
        assertEquals("high", siteSpecial.defaultReasoningEffort());
        assertEquals(List.of("minimal", "high"), effortValues(siteSpecial.supportedReasoningEfforts()));

        // manualProviderModelRules 覆盖与清空智能 reasoningLevel
        var manualOverride = response.models().get(1);
        assertEquals("xhigh", manualOverride.defaultReasoningEffort());
        assertEquals(List.of("xhigh"), effortValues(manualOverride.supportedReasoningEfforts()));

        var manualNoReasoning = response.models().get(2);
        assertEquals("", manualNoReasoning.defaultReasoningEffort());
        assertTrue(manualNoReasoning.supportedReasoningEfforts().isEmpty());

        // templateModelRules 生效且 tpl-b 已禁用
        var tplA = response.models().get(3);
        assertEquals("medium", tplA.defaultReasoningEffort());
        assertEquals(List.of("low", "medium"), effortValues(tplA.supportedReasoningEfforts()));

        // modelApiRules 仅配置 map 时保留 modelRules 提供的 low/high/max
        var glm54 = response.models().get(6);
        assertEquals("glm-5.4", glm54.displayName());
        assertEquals("max", glm54.defaultReasoningEffort());
        assertEquals(List.of("low", "high", "max"), effortValues(glm54.supportedReasoningEfforts()));
    }

    @Test
    void resolvesEntitledZhipuAccountProvidersForOAuthAndManualApiKeyWithoutExposingSecrets() throws Exception {
        Path builtin = write("builtin.json", BUILTIN_FIXTURE);
        Path personal = write("provider_config.json", """
                {
                  "schemaVersion": 1,
                  "config": {
                    "providerConfigRules": { "providerRules": [] },
                    "modelConfigRules": { "providerModelRules": [], "manualProviderModelRules": [] }
                  }
                }
                """);
        write("credentials.json", """
                {
                  "account-provider:account:bigmodel-plan:identity": "user@example.com",
                  "oauth:bigmodel:access_token": "oauth-secret-value",
                  "account-provider:account:zai-plan:identity": "team user",
                  "account-provider:account:zai-plan:auth-source": "manual",
                  "account-provider:coding-plan:account:zai-plan:account:team%20user:api-key": "manual-secret-value"
                }
                """);

        var service = new ZCodeModelCatalogService(new ZCodeCliClient(json), json);
        var response = service.query(new ZCodeModelCatalogRequest(null, null, builtin.toString(), personal.toString(), false));

        assertEquals(List.of("account:bigmodel-plan/glm-5.4", "account:zai-plan/glm-5.4"),
                response.models().stream().map(m -> m.model()).toList());
        assertEquals("max", response.models().getFirst().defaultReasoningEffort());
    }

    @Test
    void rejectsEmptyCatalogBadSchemaAndMalformedCredentialsWithoutSecretLeak() throws Exception {
        Path builtin = write("builtin.json", BUILTIN_FIXTURE);
        Path emptyPersonal = write("empty_personal.json", """
                {
                  "schemaVersion": 1,
                  "config": {
                    "providerConfigRules": { "providerRules": [] },
                    "modelConfigRules": { "providerModelRules": [], "manualProviderModelRules": [] }
                  }
                }
                """);
        var service = new ZCodeModelCatalogService(new ZCodeCliClient(json), json);
        var emptyError = assertThrows(IllegalStateException.class, () -> service.query(
                new ZCodeModelCatalogRequest(null, null, builtin.toString(), emptyPersonal.toString(), true)));
        assertTrue(emptyError.getMessage().contains("未找到可用模型"));

        Path badSchema = write("bad_schema.json", "{\"schemaVersion\":2,\"config\":{}}");
        assertThrows(IllegalArgumentException.class, () -> service.query(
                new ZCodeModelCatalogRequest(null, null, builtin.toString(), badSchema.toString(), true)));

        Path badDir = Files.createDirectory(directory.resolve("bad-cred"));
        Path badPersonal = badDir.resolve("provider_config.json");
        Files.writeString(badPersonal, Files.readString(emptyPersonal));
        Files.writeString(badDir.resolve("credentials.json"), "{top-secret-token-should-not-leak");
        var credError = assertThrows(IllegalArgumentException.class, () -> service.query(
                new ZCodeModelCatalogRequest(null, null, builtin.toString(), badPersonal.toString(), true)));
        assertFalse(credError.getMessage().contains("top-secret-token"));
    }

    @Test
    void rejectsSymlinkConfigWhenHostAllowsCreatingSymlinks() throws Exception {
        Path builtin = write("builtin.json", BUILTIN_FIXTURE);
        Path personal = write("real_personal.json", "{\"schemaVersion\":1,\"config\":{}}");
        Path symlink = directory.resolve("link.json");
        try {
            Files.createSymbolicLink(symlink, personal);
        } catch (java.nio.file.FileSystemException | UnsupportedOperationException ex) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "当前运行环境无创建符号链接权限: " + ex.getMessage());
        }
        var service = new ZCodeModelCatalogService(new ZCodeCliClient(json), json);
        assertThrows(IllegalArgumentException.class, () -> service.query(
                new ZCodeModelCatalogRequest(null, null, builtin.toString(), symlink.toString(), true)));
    }

    @Test
    void springContainerWiresServiceWithoutAmbiguousConstructors() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.register(ZCodeCliClient.class, ZCodeModelCatalogService.class);
            context.refresh();
            assertNotNull(context.getBean(ZCodeModelCatalogService.class));
        }
    }

    private Path write(String name, String content) throws Exception {
        Path path = directory.resolve(name);
        Files.writeString(path, content);
        return path;
    }

    private static List<String> effortValues(List<ReasoningEffort> efforts) {
        return efforts.stream().map(ReasoningEffort::reasoningEffort).toList();
    }
}
