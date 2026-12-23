package cn.aslight.workhub.service.agent;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static cn.aslight.workhub.service.agent.WindowsProcessApi.*;
import static java.lang.foreign.ValueLayout.*;

/** 仅用于 Windows LPAC 下 Node 的系统组件初始化。固定为一项只读能力，无外部配置入口。 */
final class WindowsRuntimeCapability {
    private static final int SE_GROUP_ENABLED = 4;
    private WindowsRuntimeCapability() {}

    static MemorySegment registryRead(Arena arena) throws IOException {
        var groups = arena.allocate(ADDRESS);
        var count = arena.allocate(JAVA_INT);
        var capabilities = arena.allocate(ADDRESS);
        var size = arena.allocate(JAVA_INT);
        DERIVE.require(wide(arena, "registryRead"), groups, count, capabilities, size);
        try (var groupArray = new SidArray(groups, count); var array = new SidArray(capabilities, size)) {
            if (array.length() != 1) throw new IOException("系统能力标识数量异常");
            var sid = array.at(0);
            int bytes = SID_LENGTH.number(sid);
            if (bytes < 8 || bytes > 68) throw new IOException("系统能力标识长度异常");
            return arena.allocate(bytes, 4).copyFrom(sid.reinterpret(bytes));
        }
    }

    static MemorySegment entry(Arena arena, MemorySegment sid) {
        var pair = arena.allocate(16, 8); // SID_AND_ATTRIBUTES
        pair.set(ADDRESS, 0, sid);
        pair.set(JAVA_INT, 8, SE_GROUP_ENABLED);
        return pair;
    }

    static boolean matches(MemorySegment tokenGroups, MemorySegment expected) throws IOException {
        // TOKEN_GROUPS x64，DWORD 后补齐到 8 字节边界。
        if (expected == null) return tokenGroups.get(JAVA_INT, 0) == 0;
        return tokenGroups.get(JAVA_INT, 0) == 1
                && (tokenGroups.get(JAVA_INT, 16) & SE_GROUP_ENABLED) != 0
                && EQUAL_SID.number(expected, tokenGroups.get(ADDRESS, 8)) != 0;
    }

    private record SidArray(MemorySegment pointer, MemorySegment count) implements AutoCloseable {
        int length() { return count.get(JAVA_INT, 0); }

        MemorySegment at(int index) {
            return pointer.get(ADDRESS, 0).reinterpret(ADDRESS.byteSize() * length()).getAtIndex(ADDRESS, index);
        }

        @Override public void close() throws IOException {
            try {
                for (int index = 0; index < length(); index++) FREE_LOCAL.release(at(index));
            } finally {
                FREE_LOCAL.release(pointer.get(ADDRESS, 0));
            }
        }
    }
}
