package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 查询和下载均在写事务之外进行，保存时只信任本次从企微重新取得的数据。
 * 列表查同步表（REQ-1a5980f6），不调企微；预览与收录仍实时读企微。
 * MCP 在需求清单未命中审批编号时回退读取（REQ-47e72fa4）：概要先查同步表，正文实时读。
 */
@Service
public class WecomApprovalService {
    private static final int MB = 1024 * 1024;
    private static final long DAY = 86400;
    private static final int PAGE_SIZE = 10;
    private static final int APPROVER_OPTIONS = 50;
    private static final Pattern USERID = Pattern.compile("[A-Za-z0-9_.@-]{1,64}");
    private static final String UNAVAILABLE = "审批单不存在、无权访问或状态不支持导入";
    private static final String UNREADABLE = "审批单不存在、无权访问，或不是已启用模板的审批中、已通过单据";
    private final WecomApprovalClient client;
    private final WecomApprovalAccess access;
    private final IntakeMapper mapper;
    private final WecomApprovalSyncMapper syncMapper;
    private final IntakeService intake;
    private final Map<String, Cursor> pages = new LinkedHashMap<>();

    public WecomApprovalService(WecomApprovalClient client, WecomApprovalAccess access, IntakeMapper mapper,
                                WecomApprovalSyncMapper syncMapper, IntakeService intake) {
        this.client = client;
        this.access = access;
        this.mapper = mapper;
        this.syncMapper = syncMapper;
        this.intake = intake;
    }

    /** 全程只查本地同步表。mineOnly 按当前登录人绑定的企微账号筛选；没绑定时按不限审批人返回，me 为 null。 */
    public WecomApproval.Page search(WecomApproval.Search request, String operator) {
        Scope scope = access.require(operator);
        String type = request.templateType() == null ? "" : request.templateType().trim();
        if (!type.isEmpty() && !scope.templates().containsKey(type)) {
            throw new IllegalArgumentException("当前审批模板未启用");
        }
        String me = blankToNull(syncMapper.findWecomUserid(operator));
        String approver = Boolean.TRUE.equals(request.mineOnly()) ? me : blankToNull(request.approverUserid());
        if (approver != null && !USERID.matcher(approver).matches()) {
            throw new IllegalArgumentException("审批人账号无效");
        }
        long now = Instant.now().getEpochSecond();
        Cursor cursor = pageStart(request, operator, scope, type, approver, now);
        List<String> types = type.isEmpty() ? List.copyOf(scope.templates().keySet()) : List.of(type);
        List<WecomApproval.Stored> rows = syncMapper.search(scope.corpId(), types, cursor.start(), cursor.end(), approver,
                cursor.alreadyImported(), cursor.applyTime(), cursor.id(), PAGE_SIZE + 1);
        String next = null;
        if (rows.size() > PAGE_SIZE) {
            var last = rows.get(PAGE_SIZE - 1);
            rows = rows.subList(0, PAGE_SIZE);
            next = savePage(new Cursor(operator, scope.corpId(), scope.templates(), type, approver,
                    cursor.alreadyImported(), cursor.start(), cursor.end(), last.applyTime(), last.id(), now + 900));
        }
        List<WecomApproval.Summary> items = new ArrayList<>(rows.size());
        for (var row : rows) {
            items.add(new WecomApproval.Summary(row.approvalCode(), row.templateType(), row.templateName(),
                    row.applyTime(), row.status(), row.applicantName(), row.alreadyImported()));
        }
        return new WecomApproval.Page(List.copyOf(items), next,
                approvers(scope, types, cursor.start(), cursor.end()),
                me == null ? null : new WecomApproval.Approver(me, approverName(me)),
                syncState(syncMapper.findState(scope.corpId()), now));
    }

    /** 当前范围内出现过的审批人及显示名。显示名取 WorkHub 用户，再取管理员维护的映射，都没有用 userid 本身。 */
    private List<WecomApproval.Approver> approvers(Scope scope, List<String> types, long start, long end) {
        var counts = syncMapper.countApprovers(scope.corpId(), types, start, end, APPROVER_OPTIONS);
        if (counts.isEmpty()) {
            return List.of();
        }
        Map<String, String> names = new HashMap<>();
        for (var user : syncMapper.findWecomUsers(counts.stream().map(WecomApproval.ApproverCount::userid).toList())) {
            String name = displayName(user);
            if (name != null) {
                names.putIfAbsent(user.userid(), name);
            }
        }
        List<WecomApproval.Approver> result = new ArrayList<>(counts.size());
        for (var count : counts) {
            result.add(new WecomApproval.Approver(count.userid(),
                    names.getOrDefault(count.userid(), access.displayName("user", count.userid(), count.userid()))));
        }
        return List.copyOf(result);
    }

    private String approverName(String userid) {
        var users = syncMapper.findWecomUsers(List.of(userid));
        if (!users.isEmpty() && displayName(users.get(0)) != null) {
            return displayName(users.get(0));
        }
        String configured = access.displayName("user", userid, "");
        return configured.isBlank() ? userid : configured;
    }

    private static String displayName(WecomApproval.WecomUser user) {
        return user.displayName() == null || user.displayName().isBlank() ? null : user.displayName();
    }

    private WecomApproval.SyncState syncState(WecomApprovalSyncStateEntity state, long now) {
        if (state == null) {
            return new WecomApproval.SyncState(null, null, null, true, null, false);
        }
        return new WecomApproval.SyncState(state.getLastFinishedAt(), state.getLastStatus(), state.getLastMessage(),
                state.getHistoryCoveredUntil() <= state.getHistorySince(), state.getHistoryCoveredUntil(),
                state.getLeaseUntil() != null && state.getLeaseUntil() > now);
    }

    /** 游标绑定用户、企业、模板、审批人、收录状态和时间段；游标只记上一页最后一行的位置。 */
    private synchronized Cursor pageStart(WecomApproval.Search request, String operator, Scope scope,
                                          String type, String approver, long now) {
        pages.values().removeIf(page -> page.expires() <= now);
        if (request.cursor() != null && !request.cursor().isBlank()) {
            Cursor page = pages.get(request.cursor());
            if (page == null || !operator.equals(page.operator()) || !scope.corpId().equals(page.corpId())
                    || !scope.templates().equals(page.templates()) || !type.equals(page.type())
                    || !Objects.equals(approver, page.approver())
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
        return new Cursor(operator, scope.corpId(), scope.templates(), type, approver, request.alreadyImported(),
                start, end, null, null, now + 900);
    }

    private synchronized String savePage(Cursor page) {
        if (pages.size() >= 1024) {
            pages.remove(pages.keySet().iterator().next());
        }
        String id = UUID.randomUUID().toString();
        pages.put(id, page);
        return id;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public WecomApproval.Preview preview(String code, String operator) {
        return load(access.require(operator), code, true).preview();
    }

    /** 企微审批编号：纯数字。MCP 用它判断需求清单未命中的编号是否值得去企微读一次。 */
    public static boolean isApprovalCode(String code) {
        return code != null && code.matches("[0-9]{1,64}");
    }

    /**
     * MCP 读取（REQ-47e72fa4）：需求清单没有该审批编号时读企微原单，读取、解析和可读范围与页面预览相同。
     * operator 为 null 表示平台内部调用，只校验开关和配置；否则与页面预览同一套权限。
     */
    public WecomApproval.Preview read(String code, String operator) {
        return load(accessFor(operator), code, false).preview();
    }

    /** MCP 检索：先查同步表，不调企微；同步表没有这张单时才实时读一张。 */
    public WecomApproval.Summary lookup(String code, String operator) {
        Scope scope = accessFor(operator);
        if (!validCode(code)) {
            throw new IllegalArgumentException("请输入有效的审批编号");
        }
        WecomApprovalRecordEntity row = syncMapper.findApproval(scope.corpId(), code);
        if (row == null) {
            return load(scope, code, false).preview().summary();
        }
        if (row.getStatus() == null || (row.getStatus() != 1 && row.getStatus() != 2)) {
            throw new IllegalArgumentException(UNREADABLE);
        }
        return new WecomApproval.Summary(row.getApprovalCode(), row.getTemplateType(), row.getTemplateName(),
                row.getApplyTime(), row.getStatus(), row.getApplicantName(),
                mapper.existsApproval(externalId(scope, code), code));
    }

    private Scope accessFor(String operator) {
        return operator == null ? access.requireEnabled() : access.require(operator);
    }

    public IntakeDetailResponse importApproval(WecomApproval.Import request, String operator) {
        Scope scope = access.require(operator);
        intake.validateApprovalAssignment(request);
        Source source = load(scope, request.approvalCode(), true);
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

    /** importing 为 false 是 MCP 只读：模板或状态不符合、单据无内容时，提示不说“导入”。 */
    private Source load(Scope scope, String code, boolean importing) {
        if (!validCode(code)) {
            throw new IllegalArgumentException("请输入有效的审批编号");
        }
        JsonNode info = client.detail(scope.corpId(), scope.secret(), code);
        String type = scope.templates().entrySet().stream()
                .filter(entry -> eligible(info, code, entry.getValue()))
                .map(Map.Entry::getKey).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(importing ? UNAVAILABLE : UNREADABLE));
        var parsed = WecomApprovalParser.parse(info);
        if (parsed.fields().isEmpty() && parsed.media().isEmpty()) {
            throw new IllegalArgumentException(importing
                    ? "审批单无可导入的表单内容或附件，请核对原单"
                    : "审批单没有可读取的表单内容或附件，请核对原单");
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
        return isApprovalCode(code);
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

    private record Cursor(String operator, String corpId, Map<String, String> templates, String type, String approver,
                          Boolean alreadyImported, long start, long end, Long applyTime, Long id, long expires) {
    }
}
