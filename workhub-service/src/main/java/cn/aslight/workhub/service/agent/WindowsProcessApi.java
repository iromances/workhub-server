package cn.aslight.workhub.service.agent;

import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.*;
import static java.nio.charset.StandardCharsets.UTF_16LE;

/** 仅在 Windows x64 首次启动隔离进程时装载。指针、HANDLE 和 SIZE_T 为 64 位，DWORD、BOOL 为 32 位。 */
final class WindowsProcessApi {
    private WindowsProcessApi() {}

    private static final Linker LINKER = Linker.nativeLinker();
    private static final StructLayout ERRORS = Linker.Option.captureStateLayout();
    private static final long LAST_ERROR = ERRORS.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));

    private static SymbolLookup library(String name) {
        Path dll = Path.of(System.getenv("SystemRoot"), "System32", name + ".dll");
        if (!dll.isAbsolute()) throw AgentMemoryException.isolation();
        return SymbolLookup.libraryLookup(dll, Arena.global());
    }

    private static final SymbolLookup WINDOWS = library("kernel32").or(library("advapi32")).or(library("userenv"))
            .or(library("kernelbase"));

    static final class Function {
        private final String name;
        private final MethodHandle handle;

        Function(String name, MemoryLayout result, MemoryLayout... args) {
            this.name = name;
            var descriptor = result == null ? FunctionDescriptor.ofVoid(args) : FunctionDescriptor.of(result, args);
            handle = LINKER.downcallHandle(WINDOWS.findOrThrow(name), descriptor, Linker.Option.captureCallState("GetLastError"));
        }

        private Object call(MemorySegment state, Object[] arguments) throws IOException {
            Object[] params = new Object[arguments.length + 1];
            params[0] = state;
            System.arraycopy(arguments, 0, params, 1, arguments.length);
            try {
                return handle.invokeWithArguments(params);
            } catch (Throwable ex) {
                if (ex instanceof Error error) throw error;
                throw new IOException(name + " FFM", ex);
            }
        }

        /** BOOL 返回 FALSE 时获取与本次下调调用一同保存的错误码。 */
        int error(Object... arguments) throws IOException {
            try (var a = Arena.ofConfined()) {
                var state = a.allocate(ERRORS);
                if ((int) call(state, arguments) != 0) return 0;
                int error = state.get(JAVA_INT, LAST_ERROR);
                return error == 0 ? -1 : error;
            }
        }

        void require(Object... arguments) throws IOException {
            int error = error(arguments);
            if (error != 0) throw new IOException(name + " Win32=" + error);
        }

        int number(Object... arguments) throws IOException {
            try (var a = Arena.ofConfined()) {
                return (int) call(a.allocate(ERRORS), arguments);
            }
        }

        MemorySegment pointer(Object... arguments) throws IOException {
            try (var a = Arena.ofConfined()) {
                var state = a.allocate(ERRORS);
                var value = (MemorySegment) call(state, arguments);
                if (value.address() == 0) throw new IOException(name + " Win32=" + state.get(JAVA_INT, LAST_ERROR));
                return value;
            }
        }

        void release(Object... arguments) throws IOException {
            try (var a = Arena.ofConfined()) {
                call(a.allocate(ERRORS), arguments);
            }
        }
    }

    private static final AddressLayout P = ADDRESS;
    private static final ValueLayout.OfInt I = JAVA_INT;
    private static final ValueLayout.OfLong N = JAVA_LONG;

    static final Function
            CREATE_PROFILE = new Function("CreateAppContainerProfile", I, P, P, P, P, I, P),
            DELETE_PROFILE = new Function("DeleteAppContainerProfile", I, P),
            FREE_SID = new Function("FreeSid", P, P),
            FREE_LOCAL = new Function("LocalFree", P, P),
            TOKEN = new Function("OpenProcessToken", I, P, I, P),
            TOKEN_INFO = new Function("GetTokenInformation", I, P, I, P, I, P),
            SID_STRING = new Function("ConvertSidToStringSidW", I, P, P),
            DERIVE = new Function("DeriveCapabilitySidsFromName", I, P, P, P, P, P),
            SID_LENGTH = new Function("GetLengthSid", I, P),
            EQUAL_SID = new Function("EqualSid", I, P, P),
            SECURITY = new Function("ConvertStringSecurityDescriptorToSecurityDescriptorW", I, P, I, P, P),
            GET_DACL = new Function("GetSecurityDescriptorDacl", I, P, P, P, P),
            GET_SACL = new Function("GetSecurityDescriptorSacl", I, P, P, P, P),
            SET_SECURITY = new Function("SetSecurityInfo", I, P, I, I, P, P, P, P),
            CREATE_JOB = new Function("CreateJobObjectW", P, P, P),
            SET_JOB = new Function("SetInformationJobObject", I, P, I, P, I),
            IN_JOB = new Function("IsProcessInJob", I, P, P, P),
            QUERY_JOB = new Function("QueryInformationJobObject", I, P, I, P, I, P),
            STOP_JOB = new Function("TerminateJobObject", I, P, I),
            MAKE_PIPE = new Function("CreatePipe", I, P, P, P, I),
            INHERIT = new Function("SetHandleInformation", I, P, I, I),
            READ = new Function("ReadFile", I, P, P, I, P, P),
            WRITE = new Function("WriteFile", I, P, P, I, P, P),
            INIT_ATTR = new Function("InitializeProcThreadAttributeList", I, P, I, I, P),
            UPDATE_ATTR = new Function("UpdateProcThreadAttribute", I, P, I, N, P, N, P, P),
            FREE_ATTR = new Function("DeleteProcThreadAttributeList", null, P),
            CREATE = new Function("CreateProcessW", I, P, P, P, P, I, I, P, P, P, P),
            RESUME = new Function("ResumeThread", I, P),
            WAIT = new Function("WaitForSingleObject", I, P, I),
            EXIT = new Function("GetExitCodeProcess", I, P, P),
            CLOSE = new Function("CloseHandle", I, P);

    static MemorySegment wide(Arena arena, String value) {
        // allocateFrom(String) 不适用于包含分隔 NUL 的环境变量块。
        byte[] bytes = (value + '\0').getBytes(UTF_16LE);
        return arena.allocate(bytes.length, 2).copyFrom(MemorySegment.ofArray(bytes));
    }

    static void close(MemorySegment handle) {
        if (handle == null || handle.address() == 0) return;
        try {
            CLOSE.require(handle);
        } catch (IOException ex) {
            System.getLogger(WindowsProcessApi.class.getName()).log(System.Logger.Level.ERROR, ex.getMessage());
        }
    }

    static MemorySegment tokenInfo(Arena arena, MemorySegment token, int type) throws IOException {
        var buffer = arena.allocate(4096, 8);
        TOKEN_INFO.require(token, type, buffer, (int) buffer.byteSize(), arena.allocate(I));
        return buffer;
    }

    static MemorySegment openToken(Arena arena, MemorySegment process) throws IOException {
        var token = arena.allocate(P);
        TOKEN.require(process, 8, token); // TOKEN_QUERY
        return token.get(P, 0);
    }

    static String sidText(Arena arena, MemorySegment sid) throws IOException {
        var string = arena.allocate(P);
        SID_STRING.require(sid, string);
        MemorySegment text = string.get(P, 0);
        try {
            return text.reinterpret(512).getString(0, UTF_16LE);
        } finally {
            FREE_LOCAL.release(text);
        }
    }
}
