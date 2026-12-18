package cn.aslight.workhub.model.system;

import java.util.List;

/**
 * 企微通讯录一轮同步的结果摘要。dryRun 为 true 时只含计划，没有写库。
 */
public record WecomSyncResponse(boolean dryRun,
                                int departmentCount,
                                int memberCount,
                                int created,
                                int disabled,
                                int suggestedLinks,
                                List<String> warnings,
                                List<Preview> preview) {

    /**
     * 将要或已经发生的变化，最多列若干条。action 取 CREATE（自动建号）、DISABLE（停用）、SUGGEST_LINK（建议关联到现有账号）、
     * MANUAL（与未关联账号同名但无法确定对应关系，需手工关联）、WOULD_DISABLE（触发了保护线，本轮没有停用）。
     */
    public record Preview(String userid, String name, String action) {
    }
}
