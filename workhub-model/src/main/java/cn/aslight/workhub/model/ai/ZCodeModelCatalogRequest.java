package cn.aslight.workhub.model.ai;

import jakarta.validation.constraints.Size;

/** ZCode 模型目录查询；cliCommand 留空或填 zcode 时由运行机器定位已安装的 ZCode。 */
public record ZCodeModelCatalogRequest(
        @Size(max = 1000) String cliCommand,
        @Size(max = 1000) String cliRuntimeCommand,
        @Size(max = 1000) String cliBuiltinConfigPath,
        @Size(max = 1000) String cliPersonalConfigPath,
        Boolean forceRefresh) {
    public AiProviderConfigEntity provider() {
        var provider = new AiProviderConfigEntity();
        provider.setCliCommand(cliCommand);
        provider.setCliRuntimeCommand(cliRuntimeCommand);
        provider.setCliBuiltinConfigPath(cliBuiltinConfigPath);
        provider.setCliPersonalConfigPath(cliPersonalConfigPath);
        return provider;
    }
}
