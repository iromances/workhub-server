package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.dao.test.TestRoundSeqMapper;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 测试轮次（REQ-e28a2785，Design 3.3、3.4「轮次」）。
 *
 * <p>只能对「开发完成」及以后的需求建轮次；同一条用例在一轮里只出现一次；回归轮可以带入上一轮没通过的用例。
 * 轮次关闭后结果不能再改，关闭时生成报告。截图证据最多 6 张、单张不超过 20MB。</p>
 */
@Service
public class TestRoundService {
    private static final String STALE = "这一轮刚被别人改过，请刷新后重试";
    private static final String NOT_OPEN = "轮次已关闭，结果和截图不能再改";
    private static final List<String> CREATABLE_STATUSES = List.of("开发完成", "测试中", "待验收", "待上线", "已完成");
    private static final int MAX_EVIDENCE = 6;
    private static final long MAX_EVIDENCE_BYTES = 20L * 1024 * 1024;
    private static final int MAX_REMARK_CHARS = 2000;
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {
    };

    private final TestRoundMapper rounds;
    private final TestRoundCaseMapper roundCases;
    private final TestRoundSeqMapper seq;
    private final IntakeMapper intakes;
    private final TestCaseMapper caseMapper;
    private final TestCaseService caseService;
    private final AttachmentService attachments;
    private final IterationTicketMapper ticketMapper;
    private final PermissionContextService permissions;
    private final ObjectMapper json;

    public TestRoundService(TestRoundMapper rounds, TestRoundCaseMapper roundCases, TestRoundSeqMapper seq,
                            IntakeMapper intakes, TestCaseMapper caseMapper, TestCaseService caseService,
                            AttachmentService attachments, IterationTicketMapper ticketMapper,
                            PermissionContextService permissions, ObjectMapper json) {
        this.rounds = rounds;
        this.roundCases = roundCases;
        this.seq = seq;
        this.intakes = intakes;
        this.caseMapper = caseMapper;
        this.caseService = caseService;
        this.attachments = attachments;
        this.ticketMapper = ticketMapper;
        this.permissions = permissions;
        this.json = json;
    }

    /** 某个需求的全部轮次，新的在前。 */
    @Transactional(readOnly = true)
    public List<TestRoundModels.Summary> list(Long intakeId, String operator) {
        permissions.requireActiveUser(operator);
        IntakeRecordEntity intake = requireIntake(intakeId);
        List<TestRoundEntity> rows = rounds.findByIntakeId(intakeId);
        List<TestRoundModels.Summary> items = new ArrayList<>();
        for (TestRoundEntity row : rows) {
            items.add(summary(row, intake.getBusinessLineCode(), counts(row.getId())));
        }
        return items;
    }

    @Transactional(readOnly = true)
    public TestRoundModels.Detail detail(Long id, String operator) {
        permissions.requireActiveUser(operator);
        return detailOf(requireRound(id));
    }

    /** 一轮的列表视图，带计数。自动执行服务改完开关后用它返回。 */
    @Transactional(readOnly = true)
    public TestRoundModels.Summary summaryOf(Long id, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireRound(id);
        return summary(round, requireIntake(round.getIntakeId()).getBusinessLineCode(), counts(round.getId()));
    }

    @Transactional
    public TestRoundModels.Summary create(TestRoundModels.CreateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        IntakeRecordEntity intake = requireIntake(request.intakeId());
        String status = intake.getDemandStatus();
        if (status == null || !CREATABLE_STATUSES.contains(status)) {
            throw new IllegalArgumentException("需求到了「开发完成」及以后才能建测试轮次，现在是「" + (status == null ? "未识别" : status) + "」");
        }
        String type = request.roundType().trim().toUpperCase(Locale.ROOT);
        if (!TestRoundEntity.TYPE_LABELS.containsKey(type)) {
            throw new IllegalArgumentException("轮次类型只能是冒烟、功能或回归");
        }
        String title = request.title().trim();
        if (title.isEmpty()) throw new IllegalArgumentException("请填写轮次标题");

        TestRoundEntity round = new TestRoundEntity();
        round.setIntakeId(intake.getId());
        round.setSeqNo(rounds.findMaxSeqNo(intake.getId()) + 1);
        round.setRoundNo(nextRoundNo());
        round.setTitle(title);
        round.setRoundType(type);
        round.setEnvironmentCode(upperOrNull(request.environmentCode()));
        round.setStatus(TestRoundEntity.OPEN);
        round.setAutoExecuteEnabled(Boolean.TRUE.equals(request.autoExecuteEnabled()));
        round.setCreatedBy(operator);
        try {
            rounds.insert(round);
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("刚有人给这个需求建了一轮，刷新后再建");
        }
        round.setVersion(0L);
        return summary(round, intake.getBusinessLineCode(), new TestRoundModels.Counts(0, 0, 0, 0, 0, 0, 0, 0));
    }

    /** 加用例；回归轮可以带上上一轮没通过的。返回实际加进去的条数。 */
    @Transactional
    public int addCases(Long id, TestRoundModels.CaseAddRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireRound(id);
        if (!round.open()) throw new IllegalArgumentException(NOT_OPEN);

        LinkedHashSet<Long> targets = new LinkedHashSet<>();
        if (request.caseIds() != null) {
            for (Long caseId : request.caseIds()) {
                if (caseId != null) targets.add(caseId);
            }
        }
        if (request.bringPrevious()) {
            if (!TestRoundEntity.REGRESSION.equals(round.getRoundType())) {
                throw new IllegalArgumentException("只有回归轮能带入上一轮没通过的用例");
            }
            if (round.getSeqNo() != null && round.getSeqNo() > 1) {
                targets.addAll(roundCases.findCaseIdsNotPassed(round.getIntakeId(), round.getSeqNo() - 1));
            }
        }
        if (targets.isEmpty()) return 0;

        Map<Long, TestCaseEntity> found = new HashMap<>();
        for (TestCaseEntity entity : caseMapper.findByIds(new ArrayList<>(targets))) found.put(entity.getId(), entity);
        for (Long caseId : targets) {
            TestCaseEntity entity = found.get(caseId);
            if (entity == null) throw new IllegalArgumentException("用例不存在：" + caseId);
            if (TestCaseEntity.DEPRECATED.equals(entity.getStatus())) {
                throw new IllegalArgumentException("用例「" + entity.getTitle() + "」已废弃，不能再加入轮次");
            }
            if (roundCases.find(id, caseId) != null) {
                throw new IllegalArgumentException("用例 " + entity.getCaseNo() + " 已经在这一轮里");
            }
        }
        for (Long caseId : targets) {
            TestRoundCaseEntity row = new TestRoundCaseEntity();
            row.setRoundId(id);
            row.setCaseId(caseId);
            row.setIntakeId(round.getIntakeId());
            row.setCreatedBy(operator);
            roundCases.insert(row);
        }
        return targets.size();
    }

    @Transactional
    public TestRoundModels.RoundCase setAssignee(Long id, Long roundCaseId, TestRoundModels.AssigneeRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireOpen(id);
        TestRoundCaseEntity row = requireRow(id, roundCaseId);
        String assignee = blankToNull(request.assigneeUserName());
        if (assignee != null) permissions.requireActiveUser(assignee);
        if (roundCases.updateAssignee(row.getId(), assignee, request.expectedVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return oneCase(round, row.getId());
    }

    /** 记结果。人工改了员工回写的结果时，来源变成人工，员工给的理由留着，改动追加进备注。 */
    @Transactional
    public TestRoundModels.RoundCase setResult(Long id, Long roundCaseId, TestRoundModels.ResultRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireOpen(id);
        TestRoundCaseEntity row = requireRow(id, roundCaseId);
        String result = request.result().trim().toUpperCase(Locale.ROOT);
        if (!TestRoundCaseEntity.RESULTS.contains(result)) {
            throw new IllegalArgumentException("结果只能是通过、失败、阻塞、跳过或执行出错");
        }
        String remark = cut(request.remark(), MAX_REMARK_CHARS);
        boolean changedFromAgent = TestRoundCaseEntity.AGENT.equals(row.getResultSource())
                && TestRoundCaseEntity.isResultSet(row.getResult()) && !result.equals(row.getResult());
        if (changedFromAgent) {
            remark = cut((remark == null ? "" : remark + "\n") + "【人工由「" + resultLabel(row.getResult()) + "」改为「" + resultLabel(result) + "」】",
                    MAX_REMARK_CHARS);
        }
        if (roundCases.updateResult(row.getId(), result, remark, operator, request.expectedVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return oneCase(round, row.getId());
    }

    @Transactional
    public List<AttachmentResponse> uploadEvidence(Long id, Long roundCaseId, MultipartFile file, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireOpen(id);
        TestRoundCaseEntity row = requireRow(id, roundCaseId);
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择截图");
        if (file.getSize() > MAX_EVIDENCE_BYTES) throw new IllegalArgumentException("单张截图不超过 20MB");
        if (file.getContentType() == null || !file.getContentType().startsWith("image/")) {
            throw new IllegalArgumentException("截图只支持图片");
        }
        if (attachments.listTestRoundEvidence(row.getId()).size() >= MAX_EVIDENCE) {
            throw new IllegalArgumentException("一条用例最多 " + MAX_EVIDENCE + " 张截图");
        }
        return attachments.appendTestRoundEvidence(row.getId(), file);
    }

    @Transactional(readOnly = true)
    public List<AttachmentResponse> listEvidence(Long id, Long roundCaseId, String operator) {
        permissions.requireActiveUser(operator);
        requireRound(id);
        return attachments.listTestRoundEvidence(requireRow(id, roundCaseId).getId());
    }

    @Transactional
    public List<AttachmentResponse> deleteEvidence(Long id, Long roundCaseId, Long attachmentId, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireOpen(id);
        TestRoundCaseEntity row = requireRow(id, roundCaseId);
        attachments.deleteTestRoundEvidence(row.getId(), attachmentId);
        return attachments.listTestRoundEvidence(row.getId());
    }

    /** 关闭并出报告。还有没出结果的用例按「未执行」计入报告，不拦。 */
    @Transactional
    public TestRoundModels.Detail close(Long id, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireRound(id);
        if (!round.open()) throw new IllegalArgumentException("这一轮已经关闭");
        if (round.executing()) throw new IllegalArgumentException("自动执行还在跑，等它结束再关闭");
        round.setClosedAt(LocalDateTime.now());
        round.setClosedBy(operator);
        List<TestRoundReportBuilder.Line> lines = new ArrayList<>();
        for (TestRoundCaseEntity row : roundCases.findByRoundId(id)) {
            TestCaseEntity entity = caseMapper.findById(row.getCaseId());
            lines.add(new TestRoundReportBuilder.Line(entity == null ? String.valueOf(row.getCaseId()) : entity.getCaseNo(),
                    entity == null ? "" : entity.getTitle(), row.getResult(), row.getRemark(), row.getAiReason()));
        }
        TestRoundModels.Report report = TestRoundReportBuilder.build(round, lines, rounds.findTicketsOfRound(id));
        if (rounds.close(id, write(report), operator, round.getVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return detailOf(requireRound(id));
    }

    private TestRoundModels.Detail detailOf(TestRoundEntity round) {
        IntakeRecordEntity intake = requireIntake(round.getIntakeId());
        List<Long> skillIds = read(round.getSkillIdsJson(), LONG_LIST);
        return TestRoundModels.Detail.of(summary(round, intake.getBusinessLineCode(), counts(round.getId())),
                roundCases(round), read(round.getReportJson(), TestRoundModels.Report.class), skillIds == null ? List.of() : skillIds);
    }

    private List<TestRoundModels.RoundCase> roundCases(TestRoundEntity round) {
        List<TestRoundCaseEntity> rows = roundCases.findByRoundId(round.getId());
        if (rows.isEmpty()) return List.of();
        List<Long> caseIds = rows.stream().map(TestRoundCaseEntity::getCaseId).toList();
        Map<Long, TestCaseResponse> cases = new HashMap<>();
        for (TestCaseEntity entity : caseMapper.findByIds(caseIds)) {
            cases.put(entity.getId(), caseService.toResponse(entity));
        }
        Map<Long, List<AttachmentResponse>> evidence = attachments.mapTestRoundEvidence(rows.stream().map(TestRoundCaseEntity::getId).toList());
        List<TestRoundModels.RoundCase> items = new ArrayList<>();
        for (TestRoundCaseEntity row : rows) {
            items.add(toRoundCase(row, cases.get(row.getCaseId()), evidence.getOrDefault(row.getId(), List.of()), ticketNo(row.getTicketId())));
        }
        return items;
    }

    private TestRoundModels.RoundCase oneCase(TestRoundEntity round, Long roundCaseId) {
        TestRoundCaseEntity row = roundCases.findById(roundCaseId);
        return toRoundCase(row, caseService.toResponse(caseMapper.findById(row.getCaseId())),
                attachments.listTestRoundEvidence(row.getId()), ticketNo(row.getTicketId()));
    }

    private String ticketNo(Long ticketId) {
        if (ticketId == null) return null;
        var ticket = ticketMapper.findById(ticketId);
        return ticket == null ? null : ticket.getTicketNo();
    }

    private static TestRoundModels.RoundCase toRoundCase(TestRoundCaseEntity row, TestCaseResponse item,
                                                          List<AttachmentResponse> evidence, String ticketNo) {
        String ownership = item == null ? null
                : ownership(item.systemName(), item.modulePath());
        return new TestRoundModels.RoundCase(row.getId(), row.getRoundId(), row.getCaseId(),
                item == null ? String.valueOf(row.getCaseId()) : item.caseNo(),
                item == null ? "" : item.title(), item == null ? null : item.priority(), item == null ? null : item.caseType(),
                item == null ? null : item.preconditions(), item == null ? List.of() : item.steps(),
                item == null ? null : item.expectedResult(), ownership, row.getAssigneeUserName(), row.getResult(),
                row.getResultSource(), row.getAiReason(), row.getAgentRunId(), row.getTicketId(), ticketNo, row.getRemark(),
                row.getTestedBy(), row.getTestedAt(), evidence, row.getVersion() == null ? 0L : row.getVersion());
    }

    /** 归属的文字：系统 / 模块路径；都没有就是「业务线级」。 */
    static String ownership(String systemName, String modulePath) {
        List<String> parts = new ArrayList<>();
        if (systemName != null && !systemName.isBlank()) parts.add(systemName.trim());
        if (modulePath != null && !modulePath.isBlank()) parts.add(modulePath.trim());
        return parts.isEmpty() ? "业务线级" : String.join(" / ", parts);
    }

    private TestRoundModels.Counts counts(Long roundId) {
        Map<String, Long> byResult = new HashMap<>();
        for (StatusCount count : roundCases.countByResult(roundId)) {
            byResult.put(count.getStatus(), count.getTotal());
        }
        long open = rounds.findTicketsOfRound(roundId).stream().filter(ticket -> !"CLOSED".equals(ticket.getStatus())).count();
        int total = 0;
        for (Long value : byResult.values()) total += value == null ? 0 : value.intValue();
        return new TestRoundModels.Counts(total, value(byResult, TestRoundCaseEntity.PASS), value(byResult, TestRoundCaseEntity.FAIL),
                value(byResult, TestRoundCaseEntity.BLOCKED), value(byResult, TestRoundCaseEntity.SKIPPED),
                value(byResult, TestRoundCaseEntity.ERROR), value(byResult, TestRoundCaseEntity.PENDING), (int) open);
    }

    private static int value(Map<String, Long> byResult, String key) {
        return byResult.get(key) == null ? 0 : byResult.get(key).intValue();
    }

    private static TestRoundModels.Summary summary(TestRoundEntity round, String businessLineCode, TestRoundModels.Counts counts) {
        boolean enabled = Boolean.TRUE.equals(round.getAutoExecuteEnabled());
        return new TestRoundModels.Summary(round.getId(), round.getRoundNo(), round.getIntakeId(), businessLineCode, round.getSeqNo(),
                round.getTitle(), round.getRoundType(), round.getEnvironmentCode(), round.getStatus(), enabled, round.getExecuteStatus(),
                round.getExecuteAgentId(), round.getExecuteRunId(), round.getExecuteSummary(), round.getWaiverReason(), round.getClosedBy(),
                round.getClosedAt(), round.getCreatedBy(), round.getCreatedAt(), round.getVersion() == null ? 0L : round.getVersion(), counts);
    }

    private String nextRoundNo() {
        String period = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        seq.insertSeq(period);
        Integer last = seq.lockSeq(period);
        int next = (last == null ? 0 : last) + 1;
        seq.updateSeq(period, next);
        return String.format("TR%s%04d", period, next);
    }

    private TestRoundEntity requireOpen(Long id) {
        TestRoundEntity round = requireRound(id);
        if (!round.open()) throw new IllegalArgumentException(NOT_OPEN);
        return round;
    }

    private TestRoundEntity requireRound(Long id) {
        TestRoundEntity round = id == null ? null : rounds.findById(id);
        if (round == null) throw new IllegalArgumentException("测试轮次不存在：" + id);
        return round;
    }

    private TestRoundCaseEntity requireRow(Long roundId, Long roundCaseId) {
        TestRoundCaseEntity row = roundCaseId == null ? null : roundCases.findById(roundCaseId);
        if (row == null || !Objects.equals(row.getRoundId(), roundId)) {
            throw new IllegalArgumentException("这条用例不在这一轮里");
        }
        return row;
    }

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakeId == null ? null : intakes.findById(intakeId);
        if (intake == null) throw new IllegalArgumentException("需求不存在：" + intakeId);
        return intake;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("报告序列化失败", ex);
        }
    }

    private <T> T read(String text, Class<T> type) {
        if (text == null || text.isBlank()) return null;
        try {
            return json.readValue(text, type);
        } catch (Exception ex) {
            throw new IllegalStateException("轮次里保存的内容读不出来", ex);
        }
    }

    private <T> T read(String text, TypeReference<T> type) {
        if (text == null || text.isBlank()) return null;
        try {
            return json.readValue(text, type);
        } catch (Exception ex) {
            throw new IllegalStateException("轮次里保存的内容读不出来", ex);
        }
    }

    private static String resultLabel(String result) {
        return switch (result == null ? "" : result) {
            case TestRoundCaseEntity.PASS -> "通过";
            case TestRoundCaseEntity.FAIL -> "失败";
            case TestRoundCaseEntity.BLOCKED -> "阻塞";
            case TestRoundCaseEntity.SKIPPED -> "跳过";
            case TestRoundCaseEntity.ERROR -> "执行出错";
            default -> "待执行";
        };
    }

    /** 备注和 AI 给的文本都是不可信文本：去掉控制字符，按长度截断。 */
    static String cut(String text, int max) {
        if (text == null) return null;
        String normalized = text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "").strip();
        return normalized.isEmpty() ? null : normalized.substring(0, Math.min(max, normalized.length()));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 环境编码统一大写（TEST、UAT、PROD），和工单、巡检里的写法一致。 */
    private static String upperOrNull(String value) {
        String trimmed = blankToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }
}
