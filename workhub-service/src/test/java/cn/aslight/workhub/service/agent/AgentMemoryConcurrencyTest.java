package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse.*;
import cn.aslight.workhub.service.agent.AgentMemoryFiles.Body;
import cn.aslight.workhub.service.agent.AgentMemoryStore.*;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.Server;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
class AgentMemoryConcurrencyTest extends AgentMemoryFixture {
    private static void copy(Path root, Path replica) throws IOException {
        Path originals = root.resolve(".memory-store");
        try (var paths = Files.walk(originals)) {
            for (Path p : paths.toList()) {
                Path dest = replica.resolve(root.relativize(p));
                if (Files.isDirectory(p)) Files.createDirectories(dest);
                else Files.copy(p, dest);
            }
        }
    }

    private static AgentMemoryStore node(JdbcDataSource db, Path path) throws Exception {
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(AgentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(config);
        var dao = new SqlSessionTemplate(factory.getObject()).getMapper(AgentMapper.class);
        var json = new ObjectMapper();
        return new AgentMemoryStore(dao, null, new AgentWorkspaceService(null, null, null, null, json, path.toString()),
                json, Clock.systemUTC(), new TransactionTemplate(new DataSourceTransactionManager(db)));
    }

    private static Candidate prepare(AgentMemoryStore store, String id, String marker) {
        var current = store.current(id);
        var next = new ArrayList<>(current.items());
        next.add(Item.changed(null, null, new Body("probe", "合成", "reference", marker), store.now()));
        return store.prepare(current.head(), next, "CREATE", "owner", null);
    }

    private static String publish(AgentMemoryStore store, Candidate draft) {
        try {
            return store.transaction(() -> {
                store.lockIdle(draft.base().agentId());
                return "generation-" + store.publish(draft);
            });
        } catch (AgentMemoryException ex) {
            return ex.code();
        }
    }

    @Test void twoCandidatesForOneGenerationExactlyOneWinner() throws Exception {
        var second = node(dataSource, root);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(2);
            List<Future<String>> futures = new ArrayList<>();
            for (var node : List.of(store, second)) futures.add(pool.submit(() -> {
                var candidate = prepare(node, agent.id(), node == store ? "primary" : "secondary");
                gate.await(10, TimeUnit.SECONDS);
                return publish(node, candidate);
            }));
            assertEquals(Set.of("generation-1", "STALE_VERSION"), Set.of(futures.get(0).get(), futures.get(1).get()));
            var current = second.current(agent.id());
            assertEquals(1, current.items().size());
            assertEquals(service.list(agent.id(), "owner").getFirst().content(), second.body(current.items().getFirst()).content());
            assertEquals(1, auditCount("CREATE"));
        } finally { second.close(); }
    }

    @Test void distinctEmployeesCreateTheSameNameConcurrentlyAndCopiesFailClosed() throws Exception {
        List<String> employees = List.of(agent.id(), otherAgent.id(), agent("third", "owner").id());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (var employee : employees) {
                futures.add(pool.submit(() -> service.create(employee, new CreateRequest("probe", "", null, employee), "owner")));
            }
            for (var f : futures) f.get();
        }
        for (var employee : employees) {
            assertEquals(employee, service.list(employee, "owner").getFirst().content());
            assertTrue(Files.readString(memoryDirectory(employee).resolve("MEMORY.md")).contains("(probe.md)"));
        }
        var replica = root.resolve("detached");
        copy(root, replica);
        var detached = node(dataSource, replica);
        assertEquals(503, assertThrows(AgentMemoryException.class, () -> detached.current(agent.id())).status());
        assertThrows(AgentMemoryException.class, () -> node(dataSource, root.resolve("absent")).current(agent.id()));
        assertEquals(3, auditCount("CREATE"));
    }

    @Test void afterFullShutdownAnEmptyOrUnrelatedRootCannotClaimTheDatabase() throws Exception {
        service.create(agent.id(), new CreateRequest("probe", "", null, "已发布"), "owner");
        store.renewStorageProbe();
        store.close();
        assertNull(mapper.storageProbe());
        Path other = Files.createDirectory(root.resolve("empty"));
        try (var wrong = node(dataSource, other)) {
            assertThrows(AgentMemoryException.class, () -> wrong.current(otherAgent.id()));
            assertThrows(AgentMemoryException.class, () -> wrong.prepare(store.head(otherAgent.id()), List.of(),
                    "CREATE", "other", null));
            assertFalse(Files.exists(other.resolve(".memory-store/.identity")));
            Files.writeString(other.resolve(".memory-store/.identity"), AgentMemoryFiles.id());
            assertThrows(AgentMemoryException.class, () -> wrong.current(otherAgent.id()));
            assertNull(mapper.storageProbe());
            Files.writeString(other.resolve(".memory-store/.identity"), store.head(agent.id()).storeId());
            assertThrows(AgentMemoryException.class, () -> wrong.current(otherAgent.id()));
            assertNull(mapper.storageProbe(), "复制标识缺少已发布清单，不能占用登记");
        }
        assertEquals("已发布", service.list(agent.id(), "owner").getFirst().content());
    }

    /** 另一块磁盘上的持有者留下的登记：库里有牌子，本机没有它的校验文件。secondsAgo 是最后一次续期距今的秒数。 */
    private void registrationLeftElsewhere(int secondsAgo) {
        mapper.registerStorageProbe("foreign-holder", AgentMemoryFiles.hash("nonce"), store.head(agent.id()).storeId());
        jdbc.update("UPDATE pm_agent_memory_operation SET created_at = DATEADD('SECOND', -?, CURRENT_TIMESTAMP)"
                + " WHERE operation_id = 'foreign-holder'", secondsAgo);
    }

    @Test void registrationLeftByACrashedHolderOnAnotherDiskIsReclaimedOnlyAfterNinetySeconds() throws Exception {
        service.create(agent.id(), new CreateRequest("probe", "", null, "已发布"), "owner");
        store.close();
        assertNull(mapper.storageProbe());
        registrationLeftElsewhere(30);
        try (var successor = node(dataSource, root)) {
            assertEquals(503, assertThrows(AgentMemoryException.class, () -> successor.current(agent.id())).status());
            assertEquals("foreign-holder", mapper.storageProbe().operationId(), "登记仍在续期窗口内，持有者可能还活着");
            jdbc.update("UPDATE pm_agent_memory_operation SET created_at = DATEADD('SECOND', -120, CURRENT_TIMESTAMP)"
                    + " WHERE operation_id = 'foreign-holder'");
            assertEquals("已发布", successor.body(successor.current(agent.id()).items().getFirst()).content());
            assertNotEquals("foreign-holder", mapper.storageProbe().operationId(), "过期登记已被本机的新登记取代");
        }
        assertEquals("已发布", service.list(agent.id(), "owner").getFirst().content());
    }

    @Test void reclaimingAStaleRegistrationStillRequiresEveryPublishedManifest() throws Exception {
        service.create(agent.id(), new CreateRequest("probe", "", null, "已发布"), "owner");
        store.close();
        registrationLeftElsewhere(120);
        AgentMemoryFiles.removeTree(root.resolve(".memory-store").resolve(agent.id()).resolve("versions"));
        try (var incomplete = node(dataSource, root)) {
            assertEquals(503, assertThrows(AgentMemoryException.class, () -> incomplete.current(agent.id())).status());
            assertNull(mapper.storageProbe(), "缺已发布清单的存储不能占用登记");
        }
    }

    @Test void storageStateNamesWhatFailedUsingOnlyFixedWordsAndCounts() throws Exception {
        service.create(agent.id(), new CreateRequest("probe", "", null, "已发布"), "owner");
        store.renewStorageProbe();
        String healthy = store.storageState();
        assertTrue(healthy.contains("标识=存在，登记=续期中") && healthy.contains("凭证文件=在本机"), healthy);
        assertTrue(healthy.contains("正式存储数=1，清单总数=1，缺失=0，不符=0"), healthy);

        // 与 2026-12-26 开发机的状态相同：另一台机器的持有者停了，本机没有标识和版本目录
        store.close();
        registrationLeftElsewhere(37200);
        Files.delete(root.resolve(".memory-store/.identity"));
        AgentMemoryFiles.removeTree(root.resolve(".memory-store").resolve(agent.id()).resolve("versions"));
        String broken = store.storageState();
        assertTrue(broken.contains("标识=缺失，登记=已过期(37200秒前)，凭证文件=不在本机"), broken);
        assertTrue(broken.contains("正式存储数=1，清单总数=1，缺失=1，不符=0"), broken);
        for (String state : List.of(healthy, broken)) assertFalse(state.contains(root.toString()), state);
    }

    @Test void oldPageAndLateWorkerCannotOverwriteCommittedRevisions() {
        var delayed = prepare(store, agent.id(), "late");
        service.create(agent.id(), new CreateRequest("probe", "", null, "first"), "owner", null, 0L, "create");
        var edit = new UpdateRequest("", null, "last");
        service.update(agent.id(), "probe", edit, "owner", null, 1L, "edit");
        assertEquals("STALE_VERSION", publish(store, delayed));
        var stale = assertThrows(AgentMemoryException.class,
                () -> service.update(agent.id(), "probe", edit, "owner", null, 1L, "stale-edit"));
        assertEquals("STALE_VERSION", stale.code());
        assertEquals(2L, store.head(agent.id()).generation());
        assertEquals("last", service.list(agent.id(), "owner").getFirst().content());
    }

    /** 在单独的 JVM 中访问同一个合成内存库，分别核对复制磁盘和共享文件锁。 */
    @Test
    @EnabledIfSystemProperty(named = "workhub.test.isolated", matches = "true")
    @EnabledIfSystemProperty(named = "h2.bindAddress", matches = "127.0.0.1")
    void separateJvmRequiresLiveStorageAndRejectsLatePublication() throws Exception {
        assertEquals("127.0.0.1", org.h2.engine.SysProperties.BIND_ADDRESS);
        var server = Server.createTcpServer("-tcpPort", "0", "-tcpDaemon", "-ifExists").start();
        try {
            service.create(agent.id(), new CreateRequest("existing", "", null, "unchanged"), "owner");
            Path replica = root.resolve("replica");
            String db = dataSource.getURL().split(";", 2)[0].substring("jdbc:h2:".length());
            String url = "jdbc:h2:tcp://127.0.0.1:" + server.getPort() + "/" + db;
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-Djava.io.tmpdir=" + root, "-Duser.home=" + root, "-cp", System.getProperty("java.class.path"),
                    getClass().getName(), url, root.toString(), replica.toString(), agent.id())
                    .redirectError(root.resolve("child-error").toFile());
            child.environment().clear();
            Process process = child.start();
            try (var reader = process.inputReader()) {
                var ready = reader.lines().filter(line -> line.startsWith("PROOF:")).findFirst();
                if (ready.isEmpty()) fail(Files.readString(root.resolve("child-error")).substring(0,
                        (int) Math.min(Files.size(root.resolve("child-error")), 550)));
                assertEquals("PROOF:COPY_BLOCKED_AND_READY", ready.orElseThrow());
                assertEquals("generation-2", publish(store, prepare(store, agent.id(), "winner")));
                process.getOutputStream().write(1);
                process.getOutputStream().flush();
                assertTrue(process.waitFor(15, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue());
                assertEquals("winner", store.body(store.current(agent.id()).find(null, "probe")).content());
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        } finally { server.stop(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !args[0].matches("jdbc:h2:tcp://127\\.0\\.0\\.1:[0-9]+/mem:[a-f0-9-]{36}")) {
            throw new IllegalArgumentException();
        }
        var db = new JdbcDataSource();
        db.setURL(args[0]);
        // 独立进程复制，避免 POSIX 同进程关闭副本来源描述符释放原持有者的文件锁。
        copy(Path.of(args[1]), Path.of(args[2]));
        var detached = node(db, Path.of(args[2]));
        assertEquals(503, assertThrows(AgentMemoryException.class, () -> detached.current(args[3])).status());
        var shared = node(db, Path.of(args[1]));
        try {
            var draft = prepare(shared, args[3], "loser");
            System.out.println("PROOF:COPY_BLOCKED_AND_READY");
            assertEquals(1, System.in.read());
            assertEquals("STALE_VERSION", publish(shared, draft));
            assertEquals("winner", shared.body(shared.current(args[3]).find(null, "probe")).content());
        } finally { shared.close(); }
    }
}
