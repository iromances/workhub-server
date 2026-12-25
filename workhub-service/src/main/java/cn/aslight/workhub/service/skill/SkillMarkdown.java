package cn.aslight.workhub.service.skill;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SKILL.md 文本的拆装：文件头和正文互转、正文指纹。纯文本处理，不依赖任何运行时组件。
 *
 * <p>文件头和 ZCode 的技能一致：开头一行 {@code ---}，里面是 {@code name}、{@code description} 两行，再一行 {@code ---} 结束。
 * 解析按行读、不按完整的 YAML 读：值只认「一行」和「下一行缩进续行」两种写法。</p>
 */
public final class SkillMarkdown {
    private static final Pattern KEY_VALUE = Pattern.compile("^([A-Za-z][\\w-]*):\\s*(.*)$");
    private static final Pattern BOOLEAN_OR_NULL = Pattern.compile("^(true|false|null|~|yes|no|on|off)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    /** 这些字符出现在值里时，不加引号会被当成 YAML 的结构符号。 */
    private static final String UNSAFE = "'\"[]{}&*!|>%@`";
    private static final Pattern CODE = Pattern.compile("^[a-z0-9]+(-[a-z0-9]+)*$");

    private SkillMarkdown() {
    }

    /** 一份 SKILL.md 拆开的结果。没有文件头时 {@code name}、{@code description} 是空串。 */
    public record Parsed(String name, String description, String bodyMd, boolean hasHeader) {
    }

    /**
     * 把一份可能是完整 SKILL.md 的文本拆开。开头 {@code ---} 到下一个 {@code ---} 之间只有「键: 值」行（或它的缩进续行）时才算文件头；
     * 否则整份都当正文——正文开头画一条分隔线是常见的写法，不能被误当成文件头。
     */
    public static Parsed parse(String text) {
        String normalized = (text == null ? "" : text).replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        List<String> lines = List.of(normalized.split("\n", -1));
        int end = closingMarker(lines);
        if (end < 0) {
            return new Parsed("", "", normalized.trim(), false);
        }
        String name = "";
        String description = "";
        String current = "";
        StringBuilder value = new StringBuilder();
        for (int index = 1; index < end; index++) {
            String line = lines.get(index);
            Matcher pair = KEY_VALUE.matcher(line);
            if (pair.matches()) {
                if (current.equals("name")) {
                    name = value.toString();
                } else if (current.equals("description")) {
                    description = value.toString();
                }
                current = pair.group(1);
                value.setLength(0);
                value.append(unquote(pair.group(2).trim()));
            } else if (!current.isEmpty() && line.startsWith(" ") && !line.isBlank()) {
                value.append(' ').append(line.trim());
            }
        }
        if (current.equals("name")) {
            name = value.toString();
        } else if (current.equals("description")) {
            description = value.toString();
        }
        return new Parsed(name, description, String.join("\n", lines.subList(end + 1, lines.size())).trim(), true);
    }

    /** 拼一份完整的 SKILL.md：文件头的 {@code name} 是目录名。 */
    public static String render(String skillCode, String description, String bodyMd) {
        return "---\nname: " + skillCode + "\ndescription: " + scalar(description) + "\n---\n\n"
                + (bodyMd == null ? "" : bodyMd.trim()) + "\n";
    }

    /** 正文指纹：SHA-256。正文一个字没改就保持不变，用它判断「这次保存要不要升版本」。 */
    public static String hash(String bodyMd) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((bodyMd == null ? "" : bodyMd).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                hex.append(Character.forDigit((item >> 4) & 0xF, 16)).append(Character.forDigit(item & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 目录名：小写字母、数字、连字符，例如 {@code test-case-review}。 */
    public static boolean isValidCode(String skillCode) {
        return skillCode != null && skillCode.length() <= 64 && CODE.matcher(skillCode).matches();
    }

    /** 返回文件头里 {@code description} 的右边：并成一行，遇到会被当成 YAML 结构符号的字符才加引号。 */
    private static String scalar(String text) {
        String singleLine = text == null ? "" : text.replaceAll("\\s*\\n\\s*", " ").trim();
        boolean unsafe = singleLine.isEmpty() || singleLine.contains(": ") || singleLine.endsWith(":") || singleLine.contains(" #")
                || BOOLEAN_OR_NULL.matcher(singleLine).matches() || NUMBER.matcher(singleLine).matches()
                || !singleLine.equals(singleLine.strip()) || containsAny(singleLine, UNSAFE);
        return unsafe ? "\"" + singleLine.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : singleLine;
    }

    private static boolean containsAny(String text, String characters) {
        for (int index = 0; index < characters.length(); index++) {
            if (text.indexOf(characters.charAt(index)) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** 去掉一对外层引号。 */
    private static String unquote(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** 文件头结束行的行号；开头不是文件头、或者中间夹着不是「键: 值」的行，返回 -1。 */
    private static int closingMarker(List<String> lines) {
        if (lines.isEmpty() || !lines.get(0).trim().equals("---")) {
            return -1;
        }
        int pairs = 0;
        for (int index = 1; index < lines.size(); index++) {
            String line = lines.get(index);
            String trimmed = line.trim();
            if (trimmed.equals("---") || trimmed.equals("...")) {
                return pairs > 0 ? index : -1;
            }
            if (trimmed.isEmpty() || line.startsWith(" ")) {
                continue;
            }
            if (!KEY_VALUE.matcher(line).matches()) {
                return -1;
            }
            pairs++;
        }
        return -1;
    }
}
