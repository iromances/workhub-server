package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisDraft;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.DevelopmentWorkItemDraft;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 给测试领域读需求的上下文（REQ-e28a2785）：需求本身、涉及的系统、研发任务。只读，不改需求。
 *
 * <p>涉及的系统和 {@code IntakeService.summarizeInvolvedSystems} 同口径：取研发任务草稿里 {@code systemTags} 的并集。</p>
 */
final class TestIntakeContext {
    private TestIntakeContext() {
    }

    /** 研发任务里和测试有关的三项：标题、模块、涉及的系统。 */
    record WorkItem(String title, String moduleName, List<String> systemTags) {
    }

    record Snapshot(IntakeRecordEntity intake, List<String> involvedSystems, List<WorkItem> workItems) {
    }

    static Snapshot load(IntakeMapper intakes, DevelopmentAnalysisMapper analyses, ObjectMapper objectMapper, Long intakeId) {
        IntakeRecordEntity intake = intakes.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在：" + intakeId);
        }
        DevelopmentAnalysisDraft draft = readDraft(analyses.findLatestByIntakeId(intakeId), intake, objectMapper);
        return new Snapshot(intake, involvedSystems(draft), workItems(draft));
    }

    /** 先取研发任务分析表的最新一份，没有再看需求记录上带的那份。 */
    static DevelopmentAnalysisDraft readDraft(DevelopmentAnalysisEntity analysis, IntakeRecordEntity intake,
                                              ObjectMapper objectMapper) {
        String draftJson = analysis == null ? null : analysis.getDraftJson();
        if (draftJson == null || draftJson.isBlank()) {
            draftJson = intake.getLatestDevelopmentDraftJson();
        }
        if (draftJson == null || draftJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(draftJson, DevelopmentAnalysisDraft.class);
        } catch (JacksonException ex) {
            return null;
        }
    }

    static List<String> involvedSystems(DevelopmentAnalysisDraft draft) {
        List<String> systems = new ArrayList<>();
        for (DevelopmentWorkItemDraft item : items(draft)) {
            if (item.systemTags() == null) {
                continue;
            }
            for (String tag : item.systemTags()) {
                String normalized = tag == null ? "" : tag.trim();
                if (!normalized.isEmpty() && !systems.contains(normalized)) {
                    systems.add(normalized);
                }
            }
        }
        return systems;
    }

    static List<WorkItem> workItems(DevelopmentAnalysisDraft draft) {
        List<WorkItem> items = new ArrayList<>();
        for (DevelopmentWorkItemDraft item : items(draft)) {
            items.add(new WorkItem(item.title(), item.moduleName() == null ? "" : item.moduleName().trim(),
                    item.systemTags() == null ? List.of() : item.systemTags()));
        }
        return items;
    }

    /** 研发任务列表里的空项跳过：旧草稿里出现过 null 元素。 */
    private static List<DevelopmentWorkItemDraft> items(DevelopmentAnalysisDraft draft) {
        if (draft == null || draft.workItems() == null) {
            return List.of();
        }
        return draft.workItems().stream().filter(Objects::nonNull).toList();
    }
}
