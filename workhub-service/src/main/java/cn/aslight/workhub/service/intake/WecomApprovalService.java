package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import cn.aslight.workhub.service.intake.WecomApprovalAccess.Scope;
import cn.aslight.workhub.service.intake.WecomApprovalClient.Download;
import cn.aslight.workhub.service.intake.WecomApprovalParser.Media;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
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
 * 查询和下载均在写事务之外进行，收录以实时原单为准。已确认 830002 的同单同素材可复用文件名和原因。
 * 列表的数据查同步表（REQ-1a5980f6），不调企微；预览与收录仍实时读企微。
 * MCP 在需求清单未命中审批编号时回退查同步表的概要与正文（REQ-47e72fa4），同样不调企微。
 * 列表里审批人的姓名在 WorkHub 没有对应账号时会读一次企微通讯录（REQ-c90e9b73，带缓存，读不到就用 userid）。
 */
@Service
public class WecomApprovalService {
    private static final int MB = 1024 * 1024;
    private static final long DAY = 86400;
    private static final int PAGE_SIZE = 10;
    private static final int APPROVER_OPTIONS = 50;
    private static final Pattern USERID = Pattern.compile("[A-Za-z0-9_.@-]{1,64}");
    private static final String UNAVAILABLE = "审批单不存在、无权访问或状态不支持导入";
    private static final String NOT_SYNCED = "企微审批同步记录中没有该审批编号";
    private static final String TEMPLATE_DISABLED = "该审批单的审批模板未启用";
    private final WecomApprovalClient client;
    private final WecomApprovalAccess access;
    private final IntakeMapper mapper;
    private final WecomApprovalSyncMapper syncMapper;
    private final IntakeService intake;
    private final UserMapper userMapper;
    private final WecomApprovalAttachments attachments;
    private final Map<String, Cursor> pages = new LinkedHashMap<>();

    public WecomApprovalService(WecomApprovalClient client, WecomApprovalAccess access, IntakeMapper mapper,
                                WecomApprovalSyncMapper syncMapper, IntakeService intake, UserMapper userMapper,
                                WecomApprovalAttachments attachments) {
        this.client = client;
        this.access = access;
        this.mapper = mapper;
        this.syncMapper = syncMapper;
        this.intake = intake;
        this.userMapper = userMapper;
        this.attachments = attachments;
    }

    /** 有需求录入权限的人调用：行为与放开前一致。 */
    public WecomApproval.Page search(WecomApproval.Search request, String operator) {
        return search(request, operator, true);
    }

    /**
     * 列表数据只查本地同步表（审批人姓名的取法见类注释）。mineOnly 按当前登录人绑定的企微账号筛选；没绑定时按不限审批人返回，me 为 null。
     * 没有需求录入权限的人（canCreate 为 false，REQ-d4ba7da5）只能看自己是审批人的单：强制按「我」筛、不返回候选审批人，
     * 没绑定企微账号时返回空页，restricted 为 true。开始与结束时间都缺省表示不限时间（REQ-84c3c058）。
     */
    public WecomApproval.Page search(WecomApproval.Search request, String operator, boolean canCreate) {
        Scope scope = access.require();
        String me = blankToNull(syncMapper.findWecomUserid(operator));
        if (!canCreate) {
            if (me == null) {
                long now = Instant.now().getEpochSecond();
                return new WecomApproval.Page(List.of(), null, List.of(), null,
                        syncState(syncMapper.findState(scope.corpId()), now), true);
            }
            request = new WecomApproval.Search(request.templateType(), request.startTime(), request.endTime(),
                    request.cursor(), request.alreadyImported(), me, true);
        }
        String type = request.templateType() == null ? "" : request.templateType().trim();
        if (!type.isEmpty() && !scope.templates().containsKey(type)) {
            throw new IllegalArgumentException("当前审批模板未启用");
        }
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
                canCreate ? approvers(scope, types, cursor.start(), cursor.end()) : List.of(),
                me == null ? null : new WecomApproval.Approver(me, approverName(scope, me)),
                syncState(syncMapper.findState(scope.corpId()), now),
                !canCreate);
    }

    /**
     * 当前范围内出现过的审批人及显示名。显示名取 WorkHub 用户，再取管理员维护的映射，再取企微通讯录里的姓名
     * （REQ-c90e9b73），都没有用 userid 本身。
     */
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
            String name = names.get(count.userid());
            result.add(new WecomApproval.Approver(count.userid(),
                    name != null ? name : access.displayName(scope, "user", count.userid(), count.userid())));
        }
        return List.copyOf(result);
    }

    private String approverName(Scope scope, String userid) {
        var users = syncMapper.findWecomUsers(List.of(userid));
        if (!users.isEmpty() && displayName(users.get(0)) != null) {
            return displayName(users.get(0));
        }
        String resolved = access.displayName(scope, "user", userid, "");
        return resolved.isBlank() ? userid : resolved;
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

    /**
     * 游标绑定用户、企业、模板、审批人、收录状态和时间段；游标只记上一页最后一行的位置。
     * 开始与结束都缺省表示不限时间（REQ-84c3c058，页面上清除了申请时间）；只缺一个时维持旧兜底，显式范围仍不超过 31 天。
     */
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
        long start;
        if (request.startTime() == null && request.endTime() == null) {
            start = 0;
        } else {
            start = request.startTime() == null ? end - 7 * DAY : request.startTime();
            if (start <= 0 || end <= start || end - start > 31 * DAY) {
                throw new IllegalArgumentException("请选择不超过 31 天的有效时间范围");
            }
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

    public WecomApproval.Preview preview(String code) {
        return preview(code, null, true);
    }

    /**
     * 预览实时读企微原单。有需求录入权限的人不按账号设限；没有的人只能看审批人表里有自己的单
     * （REQ-d4ba7da5），否则报「只能查看自己是审批人的审批单」。先按同步表里的审批人校验，再调企微。
     */
    public WecomApproval.Preview preview(String code, String operator, boolean canCreate) {
        return authorizedSource(access.require(), code, operator, canCreate).preview();
    }

    private Source authorizedSource(Scope scope, String code, String operator, boolean canCreate) {
        if (!validCode(code)) {
            throw new IllegalArgumentException("请输入有效的审批编号");
        }
        if (!canCreate) {
            String me = blankToNull(syncMapper.findWecomUserid(operator));
            if (me == null || !syncMapper.existsApprover(scope.corpId(), code, me)) {
                throw new AccessDeniedException("只能查看自己是审批人的审批单");
            }
        }
        return load(scope, code);
    }

    /** 点击时重新校验权限与整单指纹，使用实时原单的顺序，只取用户选中的一件。 */
    public Download attachment(WecomApproval.AttachmentLookup request, String operator, boolean canCreate) {
        Scope scope = access.require();
        Source source = authorizedSource(scope, request.approvalCode(), operator, canCreate);
        var preview = source.preview();
        if (!preview.fingerprint().equals(request.fingerprint())) {
            throw new IllegalArgumentException("审批单已变更，请重新预览");
        }
        int position = request.position();
        if (position < 1 || position > source.media().size()) {
            throw new IllegalArgumentException("附件序号无效，请重新预览");
        }
        if (preview.attachmentNotices().stream().anyMatch(notice -> notice.position() == position)) {
            throw new IllegalArgumentException(WecomApprovalContent.OVERSIZED_NOTE);
        }
        Media medium = source.media().get(position - 1);
        var item = source.cache().byMedia().get(medium.id());
        String name;
        byte[] bytes;
        int limit = 20 * MB;
        if (item != null && WecomApprovalContent.SYNCED.equals(item.status())) {
            bytes = attachments.read(source.cache().approvalId(), item, limit);
            name = item.fileName();
        } else {
            try {
                var file = client.download(scope.corpId(), scope.secret(), medium.id(), limit);
                bytes = file.bytes();
                name = file.filename();
            } catch (WecomApprovalClient.MediaTooLarge ex) {
                throw new IllegalArgumentException(WecomApprovalContent.OVERSIZED_NOTE);
            } catch (WecomApprovalClient.TooLarge ex) {
                throw new IllegalArgumentException("附件为空或超过单个 20 MB 限制");
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("附件读取失败，请重新预览或到企微原单查看");
            }
        }
        if (bytes == null || bytes.length == 0 || bytes.length > limit) {
            throw new IllegalArgumentException("附件为空或超过单个 20 MB 限制");
        }
        if (Boolean.TRUE.equals(request.pdfFirstPage())) {
            return WecomApprovalPdfPreview.firstPage(bytes);
        }
        String fallback = WecomApprovalContent.safeMediaName(preview.attachments().get(position - 1), medium.id(), "附件" + position);
        return new Download(WecomApprovalContent.safeMediaName(name, medium.id(), fallback),
                WecomApprovalAttachments.previewType(bytes), bytes);
    }

    /** 企微审批编号：纯数字。MCP 用它判断需求清单未命中的编号是否去同步表查一次。 */
    public static boolean isApprovalCode(String code) {
        return code != null && code.matches("[0-9]{1,64}");
    }

    /**
     * MCP 回退检索（REQ-47e72fa4）：只查同步表，不调企微。可读范围是已启用的模板，不看审批状态。
     * 同步表没有这张单、或它的模板已停用时抛出 IllegalArgumentException，由调用方按未找到处理。
     * 正文与附件来自同步任务落库的结果；contentStatus 说明同步到哪一步，没同步或解析失败时 content 为 null。
     */
    public WecomApproval.Synced lookup(String code) {
        if (!validCode(code)) {
            throw new IllegalArgumentException("请输入有效的审批编号");
        }
        Scope scope = access.require();
        WecomApprovalRecordEntity row = syncMapper.findApproval(scope.corpId(), code);
        if (row == null) {
            throw new IllegalArgumentException(NOT_SYNCED);
        }
        if (!scope.templates().containsKey(row.getTemplateType())) {
            throw new IllegalArgumentException(TEMPLATE_DISABLED);
        }
        var summary = new WecomApproval.Summary(row.getApprovalCode(), row.getTemplateType(), row.getTemplateName(),
                row.getApplyTime(), row.getStatus(), row.getApplicantName(),
                mapper.existsApproval(externalId(scope, code), code));
        return new WecomApproval.Synced(summary,
                row.getContentJson() == null ? null : WecomApprovalContent.fromJson(row.getContentJson()).toPublic(),
                WecomApproval.ContentStatus.of(row.getContentStatus()));
    }

    public IntakeDetailResponse importApproval(WecomApproval.Import request, String operator) {
        Scope scope = access.require();
        intake.validateApprovalAssignment(request);
        Source source = load(scope, request.approvalCode());
        if (source.preview().summary().alreadyImported()) {
            throw new IllegalArgumentException("该审批单已录入，请勿重复导入");
        }
        if (!source.preview().fingerprint().equals(request.fingerprint())) {
            throw new IllegalArgumentException("审批单内容或状态已变化，请重新预览");
        }
        var prepared = download(scope, source);
        try {
            return intake.saveApproval(request, operator, prepared.source(), prepared.files());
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
        var content = WecomApprovalContent.parse(info, parsed, access, scope);
        String externalId = externalId(scope, code);
        String fingerprint = fingerprint(externalId + "\n" + type + "\n" + summary.applicant()
                + "\n" + content.department() + "\n" + info);
        var cache = attachmentCache(scope, summary, parsed.media());
        var names = new ArrayList<String>();
        var notices = new ArrayList<WecomApproval.AttachmentNotice>();
        for (var item : parsed.media()) {
            String fallback = content.attachments().get(names.size()).fileName();
            var stored = cache.byMedia().get(item.id());
            if (stored != null && WecomApprovalContent.OVERSIZED.equals(stored.status())) {
                String name = WecomApprovalContent.safeMediaName(stored.fileName(), item.id(), null);
                // 同步轮次可能刚好在查文件名前结束。只补读响应头，不再尝试获取已确认过大的原件。
                if (name == null || name.matches("附件[0-9]+")) {
                    name = oversizedName(scope, item, fallback);
                }
                notices.add(notice(names.size() + 1, name));
                names.add(name);
            } else if (stored != null && WecomApprovalContent.SYNCED.equals(stored.status()) && fallback.matches("附件[0-9]+")) {
                names.add(WecomApprovalContent.safeMediaName(stored.fileName(), item.id(), fallback));
            } else {
                names.add(fallback);
            }
        }
        // 表单的开发负责人、质量负责人换算成账号（REQ-d4ba7da5）：预览给前端做默认值，收录时测试负责人落到需求上。
        String suggestedOwner = FormNameAccounts.resolve(userMapper, fieldValue(content.fields(), "开发负责人"));
        String suggestedTester = FormNameAccounts.resolve(userMapper, fieldValue(content.fields(), "质量负责人"));
        return new Source(externalId, new WecomApproval.Preview(summary, content.department(), content.fields(),
                content.opinions(), content.comments(), List.copyOf(names), fingerprint, List.copyOf(notices),
                suggestedOwner, suggestedTester), parsed.media(), cache);
    }

    /** 表单里某个栏目的值，取第一个有内容的。 */
    private static String fieldValue(List<IntakeStructuredField> fields, String label) {
        for (var field : fields) {
            if (label.equals(field.label()) && field.value() != null && !field.value().isBlank()) {
                return field.value();
            }
        }
        return null;
    }

    /** 旧的“无权访问”、本地大小限制和其他失败都不能代替企微 830002。预览不请求原件。 */
    private AttachmentCache attachmentCache(Scope scope, WecomApproval.Summary summary, List<Media> media) {
        if (media.isEmpty()) {
            return AttachmentCache.EMPTY;
        }
        var row = syncMapper.findApproval(scope.corpId(), summary.approvalCode());
        if (row == null || row.getContentJson() == null || !scope.corpId().equals(row.getCorpId())
                || !summary.approvalCode().equals(row.getApprovalCode())
                || !scope.templates().get(summary.templateType()).equals(row.getTemplateId())) {
            return AttachmentCache.EMPTY;
        }
        var items = new HashMap<String, WecomApprovalContent.StoredAttachment>();
        try {
            for (var item : WecomApprovalContent.fromJson(row.getContentJson()).attachments()) {
                if (item.mediaId() != null) {
                    items.put(item.mediaId(), item);
                }
            }
        } catch (IllegalStateException invalid) {
            // 缓存不可读时重新走正常下载校验，不能仅凭历史错误跳过。
            return AttachmentCache.EMPTY;
        }
        return new AttachmentCache(row.getId(), items);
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

    /** 提出人的显示名：管理员维护的映射优先，其次企微通讯录里的姓名（REQ-c90e9b73），都没有保留解析器的待核实提示。 */
    private WecomApproval.Summary summary(Scope scope, JsonNode info, String type, WecomApprovalParser.Parsed parsed) {
        String code = info.path("sp_no").asString();
        String applicant = access.displayName(scope, "user", info.path("applyer").path("userid").asString(""),
                parsed.applicant());
        return new WecomApproval.Summary(code, type, info.path("sp_name").asString("企微审批"),
                info.path("apply_time").asLong(), info.path("sp_status").asInt(), applicant,
                mapper.existsApproval(externalId(scope, code), code));
    }

    private String externalId(Scope scope, String code) {
        return "WECOM:" + scope.corpId() + ":" + code;
    }

    private record Prepared(Source source, List<Download> files) {}

    private static WecomApproval.AttachmentNotice notice(int position, String name) {
        return new WecomApproval.AttachmentNotice(position, name, WecomApprovalContent.OVERSIZED_NOTE);
    }

    private String oversizedName(Scope scope, Media medium, String fallback) {
        String name = medium.filename();
        if (name == null || name.isBlank()) {
            name = client.mediaFilename(scope.corpId(), scope.secret(), medium.id());
        }
        return WecomApprovalContent.safeMediaName(name, medium.id(), fallback);
    }

    private Prepared download(Scope scope, Source source) {
        var preview = source.preview();
        var names = new ArrayList<>(preview.attachments());
        var notices = new ArrayList<WecomApproval.AttachmentNotice>();
        var known = new HashMap<Integer, WecomApproval.AttachmentNotice>();
        preview.attachmentNotices().forEach(item -> known.put(item.position(), item));
        List<Download> files = new ArrayList<>();
        int remaining = 50 * MB;
        for (int index = 0; index < source.media().size(); index++) {
            Media medium = source.media().get(index);
            if (known.containsKey(index + 1)) {
                notices.add(known.get(index + 1));
                continue;
            }
            int limit = Math.min(20 * MB, remaining);
            if (limit <= 0) {
                throw new IllegalArgumentException("审批单附件总大小不能超过 50 MB");
            }
            Download file;
            try {
                file = client.download(scope.corpId(), scope.secret(), medium.id(), limit);
            } catch (WecomApprovalClient.MediaTooLarge ex) {
                String name = oversizedName(scope, medium, names.get(index));
                names.set(index, name);
                notices.add(notice(index + 1, name));
                continue;
            } catch (WecomApprovalClient.TooLarge ex) {
                throw new IllegalArgumentException("附件为空或超过大小限制，单个 20 MB，合计 50 MB");
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("附件 " + (index + 1) + "，" + ex.getMessage());
            }
            if (file.bytes() == null || file.bytes().length == 0 || file.bytes().length > limit) {
                throw new IllegalArgumentException("附件为空或超过大小限制，单个 20 MB，合计 50 MB");
            }
            remaining -= file.bytes().length;
            String fallback = names.get(index);
            String name = WecomApprovalContent.safeName(file.filename(), fallback);
            if (name.equals(medium.id()) || (medium.id().length() > 16 && name.contains(medium.id()))) {
                name = fallback;
            }
            files.add(new Download(name, file.contentType(), file.bytes()));
        }
        if (!notices.isEmpty()) {
            var resolved = new WecomApproval.Preview(preview.summary(), preview.department(), preview.fields(),
                    preview.opinions(), preview.comments(), List.copyOf(names), preview.fingerprint(), List.copyOf(notices),
                    preview.suggestedOwnerUserName(), preview.suggestedTesterUserName());
            source = new Source(source.externalId(), resolved, source.media());
        }
        return new Prepared(source, files);
    }

    private String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法校验审批版本", ex);
        }
    }

    private record AttachmentCache(Long approvalId, Map<String, WecomApprovalContent.StoredAttachment> byMedia) {
        private static final AttachmentCache EMPTY = new AttachmentCache(null, Map.of());
    }

    record Source(String externalId, WecomApproval.Preview preview, List<Media> media, AttachmentCache cache) {
        Source(String externalId, WecomApproval.Preview preview, List<Media> media) {
            this(externalId, preview, media, AttachmentCache.EMPTY);
        }
    }

    private record Cursor(String operator, String corpId, Map<String, String> templates, String type, String approver,
                          Boolean alreadyImported, long start, long end, Long applyTime, Long id, long expires) {
    }
}
