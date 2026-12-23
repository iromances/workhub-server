package cn.aslight.workhub.service.agent;

import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** CLI 进程的身份探测与停止。父 PID 消失不能证明其子进程树已停止，收尾时仍须确认整棵树。 */
@Component
public class AgentCliProcessProbe {
    /** 只排除仍存活的同一进程：本机进程不存在或已被复用即视为原进程结束；其他主机与无法确认身份的情况保持等待。 */
    public String observe(String host, Long pid, String startInstant) {
        try {
            if (!InetAddress.getLocalHost().getHostName().equals(host)) return "REMOTE_HOST";
            if (pid == null) return "IDENTITY_UNAVAILABLE";
            var process = ProcessHandle.of(pid).filter(ProcessHandle::isAlive);
            if (process.isEmpty()) return "PARENT_NOT_FOUND";
            var actualStart = process.get().info().startInstant();
            if (startInstant == null || actualStart.isEmpty()) return "LIVE_IDENTITY_UNAVAILABLE";
            return Instant.parse(startInstant).equals(actualStart.get()) ? "RUNNING" : "PID_REUSED";
        } catch (DateTimeParseException ex) {
            return "LIVE_IDENTITY_UNAVAILABLE";
        } catch (UnknownHostException | SecurityException ex) {
            return "IDENTITY_UNAVAILABLE";
        }
    }

    /** 停止整棵进程树并确认：WorkHub MCP 调用都在 CLI 进程树内，进程树停止即无在途企业调用。 */
    static boolean stopTree(Process process, Map<Long, ProcessHandle> descendants) {
        process.descendants().forEach(child -> descendants.put(child.pid(), child));
        descendants.values().forEach(child -> { if (child.isAlive()) child.destroy(); });
        if (process.isAlive()) process.destroy();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            descendants.values().forEach(child -> { if (child.isAlive()) child.destroyForcibly(); });
            if (process.isAlive()) process.destroyForcibly();
            if (!process.isAlive() && descendants.values().stream().noneMatch(ProcessHandle::isAlive)) return confirmed(process);
            try { Thread.sleep(20); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return false; }
        } while (System.nanoTime() < until);
        return !process.isAlive() && descendants.values().stream().noneMatch(ProcessHandle::isAlive) && confirmed(process);
    }

    private static boolean confirmed(Process process) {
        if (process instanceof WindowsAgentBridge bridge) return bridge.confirmedStopped();
        return !(process instanceof WindowsAgentProcess job) || job.confirmedStopped();
    }
}
