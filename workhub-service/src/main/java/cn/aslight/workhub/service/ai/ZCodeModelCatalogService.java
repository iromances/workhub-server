package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.CodexModelCatalogResponse;
import cn.aslight.workhub.model.ai.ZCodeModelCatalogRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;

/** 与 Codex 共用目录响应形状；直接读取本机 ZCode 内置与个人配置计算可用模型与推理强度，不拉起 CLI 子进程、不缓存认证材料。 */
@Service
public class ZCodeModelCatalogService {
    private final ZCodeCliClient client;

    @Autowired
    public ZCodeModelCatalogService(ZCodeCliClient client, ObjectMapper json) {
        this.client = client;
    }

    public CodexModelCatalogResponse query(ZCodeModelCatalogRequest request) {
        try {
            var source = client.loadCatalogConfig(request.provider());
            var models = ZCodeModelCatalogParser.parse(source.builtin(), source.personal(), source.entitledAccountProviders());
            return new CodexModelCatalogResponse(models, Instant.now(), false);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取 ZCode 配置文件，请检查安装位置与配置路径");
        }
    }
}
