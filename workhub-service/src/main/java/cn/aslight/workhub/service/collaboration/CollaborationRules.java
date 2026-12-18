package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;

public final class CollaborationRules {
    private CollaborationRules() {}
    public static class Rejected extends RuntimeException {
        public final int status;
        public Rejected(int status, String reason) { super(reason); this.status = status; }
    }
    public static Rejected denied() { return new Rejected(403, "未获得此协作动作授权"); }
    public static Rejected hidden() { return new Rejected(404, "协作对象不存在或不可见"); }
    public static Rejected conflict(String reason) { return new Rejected(409, reason); }
    public static Rejected invalid(String reason) { return new Rejected(400, reason); }
    public static Rejected unavailable(String reason) { return new Rejected(503, reason); }

    static void require(boolean condition, String reason) { if (!condition) throw invalid(reason); }
    static void version(Long expected, long actual) {
        if (expected == null || expected != actual) throw conflict("数据已更新，请刷新后重新核对");
    }
    static void changed(int rows) { if (rows != 1) throw conflict("状态已变化，请刷新后重试"); }
    static String text(String s, int max) {
        require(s != null && !s.isBlank() && s.length() <= max, "请核对必填字段与长度");
        return s.strip();
    }
    static void scope(AgentScope scope) {
        require(scope != null, "缺少业务线与环境");
        text(scope.businessLineCode(), 32);
        text(scope.environmentCode(), 64);
    }
    static List<String> checks(List<String> values) {
        require(values != null && !values.isEmpty() && values.size() <= 100, "检查项应为 1 至 100 条");
        var keys = values.stream().map(v -> text(v, 128)).toList();
        require(new HashSet<>(keys).size() == keys.size(), "检查项不能重复");
        return keys;
    }
    public static int offset(int page, int size) {
        require(page > 0 && page <= 10_000_000 && size > 0 && size <= 100, "分页范围不合法");
        return (page - 1) * size;
    }
    static String id() { return UUID.randomUUID().toString(); }
    static LocalDateTime utc(Instant time) {
        require(time != null, "时间不能为空");
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }
    static Instant instant(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC); }
    static String hash(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    static Map<String, Object> fields(Object... pairs) {
        var map = new LinkedHashMap<String, Object>();
        for (int i=0; i<pairs.length; i+=2) {
            Object value = pairs[i+1];
            map.put((String)pairs[i], value instanceof LocalDateTime time ? instant(time) : value);
        }
        return map;
    }
}
