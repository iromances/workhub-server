package cn.aslight.workhub.maintenance;

import cn.aslight.workhub.service.ops.signal.SlowSqlTicketCleanup;

import java.sql.Connection;
import java.sql.DriverManager;

/**
 * 一次性维护命令（REQ-8537152e v1.11，T-27）：物理删除信号核实为慢 SQL 建的、还没有开始任何环节的迭代工单。
 * 怎么认工单、删什么，见 {@link SlowSqlTicketCleanup}。
 *
 * <p>默认只预览，只有显式传入 {@code --apply} 才写数据库。连接信息通过
 * {@code WORKHUB_SLOW_SQL_TICKET_CLEANUP_JDBC_URL}、{@code WORKHUB_SLOW_SQL_TICKET_CLEANUP_DB_USER} 和
 * {@code WORKHUB_SLOW_SQL_TICKET_CLEANUP_DB_PASSWORD} 环境变量传入。</p>
 */
public final class SlowSqlTicketCleanupCli {

    private SlowSqlTicketCleanupCli() {
    }

    public static void main(String[] args) throws Exception {
        boolean apply = args.length == 1 && "--apply".equals(args[0]);
        if (args.length > 1 || (args.length == 1 && !apply)) {
            throw new IllegalArgumentException("仅支持无参数 dry-run 或 --apply");
        }

        String jdbcUrl = requiredEnvironment("WORKHUB_SLOW_SQL_TICKET_CLEANUP_JDBC_URL");
        String user = requiredEnvironment("WORKHUB_SLOW_SQL_TICKET_CLEANUP_DB_USER");
        String password = requiredEnvironment("WORKHUB_SLOW_SQL_TICKET_CLEANUP_DB_PASSWORD");
        try (Connection connection = DriverManager.getConnection(jdbcUrl, user, password)) {
            SlowSqlTicketCleanup.run(connection, apply, System.out);
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少环境变量 " + name);
        }
        return value;
    }
}
