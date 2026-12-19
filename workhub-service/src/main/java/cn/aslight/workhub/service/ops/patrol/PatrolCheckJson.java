package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/** 巡检任务上的两段 JSON（应检清单快照、缺项）的读写。写坏了按没有内容处理，不让一条任务拖垮列表。 */
public final class PatrolCheckJson {
    private PatrolCheckJson() {
    }

    /** 应检清单快照；没有或写坏了返回空数组。 */
    public static List<RequiredCheck> requiredChecks(String text, ObjectMapper json) {
        List<RequiredCheck> items = new ArrayList<>();
        for (JsonNode node : array(text, json)) {
            items.add(new RequiredCheck(node.path("code").asText(), node.path("title").asText(), node.path("severity").asText()));
        }
        return items;
    }

    /** 缺项；没有缺项或写坏了返回 null。 */
    public static List<MissingCheck> missing(String text, ObjectMapper json) {
        List<JsonNode> nodes = array(text, json);
        if (nodes.isEmpty()) return null;
        List<MissingCheck> items = new ArrayList<>();
        for (JsonNode node : nodes) {
            items.add(new MissingCheck(node.path("code").asText(), node.path("title").asText(), node.path("reason").asText()));
        }
        return items;
    }

    private static List<JsonNode> array(String text, ObjectMapper json) {
        List<JsonNode> items = new ArrayList<>();
        if (text == null || text.isBlank()) return items;
        try {
            JsonNode parsed = json.readTree(text);
            if (parsed.isArray()) for (JsonNode node : parsed) items.add(node);
        } catch (RuntimeException ignored) {
            // 写坏了按没有内容处理
        }
        return items;
    }
}
