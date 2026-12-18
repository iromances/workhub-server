package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalApproverEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import cn.aslight.workhub.service.intake.WecomApprovalAccess.Scope;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * REQ-1a5980f6：企微审批单同步。一轮 = 增量发现 → 状态跟进 → 历史回溯（仅定时）→ 收尾。
 * 每读到一张单的详情，就把概要和解析后的正文（表单字段、审批意见、流程备注、附件文件名，REQ-47e72fa4 v1.2）一起落库。
 * 多个实例共用一个库时靠状态表的租约保证同一时刻只有一个在同步。
 * 任一步预算用完或企微限流即收尾，已入库的数据保留，没做完的留给下一轮。
 */
@Service
public class WecomApprovalSyncService {
    static final long DAY = 86400;
    static final int SCHEDULED_CALL_BUDGET = 300;
    static final long SCHEDULED_TIME_BUDGET = 60;
    static final int MANUAL_CALL_BUDGET = 100;
    static final long MANUAL_TIME_BUDGET = 20;
    static final int REFRESH_LIMIT = 200;
    static final int LIST_PAGE_SIZE = 100;
    static final long LEASE_SECONDS = 90;
    static final int RENEW_EVERY_CALLS = 20;
    static final long MANUAL_MIN_INTERVAL = 30;
    static final int CONSECUTIVE_FAILURE_LIMIT = 5;
    static final long DEFAULT_LOOKBACK_DAYS = 365;
    /** 增量发现与历史回溯的时间窗都是 31 天，这是企微列表接口允许的最大跨度。 */
    static final int WINDOW_DAYS = 31;
    static final long INFLIGHT_EVERY_RUN_DAYS = 30;
    static final long ENDED_REFRESH_DAYS = 31;
    static final String SUCCESS = "SUCCESS";
    static final String ERROR = "ERROR";
    /** 回溯天数填 0 时的下限：2016-01-01（北京时间）。 */
    static final long UNBOUNDED_SINCE = 1451577600L;
    private static final String GROUP = "wecom.approval";
    private static final String LOOKBACK_KEY = "syncLookbackDays";
    private static final Pattern USERID = Pattern.compile("[a-zA-Z0-9_.@-]{1,64}");
    private static final Pattern CODE = Pattern.compile("[0-9]{1,64}");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int MESSAGE_LIMIT = 500;
    private static final Logger log = LoggerFactory.getLogger(WecomApprovalSyncService.class);

    private final WecomApprovalClient client;
    private final WecomApprovalAccess access;
    private final WecomApprovalSyncMapper mapper;
    private final SysConfigService settings;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;
    private final long minCallIntervalMillis;
    private final String ownerId = newOwnerId();

    @Autowired
    public WecomApprovalSyncService(WecomApprovalClient client, WecomApprovalAccess access,
                                    WecomApprovalSyncMapper mapper, SysConfigService settings,
                                    PlatformTransactionManager transactions, ObjectMapper json) {
        this(client, access, mapper, settings, transactions, json, Clock.systemUTC(), 150);
    }

    WecomApprovalSyncService(WecomApprovalClient client, WecomApprovalAccess access, WecomApprovalSyncMapper mapper,
                             SysConfigService settings, PlatformTransactionManager transactions, ObjectMapper json,
                             Clock clock, long minCallIntervalMillis) {
        this.client = client;
        this.access = access;
        this.mapper = mapper;
        this.settings = settings;
        this.transaction = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
        this.minCallIntervalMillis = minCallIntervalMillis;
    }

    /** 定时触发：含历史回溯。失败时记完状态后抛出，由调度器记为 ERROR。 */
    public WecomApproval.SyncResult runScheduled() {
        Run run = execute(false, null);
        if (run.failure != null) {
            throw new IllegalStateException(run.failure);
        }
        return run.result;
    }

    /** 页面点「立即同步」：同步执行一轮增量，不做历史回溯。权限与报错口径和 search 相同。 */
    public WecomApproval.SyncResult runManual(String operator) {
        Run run = execute(true, operator);
        if (run.failure != null) {
            throw new IllegalArgumentException(run.failure);
        }
        return run.result;
    }

    private Run execute(boolean manual, String operator) {
        Scope scope;
        try {
            scope = access.require();
        } catch (IllegalArgumentException ex) {
            if (manual) {
                throw ex;
            }
            // 定时任务在功能未启用或未配置时空跑，不报错。
            log.debug("Wecom approval sync skipped: {}", ex.getMessage());
            return skipped(ex.getMessage(), null);
        }
        long now = now();
        var state = mapper.findState(scope.corpId());
        if (manual && justFinished(state, now)) {
            return skipped("刚刚已同步过（" + TIME.format(Instant.ofEpochSecond(state.getLastFinishedAt())) + "），无需重复", state);
        }
        if (!acquire(scope.corpId(), now)) {
            return skipped("同步正在进行中，请稍后刷新列表", mapper.findState(scope.corpId()));
        }
        // 租约可能是本轮刚建的状态行，或刚按配置前移了回溯起点，取租约之后的值。
        var current = mapper.findState(scope.corpId());
        Run run = new Run(manual, current.getHistorySince(), current.getHistoryCoveredUntil());
        try {
            mapper.markStarted(scope.corpId(), now);
            discover(run, scope, now);
            refresh(run, scope, now);
            if (!manual) {
                backfill(run, scope);
            }
        } catch (Stop stop) {
            run.note = stop.getMessage();
        } catch (RuntimeException ex) {
            run.note = ex.getMessage() == null ? ex.getClass().getName() : ex.getMessage();
            run.failure = run.note;
            log.warn("Wecom approval sync failed: {}", run.note);
        }
        return finish(run, scope, operator);
    }

    /** 近 31 天的单号里，表里没有的读详情入库。 */
    private void discover(Run run, Scope scope, long now) {
        for (var template : scope.templates().entrySet()) {
            List<String> codes = list(run, scope, template.getValue(), now - WINDOW_DAYS * DAY, now);
            var known = existing(scope, codes);
            for (String code : codes) {
                if (!known.contains(code)) {
                    fetch(run, scope, template.getKey(), template.getValue(), code);
                }
            }
        }
    }

    private void refresh(Run run, Scope scope, long now) {
        var candidates = mapper.findRefreshCandidates(scope.corpId(), new ArrayList<>(scope.templates().keySet()),
                now - INFLIGHT_EVERY_RUN_DAYS * DAY, now - ENDED_REFRESH_DAYS * DAY, now - DAY, REFRESH_LIMIT);
        for (var row : candidates) {
            fetch(run, scope, row.getTemplateType(), row.getTemplateId(), row.getApprovalCode());
        }
    }

    /** 从上次读到的位置往前，一个 31 天窗口一个窗口地读；窗口没读完位置不动，下一轮重来这个窗口。 */
    private void backfill(Run run, Scope scope) {
        while (run.covered > run.since) {
            long end = run.covered;
            long start = Math.max(run.since, end - WINDOW_DAYS * DAY + 1);
            for (var template : scope.templates().entrySet()) {
                List<String> codes = list(run, scope, template.getValue(), start, end);
                var known = existing(scope, codes);
                for (String code : codes) {
                    if (!known.contains(code)) {
                        fetch(run, scope, template.getKey(), template.getValue(), code);
                    }
                }
            }
            run.covered = start - 1;
            var state = new WecomApprovalSyncStateEntity();
            state.setCorpId(scope.corpId());
            state.setHistorySince(run.since);
            state.setHistoryCoveredUntil(run.covered);
            mapper.updateHistory(state);
        }
    }

    /** 列出一个窗口内的全部单号。预算用完抛 Stop；列表接口失败视为整轮失败，原样抛出。 */
    private List<String> list(Run run, Scope scope, String templateId, long start, long end) {
        List<String> codes = new ArrayList<>();
        String cursor = null;
        do {
            beforeCall(run, scope.corpId());
            var page = client.list(scope.corpId(), scope.secret(), templateId, start, end, cursor, LIST_PAGE_SIZE);
            cursor = page.nextCursor();
            for (String code : page.codes()) {
                if (code != null && CODE.matcher(code).matches()) {
                    codes.add(code);
                }
            }
        } while (cursor != null);
        return codes;
    }

    private HashSet<String> existing(Scope scope, List<String> codes) {
        return new HashSet<>(codes.isEmpty() ? List.of() : mapper.findExistingCodes(scope.corpId(), codes));
    }

    /** 读一张单的详情并把概要、正文一起入库。一轮里一张单只尝试一次；单张读失败只跳过，连续多张失败按企微限流处理，本轮提前结束。 */
    private void fetch(Run run, Scope scope, String type, String templateId, String code) {
        // 历史回溯的第一个窗口和增量发现重叠，读失败的单不能在同一轮里再读一遍。
        if (!run.attempted.add(code)) {
            return;
        }
        beforeCall(run, scope.corpId());
        JsonNode info;
        try {
            info = client.detail(scope.corpId(), scope.secret(), code);
        } catch (IllegalArgumentException ex) {
            run.failed++;
            if (++run.consecutiveFailures >= CONSECUTIVE_FAILURE_LIMIT) {
                throw new Stop("连续 " + CONSECUTIVE_FAILURE_LIMIT + " 张读取失败（" + ex.getMessage() + "），提前结束");
            }
            return;
        }
        run.consecutiveFailures = 0;
        long applyTime = info.path("apply_time").asLong(0);
        if (!code.equals(info.path("sp_no").asString("")) || applyTime <= 0) {
            run.failed++;
            return;
        }
        List<Approver> approvers = approvers(info);
        WecomApproval.Content content = content(code, info);
        if (content == null) {
            run.failed++;
        }
        String hash = hash(info);
        String detailTemplate = info.path("template_id").asString("").strip();
        String templateName = info.path("sp_name").asString("").strip();
        long syncedAt = now();
        transaction.executeWithoutResult(status -> {
            var existing = mapper.findApproval(scope.corpId(), code);
            var row = new WecomApprovalRecordEntity();
            row.setCorpId(scope.corpId());
            row.setApprovalCode(code);
            row.setTemplateId(detailTemplate.isEmpty() ? templateId : detailTemplate);
            row.setTemplateType(type);
            row.setTemplateName(templateName.isEmpty() ? "企微审批" : templateName);
            row.setApplyTime(applyTime);
            row.setStatus(info.path("sp_status").asInt(0));
            row.setApplicantName(applicant(scope, info));
            row.setDetailHash(hash);
            row.setDetailSyncedAt(syncedAt);
            row.setContentJson(content == null ? null : WecomApprovalContent.toJson(content));
            if (existing == null) {
                mapper.insertApproval(row);
                replaceApprovers(row.getId(), approvers);
                run.created++;
            } else if (hash.equals(existing.getDetailHash())) {
                if (content != null && existing.getContentJson() == null) {
                    // 加正文列之前同步的存量行：摘要没变也要把正文补上。
                    mapper.fillContent(existing.getId(), syncedAt, row.getContentJson());
                    run.updated++;
                } else {
                    mapper.touchApproval(existing.getId(), syncedAt);
                }
            } else {
                row.setId(existing.getId());
                mapper.updateApproval(row);
                replaceApprovers(existing.getId(), approvers);
                run.updated++;
            }
        });
    }

    /**
     * 正文解析失败不影响概要入库：状态、申请人照常更新，正文留空并记一次失败，
     * 同步任务下次按「正文未入库」重读（每天最多一次），不在这里猜内容。
     */
    private WecomApproval.Content content(String code, JsonNode info) {
        try {
            return WecomApprovalContent.parse(info, WecomApprovalParser.parse(info), access);
        } catch (IllegalArgumentException ex) {
            log.warn("Wecom approval content not parsable. code={}, reason={}", code, ex.getMessage());
            return null;
        }
    }

    private void replaceApprovers(Long approvalId, List<Approver> approvers) {
        mapper.deleteApprovers(approvalId);
        if (approvers.isEmpty()) {
            return;
        }
        List<WecomApprovalApproverEntity> rows = new ArrayList<>(approvers.size());
        for (Approver approver : approvers) {
            var row = new WecomApprovalApproverEntity();
            row.setApprovalId(approvalId);
            row.setUserid(approver.userid());
            row.setNodeIndex(approver.nodeIndex());
            row.setStepStatus(approver.stepStatus());
            row.setOperatedAt(approver.operatedAt());
            rows.add(row);
        }
        mapper.insertApprovers(rows);
    }

    record Approver(String userid, int nodeIndex, int stepStatus, long operatedAt) {
    }

    /** 审批人取 sp_record 与 process_list（审批人节点）两处的并集，任何一处出现即算；抄送人、办理人不算。 */
    static List<Approver> approvers(JsonNode info) {
        Map<String, Approver> byUser = new LinkedHashMap<>();
        int index = 0;
        for (JsonNode step : info.path("sp_record")) {
            index++;
            for (JsonNode detail : step.path("details")) {
                merge(byUser, detail.path("approver").path("userid").asString(""), index,
                        detail.path("sp_status").asInt(0), detail.path("sptime").asLong(0));
            }
        }
        JsonNode process = info.path("process_list");
        JsonNode nodes = process.isArray() ? process : process.path("node_list");
        index = 0;
        for (JsonNode node : nodes) {
            index++;
            if (node.path("node_type").asInt(1) != 1) {
                continue;
            }
            for (JsonNode sub : node.path("sub_node_list")) {
                merge(byUser, sub.path("userid").asString(""), index, sub.path("sp_yj").asInt(0),
                        sub.path("sptime").asLong(0));
            }
        }
        return List.copyOf(byUser.values());
    }

    /** 同一人多处出现只留一行：节点序号取第一次出现的，状态与操作时间取最近一次操作的。 */
    private static void merge(Map<String, Approver> byUser, String userid, int node, int status, long operatedAt) {
        if (!USERID.matcher(userid).matches()) {
            return;
        }
        Approver existing = byUser.get(userid);
        if (existing == null) {
            byUser.put(userid, new Approver(userid, node, status, operatedAt));
        } else if (existing.operatedAt() == 0 || operatedAt > existing.operatedAt()) {
            byUser.put(userid, new Approver(userid, existing.nodeIndex(), status, operatedAt));
        }
    }

    private String applicant(Scope scope, JsonNode info) {
        String name = info.path("applyer").path("name").asString("").strip();
        return access.displayName("user", info.path("applyer").path("userid").asString(""), name.isEmpty() ? "待核实" : name);
    }

    /** 每次调企微前检查预算、限速并续租。 */
    private void beforeCall(Run run, String corpId) {
        if (run.calls >= run.callBudget) {
            throw new Stop("本轮调用次数用完，下一轮继续");
        }
        if (clock.millis() - run.startedMillis >= run.timeBudgetSeconds * 1000) {
            throw new Stop("本轮时间用完，下一轮继续");
        }
        long wait = run.lastCallAt + minCallIntervalMillis - clock.millis();
        if (run.calls > 0 && wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new Stop("同步被中断");
            }
        }
        if (run.calls > 0 && run.calls % RENEW_EVERY_CALLS == 0
                && mapper.renewLease(corpId, ownerId, now() + LEASE_SECONDS) != 1) {
            throw new Stop("同步租约已失效，本轮停止");
        }
        run.lastCallAt = clock.millis();
        run.calls++;
    }

    private boolean justFinished(WecomApprovalSyncStateEntity state, long now) {
        return state != null && SUCCESS.equals(state.getLastStatus()) && state.getLastFinishedAt() != null
                && now - state.getLastFinishedAt() < MANUAL_MIN_INTERVAL;
    }

    /** 建状态行（另一个实例可能刚建过）并抢占租约；回溯起点按配置前移。 */
    private boolean acquire(String corpId, long now) {
        var state = mapper.findState(corpId);
        if (state == null) {
            var fresh = new WecomApprovalSyncStateEntity();
            fresh.setCorpId(corpId);
            fresh.setHistorySince(historySince(now));
            fresh.setHistoryCoveredUntil(now);
            try {
                mapper.insertState(fresh);
            } catch (DuplicateKeyException ignored) {
                // 另一个实例刚建了这一行，沿用它的。
            }
            state = mapper.findState(corpId);
        }
        long since = historySince(now);
        if (since < state.getHistorySince()) {
            state.setHistorySince(since);
            mapper.updateHistory(state);
        }
        return mapper.acquireLease(corpId, ownerId, now + LEASE_SECONDS, now) == 1;
    }

    /**
     * 历史回溯起点：系统配置 wecom.approval.syncLookbackDays，缺省 365。
     * 填 0 表示全部历史，回溯到固定下限 2016-01-01（早于企微审批接口可用的时间）。
     */
    private long historySince(long now) {
        String raw = settings.findPlainValue(GROUP, LOOKBACK_KEY);
        long days = DEFAULT_LOOKBACK_DAYS;
        if (raw != null && !raw.isBlank()) {
            try {
                days = Long.parseLong(raw.trim());
            } catch (NumberFormatException ex) {
                log.warn("Invalid {}={}, use {}", LOOKBACK_KEY, raw, DEFAULT_LOOKBACK_DAYS);
            }
            if (days < 0) {
                days = DEFAULT_LOOKBACK_DAYS;
            }
        }
        return days == 0 ? UNBOUNDED_SINCE : now - days * DAY;
    }

    private Run finish(Run run, Scope scope, String operator) {
        long finishedAt = now();
        boolean complete = run.covered <= run.since;
        String message = "新增 " + run.created + "，更新 " + run.updated + "，失败 " + run.failed;
        if (run.note != null) {
            message += "；" + run.note;
        }
        message += "；" + (complete ? "历史回溯完成" : "历史回溯至 " + DATE.format(Instant.ofEpochSecond(run.covered)));
        if (message.length() > MESSAGE_LIMIT) {
            message = message.substring(0, MESSAGE_LIMIT - 3) + "...";
        }
        String status = run.failure == null ? SUCCESS : ERROR;
        mapper.finishRun(scope.corpId(), finishedAt, status, message);
        mapper.releaseLease(scope.corpId(), ownerId);
        log.info("Wecom approval sync finished: manual={}, operator={}, calls={}, created={}, updated={}, failed={}, "
                + "status={}, message={}", run.manual, operator, run.calls, run.created, run.updated, run.failed, status, message);
        run.result = new WecomApproval.SyncResult(false, message, finishedAt, run.created, run.updated, run.failed,
                complete, run.covered);
        return run;
    }

    private String hash(JsonNode info) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(info)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算企微审批单摘要", ex);
        }
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }

    private static String newOwnerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            host = "unknown";
        }
        String id = host + ":" + UUID.randomUUID();
        return id.length() > 80 ? id.substring(id.length() - 80) : id;
    }

    /** 预算用完、限流或租约失效：本轮到此为止，已入库的保留。 */
    private static final class Stop extends RuntimeException {
        Stop(String message) {
            super(message, null, false, false);
        }
    }

    private final class Run {
        private final boolean manual;
        private final long startedMillis = clock.millis();
        private final int callBudget;
        private final long timeBudgetSeconds;
        private long since;
        private long covered;
        private int calls;
        private int created;
        private int updated;
        private int failed;
        private int consecutiveFailures;
        private final Set<String> attempted = new HashSet<>();
        private long lastCallAt;
        private String note;
        private String failure;
        private WecomApproval.SyncResult result;

        private Run(boolean manual, Long since, long covered) {
            this.manual = manual;
            this.callBudget = manual ? MANUAL_CALL_BUDGET : SCHEDULED_CALL_BUDGET;
            this.timeBudgetSeconds = manual ? MANUAL_TIME_BUDGET : SCHEDULED_TIME_BUDGET;
            this.since = since == null ? 0 : since;
            this.covered = covered;
        }
    }

    private Run skipped(String message, WecomApprovalSyncStateEntity state) {
        Run run = new Run(true, state == null ? null : state.getHistorySince(),
                state == null ? 0 : state.getHistoryCoveredUntil());
        run.result = new WecomApproval.SyncResult(true, message, state == null ? null : state.getLastFinishedAt(), 0, 0, 0,
                run.covered <= run.since, run.covered);
        return run;
    }
}
