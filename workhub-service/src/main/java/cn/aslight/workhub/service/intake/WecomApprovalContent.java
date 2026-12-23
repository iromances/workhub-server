package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 企微审批单的正文（REQ-47e72fa4 v1.2、v1.3）：提单部门、表单字段、审批意见、流程备注、附件。
 * 同步任务读企微详情后按这里解析并落库，MCP 回退从同步表读；页面预览与收录实时读企微时也走这里，两边口径一致。
 * 只保留展示值：不含企业标识和应用密钥。素材标识只出现在同步表保存的 {@link StoredAttachment} 里（用来去重与补下载），
 * 对外的 {@link WecomApproval.Content} 不带。
 */
final class WecomApprovalContent {
    static final String SYNCED = "SYNCED";
    static final String FAILED = "FAILED";
    static final String PENDING = "PENDING";
    static final String OVERSIZED = "OVERSIZED";
    static final String OVERSIZED_NOTE = "文件过大，未下载，请到企微审批原单查看（企微错误码 830002）";
    private static final String LEGACY_DOWNLOAD_ERROR = "企微审批数据不可用或无权访问，请核对单据和应用权限";
    /** 同一个附件最多尝试下载的次数，用完不再自动重试。 */
    static final int MAX_ATTEMPTS = 3;
    /** 附件下载失败后隔这么久再试一次（秒）。 */
    static final long RETRY_DELAY_SECONDS = 3600;
    private static final ObjectMapper JSON = new ObjectMapper();

    private WecomApprovalContent() {
    }

    /** 页面预览与收录用：附件只有文件名，文件在收录时才从企微下载。数据格式异常时抛 IllegalArgumentException。 */
    static WecomApproval.Content parse(JsonNode info, WecomApprovalParser.Parsed parsed, WecomApprovalAccess access,
                                      WecomApprovalAccess.Scope scope) {
        List<WecomApproval.Attachment> names = new ArrayList<>(parsed.media().size());
        for (WecomApprovalParser.Media media : parsed.media()) {
            names.add(new WecomApproval.Attachment(
                    safeName(media.filename(), "附件" + (names.size() + 1)), null, null, null, PENDING, null));
        }
        return new WecomApproval.Content(department(info, parsed, access, scope), fields(parsed), parsed.opinions(),
                parsed.comments(), List.copyOf(names));
    }

    /**
     * 同步任务用：每个附件记下素材标识，待下载。文件名过长只让这一个附件失败，不影响其余正文。
     * 企微返回的数据格式异常时抛 IllegalArgumentException。
     */
    static Stored stored(JsonNode info, WecomApprovalParser.Parsed parsed, WecomApprovalAccess access,
                         WecomApprovalAccess.Scope scope) {
        List<StoredAttachment> attachments = new ArrayList<>(parsed.media().size());
        for (WecomApprovalParser.Media media : parsed.media()) {
            String fallback = "附件" + (attachments.size() + 1);
            try {
                attachments.add(StoredAttachment.toDownload(media.id(), safeName(media.filename(), fallback)));
            } catch (IllegalArgumentException ex) {
                // 文件名过长企微那边不会自己变好，不必再试。
                attachments.add(StoredAttachment.toDownload(media.id(), fallback).gaveUp(ex.getMessage()));
            }
        }
        return new Stored(department(info, parsed, access, scope), fields(parsed), parsed.opinions(), parsed.comments(),
                List.copyOf(attachments));
    }

    private static String department(JsonNode info, WecomApprovalParser.Parsed parsed, WecomApprovalAccess access,
                                     WecomApprovalAccess.Scope scope) {
        // 提单部门的显示名：管理员维护的映射优先，其次企微通讯录里的部门名称，最后才是企微详情里直接给的部门名。
        return access.displayName(scope, "department", info.path("applyer").path("partyid").asString(""),
                parsed.department());
    }

    private static List<IntakeStructuredField> fields(WecomApprovalParser.Parsed parsed) {
        List<IntakeStructuredField> fields = new ArrayList<>(parsed.fields().size());
        for (WecomApprovalParser.Field field : parsed.fields()) {
            fields.add(new IntakeStructuredField(field.label(), field.value()));
        }
        return List.copyOf(fields);
    }

    static String toJson(Stored stored) {
        return JSON.writeValueAsString(stored);
    }

    /** 同步表里的正文只会由 toJson 写入；读不出来说明数据被改过，不猜测内容。v1.2 只存了附件文件名，按待下载处理。 */
    static Stored fromJson(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            JsonNode attachments = node.path("attachments");
            if (attachments.isArray()) {
                ArrayNode normalized = JSON.createArrayNode();
                boolean nameOnly = false;
                for (JsonNode item : attachments) {
                    if (item.isString()) {
                        nameOnly = true;
                        normalized.addObject().put("fileName", item.asString()).put("status", PENDING).put("note", "附件尚未同步")
                                .put("attempts", 0);
                    } else {
                        normalized.add(item);
                    }
                }
                if (nameOnly) {
                    return JSON.treeToValue(((ObjectNode) node).deepCopy().set("attachments", normalized), Stored.class);
                }
            }
            return JSON.treeToValue(node, Stored.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("企微审批同步记录的正文无法解析", ex);
        }
    }

    /** 文件名只留最后一段路径并去掉控制字符；为空时用兜底名。 */
    static String safeName(String filename, String fallback) {
        if (filename == null || filename.isBlank()) {
            return fallback;
        }
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            return fallback;
        }
        if (name.length() > 255) {
            throw new IllegalArgumentException("企微附件文件名过长，请核对原单");
        }
        return name;
    }

    /** 企微响应头中的文件名仅作参考，不回显素材标识。fallback 可为 null。 */
    static String safeMediaName(String name, String mediaId, String fallback) {
        try {
            String safe = safeName(name, null);
            return safe == null || safe.equals(mediaId) || (mediaId != null && mediaId.length() >= 8 && safe.contains(mediaId))
                    ? fallback : safe;
        } catch (IllegalArgumentException tooLong) {
            return fallback;
        }
    }

    /**
     * 同步表保存的正文。比对外结构多记每个附件的素材标识，用来去重与补下载；只在服务端使用，
     * 经 {@link #toPublic()} 去掉素材标识后才能对外。
     */
    record Stored(String department, List<IntakeStructuredField> fields, List<String> opinions, List<String> comments,
                  List<WecomApprovalContent.StoredAttachment> attachments) {

        WecomApproval.Content toPublic() {
            return new WecomApproval.Content(department, fields, opinions, comments,
                    attachments.stream().map(WecomApprovalContent.StoredAttachment::toPublic).toList());
        }

        /** 企微明确拒绝下载的大附件与耗尽重试的附件均不再自动重试，不视为原件已同步。 */
        WecomApproval.ContentStatus status() {
            boolean retryable = false;
            boolean exhausted = false;
            for (WecomApprovalContent.StoredAttachment attachment : attachments) {
                if (PENDING.equals(attachment.status())) {
                    return WecomApproval.ContentStatus.PENDING;
                }
                if (FAILED.equals(attachment.status()) && attachment.attempts() < MAX_ATTEMPTS) {
                    retryable = true;
                } else if (FAILED.equals(attachment.status()) || OVERSIZED.equals(attachment.status())) {
                    exhausted = true;
                }
            }
            return retryable ? WecomApproval.ContentStatus.PARTIAL
                    : exhausted ? WecomApproval.ContentStatus.INCOMPLETE : WecomApproval.ContentStatus.SYNCED;
        }

        List<WecomApprovalContent.StoredAttachment> toDownload() {
            return attachments.stream().filter(attachment -> PENDING.equals(attachment.status())).toList();
        }

        /** 已入库、但详情里已不再引用的附件。 */
        List<WecomApprovalContent.StoredAttachment> orphaned(List<String> mediaIds) {
            return attachments.stream()
                    .filter(attachment -> SYNCED.equals(attachment.status()) && !mediaIds.contains(attachment.mediaId()))
                    .toList();
        }

        /** 还有可重试的失败附件时，最早可以重试的时间（秒）；没有时为 null。 */
        Long retryAt() {
            long earliest = Long.MAX_VALUE;
            for (WecomApprovalContent.StoredAttachment attachment : attachments) {
                if (FAILED.equals(attachment.status()) && attachment.attempts() < MAX_ATTEMPTS
                        && attachment.failedAt() != null) {
                    earliest = Math.min(earliest, attachment.failedAt());
                }
            }
            return earliest == Long.MAX_VALUE ? null : earliest + RETRY_DELAY_SECONDS;
        }

        /**
         * 以本次解析为准，同一素材已入库或已确认 830002 时不重复下载。
         * 其他失败按详情变化和重试间隔处理，旧版未区分具体错误码的失败另补试一次。
         */
        Stored keepSynced(Stored previous, boolean detailChanged, boolean retryDue) {
            if (previous == null) {
                return this;
            }
            List<WecomApprovalContent.StoredAttachment> merged = new ArrayList<>(attachments.size());
            for (WecomApprovalContent.StoredAttachment attachment : attachments) {
                WecomApprovalContent.StoredAttachment kept = null;
                for (WecomApprovalContent.StoredAttachment old : previous.attachments()) {
                    if (old.mediaId() != null && old.mediaId().equals(attachment.mediaId())) {
                        kept = old;
                        break;
                    }
                }
                merged.add(kept == null ? attachment : kept.followUp(detailChanged, retryDue));
            }
            return new Stored(department, fields, opinions, comments, List.copyOf(merged));
        }

        Stored with(List<WecomApprovalContent.StoredAttachment> attachments) {
            return new Stored(department, fields, opinions, comments, List.copyOf(attachments));
        }

        /** 只换提单部门，其余照旧（REQ-c90e9b73：部门解析出来后替换正文里的待核实）。 */
        Stored withDepartment(String department) {
            return new Stored(department, fields, opinions, comments, attachments);
        }
    }
    /** 同步表里的一个附件。attempts 是已尝试下载的次数，failedAt 是最近一次下载失败的时间（秒）。 */
    record StoredAttachment(String mediaId, String fileName, Long attachmentId, Long fileSize, String fileSha256,
                            String status, String note, int attempts, Long failedAt) {

        static StoredAttachment toDownload(String mediaId, String fileName) {
            return new StoredAttachment(mediaId, fileName, null, null, null, PENDING, null, 0, null);
        }

        WecomApproval.Attachment toPublic() {
            return new WecomApproval.Attachment(fileName, attachmentId, fileSize, fileSha256, status, note);
        }

        StoredAttachment failed(String reason, long at) {
            return new StoredAttachment(mediaId, fileName, null, null, null, FAILED, reason, attempts + 1, at);
        }

        /** 不值得再试的失败（比如超出大小上限）：直接记为尝试次数用完。 */
        StoredAttachment gaveUp(String reason) {
            return new StoredAttachment(mediaId, fileName, null, null, null, FAILED, reason, MAX_ATTEMPTS, null);
        }

        StoredAttachment oversized(String name) {
            return new StoredAttachment(mediaId, name, null, null, null, OVERSIZED, OVERSIZED_NOTE, attempts + 1, null);
        }

        StoredAttachment downloaded(Long attachmentId, String storedFileName, Long fileSize, String fileSha256) {
            return new StoredAttachment(mediaId, storedFileName, attachmentId, fileSize, fileSha256, SYNCED, null, attempts,
                    null);
        }

        /** 上一次已入库的沿用原样；上一次失败或没轮到的，详情变了或到了重试时间才转回待下载。 */
        StoredAttachment followUp(boolean detailChanged, boolean retryDue) {
            if (SYNCED.equals(status) || OVERSIZED.equals(status)) {
                return this;
            }
            if (FAILED.equals(status) && !detailChanged) {
                // 只有精确匹配的旧提示在正常复读时补试。补试再失败会记为第 4 次，不能重复激活。
                boolean legacy = attempts == MAX_ATTEMPTS && LEGACY_DOWNLOAD_ERROR.equals(note);
                if (!legacy && !(retryDue && attempts < MAX_ATTEMPTS)) {
                    return this;
                }
            }
            return new StoredAttachment(mediaId, fileName, null, null, null, PENDING, null, detailChanged ? 0 : attempts, null);
        }
    }
}
