package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.ssh.SshTunnel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

class McpDatabaseConnectionTesterTest {

    @Test
    void test_shouldUseDirectConnectionWhenBastionMissing() {
        AtomicReference<McpDatabaseConnectionTester.Input> captured = new AtomicReference<>();
        McpDatabaseConnectionTester tester = new McpDatabaseConnectionTester(captured::set);
        McpDatabaseConnectionTester.Input input = input(null);

        McpDatabaseConnectionTester.Result result = tester.test(input);

        assertTrue(result.success());
        assertEquals("DIRECT", result.connectionMode());
        assertEquals("直连数据库成功", result.message());
        assertEquals(input, captured.get());
    }

    @Test
    void test_shouldUseBastionConnectionWhenConfigured() {
        McpDatabaseConnectionTester tester = new McpDatabaseConnectionTester(input -> {
        });

        McpDatabaseConnectionTester.Result result = tester.test(input(new McpDatabaseConnectionTester.Bastion(
                "bastion", 22, "ops", "ssh-password", null
        )));

        assertTrue(result.success());
        assertEquals("BASTION", result.connectionMode());
        assertEquals("经 SSH 隧道连接数据库成功", result.message());
    }

    @Test
    void actualProbePassesSavedBastionIdIntoTunnel() {
        try (var tunnels = mockStatic(SshTunnel.class)) {
            tunnels.when(() -> SshTunnel.open(any(DatabaseTarget.class)))
                    .thenThrow(new IOException("test tunnel failure"));

            var result = new McpDatabaseConnectionTester().test(input(
                    new McpDatabaseConnectionTester.Bastion("bastion", 22, "ops", "ssh-password", null, 8L)));

            assertFalse(result.success());
            assertEquals("BASTION", result.failureStage());
            ArgumentCaptor<DatabaseTarget> target = ArgumentCaptor.forClass(DatabaseTarget.class);
            tunnels.verify(() -> SshTunnel.open(target.capture()));
            assertEquals(8L, target.getValue().sshTunnel().bastionId());
            assertEquals("db.internal", target.getValue().host());
        }
    }

    @Test
    void actualProbeKeepsAdminWordingWhenTunnelReportsAuthenticationFailure() {
        try (var tunnels = mockStatic(SshTunnel.class)) {
            tunnels.when(() -> SshTunnel.open(any(DatabaseTarget.class)))
                    .thenThrow(new IOException("SSH 隧道认证失败"));

            var result = new McpDatabaseConnectionTester().test(input(
                    new McpDatabaseConnectionTester.Bastion("bastion", 22, "ops", "ssh-password", null)));

            assertFalse(result.success());
            assertEquals("BASTION", result.failureStage());
            assertEquals("SSH 隧道认证失败", result.message(), "隧道层报认证失败时保留具体原因，不退成笼统的“SSH 隧道建立失败”");
        }
    }

    @Test
    void test_shouldDistinguishBastionAndDatabaseFailures() {
        McpDatabaseConnectionTester bastionTester = new McpDatabaseConnectionTester(input -> {
            throw new McpDatabaseConnectionTester.ProbeException("BASTION", "SSH 隧道认证失败", null);
        });
        McpDatabaseConnectionTester databaseTester = new McpDatabaseConnectionTester(input -> {
            throw new SQLException("Access denied for user");
        });

        McpDatabaseConnectionTester.Result bastionResult = bastionTester.test(input(
                new McpDatabaseConnectionTester.Bastion("bastion", 22, "ops", "ssh-password", null)
        ));
        McpDatabaseConnectionTester.Result databaseResult = databaseTester.test(input(null));

        assertFalse(bastionResult.success());
        assertEquals("BASTION", bastionResult.failureStage());
        assertEquals("SSH 隧道认证失败", bastionResult.message());
        assertFalse(databaseResult.success());
        assertEquals("DATABASE", databaseResult.failureStage());
        assertEquals("数据库认证失败", databaseResult.message());
    }

    @Test
    void jdbcUrl_shouldApplyConnectionAndSocketTimeouts() {
        String url = McpDatabaseConnectionTester.jdbcUrl("db.internal", 3306, "asset");

        assertTrue(url.startsWith("jdbc:mysql://db.internal:3306/asset?"));
        assertTrue(url.contains("allowPublicKeyRetrieval=true"));
        assertTrue(url.contains("connectTimeout=8000"));
        assertTrue(url.contains("socketTimeout=8000"));
    }

    private McpDatabaseConnectionTester.Input input(McpDatabaseConnectionTester.Bastion bastion) {
        return new McpDatabaseConnectionTester.Input(
                "db.internal", 3306, "asset", "readonly", "db-password", bastion
        );
    }
}
