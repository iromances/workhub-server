package cn.aslight.workhub.model.mcp;

import jakarta.validation.constraints.NotNull;

/** 对已保存的目标做只读探测：核对命名空间可读，并逐个核对已登记的工作负载是否存在。 */
public class McpK8sTargetConnectionTestRequest {

    @NotNull
    private Long targetId;

    public Long getTargetId() {
        return targetId;
    }

    public void setTargetId(Long targetId) {
        this.targetId = targetId;
    }
}
