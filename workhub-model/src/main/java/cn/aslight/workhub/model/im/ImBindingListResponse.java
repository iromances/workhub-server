package cn.aslight.workhub.model.im;

import java.util.List;

/** Agent 接入管理页的绑定列表（REQ-f28567e3，Design 3.4）：GET /api/agents/integration/bindings。 */
public record ImBindingListResponse(List<ImBindingListItem> items) {
}
