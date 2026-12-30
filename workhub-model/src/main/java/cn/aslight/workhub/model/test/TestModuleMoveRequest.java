package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotNull;

/**
 * 模块移动（REQ-e28a2785）：换到另一个父节点下，可以是同一棵树里的任何节点，也可以移回顶层（{@code parentId} 为 0）。
 */
public record TestModuleMoveRequest(@NotNull Long parentId,
                                    @NotNull Long expectedVersion) {
}
