package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.SystemAlertReceiptCleanupMapper;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptCleanupMapper.Scope;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptCleanupMapper.Window;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptPartitions;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptPartitions.Partition;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptPartitions.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static cn.aslight.workhub.service.ops.SystemAlertVerificationQueryService.MAX_PAGES;

@Service
public class SystemAlertReceiptCleanupService {
    private static final Logger log = LoggerFactory.getLogger(SystemAlertReceiptCleanupService.class);
    private static final int KEEP_DAYS = 7;
    private static final int MAX_CHAIN_CHECKS = 16;
    private static final int MAX_DROPS = 3;

    private final SystemAlertReceiptCleanupMapper mapper;
    private final SystemAlertVerificationQueryService verifier;
    private final SystemAlertReceiptPartitions partitions;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public SystemAlertReceiptCleanupService(SystemAlertReceiptCleanupMapper mapper,
            SystemAlertVerificationQueryService verifier, SystemAlertReceiptPartitions partitions,
            PlatformTransactionManager transactions) {
        this(mapper, verifier, partitions, transactions, Clock.systemUTC());
    }

    SystemAlertReceiptCleanupService(SystemAlertReceiptCleanupMapper mapper,
            SystemAlertVerificationQueryService verifier, SystemAlertReceiptPartitions partitions,
            PlatformTransactionManager transactions, Clock clock) {
        this.mapper = mapper;
        this.verifier = verifier;
        this.partitions = partitions;
        this.clock = clock;
        tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(10);
    }

    public record Result(int months, int candidates, int dropped, int deferred, long protectedPages) {}

    public void extend() {
        partitions.exclusive(session -> maintain(session, false, true));
    }

    public Result cleanup(boolean preview) {
        return partitions.exclusive(session -> maintain(session, preview, false));
    }

    /** 存量切换前用于旧表。只输出窗口标识，禁止记录游标、原始日志和回执正文。 */
    public void migrationManifest() {
        var cutoff = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(KEEP_DAYS);
        var scopes = mapper.scopes();
        for (var scope : scopes) {
            var protection = protect(scope.scopeId(), cutoff);
            log.info("回执迁移清单 cutoffUtc={} scope={} current={} toTime={} protected={} conservative={}",
                    cutoff, scope.scopeId(), scope.windowId(), scope.toTime(), protection.ids(), protection.conservative());
        }
        log.info("回执迁移清单完成 cutoffUtc={} scopes={}", cutoff, scopes.size());
    }

    private Result maintain(Session session, boolean preview, boolean extendOnly) {
        var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        var today = now.toLocalDate();
        var cutoff = now.minusDays(KEEP_DAYS);
        var layout = session.layout();
        var next = layout.getLast().upper();
        var through = today.withDayOfMonth(1).plusMonths(2);
        int months = 0, candidates = 0, dropped = 0, deferred = 0;
        long protectedPages = 0;
        // 正常每月一条 ADD。中断跨月时逐月补齐；扩容失败直接抛出，绝不继续回收。
        while (next.isBefore(through)) {
            log.info("预警回执补充分区 preview={} first={}", preview, next);
            if (!preview) session.appendMonth(next);
            next = next.withDayOfMonth(1).plusMonths(1);
            months++;
        }
        if (extendOnly) return new Result(months, 0, 0, 0, 0);
        if (months > 0 && !preview) layout = session.layout();
        if (!preview && layout.getLast().upper().isBefore(through)) {
            throw new IllegalStateException("未来分区不足，停止回收");
        }

        var protections = new HashMap<Long, Protection>();
        for (var part : layout) {
            if (part.upper().isAfter(cutoff.toLocalDate()) || candidates >= MAX_DROPS) break;
            var scopes = new HashMap<Long, Scope>();
            for (var scope : mapper.scopes()) scopes.put(scope.scopeId(), scope);
            // 先读进度再读回执。未写首页或 PIT 重开后尚无新页的范围同样需要保留。
            if (busy(part, scopes.values())) {
                log.warn("预警回执分区 {} 尚有待续读窗口，延期回收", part.name());
                deferred++;
                continue;
            }
            var windows = mapper.windows(part.lower(), part.upper());
            var keep = new ArrayList<Window>();
            var expired = new HashSet<Window>();
            boolean uncertain = false;
            for (var window : windows) {
                var scope = scopes.get(window.scopeId());
                if (scope == null || (!"COMPLETE".equals(scope.status())
                        && (scope.windowId().equals(window.windowId()) || scope.toTime().equals(window.toTime())))) {
                    uncertain = true;
                    break;
                }
                var protection = protections.computeIfAbsent(window.scopeId(), id -> protect(id, cutoff));
                if (scope.windowId().equals(window.windowId()) || !window.lastWritten().isBefore(cutoff)
                        || !window.toTime().isBefore(cutoff) || protection.ids().contains(window.windowId())) {
                    keep.add(window);
                } else if (protection.uncertain(window)) {
                    uncertain = true;
                    break;
                } else {
                    expired.add(window);
                }
            }
            if (uncertain) {
                log.warn("预警回执分区 {} 无法确认全部窗口的安全性，延期回收", part.name());
                deferred++;
                continue;
            }
            long pages = keep.stream().mapToLong(Window::pages).sum();
            protectedPages += pages;
            candidates++;
            log.info("预警回执分区 preview={} partition={} expiredWindows={} protectedPages={}",
                    preview, part.name(), expired.size(), pages);
            if (preview) continue;

            // 按完整窗口原子移动。后续 DDL 超时不回滚已保护的数据，重试时只检查剩下的窗口。
            for (var window : keep) {
                tx.executeWithoutResult(status -> {
                    var before = mapper.proofs(window, part.lower(), part.upper());
                    if (before.size() != window.pages()
                            || mapper.move(window, part.lower(), part.upper(), today) != window.pages()
                            || !before.equals(mapper.proofs(window, today, today.plusDays(1)))) {
                        throw new IllegalStateException("分区迁移页号、标识或摘要不一致，停止回收");
                    }
                });
            }
            if (!expired.equals(new HashSet<>(mapper.windows(part.lower(), part.upper())))) {
                throw new IllegalStateException("分区内容已变化，停止回收");
            }
            dropGuarded(session, part, scopes);
            dropped++;
        }
        var result = new Result(months, candidates, dropped, deferred, protectedPages);
        log.info("预警回执分区维护 preview={} cutoffUtc={} result={}", preview, cutoff, result);
        return result;
    }

    private boolean busy(Partition part, Collection<Scope> scopes) {
        return scopes.stream().anyMatch(s -> part.contains(s.toTime().toLocalDate()) && !"COMPLETE".equals(s.status()));
    }

    private void dropGuarded(Session session, Partition part, Map<Long, Scope> scopes) {
        // 新建窗口只能写当前 UTC 日，续写必须先锁住原进度行，已完成窗口不会重开原日期。
        // 事务连接只访问进度表，避免自己持有回执表的元数据锁。DDL 在持有命名锁的另一连接执行。
        tx.executeWithoutResult(status -> {
            var current = mapper.scopes();
            if (busy(part, current)) throw new IllegalStateException("已有采集进入目标分区，取消回收");
            for (var scope : scopes.values()) {
                if (!part.contains(scope.toTime().toLocalDate())) continue;
                var locked = mapper.guard(scope.scopeId());
                if (locked == null || !"COMPLETE".equals(locked.status()) || !locked.equals(scope)) {
                    throw new IllegalStateException("采集窗口变化，取消分区回收");
                }
            }
            session.drop(part);
        });
    }

    private record Protection(Set<String> ids, Set<String> invalid, boolean conservative) {
        boolean uncertain(Window window) {
            return conservative && window.completed() != 0 && window.lastPage() <= MAX_PAGES
                    && !invalid.contains(window.windowId());
        }
    }

    private Protection protect(long scopeId, LocalDateTime cutoff) {
        var latest = mapper.recentEnds(scopeId, null, MAX_PAGES, 1);
        if (latest.isEmpty()) return new Protection(Set.of(), Set.of(), true);
        var end = latest.getFirst();
        var newest = end.windowId();
        if (verifier.hasIntactChain(scopeId, newest, end.pageNumber())) {
            return new Protection(Set.of(newest), Set.of(), false);
        }
        var invalid = new HashSet<String>();
        for (var older : mapper.recentEnds(scopeId, cutoff, MAX_PAGES, MAX_CHAIN_CHECKS)) {
            if (newest.equals(older.windowId())) continue;
            if (verifier.hasIntactChain(scopeId, older.windowId(), older.pageNumber())) {
                return new Protection(Set.of(newest, older.windowId()), Set.of(), false);
            }
            invalid.add(older.windowId());
        }
        return new Protection(Set.of(newest), invalid, true);
    }
}
