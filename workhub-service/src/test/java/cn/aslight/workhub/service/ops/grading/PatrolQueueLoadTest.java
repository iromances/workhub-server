package cn.aslight.workhub.service.ops.grading;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import static cn.aslight.workhub.service.ops.grading.PatrolJournal.utc;
import static org.junit.jupiter.api.Assertions.*;

/** T09 隔离服务层基线。仅在明确指定时执行，避免把共享 CI 负载当作业务回归。 */
@EnabledIfSystemProperty(named = "workhub.test.patrol.load", matches = "true")
class PatrolQueueLoadTest extends PatrolWorkflowFixture {
    private static final int SIZE = 10_000;
    private static final int CLIENTS = 10;
    private static final int SAMPLES = 30;

    @Test
    @Timeout(150)
    void scopedQueueAndPreviewWithTenConcurrentOperators() throws Exception {
        seed();
        var queries = queryService();
        var input = json.createObjectNode().put("businessLineCode", LINE).put("environmentCode", "PROD");
        input.set("risk", graded("probe", "P2", "CATASTROPHIC").at("/findings/0/risk"));
        IntConsumer page = index -> {
            var q = new PatrolQueryService.Query(null, null, null, null, null, false, false, false,
                    null, null, 1 + index % 10, 20, null, null);
            var result = queries.page(q, "primary");
            assertEquals(SIZE, result.total());
            assertEquals(20, result.items().size());
            assertEquals(SIZE - (index % 10) * 20L, result.items().getFirst().id());
        };
        IntConsumer preview = ignored -> assertEquals("P0", queries.preview(input.deepCopy(), "primary").grade().currentSeverity());
        double listP95 = measure("page", page);
        double previewP95 = measure("preview", preview);
        assertEquals(1, count("ops_patrol_assessment_event"));
        assertEquals(0, count("pm_iteration_ticket"));
        assertTrue(listP95 <= 500, "列表 P95 超过 500ms");
        assertTrue(previewP95 <= 200, "试算 P95 超过 200ms");
    }

    private void seed() {
        accept(graded("load", "P3", null), PROD);
        var a = active();
        assertEquals(1L, a.id);
        jdbc.batchUpdate("""
                INSERT INTO ops_patrol_assessment (id, business_line_code, environment_code, signature, round_no, title,
                    nature, verification_status, needs_verification, current_severity, handling_status, detected_at,
                    next_due_at, respond_due_at, version, state_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, 'IMPROVEMENT', 'VERIFIED', 0, 'P3', 'IMPROVEMENT', ?, ?, ?, 1, ?, ?, ?)
                """, IntStream.rangeClosed(2, SIZE).boxed().toList(), 250, (statement, id) -> {
            a.id = id.longValue();
            a.signature = "disk-" + id;
            statement.setInt(1, id);
            statement.setString(2, a.businessLineCode);
            statement.setString(3, a.environmentCode);
            statement.setString(4, a.signature);
            statement.setString(5, a.title);
            statement.setObject(6, utc(a.detectedAt));
            statement.setObject(7, utc(a.nextDueAt));
            statement.setObject(8, utc(a.timing.respondDueAt()));
            statement.setString(9, journal.snapshot(a));
            statement.setObject(10, utc(a.createdAt));
            statement.setObject(11, utc(a.updatedAt));
        });
    }

    private double measure(String name, IntConsumer query) throws Exception {
        var gate = new CyclicBarrier(CLIENTS);
        double[] times = new double[CLIENTS * SAMPLES];
        try (var pool = Executors.newFixedThreadPool(CLIENTS)) {
            var tasks = IntStream.range(0, CLIENTS).mapToObj(worker -> pool.submit(() -> {
                for (int i = 0; i < 5; i++) tx.executeWithoutResult(t -> query.accept(worker));
                gate.await(30, TimeUnit.SECONDS);
                for (int i = 0; i < SAMPLES; i++) {
                    int index = worker * SAMPLES + i;
                    long start = System.nanoTime();
                    tx.executeWithoutResult(t -> query.accept(index));
                    times[index] = (System.nanoTime() - start) / 1_000_000.0;
                }
                return true;
            })).toList();
            for (var task : tasks) task.get();
        }
        Arrays.sort(times);
        double p95 = times[times.length * 95 / 100 - 1];
        System.out.printf(Locale.ROOT, "PATROL_LOAD %s rows=%d clients=%d samples=%d p50=%.2fms p95=%.2fms max=%.2fms%n",
                name, SIZE, CLIENTS, times.length, times[times.length / 2 - 1], p95, times[times.length - 1]);
        return p95;
    }
}
