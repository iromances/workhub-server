package cn.aslight.workhub.model.im;

import java.util.List;

/** IM 接入管理页的绑定列表（REQ-f28567e3，Design 3.4）：GET /api/agents/im/bindings。 */
public record ImBindingListResponse(List<ImBindingListItem> items) {
}
