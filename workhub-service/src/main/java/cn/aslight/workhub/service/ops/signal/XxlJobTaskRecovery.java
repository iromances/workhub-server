package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper.TaskWatch;
import cn.aslight.workhub.model.ops.OpsMonitorEntity;
import cn.aslight.workhub.service.ops.FunctionCallService;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector.*;

/** 失败页不含成功记录。仅为当前有异常的任务读取恢复证据，不用水位推进、缺行或停用代替成功。 */
final class XxlJobTaskRecovery {
    private static final int PAGE = 100;
    private final SignalIncidentMapper incidents;
    private final SignalLifecycleService lifecycle;

    XxlJobTaskRecovery(SignalIncidentMapper incidents, SignalLifecycleService lifecycle) {
        this.incidents = incidents;
        this.lifecycle = lifecycle;
    }

    @FunctionalInterface
    interface Query {
        List<Map<String, Object>> run(String code, Map<String, String> params);
    }

    void check(OpsMonitorEntity monitor, long upper, LocalDateTime now, Query query, Predicate<Map<String, Object>> forwardFailure) {
        String db = monitor.getXxlJobDatabaseName().strip();
        var watches = incidents.taskWatches(monitor.getBusinessLineCode(), monitor.getEnvironmentCode(), db);
        if (watches.isEmpty()) return;
        var jobs = new HashMap<Long, List<TaskWatch>>();
        for (var watch : watches) {
            if (watch.occurredAt() == null || watch.title() == null || !watch.sourceEventId().startsWith(db + ":")) continue;
            if (AGGREGATE_TITLE.equals(watch.title()) && "SILENT".equals(watch.errorType())
                    && Objects.equals(watch.serviceName(), monitor.getMonitorKey())) {
                checkPool(monitor, upper, now, query, watch);
                continue;
            }
            var match = SignalSupport.JOB_TITLE.matcher(watch.title());
            if (!match.find()) continue;
            Long job = number(match.group(1));
            if (job == null || job <= 0) continue;
            if ("STUCK".equals(watch.errorType())) {
                checkStuck(monitor, now, query, forwardFailure, job, watch);
            } else {
                jobs.computeIfAbsent(job, key -> new ArrayList<>()).add(watch);
            }
        }
        List<Long> ids = new ArrayList<>(jobs.keySet());
        for (int start = 0; start < ids.size(); start += PAGE) {
            List<Long> page = ids.subList(start, Math.min(ids.size(), start + PAGE));
            var since = page.stream().flatMap(id -> jobs.get(id).stream()).map(TaskWatch::occurredAt)
                    .min(LocalDateTime::compareTo).orElseThrow();
            var results = query.run("OPS_XXL_TASK_RECOVERY", FunctionCallService.params(
                    "databaseName", database(db), "jobIds", csv(page), "since", SQL_TIME.format(since), "maxId", upper,
                    "executorFilter", executorFilter(monitor.getExecutorAppName()), "limit", page.size()));
            for (var result : results) {
                Long job = number(value(result, "jobId"));
                if (job == null || !page.contains(job)) continue;
                for (var watch : jobs.get(job)) {
                    if (!Objects.equals(service(monitor, result), watch.serviceName())) continue;
                    checkTask(watch, result, now);
                }
            }
        }
    }

    private void checkTask(TaskWatch watch, Map<String, Object> row, LocalDateTime now) {
        if ("SILENT".equals(watch.errorType())) {
            LocalDateTime next = time(value(row, "triggerNextTime"));
            if (!Integer.valueOf(1).equals(integer(value(row, "enabled"))) || next == null
                    || next.isBefore(now.minusMinutes(SILENT_GRACE_MINUTES))) return;
            finish(watch, "静默任务已恢复触发", now, time(value(row, "lastTrigger")));
            return;
        }
        boolean dispatch = "TRIGGER_FAILED".equals(watch.errorType()) || watch.errorType() == null
                && watch.message() != null && watch.message().startsWith("调度失败：");
        Long failureId = number(watch.sourceEventId().substring(watch.sourceEventId().indexOf(':') + 1));
        Long successId = number(value(row, dispatch ? "dispatchId" : "executionId"));
        if (failureId == null || successId == null || successId <= failureId) return;
        finish(watch, dispatch ? "同任务后续调度成功" : "同任务后续执行成功", now, time(value(row, dispatch ? "dispatchedAt" : "executedAt")));
    }

    /** 卡死时逐个核对原执行。失败的回调必须先转交失败采集，避免旧 ID 落在增量水位之前而丢失。 */
    private void checkStuck(OpsMonitorEntity monitor, LocalDateTime now, Query query,
                            Predicate<Map<String, Object>> forwardFailure, Long job, TaskWatch watch) {
        var ids = new ArrayList<Long>();
        String prefix = monitor.getXxlJobDatabaseName().strip() + ":";
        for (String source : incidents.stuckExecutions(watch.id())) {
            if (source == null || !source.startsWith(prefix) || !source.endsWith(":stuck")) return;
            Long id = number(source.substring(prefix.length(), source.length() - ":stuck".length()));
            if (id == null || id <= 0) return;
            ids.add(id);
        }
        Integer configured = monitor.getStaleThresholdMinutes();
        int minutes = configured == null || configured < 1 ? DEFAULT_STALE_THRESHOLD_MINUTES : configured;
        LocalDateTime last = null;
        boolean complete = !ids.isEmpty();
        boolean failed = false;
        for (int start = 0; start < ids.size(); start += PAGE) {
            var page = ids.subList(start, Math.min(ids.size(), start + PAGE));
            var results = query.run("OPS_XXL_TASK_STUCK_RESULTS", FunctionCallService.params(
                    "databaseName", database(monitor.getXxlJobDatabaseName()), "logIds", csv(page),
                    "executorFilter", executorFilter(monitor.getExecutorAppName()), "limit", page.size(),
                    "staleCutoff", SQL_TIME.format(now.minusMinutes(minutes))));
            var seen = new java.util.HashSet<Long>();
            for (var result : results) {
                Long id = number(value(result, "logId"));
                Integer code = integer(value(result, "handleCode"));
                var at = time(value(result, "handleTime"));
                if (id == null || !page.contains(id) || !job.equals(number(value(result, "jobId")))
                        || !Objects.equals(service(monitor, result), watch.serviceName())
                        || !Integer.valueOf(200).equals(integer(value(result, "triggerCode")))
                        || code == null || code == 0 || at == null || at.isAfter(now) || !seen.add(id)) continue;
                Object pending = value(result, "stillStuck");
                if (!Boolean.FALSE.equals(pending) && !Integer.valueOf(0).equals(integer(pending))) complete = false;
                if (code != 200) {
                    failed = true;
                    if (!forwardFailure.test(result)) complete = false;
                }
                if (last == null || at.isAfter(last)) last = at;
            }
            if (!seen.containsAll(page)) complete = false;
        }
        if (complete) finish(watch, failed ? "卡死执行已结束，失败已转为执行失败信号" : "原卡死执行已成功，当前无其他卡死", now, last);
    }

    private void checkPool(OpsMonitorEntity monitor, long upper, LocalDateTime now, Query query, TaskWatch watch) {
        var rows = query.run("OPS_XXL_TASK_POOL_RECOVERY", FunctionCallService.params(
                "databaseName", database(monitor.getXxlJobDatabaseName()), "since", SQL_TIME.format(watch.occurredAt()),
                "silentCutoff", SQL_TIME.format(now.minusMinutes(SILENT_GRACE_MINUTES)), "maxId", upper,
                "executorFilter", executorFilter(monitor.getExecutorAppName())));
        if (rows.size() != 1) return;
        var row = rows.getFirst();
        Long resumed = number(value(row, "resumed"));
        if (resumed != null && resumed > SILENT_AGGREGATE_ABOVE && Long.valueOf(0).equals(number(value(row, "silent")))) {
            finish(watch, "整库调度已恢复，启用任务无静默", now, time(value(row, "lastTrigger")));
        }
    }

    private void finish(TaskWatch watch, String reason, LocalDateTime now, LocalDateTime at) {
        if (at == null || !at.isAfter(watch.occurredAt()) || at.isAfter(now)) return;
        lifecycle.taskRecovered(watch, reason, utc(now), utc(at));
    }

    private static String csv(List<Long> values) {
        return values.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static LocalDateTime utc(LocalDateTime local) {
        return local.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
