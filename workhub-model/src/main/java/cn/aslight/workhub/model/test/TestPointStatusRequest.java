package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 测试点的确认、忽略、改回待确认（REQ-e28a2785）。可以一条，也可以一批。
 */
public record TestPointStatusRequest(@NotEmpty @Size(max = 1000) List<Long> pointIds,
                                     @NotBlank @Size(max = 16) String status) {
}
