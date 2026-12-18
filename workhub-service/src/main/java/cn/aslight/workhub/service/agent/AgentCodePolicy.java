package cn.aslight.workhub.service.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** 数字员工经手的代码标识校验（分支名、提交 SHA）；GitLab、Jenkins 与交付核验共用同一口径。 */
public final class AgentCodePolicy {
    private AgentCodePolicy() { }

    public static void branch(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}") || value.contains("..")
                || value.contains("//") || value.endsWith("/") || value.endsWith(".") || value.endsWith(".lock")
                || Arrays.stream(value.split("/")).anyMatch(part -> part.startsWith("."))) throw new IllegalArgumentException("基线分支名称非法");
    }

    /** 完整提交或对象 SHA（40 位，可选 64 位）才可作为交付声明。 */
    static String sha(String value) {
        if (value == null || !value.matches("[a-f0-9]{40}([a-f0-9]{24})?")) throw new IllegalArgumentException("必须使用完整提交或对象 SHA");
        return value;
    }

    static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    public static class Unavailable extends IllegalStateException { public Unavailable(String message) { super(message); } }
}
