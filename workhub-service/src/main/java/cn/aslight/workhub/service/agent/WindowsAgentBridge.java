package cn.aslight.workhub.service.agent;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 无网络能力的 AppContainer 只能通过本轮的标准流访问已有出口。
 * 子进程仅提供流编号和数据。目标地址、端口由父进程固定，授权和上游校验由 AgentCliRelay 执行。
 */
final class WindowsAgentBridge extends Process {
    private static final System.Logger LOG = System.getLogger(WindowsAgentBridge.class.getName());
    private enum Failure { INVALID_FRAME, STREAM_LIMIT, PIPE_READ, PIPE_WRITE, INTERNAL }
    private static final int CHUNK = 16384;
    private static final int MAX_STREAMS = 12;
    private final Process child;
    private final int port;
    private final Map<Integer, Connection> sockets = new ConcurrentHashMap<>();
    private final AtomicBoolean aborted = new AtomicBoolean();
    private volatile boolean closing;
    private int lastOpened;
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
        @Override public void close() throws IOException {
            closing = true;
            sink.close();
        }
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
        if (id > 0 && count >= 0) {
            var connection = sockets.get(id);
            if (connection == null || connection.closed.get()) return;
        }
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
                        if (b < 0 || frame.length() >= 22000) throw new IllegalArgumentException();
                        frame.append((char) b);
                    }
                    if (!frame.isEmpty() && frame.charAt(frame.length() - 1) == '\r') frame.setLength(frame.length() - 1);
                    receive(frame.toString());
                } else {
                    int b = first;
                    do {
                        if (b < 0) throw new IOException("轮次通信中断");
                        out.write(b);
                    } while (b != '\n' && (b = input.read()) >= 0);
                    out.flush();
                }
            }
        } catch (IllegalArgumentException ex) {
            abort(Failure.INVALID_FRAME);
        } catch (RejectedExecutionException ex) {
            abort(Failure.STREAM_LIMIT);
        } catch (IOException ex) {
            abort(Failure.PIPE_READ);
        } catch (RuntimeException ex) {
            abort(Failure.INTERNAL);
        } finally {
            closing = true;
            sockets.values().forEach(connection -> connection.close(false));
            writer.shutdown();
        }
    }

    private void abort(Failure reason) {
        if (child.isAlive() && aborted.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.ERROR, "Windows 员工通信桥终止进程，原因=" + reason);
            child.destroyForcibly();
        }
    }

    private void receive(String line) {
        int sep = line.indexOf(':');
        if (sep < 1 || sep > 10 || line.length() <= sep + 1 || line.charAt(0) < '1') throw new IllegalArgumentException();
        int id = Integer.parseInt(line, 0, sep, 10);
        char action = line.charAt(sep + 1);
        if (action != 'D' && line.length() != sep + 2) throw new IllegalArgumentException();
        // windows-relay.cjs 从 1 连续分配编号。关闭后不可复用，合法迟到的 D/C 不能打到新连接。
        if (action != 'O' && id > lastOpened) throw new IllegalArgumentException();
        switch (action) {
            case 'O' -> {
                if (id != lastOpened + 1L) throw new IllegalArgumentException();
                if (sockets.size() >= MAX_STREAMS) throw new RejectedExecutionException();
                lastOpened = id;
                var connection = new Connection(id);
                sockets.put(id, connection);
                Thread.ofVirtual().name("agent-relay-connect").start(connection::send);
            }
            case 'D' -> {
                byte[] data = Base64.getDecoder().decode(line.substring(sep + 2));
                if (data.length == 0 || data.length > CHUNK) throw new IllegalArgumentException();
                var connection = sockets.get(id);
                if (connection != null && !connection.closed.get() && !connection.pending.offer(data)) {
                    throw new RejectedExecutionException();
                }
            }
            case 'C' -> {
                var connection = sockets.get(id);
                if (connection != null) connection.close(false);
            }
            default -> throw new IllegalArgumentException();
        }
    }

    /** 每条连接独立建连并按序写入。不能在标准输出读取线程里等待 TCP 或向子进程回写。 */
    private final class Connection {
        private final int id;
        private final Socket socket = new Socket(Proxy.NO_PROXY);
        private final AtomicBoolean closed = new AtomicBoolean();
        // 单帧至多 16 KiB，容纳出口允许的 8 MiB 请求和头部，禁止无限制积压。
        private final ArrayBlockingQueue<byte[]> pending = new ArrayBlockingQueue<>(520);

        Connection(int id) { this.id = id; }

        void send() {
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                var output = socket.getOutputStream();
                Thread.ofVirtual().name("agent-relay-reply").start(this::reply);
                while (!closed.get()) {
                    byte[] data = pending.take();
                    if (data.length == 0) return;
                    output.write(data);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 拒绝连接或写入时对端复位，仅结束本流。
            } catch (RuntimeException ex) {
                abort(Failure.INTERNAL);
            } finally {
                close(true);
            }
        }

        void reply() {
            try {
                var input = socket.getInputStream();
                byte[] buffer = new byte[CHUNK];
                for (int read; (read = input.read(buffer)) != -1;) {
                    try {
                        frame(id, buffer, 0, read);
                    } catch (IOException ex) {
                        if (!closing) abort(Failure.PIPE_WRITE);
                        return;
                    }
                }
            } catch (IOException ignored) {
                // TCP 读取失败不会破坏其他流的帧边界。
            } catch (RuntimeException ex) {
                abort(Failure.INTERNAL);
            } finally {
                close(true);
            }
        }

        void close(boolean notify) {
            if (!closed.compareAndSet(false, true)) return;
            try {
                try { socket.close(); } catch (IOException ignored) { }
                pending.clear();
                pending.offer(new byte[0]);
                if (notify && !closing) frame(id, null, 0, -1);
            } catch (IOException ex) {
                if (!closing) abort(Failure.PIPE_WRITE);
            } finally {
                sockets.remove(id, this);
            }
        }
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
