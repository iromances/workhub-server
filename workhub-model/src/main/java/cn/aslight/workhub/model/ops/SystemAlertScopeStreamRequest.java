package cn.aslight.workhub.model.ops;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 范围保存请求里的一个 LTS 日志流。只传 ID，不传名称和密钥（REQ-ac608c0d）。 */
public class SystemAlertScopeStreamRequest {

    @NotBlank(message = "日志组ID不能为空")
    @Size(max = 64, message = "日志组ID长度不能超过64")
    @Pattern(regexp = "[A-Za-z0-9-]+", message = "日志组ID只能是字母、数字和连字符")
    private String logGroupId;

    @NotBlank(message = "日志流ID不能为空")
    @Size(max = 64, message = "日志流ID长度不能超过64")
    @Pattern(regexp = "[A-Za-z0-9-]+", message = "日志流ID只能是字母、数字和连字符")
    private String logStreamId;

    public String getLogGroupId() {
        return logGroupId;
    }

    public void setLogGroupId(String logGroupId) {
        this.logGroupId = logGroupId;
    }

    public String getLogStreamId() {
        return logStreamId;
    }

    public void setLogStreamId(String logStreamId) {
        this.logStreamId = logStreamId;
    }
}
