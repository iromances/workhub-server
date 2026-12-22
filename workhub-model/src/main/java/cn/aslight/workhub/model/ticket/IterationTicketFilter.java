package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;
import java.util.Locale;

/** 巡检概览、工单清单及状态计数共享的条件。当前选中的状态页签仅约束清单。 */
public record IterationTicketFilter(
        String businessLineCode, String environmentCode, String systemName, String severity, String sourceType,
        String owner, String keyword, String devOwner, boolean devUnassigned, boolean openOnly, boolean includeReleased,
        String nature, String handlingStatus, boolean overdue, LocalDateTime asOf) {

    public static final String ZONE = "Asia/Shanghai";
    public static final String SCOPE_VERSION = "ticket-v1.17";

    public IterationTicketFilter(String businessLineCode, String environmentCode, String systemName, String severity,
                                 String sourceType, String owner, String keyword, String devOwner, boolean devUnassigned,
                                 boolean openOnly, boolean includeReleased) {
        this(businessLineCode, environmentCode, systemName, severity, sourceType, owner, keyword, devOwner,
                devUnassigned, openOnly, includeReleased, null, null, false, null);
    }

    public IterationTicketFilter {
        businessLineCode = trim(businessLineCode);
        environmentCode = code(environmentCode);
        systemName = trim(systemName);
        severity = code(severity);
        nature = code(nature);
        handlingStatus = code(handlingStatus);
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

    public IterationTicketFilter withHandling(String nature, String status, boolean overdue, LocalDateTime at) {
        return new IterationTicketFilter(businessLineCode, environmentCode, systemName, severity, sourceType, owner,
                keyword, devOwner, devUnassigned, openOnly, includeReleased, nature, status, overdue, at);
    }

    public IterationTicketFilter at(LocalDateTime now) {
        LocalDateTime cutoff = asOf == null || asOf.isAfter(now) ? now : asOf;
        return withHandling(nature, handlingStatus, overdue, cutoff);
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String code(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }
}
