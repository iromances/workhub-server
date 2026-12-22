package cn.aslight.workhub.model.ticket;

import java.util.Locale;

/** 巡检概览、工单清单及状态计数共享的条件。当前选中的状态页签仅约束清单。 */
public record IterationTicketFilter(
        String businessLineCode, String environmentCode, String systemName, String severity, String sourceType,
        String owner, String keyword, String devOwner, boolean devUnassigned, boolean openOnly, boolean includeReleased) {

    public IterationTicketFilter {
        businessLineCode = trim(businessLineCode);
        environmentCode = code(environmentCode);
        systemName = trim(systemName);
        severity = code(severity);
        sourceType = code(sourceType);
        owner = trim(owner);
        keyword = trim(keyword);
        devOwner = trim(devOwner);
        devUnassigned = devUnassigned && devOwner == null;
    }

    public static IterationTicketFilter dashboard(String businessLineCode, String environmentCode, String sourceType,
                                                    boolean openOnly, boolean includeReleased) {
        return new IterationTicketFilter(businessLineCode, environmentCode, null, null, sourceType,
                null, null, null, false, openOnly, includeReleased);
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String code(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }
}
