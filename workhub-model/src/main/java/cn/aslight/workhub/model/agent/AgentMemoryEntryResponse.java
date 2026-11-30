package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/** 记忆条目视图（REQ-5e0a9e11 T-06）：MEMORY.md 索引文件不作为条目。 */
public record AgentMemoryEntryResponse(String name, String description, String type, String content,
                                       long sizeBytes, LocalDateTime updatedAt) {

    /** 新建记忆条目请求：name 须匹配 ^[A-Za-z0-9_-]+$（文件名即 name.md）。 */
    public record CreateRequest(@NotBlank @Size(max = 100) String name,
                                @Size(max = 500) String description,
                                @Size(max = 64) String type,
                                @NotBlank String content) {
    }

    /** 修改记忆条目请求：按 name 定位文件并保留文件名，请求体为完整条目 {description,type,content}。 */
    public record UpdateRequest(@Size(max = 500) String description,
                                @Size(max = 64) String type,
                                @NotBlank String content) {
    }
}
