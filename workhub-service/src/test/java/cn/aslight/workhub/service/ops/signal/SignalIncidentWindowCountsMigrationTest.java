package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-8537152e 缺陷修正：事件表的 window_counts 放不下一个保留周期的分钟桶，归并累加时报写入超长、整轮回滚。
 * 在 H2（MODE=MySQL）下按建表脚本里这一列的定义建表，先复现「满一个保留周期的分钟桶写不进去」，再执行迁移，
 * 核对已有的值不变、写得进去、可以重复执行。真实 MySQL 上的执行由发布时的 Flyway 完成。
 */
class SignalIncidentWindowCountsMigrationTest {
    private static final String CREATE =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_110000__patrol_signal_stage2.sql";
    private static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261220_010000__signal_incident_window_counts_text.sql";
    private static final String EXISTING = "{\"202612190639\":3,\"202612190640\":1}";

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        String definition = Files.readString(Path.of(CREATE), StandardCharsets.UTF_8).lines().map(String::strip)
                .filter(line -> line.startsWith("window_counts")).findFirst().orElseThrow();
        jdbc.execute("CREATE TABLE ops_signal_incident (id BIGINT PRIMARY KEY, " + definition.substring(0, definition.length() - 1) + ")");
        jdbc.update("INSERT INTO ops_signal_incident (id, window_counts) VALUES (1, ?)", EXISTING);
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void theColumnTakesAWholeRetentionOfMinuteBucketsOnceWidened() {
        String wholeRetention = SignalSupport.toJson(wholeRetention());
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE ops_signal_incident SET window_counts = ? WHERE id = 1", wholeRetention),
                "加宽之前：一个事件持续超过约 55 个不同的分钟就写不进去");

        List<String> statements = PermissionTestSchema.statements(MIGRATION);
        assertEquals(1, statements.size());
        assertTrue(statements.getFirst().contains("MODIFY COLUMN `window_counts` TEXT"), statements.getFirst());
        statements.forEach(jdbc::execute);
        statements.forEach(jdbc::execute);

        assertEquals(EXISTING, windowCounts(), "已有的值原样保留");
        jdbc.update("UPDATE ops_signal_incident SET window_counts = ? WHERE id = 1", wholeRetention);
        assertEquals(wholeRetention, windowCounts(), "加宽之后：满一个保留周期的分钟桶写得进去");
    }

    /** 一个事件持续一整天、每分钟都有信号：保留周期内每一分钟一个桶。 */
    private static Map<String, Long> wholeRetention() {
        Map<String, Long> counts = new LinkedHashMap<>();
        String newest = "202612200854";
        for (int minute = 0; minute <= SignalSupport.MINUTE_COUNT_RETENTION; minute++) {
            counts.put(SignalSupport.minuteKey(SignalSupport.minuteOf(newest).minusMinutes(minute)), 123_456L);
        }
        return counts;
    }

    private String windowCounts() {
        return jdbc.queryForObject("SELECT window_counts FROM ops_signal_incident WHERE id = 1", String.class);
    }
}
