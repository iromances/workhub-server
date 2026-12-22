package cn.aslight.workhub.service.intake;

import tools.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 将原生审批详情中的展示值和仅供后端下载的素材标识分开。每张单独立解析。 */
final class WecomApprovalParser {

    record Parsed(String applicant, String department, List<Field> fields, List<String> opinions,
                  List<String> comments, List<Media> media) {}
    record Field(String label, String value) {}
    record Media(String id, String filename) {}

    /** 没取到具体值时的提示。同步任务按它判断哪些单的提出人、部门还没解析出来（REQ-c90e9b73）。 */
    static final String UNVERIFIED = "待核实";
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");

    private final List<Field> fields = new ArrayList<>();
    private final List<Media> media = new ArrayList<>();
    private final Map<String, Integer> mediaIndices = new HashMap<>();

    private WecomApprovalParser() {
    }

    static Parsed parse(JsonNode info) {
        WecomApprovalParser parser = new WecomApprovalParser();
        parser.readFields(info.path("apply_data").path("contents"), "");
        List<String> opinions = parser.readOpinions(info);
        List<String> comments = new ArrayList<>();
        for (JsonNode entry : info.path("comments")) {
            String comment = text(entry, "commentcontent");
            if (!comment.isBlank()) {
                comments.add(comment);
            }
            parser.readAttachments(entry);
        }

        JsonNode applicant = info.path("applyer");
        return new Parsed(verifiedName(text(applicant, "name")),
                verifiedName(text(applicant, "party_name", "partyname", "department_name")),
                List.copyOf(parser.fields), List.copyOf(opinions), List.copyOf(comments),
                List.copyOf(parser.media));
    }

    private void readFields(JsonNode contents, String prefix) {
        int index = 0;
        for (JsonNode item : contents) {
            index++;
            String title = localized(item.path("title"));
            String label = prefix + (title.isBlank() ? "字段 " + index : title);
            JsonNode value = item.path("value");
            if ("Tips".equals(text(item, "control")) || !value.isObject()) {
                continue;
            }
            if (value.path("children").isArray() && !value.path("children").isEmpty()) {
                int row = 0;
                for (JsonNode child : value.path("children")) {
                    readFields(child.path("list"), label + "[" + (++row) + "] / ");
                }
                continue;
            }
            String display = displayValue(value);
            if (!display.isBlank()) {
                fields.add(new Field(label, display));
            }
        }
    }

    /** 详情中常同时返回未使用的空数组，只读取有内容的已知字段，禁止把 JSON 当作展示值。 */
    private String displayValue(JsonNode value) {
        List<String> values = new ArrayList<>();
        String plain = text(value, "text", "new_number", "new_money");
        if (!plain.isBlank()) {
            values.add(plain);
        }
        JsonNode date = value.path("date");
        String timestamp = text(date, "s_timestamp");
        if (!timestamp.isBlank()) {
            values.add(formatDate(timestamp, text(date, "type")));
        }
        for (JsonNode option : value.path("selector").path("options")) {
            values.add(verifiedName(localized(option.path("value"))));
        }
        for (String kind : List.of("members", "departments")) {
            for (JsonNode contact : value.path(kind)) {
                values.add(verifiedName(text(contact, "name")));
            }
        }
        if (value.hasNonNull("files") && !value.path("files").isArray()) {
            throw new IllegalArgumentException("企微审批附件格式异常，请核对原单");
        }
        for (JsonNode file : value.path("files")) {
            int index = addMedia(file);
            String name = media.get(index).filename();
            values.add(name.isBlank() ? "附件 " + (index + 1) : name);
        }
        if (values.isEmpty() && !value.has("selector") && !value.has("date")
                && value.valueStream().anyMatch(WecomApprovalParser::hasContent)) {
            return "待核实（暂不支持该控件）";
        }
        return String.join("、", values);
    }

    private static boolean hasContent(JsonNode node) {
        return node.isContainer() ? node.valueStream().anyMatch(WecomApprovalParser::hasContent)
                : !node.isNull() && !node.asString("").isBlank();
    }

    private static String formatDate(String timestamp, String type) {
        try {
            var date = Instant.ofEpochSecond(Long.parseLong(timestamp)).atZone(CHINA);
            return "day".equals(type) ? date.toLocalDate().toString() : DATE_TIME.format(date);
        } catch (DateTimeException | NumberFormatException ignored) {
            throw new IllegalArgumentException("企微审批日期无效，请核对原单");
        }
    }

    private List<String> readOpinions(JsonNode info) {
        List<String> opinions = new ArrayList<>();
        JsonNode process = info.path("process_list");
        JsonNode nodes = process.isArray() ? process : process.path("node_list");
        for (JsonNode node : nodes) {
            for (JsonNode detail : node.path("sub_node_list")) {
                String speech = text(detail, "speech");
                if (!speech.isBlank()) {
                    opinions.add(speech);
                }
                readAttachments(detail);
            }
        }
        // 同一批审批人可能同时出现在新旧结构中。仅跨结构按出现次数去重，保留多人填写的同文意见。
        List<String> mirrored = new ArrayList<>(opinions);
        for (JsonNode step : info.path("sp_record")) {
            for (JsonNode detail : step.path("details")) {
                String speech = text(detail, "speech");
                if (!speech.isBlank() && !mirrored.remove(speech)) {
                    opinions.add(speech);
                }
                readAttachments(detail);
            }
        }
        return opinions;
    }

    private void readAttachments(JsonNode entry) {
        for (String key : List.of("media_ids", "media_id")) {
            JsonNode ids = entry.path(key);
            if (ids.isArray()) {
                ids.forEach(this::addMedia);
            } else if (entry.hasNonNull(key) && (!ids.isString() || !ids.asString().isBlank())) {
                addMedia(ids);
            }
        }
    }

    private int addMedia(JsonNode file) {
        String id = file.isString() ? file.asString().strip() : text(file, "file_id", "media_id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("企微审批附件缺少素材标识，请核对原单");
        }
        String path = text(file, "file_name", "filename", "name").replace('\\', '/');
        String name = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (".".equals(name) || "..".equals(name) || name.equals(id) || (id.length() > 16 && name.contains(id))) {
            name = "";
        }
        int index = mediaIndices.computeIfAbsent(id, key -> media.size());
        if (index == media.size()) {
            media.add(new Media(id, name));
        } else if (media.get(index).filename().isBlank() && !name.isBlank()) {
            media.set(index, new Media(id, name));
        }
        return index;
    }

    private static String localized(JsonNode labels) {
        if (labels.isString()) {
            return labels.asString().strip();
        }
        if (labels.isObject()) {
            return text(labels, "text");
        }
        String fallback = "";
        for (JsonNode label : labels) {
            String value = text(label, "text");
            if (value.isBlank()) {
                continue;
            }
            if ("zh_CN".equalsIgnoreCase(text(label, "lang"))) {
                return value;
            }
            if (fallback.isBlank()) {
                fallback = value;
            }
        }
        return fallback;
    }

    private static String text(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode value = node.path(key);
            if (value.isString() || value.isNumber()) {
                String text = value.asString().strip();
                if (!text.isBlank()) {
                    return text;
                }
            }
        }
        return "";
    }

    private static String verifiedName(String name) {
        return name.isBlank() ? UNVERIFIED : name;
    }

    /** 是否还没有具体值：空，或就是待核实提示。 */
    static boolean unresolved(String value) {
        return value == null || value.isBlank() || UNVERIFIED.equals(value.strip());
    }
}
