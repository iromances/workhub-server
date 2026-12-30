package cn.aslight.workhub.dao.ops;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** 分区 DDL 隐式提交。使用独立连接上的 MySQL 命名锁串行化所有实例，绝不与采集共用事务。 */
@Repository
public class SystemAlertReceiptPartitions {
    private static final String TABLE = "ops_system_alert_collection_page";
    private static final String LOCK = "CONCAT('wh.receipt.', LEFT(SHA2(DATABASE(),256), 40))";
    private final JdbcTemplate jdbc;

    public SystemAlertReceiptPartitions(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public <T> T exclusive(Function<Session, T> work) {
        return jdbc.execute((ConnectionCallback<T>) connection -> {
            if (!connection.getAutoCommit()) throw new IllegalStateException("分区维护不可在业务事务中执行");
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            db.setQueryTimeout(30);
            var previous = db.queryForObject("SELECT @@SESSION.lock_wait_timeout", Long.class);
            if (!Objects.equals(1, db.queryForObject("SELECT GET_LOCK(" + LOCK + ", 0)", Integer.class))) {
                throw new IllegalStateException("已有回执分区任务在运行或无法获取维护锁");
            }
            try {
                db.execute("SET SESSION lock_wait_timeout = 2");
                return work.apply(new Session(db));
            } finally {
                try {
                    db.execute("SET SESSION lock_wait_timeout = " + previous);
                } finally {
                    db.queryForObject("SELECT RELEASE_LOCK(" + LOCK + ")", Integer.class);
                }
            }
        });
    }

    public record Partition(LocalDate lower, LocalDate upper) {
        public boolean contains(LocalDate day) {
            return !day.isBefore(lower) && day.isBefore(upper);
        }
        public String name() {
            return nameOf(upper.minusDays(1));
        }
    }

    private static String nameOf(LocalDate day) {
        return "p" + day.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    public static class Session {
        private final JdbcTemplate db;

        Session(JdbcTemplate db) {
            this.db = db;
        }

        public List<Partition> layout() {
            // MySQL 的 PARTITIONS 不提供 ENGINE，按库名和表名从 TABLES 读取。
            return db.query("""
                    SELECT p.partition_name, p.partition_method, p.partition_expression, p.partition_description,
                           p.subpartition_name, t.engine
                    FROM information_schema.partitions p
                    JOIN information_schema.tables t
                      ON t.table_schema = p.table_schema AND t.table_name = p.table_name
                    WHERE p.table_schema = DATABASE() AND p.table_name = 'ops_system_alert_collection_page'
                    ORDER BY p.partition_ordinal_position
                    """, rs -> {
                var partitions = new ArrayList<Partition>();
                LocalDate lower = LocalDate.of(1000, 1, 1);
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null) throw new IllegalStateException("回执表未分区，需先执行存量迁移");
                    if (!"RANGE COLUMNS".equalsIgnoreCase(rs.getString(2))
                            || !"partition_date".equalsIgnoreCase(rs.getString(3).replace("`", "").trim())
                            || rs.getString(5) != null || !"InnoDB".equalsIgnoreCase(rs.getString(6))) {
                        throw new IllegalStateException("回执表分区定义不符，停止维护");
                    }
                    var upper = LocalDate.parse(rs.getString(4).replace("'", ""));
                    var partition = new Partition(lower, upper);
                    if (!upper.isAfter(lower) || !partition.name().equals(name)) {
                        throw new IllegalStateException("回执分区名称与实际边界不符");
                    }
                    partitions.add(partition);
                    lower = upper;
                }
                if (partitions.isEmpty()) throw new IllegalStateException("无法读取回执分区元数据");
                return List.copyOf(partitions);
            });
        }

        // 只拼接由日期生成的白名单标识符。每月所有日分区由同一条 ALTER 原子创建。
        public void appendMonth(LocalDate first) {
            var definitions = new ArrayList<String>();
            var end = first.withDayOfMonth(1).plusMonths(1);
            for (var d = first; d.isBefore(end); d = d.plusDays(1)) {
                definitions.add("PARTITION " + nameOf(d) + " VALUES LESS THAN ('" + d.plusDays(1) + "')");
            }
            alter("ADD PARTITION (" + String.join(",", definitions) + ")");
        }

        public void drop(Partition partition) {
            alter("DROP PARTITION " + partition.name());
        }

        private void alter(String operation) {
            // 显式禁止回退到复制整表或阻塞并发写入的算法。
            db.execute("ALTER TABLE " + TABLE + " ALGORITHM=INPLACE, LOCK=NONE, " + operation);
        }
    }
}
