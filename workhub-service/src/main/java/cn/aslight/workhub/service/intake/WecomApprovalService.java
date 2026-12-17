package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.service.intake.WecomApprovalAccess.Scope;
import cn.aslight.workhub.service.intake.WecomApprovalClient.Download;
import cn.aslight.workhub.service.intake.WecomApprovalParser.Media;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 查询和下载均在写事务之外进行，保存时只信任本次从企微重新取得的数据。 */
@Service
public class WecomApprovalService {
    private static final int MB = 1024 * 1024;
    private static final long DAY = 86400;
    private static final String UNAVAILABLE = "审批单不存在、无权访问或状态不支持导入";
    private final WecomApprovalClient client;
    private final WecomApprovalAccess access;
    private final IntakeMapper mapper;
    private final IntakeService intake;
    private final Map<String, Cursor> pages = new LinkedHashMap<>();

    public WecomApprovalService(WecomApprovalClient client, WecomApprovalAccess access, IntakeMapper mapper,
                                IntakeService intake) {
        this.client = client;
        this.access = access;
        this.mapper = mapper;
        this.intake = intake;
    }

    public WecomApproval.Page search(WecomApproval.Search request, String operator) {
        Scope scope = access.require(operator);
        String type = request.templateType() == null ? "" : request.templateType().trim();
        if (!type.isEmpty() && !scope.templates().containsKey(type)) {
            throw new IllegalArgumentException("当前审批模板未启用");
        }
        long now = Instant.now().getEpochSecond();
        Cursor cursor = pageStart(request, operator, scope, type, now);
        List<WecomApproval.Summary> items = new ArrayList<>();
        Map<String, String> next = new LinkedHashMap<>();
        var seen = new HashSet<String>();
        int limit = 10 / cursor.tokens().size();
        for (var entry : cursor.tokens().entrySet()) {
            String template = scope.templates().get(entry.getKey());
            var batch = client.list(scope.corpId(), scope.secret(), template, cursor.start(), cursor.end(),
                    entry.getValue(), limit);
            for (String code : batch.codes().stream().limit(limit).toList()) {
                if (!seen.add(code) || !validCode(code)) {
                    continue;
                }
                JsonNode info = client.detail(scope.corpId(), scope.secret(), code);
                long time = info.path("apply_time").asLong(0);
                if (time < cursor.start() || time > cursor.end() || !eligible(info, code, template)) {
                    continue;
                }
                var item = summary(scope, info, entry.getKey(), WecomApprovalParser.parse(info));
                if (cursor.alreadyImported() == null || cursor.alreadyImported() == item.alreadyImported()) {
                    items.add(item);
                }
            }
            String token = batch.nextCursor();
            if (token != null && !token.isBlank() && !token.equals(entry.getValue())) {
                next.put(entry.getKey(), token);
            }
        }
        items.sort(Comparator.comparingLong(WecomApproval.Summary::applyTime).reversed());
        return new WecomApproval.Page(items, next.isEmpty() ? null : savePage(new Cursor(operator, scope.corpId(),
                scope.templates(), type, cursor.alreadyImported(), cursor.start(), cursor.end(), Map.copyOf(next), now + 900)));
    }

    /** 游标绑定用户、企业、模板、收录状态和时间段，不允许浏览器指定企微游标。 */
    private synchronized Cursor pageStart(WecomApproval.Search request, String operator, Scope scope,
                                          String type, long now) {
        pages.values().removeIf(page -> page.expires() <= now);
        if (request.cursor() != null && !request.cursor().isBlank()) {
            Cursor page = pages.get(request.cursor());
            if (page == null || !operator.equals(page.operator()) || !scope.corpId().equals(page.corpId())
                    || !scope.templates().equals(page.templates()) || !type.equals(page.type())
                    || !Objects.equals(request.alreadyImported(), page.alreadyImported())
                    || (request.startTime() != null && request.startTime() != page.start())
                    || (request.endTime() != null && request.endTime() != page.end())) {
                throw new IllegalArgumentException("列表已过期，请重新查询");
            }
            return page;
        }
        long end = request.endTime() == null ? now : request.endTime();
        long start = request.startTime() == null ? end - 7 * DAY : request.startTime();
        if (start <= 0 || end <= start || end - start > 31 * DAY) {
            throw new IllegalArgumentException("请选择不超过 31 天的有效时间范围");
        }
        Map<String, String> tokens = new LinkedHashMap<>();
        for (String selected : scope.templates().keySet()) {
            if (type.isEmpty() || type.equals(selected)) {
                tokens.put(selected, "");
            }
        }
        return new Cursor(operator, scope.corpId(), scope.templates(), type, request.alreadyImported(),
                start, end, tokens, now + 900);
    }

    private synchronized String savePage(Cursor page) {
        if (pages.size() >= 1024) {
            pages.remove(pages.keySet().iterator().next());
        }
        String id = UUID.randomUUID().toString();
        pages.put(id, page);
        return id;
    }

    public WecomApproval.Preview preview(String code, String operator) {
        return load(access.require(operator), code).preview();
    }

    public IntakeDetailResponse importApproval(WecomApproval.Import request, String operator) {
        Scope scope = access.require(operator);
        intake.validateApprovalAssignment(request);
        Source source = load(scope, request.approvalCode());
        if (source.preview().summary().alreadyImported()) {
            throw new IllegalArgumentException("该审批单已录入或已删除，请先核对历史记录");
        }
        if (!source.preview().fingerprint().equals(request.fingerprint())) {
            throw new IllegalArgumentException("审批单内容或状态已变化，请重新预览");
        }
        List<Download> files = download(scope, source);
        try {
            return intake.saveApproval(request, operator, source, files);
        } catch (DuplicateKeyException duplicate) {
            if (mapper.existsApproval(source.externalId(), request.approvalCode())) {
                throw new IllegalArgumentException("该审批单已录入，请勿重复导入");
            }
            throw duplicate;
        }
    }

    private Source load(Scope scope, String code) {
        if (!validCode(code)) {
            throw new IllegalArgumentException("请输入有效的审批编号");
        }
        JsonNode info = client.detail(scope.corpId(), scope.secret(), code);
        String type = scope.templates().entrySet().stream()
                .filter(entry -> eligible(info, code, entry.getValue()))
                .map(Map.Entry::getKey).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(UNAVAILABLE));
        var parsed = WecomApprovalParser.parse(info);
        if (parsed.fields().isEmpty() && parsed.media().isEmpty()) {
            throw new IllegalArgumentException("审批单无可导入的表单内容或附件，请核对原单");
        }
        var summary = summary(scope, info, type, parsed);
        String department = access.displayName("department", info.path("applyer").path("partyid").asString(""),
                parsed.department());
        List<IntakeStructuredField> fields = parsed.fields().stream()
                .map(field -> new IntakeStructuredField(field.label(), field.value())).toList();
        List<String> names = new ArrayList<>();
        for (Media media : parsed.media()) {
            names.add(safeName(media.filename(), "附件" + (names.size() + 1)));
        }
        String externalId = externalId(scope, code);
        String fingerprint = fingerprint(externalId + "\n" + type + "\n" + summary.applicant()
                + "\n" + department + "\n" + info);
        return new Source(externalId, new WecomApproval.Preview(summary, department, fields, parsed.opinions(),
                parsed.comments(), names, fingerprint), parsed.media());
    }

    private boolean validCode(String code) {
        return code != null && code.matches("[0-9]{1,64}");
    }

    private boolean eligible(JsonNode info, String code, String template) {
        int status = info.path("sp_status").asInt(0);
        return (status == 1 || status == 2) && code.equals(info.path("sp_no").asString(""))
                && template.equals(info.path("template_id").asString(""))
                && info.path("apply_time").asLong(0) > 0 && info.path("apply_data").path("contents").isArray();
    }

    private WecomApproval.Summary summary(Scope scope, JsonNode info, String type, WecomApprovalParser.Parsed parsed) {
        String code = info.path("sp_no").asString();
        String applicant = access.displayName("user", info.path("applyer").path("userid").asString(""),
                parsed.applicant());
        return new WecomApproval.Summary(code, type, info.path("sp_name").asString("企微审批"),
                info.path("apply_time").asLong(), info.path("sp_status").asInt(), applicant,
                mapper.existsApproval(externalId(scope, code), code));
    }

    private String externalId(Scope scope, String code) {
        return "WECOM:" + scope.corpId() + ":" + code;
    }

    private List<Download> download(Scope scope, Source source) {
        List<Download> files = new ArrayList<>();
        int remaining = 50 * MB;
        for (Media medium : source.media()) {
            int limit = Math.min(20 * MB, remaining);
            if (limit <= 0) {
                throw new IllegalArgumentException("审批单附件总大小不能超过 50 MB");
            }
            Download file = client.download(scope.corpId(), scope.secret(), medium.id(), limit);
            if (file.bytes() == null || file.bytes().length == 0 || file.bytes().length > limit) {
                throw new IllegalArgumentException("附件为空或超过大小限制，单个 20 MB，合计 50 MB");
            }
            remaining -= file.bytes().length;
            String fallback = source.preview().attachments().get(files.size());
            String name = safeName(file.filename(), fallback);
            if (name.equals(medium.id()) || (medium.id().length() > 16 && name.contains(medium.id()))) {
                name = fallback;
            }
            files.add(new Download(name, file.contentType(), file.bytes()));
        }
        return files;
    }

    private String safeName(String filename, String fallback) {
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

    private String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法校验审批版本", ex);
        }
    }

    record Source(String externalId, WecomApproval.Preview preview, List<Media> media) {
    }

    private record Cursor(String operator, String corpId, Map<String, String> templates, String type, Boolean alreadyImported,
                          long start, long end, Map<String, String> tokens, long expires) {
    }
}
