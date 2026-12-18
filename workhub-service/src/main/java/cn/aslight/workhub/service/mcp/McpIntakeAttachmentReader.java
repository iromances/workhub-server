package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.service.attachment.IntakeZipReader;
import cn.aslight.workhub.service.intake.WecomApprovalAttachments;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/** 需求附件按需读取。每次都重新校验归属和文件完整性，无会话、无解压缓存。未录入需求清单的企微审批附件按审批编号校验归属。 */
final class McpIntakeAttachmentReader {
    static final int CHUNK_BYTES = 64 * 1024;

    private final AttachmentService attachments;
    private final AttachmentTextExtractionService extraction;
    private final ObjectMapper mapper;
    private WecomApprovalAttachments wecomAttachments;

    McpIntakeAttachmentReader(AttachmentService attachments, AttachmentTextExtractionService extraction,
                              ObjectMapper mapper) {
        this.attachments = attachments;
        this.extraction = extraction;
        this.mapper = mapper;
    }

    /** 未收录企微审批的附件归属校验由运行时装配（REQ-47e72fa4 v1.3）；没装配时这类附件读不了。 */
    void wire(WecomApprovalAttachments wecomAttachments) {
        this.wecomAttachments = wecomAttachments;
    }

    /** 只有本类构造的已脱敏结果可保留原件分块和哈希，避免对序列化后的数据二次替换。 */
    record Reply(ObjectNode fields) {}

    Reply read(JsonNode args, boolean download, McpExternalOutputMasker masker) {
        long id = number(args, "attachmentId", 1, Long.MAX_VALUE);
        Long intakeId = args.hasNonNull("intakeId") ? number(args, "intakeId", 1, Long.MAX_VALUE) : null;
        String approvalCode = args.hasNonNull("approvalCode") ? args.path("approvalCode").asText().trim() : null;
        McpAuthorizationService.requireOwnerLocator(download, intakeId, approvalCode);
        Integer index = args.has("entryIndex") ? (int) number(args, "entryIndex", 0, Integer.MAX_VALUE) : null;
        int offset = args.has("offset") ? (int) number(args, "offset", 0, Integer.MAX_VALUE) : 0;
        int max = download ? CHUNK_BYTES : Integer.MAX_VALUE;
        int limit = args.has("limit") ? (int) number(args, "limit", 1, max) : max;

        AttachmentService.AttachmentResource resource = attachments.loadAsResource(id);
        AttachmentEntity entity = resource.entity();
        String ownerApprovalCode = requireOwner(entity, intakeId, approvalCode);
        byte[] bytes = content(resource);
        String fileHash = entity.getFileSha256();
        if (fileHash == null || fileHash.isBlank()) {
            fileHash = AttachmentService.sha256(bytes);
        }
        if (args.has("expectedFileSha256") && !fileHash.equalsIgnoreCase(args.path("expectedFileSha256").asText())) {
            throw new IllegalArgumentException("附件版本不匹配，请从头读取");
        }

        String name = entity.getFileName();
        String type = entity.getContentType();
        // 部分上传端把 DOCX、XLSX 等也标记为 ZIP。有扩展名时优先按文件名解析。
        boolean zip = name != null && name.contains(".")
                ? name.toLowerCase(Locale.ROOT).endsWith(".zip")
                : "application/zip".equalsIgnoreCase(type) || "application/x-zip-compressed".equalsIgnoreCase(type);
        ObjectNode result = mapper.createObjectNode();
        result.put("attachmentId", id);
        if (ownerApprovalCode == null) {
            result.put("intakeId", entity.getBizId());
        } else {
            result.put("source", McpWecomApprovalFallback.SOURCE);
            result.put("approvalCode", ownerApprovalCode);
        }
        result.put("bizType", entity.getBizType());
        result.put("fileName", name);
        result.put("fileSize", bytes.length);
        result.put("contentType", type);

        String hash = fileHash;
        if (index != null) {
            if (!zip) {
                throw new IllegalArgumentException("仅 ZIP 附件支持 entryIndex");
            }
            IntakeZipReader.Member member = IntakeZipReader.read(bytes, index);
            result.set("entry", mapper.valueToTree(member.entry()));
            bytes = member.content();
            name = member.entry().name();
            name = name.substring(name.lastIndexOf('/') + 1);
            type = null;
            hash = AttachmentService.sha256(bytes);
        }

        if (download) {
            result = mask(result, masker);
            int end = page(result, offset, limit, bytes.length, "bytes");
            result.put("encoding", "base64");
            result.put("content", Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, offset, end)));
        } else if (zip && index == null) {
            List<IntakeZipReader.Entry> entries = IntakeZipReader.list(bytes);
            int end = page(result, offset, limit, entries.size(), "entries");
            result.put("fileType", "ZIP");
            result.put("image", false);
            result.set("entries", mapper.valueToTree(entries.subList(offset, end)));
            result.put("note", "指定 entryIndex 读取成员正文，或用 download_intake_attachment 获取原件。");
            result = mask(result, masker);
        } else {
            var context = new AttachmentService.AttachmentFileContext(id, entity.getBizType(), name, null, type,
                    bytes, (long) bytes.length, hash);
            result = text(result, context, offset, limit, masker);
        }
        result.put("fileSha256", fileHash);
        result.put("sha256", hash);
        return new Reply(result);
    }

    private ObjectNode text(ObjectNode result, AttachmentService.AttachmentFileContext context,
                            int offset, int limit, McpExternalOutputMasker masker) {
        var extracted = extraction.extractTextInMemory(context);
        result.put("fileType", extracted.fileType());
        result.put("image", extracted.image());
        if (extracted.note() != null) {
            result.put("note", extracted.note());
        }
        if (extracted.text() != null) {
            result.put("text", extracted.text());
        }
        result = mask(result, masker);
        if (result.hasNonNull("text")) {
            String full = result.get("text").asText();
            int total = full.codePointCount(0, full.length());
            int end = page(result, offset, limit, total, "codePoints");
            result.put("text", full.substring(full.offsetByCodePoints(0, offset), full.offsetByCodePoints(0, end)));
        } else if (offset != 0) {
            throw new IllegalArgumentException("该附件没有可分页正文");
        }
        return result;
    }

    /**
     * 校验附件归属（REQ-47e72fa4 v1.3）：需求附件按 intakeId 校验；未录入需求清单的企微审批附件没有需求 ID，
     * 按审批编号校验，返回所属同步单的审批编号；需求附件返回 null。
     */
    private String requireOwner(AttachmentEntity entity, Long intakeId, String approvalCode) {
        if (!WecomApprovalAttachments.owns(entity)) {
            if (approvalCode != null) {
                throw new IllegalArgumentException("附件不属于该审批编号");
            }
            McpAuthorizationService.requireIntakeAttachment(entity, intakeId);
            return null;
        }
        if (intakeId != null) {
            throw new IllegalArgumentException("附件不属于当前需求");
        }
        if (wecomAttachments == null) {
            throw new IllegalStateException("企微审批附件权限服务尚未就绪");
        }
        return wecomAttachments.require(entity, approvalCode).getApprovalCode();
    }

    private ObjectNode mask(ObjectNode fields, McpExternalOutputMasker masker) {
        return masker == null ? fields : masker.maskAttachmentFields(fields);
    }

    private int page(ObjectNode result, int offset, int limit, int total, String unit) {
        if (offset > total) {
            throw new IllegalArgumentException("offset 超出可读范围");
        }
        int end = offset + Math.min(total - offset, limit);
        result.put("offset", offset);
        result.put("unit", unit);
        result.put("total", total);
        result.put("nextOffset", end);
        result.put("complete", end == total);
        result.put("truncated", end < total);
        return end;
    }

    private byte[] content(AttachmentService.AttachmentResource resource) {
        if (resource.resource() instanceof ByteArrayResource memory) {
            return memory.getByteArray();
        }
        try {
            return resource.resource().getContentAsByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("附件内容读取失败", ex);
        }
    }

    private long number(JsonNode args, String field, long min, long max) {
        JsonNode value = args.path(field);
        if (value.isIntegralNumber() || value.isTextual()) {
            try {
                long parsed = Long.parseLong(value.asText().trim());
                if (parsed >= min && parsed <= max) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 拒绝溢出与小数，不把用户输入写入错误响应。
            }
        }
        throw new IllegalArgumentException("MCP 参数 " + field + " 必须为 " + min + " 至 " + max + " 之间的整数");
    }
}
