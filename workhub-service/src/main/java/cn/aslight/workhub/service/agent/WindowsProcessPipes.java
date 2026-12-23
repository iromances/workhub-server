package cn.aslight.workhub.service.agent;

import java.io.*;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Objects;

import static cn.aslight.workhub.service.agent.WindowsProcessApi.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.*;

/** 父端永不继承。子端只在 CreateProcess 的句柄清单里传给指定进程。 */
final class WindowsProcessPipes implements AutoCloseable {
    private MemorySegment in, out, err;
    private final PipeWriter input = new PipeWriter();
    private final PipeReader output = new PipeReader();
    private final PipeReader error = new PipeReader();

    MemorySegment prepare(Arena a, MemorySegment startup) throws IOException {
        var read = a.allocate(ADDRESS);
        var write = a.allocate(ADDRESS);
        MAKE_PIPE.require(read, write, NULL, 0);
        in = read.get(ADDRESS, 0);
        input.handle = write.get(ADDRESS, 0);
        MAKE_PIPE.require(read, write, NULL, 0);
        out = write.get(ADDRESS, 0);
        output.handle = read.get(ADDRESS, 0);
        MAKE_PIPE.require(read, write, NULL, 0);
        err = write.get(ADDRESS, 0);
        error.handle = read.get(ADDRESS, 0);
        var handles = a.allocate(ADDRESS, 3);
        int i = 0;
        for (var handle : new MemorySegment[]{in, out, err}) {
            INHERIT.require(handle, 1, 1);
            handles.setAtIndex(ADDRESS, i, handle);
            startup.set(ADDRESS, 80L + i++ * 8L, handle);
        }
        return handles;
    }

    void childStarted() {
        WindowsProcessApi.close(in);
        WindowsProcessApi.close(out);
        WindowsProcessApi.close(err);
        in = out = err = null;
    }

    private volatile String stage = "none";

    String probeStage() { return stage; }

    void drainError(boolean synthetic) {
        // CLI 错误输出可能含用户配置。永不保留、转发、记录，也不让管道写满后阻塞整个轮次。
        Thread.ofPlatform().daemon().name("workhub-agent-stderr").start(() -> {
            try (error) {
                if (synthetic) {
                    // 仅处理写死的独立 Node 探针，不解析 CLI 错误输出。只保留已知标记名。
                    String diagnostic = new String(error.readNBytes(16384), java.nio.charset.StandardCharsets.US_ASCII);
                    StringBuilder tags = new StringBuilder();
                    for (var tag : java.util.List.of("WH_PROBE_RUNTIME", "WH_PROBE_WRITE", "WH_PROBE_BOUNDARY",
                            "FATAL ERROR", "Fatal error", "Assertion", "Check failed", "node::", "v8::", "uv_",
                            "crypto", "openssl", "ICU", "Initialize", "EACCES", "EPERM", "ENOENT", "ERR_",
                            "MODULE_NOT_FOUND", "realpath", "lstat", "statSync", "openSync", "readFileSync", "mkdir",
                            "EISDIR", "ENOTDIR", "EINVAL", "EIO", "ENOTSUP", "UNKNOWN", "spawn", "EPIPE",
                            "Cannot find module", "SyntaxError", "TypeError", "ReferenceError", "RangeError",
                            "ERR_ACCESS_DENIED", "ERR_INVALID_ARG", "ERR_UNKNOWN", "internal/modules/cjs",
                            "socket", "permission denied", "access is denied", "Access is denied", "allocation")) {
                        if (diagnostic.contains(tag)) tags.append(tag).append(',');
                    }
                    // Windows libuv 在中止前写出 syscall: (Win32 数字码) 描述。仅取固定函数名和数字。
                    var win32 = java.util.regex.Pattern.compile("(?m)^([A-Za-z_0-9]{1,64}): \\(([0-9]{1,10})\\)")
                            .matcher(diagnostic);
                    if (win32.find()) {
                        if (java.util.Set.of("WSAStartup", "WSASocketW", "WSASocket", "CreateIoCompletionPort",
                                "GetQueuedCompletionStatus", "GetProcAddress", "RegisterWaitForSingleObject",
                                "GetModuleHandleW", "WSAIoctl", "GetFileType", "GetStdHandle", "CreateFileW",
                                "SetHandleInformation", "CreateEventW", "DuplicateHandle", "LoadLibraryW",
                                "GetConsoleMode", "SetConsoleMode", "CreateNamedPipeW", "bind", "socket")
                                .contains(win32.group(1))) tags.append(win32.group(1));
                        tags.append(" Win32=").append(win32.group(2));
                    }
                    stage = tags.isEmpty() ? diagnostic.isEmpty() ? "empty" : "other" : tags.toString();
                }
                error.transferTo(OutputStream.nullOutputStream());
            } catch (IOException ignored) { /* 进程退出 */ }
        });
    }

    InputStream stdout() { return output; }
    OutputStream stdin() { return input; }

    void exited() {
        input.close();
    }

    @Override public void close() {
        childStarted();
        input.close();
        output.close();
        error.close();
    }

    private static final class PipeReader extends InputStream {
        private MemorySegment handle;

        @Override public int read() throws IOException {
            var one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override public synchronized int read(byte[] data, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, data.length);
            if (len == 0) return 0;
            if (handle == null) return -1;
            try (var a = Arena.ofConfined()) {
                int n = Math.min(len, 65_536);
                var buffer = a.allocate(n);
                var count = a.allocate(JAVA_INT);
                int error = READ.error(handle, buffer, n, count, NULL);
                if (error == 109 || error == 38) {
                    close();
                    return -1;
                }
                if (error != 0) throw new IOException("ReadFile Win32=" + error);
                int received = count.get(JAVA_INT, 0);
                MemorySegment.copy(buffer, JAVA_BYTE, 0, data, off, received);
                return received;
            }
        }

        @Override public synchronized void close() {
            WindowsProcessApi.close(handle);
            handle = null;
        }
    }

    private static final class PipeWriter extends OutputStream {
        private MemorySegment handle;

        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public synchronized void write(byte[] data, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, data.length);
            if (len == 0) return;
            if (handle == null) throw new IOException("本轮输入管道已关闭");
            try (var a = Arena.ofConfined()) {
                var buffer = a.allocate(Math.min(len, 65_536));
                var count = a.allocate(JAVA_INT);
                while (len > 0) {
                    int n = Math.min(len, (int) buffer.byteSize());
                    MemorySegment.copy(data, off, buffer, JAVA_BYTE, 0, n);
                    WRITE.require(handle, buffer, n, count, NULL);
                    int sent = count.get(JAVA_INT, 0);
                    if (sent <= 0 || sent > n) throw new IOException("本轮输入管道写入失败");
                    len -= sent;
                    off += sent;
                }
            }
        }

        @Override public synchronized void close() {
            WindowsProcessApi.close(handle);
            handle = null;
        }
    }
}
