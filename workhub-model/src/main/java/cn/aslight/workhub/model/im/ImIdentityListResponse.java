package cn.aslight.workhub.model.im;

import java.util.List;

/** GET /api/agents/integration/identities 的返回（REQ-f28567e3，Design 3.4）：已对应和待对应的平台用户。 */
public record ImIdentityListResponse(List<ImIdentityView> mapped, List<ImUnmappedIdentityView> unmapped) {
}
