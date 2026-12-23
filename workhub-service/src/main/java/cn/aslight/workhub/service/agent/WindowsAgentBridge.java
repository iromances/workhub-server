package cn.aslight.workhub.service.agent;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 无网络能力的 AppContainer 只能通过本轮的标准流访问已有出口。
 * 子进程仅提供流编号和数据。目标地址、端口由父进程固定，授权和上游校验由 AgentCliRelay 执行。
 */
final class WindowsAgentBridge extends Process {
    private static final int CHUNK = 16384;
    private final Process child;
    private final int port;
    private final Map<Integer, Socket> sockets = new ConcurrentHashMap<>();
    private final PipedInputStream protocol = new PipedInputStream(65536);
    private final OutputStream sink;
    // Win32 同步管道会阻塞原生线程。每轮独立读写，避免并发员工占尽虚拟线程的载体。
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("agent-stdio-write").factory());
    private final OutputStream commands = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}); }
        @Override public void write(byte[] buf, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, buf.length);
            for (int i = 0; i < len; i += CHUNK) frame(0, buf, off + i, Math.min(CHUNK, len - i));
        }
        @Override public void close() throws IOException { sink.close(); }
    };

    WindowsAgentBridge(Process child, int port) throws IOException {
        this.child = child;
        this.port = port;
        sink = child.getOutputStream();
        var out = new PipedOutputStream(protocol);
        Thread.ofPlatform().daemon().name("agent-stdio-read").start(() -> pump(out));
    }

    static byte[] module(int port) throws IOException {
        if (port < 1 || port > 65535) throw new IOException("无效的轮次出口");
        try (var resource = WindowsAgentBridge.class.getResourceAsStream("/agent/windows-relay.cjs")) {
            if (resource == null) throw new IOException("缺少轮次通信模块");
            return new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__WORKHUB_PORT__", Integer.toString(port))
                    .replace("__WORKHUB_PIPE__", UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8);
        }
    }

    private synchronized void frame(int id, byte[] bytes, int offset, int count) throws IOException {
        String data = count < 0 ? "C" : "D" + Base64.getEncoder().encodeToString(
                Arrays.copyOfRange(bytes, offset, offset + count));
        byte[] bytesToSend = ("!" + id + ":" + data + "\n").getBytes(StandardCharsets.US_ASCII);
        // 同步等待本帧完成再接收下一帧，保留背压和原始顺序。
        try {
            writer.submit(() -> {
                sink.write(bytesToSend);
                sink.flush();
                return null;
            }).get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("轮次通信中断");
        } catch (ExecutionException | RejectedExecutionException ex) {
            throw new IOException("轮次管道已关闭", ex);
        }
    }

    private void pump(OutputStream out) {
        try (out; var input = new BufferedInputStream(child.getInputStream(), 65536)) {
            // 按行首区分数据帧和 CLI 消息。只有数据帧需要缓冲，CLI 长消息原样流过。
            while (true) {
                int first = input.read();
                if (first < 0) return;
                if (first == '!') {
                    StringBuilder frame = new StringBuilder();
                    int b;
                    while ((b = input.read()) != '\n') {
                        if (b < 0 || frame.length() >= 22000) throw new IOException("通信帧无效");
                        frame.append((char) b);
                    }
                    receive(frame.toString().stripTrailing());
                } else {
                    int b = first;
                    do {
                        if (b < 0) throw new IOException("轮次通信中断");
                        out.write(b);
                    } while (b != '\n' && (b = input.read()) >= 0);
                    out.flush();
                }
            }
        } catch (IOException | RuntimeException ex) {
            if (child.isAlive()) child.destroyForcibly();
        } finally {
            writer.shutdown();
            sockets.values().forEach(WindowsAgentBridge::closeSocket);
            sockets.clear();
        }
    }

    private void receive(String frame) throws IOException {
        int sep = frame.indexOf(':');
        if (sep < 1 || sep > 10 || frame.length() <= sep + 1) throw new IOException("无效轮次通信帧");
        int id = Integer.parseInt(frame, 0, sep, 10);
        if (id <= 0) throw new IOException("无效轮次流");
        switch (frame.charAt(sep + 1)) {
            case 'O' -> {
                if (sockets.size() >= 12 || sockets.containsKey(id)) throw new IOException("轮次连接受限");
                var socket = new Socket(Proxy.NO_PROXY);
                sockets.put(id, socket);
                socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                Thread.ofVirtual().name("agent-relay").start(() -> reply(id, socket));
            }
            case 'D' -> {
                var socket = sockets.get(id);
                if (socket != null) socket.getOutputStream().write(Base64.getDecoder().decode(frame.substring(sep + 2)));
            }
            case 'C' -> closeSocket(sockets.remove(id));
            default -> throw new IOException("未知轮次操作");
        }
    }

    private void reply(int id, Socket socket) {
        try (socket) {
            byte[] buffer = new byte[CHUNK];
            for (int read; (read = socket.getInputStream().read(buffer)) != -1;) frame(id, buffer, 0, read);
        } catch (IOException ignored) {
            // 取消或出口关闭时结束对应连接。
        } finally {
            if (sockets.remove(id, socket)) {
                try { frame(id, null, 0, -1); } catch (IOException ignored) { }
            }
        }
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    boolean confirmedStopped() {
        return child instanceof WindowsAgentProcess job && job.confirmedStopped();
    }

    @Override public OutputStream getOutputStream() { return commands; }
    @Override public InputStream getInputStream() { return protocol; }
    @Override public InputStream getErrorStream() { return child.getErrorStream(); }
    @Override public int waitFor() throws InterruptedException { return child.waitFor(); }
    @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return child.waitFor(timeout, unit); }
    @Override public int exitValue() { return child.exitValue(); }
    @Override public long pid() { return child.pid(); }
    @Override public ProcessHandle toHandle() { return child.toHandle(); }
    @Override public ProcessHandle.Info info() { return child.info(); }
    @Override public boolean isAlive() { return child.isAlive(); }
    @Override public void destroy() { child.destroy(); }
    @Override public Process destroyForcibly() { child.destroyForcibly(); return this; }
}
