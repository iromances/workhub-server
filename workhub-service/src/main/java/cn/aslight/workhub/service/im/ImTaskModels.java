package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImGroupSettingMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse.Model;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.im.AgentImGroupSettingEntity;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService.Selection;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.im.ImAgentSettings.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 平台任务用哪个模型（REQ-f28567e3 T-09，Design 3.6「模型」「群内切换模型」）。
 *
 * <p>发起一轮时的取值顺序是群设置 → 员工自己的模型 → {@code agent.integration.defaultModel}。会话级换模型只对命令行接入的数字员工有效，
 * 而且只能换到它自己那个接入上的模型；群设置解析不成立（模型下架了、换了接入、员工改成 API 接入）时退回员工自己的模型，
 * 不让任务卡住。这里的方法不向外抛解析失败，返回 null 就是「沿用员工自己的模型」。
 *
 * <p>群内切换模型：触发消息是「/模型 名称」时不发起轮次。先看发起人是不是归属人（别人发的一律回「只有分身主人可以切换」，
 * 也不为他去查模型目录），再校验模型在目录里、在这个员工当前的接入上，然后写群设置。
 * {@code AgentConfigurationModelService.resolve} 按模型目录里的显示名取模型，所以群设置里记的也是显示名。
 */
@Component
public class ImTaskModels {

    /** /模型 后面没写名称。 */
    static final String CODE_USAGE = "MODEL_USAGE";
    /** 名称在模型目录里找不到。 */
    static final String CODE_UNKNOWN = "MODEL_UNKNOWN";
    /** 发起人不是归属人。 */
    static final String CODE_NOT_OWNER = "MODEL_SWITCH_DENIED";
    /** 数字员工不是命令行接入，不支持换模型。 */
    static final String CODE_UNSUPPORTED = "MODEL_SWITCH_UNSUPPORTED";
    /** 模型不在这个数字员工当前的接入上。 */
    static final String CODE_NOT_ON_PROVIDER = "MODEL_NOT_ON_PROVIDER";
    /** 取不到模型目录（接入在查命令行时失败等）。 */
    static final String CODE_UNAVAILABLE = "MODEL_CATALOG_UNAVAILABLE";
    /** 认不出所在的群，没处保存群设置。 */
    static final String CODE_NO_GROUP = "MODEL_GROUP_UNKNOWN";
    static final String NOT_OWNER_MESSAGE = "只有分身主人可以切换分身在群里使用的模型";
    private static final int NAME_LENGTH = 64;
    private static final int LIST_LENGTH = 300;
    private static final String CLI = "CLI";
    private static final Logger log = LoggerFactory.getLogger(ImTaskModels.class);

    private final AgentImGroupSettingMapper groupSettings;
    private final AgentConfigurationModelService models;
    private final AiProviderConfigService providers;
    private final ImAgentSettings settings;
    private final ObjectMapper json;

    @Autowired
    public ImTaskModels(AgentImGroupSettingMapper groupSettings, AgentConfigurationModelService models,
                        AiProviderConfigService providers, ImAgentSettings settings, ObjectMapper json) {
        this.groupSettings = groupSettings;
        this.models = models;
        this.providers = providers;
        this.settings = settings;
        this.json = json;
    }

    /**
     * 群内切换模型的结果。switched 为真时 model 是切到的模型、text 是发到群里的确认；
     * 否则 code 记在任务上（交回接入平台时据此选失败原因），text 是发到群里的原因。
     */
    public record Outcome(boolean switched, String model, String code, String text) {
        static Outcome switched(String model) {
            return new Outcome(true, model, null, "已切换为 " + model + "，本群下一轮生效");
        }

        static Outcome refused(String code, String text) {
            return new Outcome(false, null, code, text);
        }
    }

    /** 这一轮该用的模型；null 表示沿用员工自己的模型。任何一步不成立都退回，不抛错。 */
    public Selection forTurn(Long bindingId, String imGroupId, AgentDefinitionEntity agent) {
        AgentConfiguration configuration = configuration(agent);
        if (bindingId != null && !blank(imGroupId)) {
            AgentImGroupSettingEntity setting = groupSettings.findByBindingAndGroup(bindingId, imGroupId);
            if (setting != null && !blank(setting.getModel())) {
                Selection chosen = resolveFor(setting.getModel(), setting.getReasoningLevel(), configuration);
                if (chosen != null) return chosen;
                log.info("会话里设置的模型这个员工用不上，这一轮退回员工自己的模型. agentId={}, platformGroupId={}", agent.id(), imGroupId);
            }
        }
        if (!blank(configuration.model())) return null;
        return defaultModel(configuration, settings.current());
    }

    /**
     * 处理「/模型 名称」：能切就写群设置并返回确认，不能切返回原因。requested 是指令里的名称（可以是空的）。
     * 归属人按 WorkHub 账号比，不分大小写。
     */
    public Outcome switchModel(Long bindingId, String imGroupId, AgentDefinitionEntity agent, String requester,
                               String requested, LocalDateTime now) {
        if (agent == null) return Outcome.refused(CODE_UNAVAILABLE, "这个分身对应的数字员工已经不存在，没法切换模型");
        if (requester == null || !agent.ownerName().equalsIgnoreCase(requester)) {
            return Outcome.refused(CODE_NOT_OWNER, NOT_OWNER_MESSAGE);
        }
        if (bindingId == null || blank(imGroupId)) return Outcome.refused(CODE_NO_GROUP, "认不出这条指令是在哪个群里发的，没法保存模型设置");
        AgentConfiguration configuration = configuration(agent);
        AiProviderConfigEntity provider;
        AgentConfigurationModelsResponse catalog;
        try {
            provider = providers.requireExisting(configuration.providerConfigId());
            catalog = models.options(agent.id(), false, requester);
        } catch (RuntimeException unavailable) {
            // 接入不存在，或者查模型目录失败（要问各接入的命令行，预算 40 秒）：原因类型记日志，不往群里带
            log.warn("会话内切换模型：取不到模型目录. agentId={}, errorType={}", agent.id(), unavailable.getClass().getSimpleName());
            return Outcome.refused(CODE_UNAVAILABLE, "暂时取不到可用的模型列表，请稍后再试");
        }
        if (!CLI.equalsIgnoreCase(provider.getChannelType())) {
            return Outcome.refused(CODE_UNSUPPORTED, "这个数字员工不是命令行接入，不支持在群里切换模型");
        }
        String name = requested == null ? "" : requested.strip();
        if (name.isEmpty()) return Outcome.refused(CODE_USAGE, "用法：/模型 <模型名称>。可用的模型：" + names(catalog));
        Model match = find(catalog.models(), name);
        if (match == null) {
            return Outcome.refused(CODE_UNKNOWN, "没有名为「" + ImBindingService.clip(name, NAME_LENGTH) + "」的模型。可用的模型：" + names(catalog));
        }
        Selection selection;
        try {
            selection = models.resolve(match.name(), match.defaultReasoningLevel(), configuration);
        } catch (RuntimeException unavailable) {
            log.warn("会话内切换模型：模型解析不成立. agentId={}, model={}", agent.id(), match.name());
            return Outcome.refused(CODE_UNAVAILABLE, "模型「" + match.name() + "」暂时不可用，请稍后再试");
        }
        if (!Objects.equals(selection.providerConfigId(), configuration.providerConfigId())) {
            return Outcome.refused(CODE_NOT_ON_PROVIDER, "模型「" + match.name() + "」不在该数字员工当前的 AI 接入上，不能切换");
        }
        AgentImGroupSettingEntity entity = new AgentImGroupSettingEntity();
        entity.setBindingId(bindingId);
        entity.setImGroupId(imGroupId);
        entity.setModel(match.name());
        entity.setReasoningLevel(match.defaultReasoningLevel());
        entity.setUpdatedBy(requester);
        entity.setUpdatedAt(now);
        groupSettings.upsert(entity);
        return Outcome.switched(match.name());
    }

    /** 目录里与 name 对应的模型：显示名完全相同（不分大小写）；或一方带「供应商/」前缀、另一方不带时，模型名相同。 */
    static Model find(List<Model> models, String name) {
        if (models == null || name == null) return null;
        String wanted = name.strip();
        for (Model model : models) {
            if (model.name() != null && model.name().equalsIgnoreCase(wanted)) return model;
        }
        if (wanted.contains("/")) {
            String tail = wanted.substring(wanted.lastIndexOf('/') + 1);
            for (Model model : models) {
                // 带前缀的写法只认目录里不带前缀的显示名，免得切到别的供应商的同名模型
                if (model.name() != null && !model.name().contains("/") && model.name().equalsIgnoreCase(tail)) return model;
            }
            return null;
        }
        for (Model model : models) {
            String candidate = model.name() == null ? "" : model.name();
            if (candidate.contains("/") && candidate.substring(candidate.lastIndexOf('/') + 1).equalsIgnoreCase(wanted)) return model;
        }
        return null;
    }

    /** 把一个模型名解析到这个员工的接入上：只对命令行接入、且解析出来就在它自己接入上的才算数。 */
    private Selection resolveFor(String model, String level, AgentConfiguration configuration) {
        if (blank(model) || !cliChannel(configuration)) return null;
        try {
            Selection selection = models.resolve(model, level, configuration);
            return selection != null && Objects.equals(selection.providerConfigId(), configuration.providerConfigId())
                    ? selection : null;
        } catch (RuntimeException unavailable) {
            // 目录里没有这个组合，或者推理强度没给；也可能是查目录超时
            log.info("平台任务要用的模型解析不成立，退回员工自己的模型. providerConfigId={}, errorType={}",
                    configuration.providerConfigId(), unavailable.getClass().getSimpleName());
            return null;
        }
    }

    /** 员工自己没有模型时才用得上：把配置里的默认模型解析到这个员工的接入上。配置值可以是完整标识（供应商/模型），也可以只有模型名。 */
    private Selection defaultModel(AgentConfiguration configuration, Settings config) {
        String model = config.defaultModel();
        if (blank(model)) return null;
        Selection direct = resolveFor(model, config.defaultReasoningLevel(), configuration);
        if (direct != null) return direct;
        int slash = model.indexOf('/');
        if (slash < 0) return null;
        Selection byName = resolveFor(model.substring(slash + 1), config.defaultReasoningLevel(), configuration);
        // 同名模型可能来自别的接入：解析出来的完整标识要与配置的一致才算
        return byName != null && byName.model().equalsIgnoreCase(model) ? byName : null;
    }

    private boolean cliChannel(AgentConfiguration configuration) {
        try {
            AiProviderConfigEntity provider = providers.getEnabledById(configuration.providerConfigId());
            return provider != null && CLI.equalsIgnoreCase(provider.getChannelType());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private AgentConfiguration configuration(AgentDefinitionEntity agent) {
        return json.readValue(agent.configurationJson(), AgentConfiguration.class);
    }

    /** 可用模型的名字，截到 300 字；目录只取到一部分时注明。 */
    private static String names(AgentConfigurationModelsResponse catalog) {
        List<String> names = catalog.models().stream().map(Model::name).filter(Objects::nonNull).distinct().toList();
        if (names.isEmpty()) return "（没有可用的模型，请在 WorkHub 里核对这个数字员工的 AI 接入）";
        String joined = ImBindingService.clip(String.join("、", names), LIST_LENGTH);
        return catalog.partial() ? joined + "（部分接入的模型列表暂时取不到）" : joined;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
