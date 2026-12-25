package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.agent.TestCaseResultPort;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.skill.RunSkillSource;
import cn.aslight.workhub.service.skill.SkillService;
import cn.aslight.workhub.service.system.SysConfigService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 测试轮次的自动执行（REQ-e28a2785，Design 3.5）。
 *
 * <p>开关两级：平台总开关 {@code test.autoExecute.enabled}，和每一轮自己的开关（默认关）。两个都开才能启动。
 * 启动＝把这一轮还没出结果的用例写成一条任务消息，交给岗位是「测试」的数字员工跑一轮（会话来源 {@code TEST_EXECUTE}，
 * 关联对象是轮次编号）。员工用平台工具 {@code report_test_case_results} 回写结果，由这里的 {@link #report} 落库：
 * 一条用例本轮只能回写一次，不在这一轮里的用例不收。运行结束后由 {@link TestExecuteSettlement} 把没回写的标成执行出错。</p>
 *
 * <p>发起人和准入跟「需求 AI 开发」「工单开发」一样：点启动的人要有 {@code agent:task:operate}，并且是所选员工的归属人
 * 或者有 {@code agent:manage}；实际入队时员工工作台还会再核一遍。任务消息有 12000 字符上限，装不下的用例这次不交给员工，
 * 消息里会写明，留给人工执行。</p>
 */
@Service
public class TestAutoExecuteService implements TestCaseResultPort, RunSkillSource {
    static final String CONFIG_GROUP = "test.autoExecute";
    static final String CONFIG_KEY_ENABLED = "enabled";
    /** 岗位字典 agentPosition 里「测试」的编码；只有这个岗位的员工会出现在执行人下拉里。 */
    static final String TEST_POSITION = "TEST";
    static final String GLOBALLY_OFF = "平台已关闭测试自动执行，暂时不能启动";
    private static final String STALE = "这一轮刚被别人改过，请刷新后重试";
    /** 任务消息里留给用例的字符数；加上开头和回写规则，整条消息仍在 12000 以内。 */
    static final int CASE_BUDGET_CHARS = 9000;
    /** 单条用例超过这个长度就不交给员工（步骤太多会占掉整条消息），留给人工执行。 */
    static final int MAX_CASE_CHARS = 3000;
    private static final int MAX_SKILLS = 20;
    private static final int MAX_EVIDENCE = 6;
    private static final int MAX_TITLE = 200;
    private static final int MAX_REASON_CHARS = 1000;
    private static final String DEFAULT_ENVIRONMENT = "TEST";
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {
    };
    private static final Logger log = LoggerFactory.getLogger(TestAutoExecuteService.class);

    private final TestRoundMapper rounds;
    private final TestRoundCaseMapper roundCases;
    private final TestCaseMapper caseMapper;
    private final IntakeMapper intakes;
    private final TestCaseService caseService;
    private final TestRoundService roundService;
    private final AttachmentService attachments;
    private final SkillService skillService;
    private final SysConfigService configs;
    private final AgentMapper agents;
    private final AgentAccessService access;
    private final AgentWorkbenchService workbench;
    private final AgentConversationService conversations;
    private final AgentExecutionCoordinator coordinator;
    private final PermissionContextService permissions;
    private final ObjectMapper json;

    public TestAutoExecuteService(TestRoundMapper rounds, TestRoundCaseMapper roundCases, TestCaseMapper caseMapper,
                                  IntakeMapper intakes, TestCaseService caseService, TestRoundService roundService,
                                  AttachmentService attachments, SkillService skillService, SysConfigService configs,
                                  AgentMapper agents, AgentAccessService access, AgentWorkbenchService workbench,
                                  AgentConversationService conversations, AgentExecutionCoordinator coordinator,
                                  PermissionContextService permissions, ObjectMapper json) {
        this.rounds = rounds;
        this.roundCases = roundCases;
        this.caseMapper = caseMapper;
        this.intakes = intakes;
        this.caseService = caseService;
        this.roundService = roundService;
        this.attachments = attachments;
        this.skillService = skillService;
        this.configs = configs;
        this.agents = agents;
        this.access = access;
        this.workbench = workbench;
        this.conversations = conversations;
        this.coordinator = coordinator;
        this.permissions = permissions;
        this.json = json;
    }

    /** 平台总开关：配置项 {@code test.autoExecute.enabled} 是 true 才开。配置项不存在或被停用按关处理。 */
    @Transactional(readOnly = true)
    public boolean enabled() {
        return Boolean.parseBoolean(configs.findPlainValue(CONFIG_GROUP, CONFIG_KEY_ENABLED));
    }

    /** 改一轮自己的自动执行开关。平台总开关关着时不允许打开。 */
    @Transactional
    public TestRoundModels.Summary setSwitch(Long roundId, boolean on, Long expectedVersion, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireRound(roundId);
        if (!round.open()) throw new IllegalArgumentException("轮次已关闭，不能再改自动执行开关");
        if (on && !enabled()) throw new IllegalArgumentException(GLOBALLY_OFF);
        if (rounds.updateSwitch(roundId, on, expectedVersion) != 1) throw new IllegalArgumentException(STALE);
        return roundService.summaryOf(roundId, operator);
    }

    /** 自动执行面板要的数据：进度、两个开关、这个人能交给她的员工。 */
    @Transactional(readOnly = true)
    public TestRoundModels.ExecutionProgress execution(Long roundId, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = requireRound(roundId);
        boolean globallyEnabled = enabled();
        Choices choices = choices(operator, scope(requireIntake(round.getIntakeId()), round));
        int total = roundCases.countByRoundId(roundId);
        int pending = pendingCount(roundId);
        String agentId = choices.agentId(round.getExecuteAgentId());
        return new TestRoundModels.ExecutionProgress(round.getExecuteStatus(), total, total - pending, pending, agentId,
                round.getExecuteSummary(), Boolean.TRUE.equals(round.getAutoExecuteEnabled()), globallyEnabled,
                choices.usable(), choices.hint());
    }

    /** 启动一次自动执行：把还没出结果的用例交给所选员工，并记下这次运行。 */
    @Transactional
    public TestRoundModels.Summary start(Long roundId, TestRoundModels.AutoExecuteRequest request, String operator) {
        permissions.requireActiveUser(operator);
        if (!enabled()) throw new IllegalArgumentException(GLOBALLY_OFF);
        TestRoundEntity round = requireRound(roundId);
        if (!round.open()) throw new IllegalArgumentException("轮次已关闭，不能再启动自动执行");
        if (!Boolean.TRUE.equals(round.getAutoExecuteEnabled())) throw new IllegalArgumentException("这一轮的自动执行开关没有打开");
        if (round.executing()) throw new IllegalArgumentException("这一轮的自动执行正在执行，不能重复启动");
        String agentId = request.agentId() == null ? "" : request.agentId().trim();
        IntakeRecordEntity intake = requireIntake(round.getIntakeId());
        List<Long> skillIds = visibleSkills(request.skillIds(), operator);
        List<TestCaseResponse> cases = pendingCases(round.getId());
        workbench.requireAssignable(agentId, List.of(scope(intake, round)), operator);

        Task task = message(intake, round, cases);
        if (task.assigned() == 0) throw new IllegalArgumentException("这一轮的用例都装不进一条任务消息，请人工执行");
        var turn = conversations.startSystemTurn(agentId, AgentConversationEntity.TEST_EXECUTE, round.getRoundNo(),
                title(round), task.text(), operator);
        if (rounds.startExecution(round.getId(), agentId, turn.run().id(), write(skillIds), round.getVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        drainAfterCommit();
        return roundService.summaryOf(roundId, operator);
    }

    /** 员工回写结果。一条用例本轮只能回写一次；不在这轮里的、已经回写过的都拒收并说明原因。 */
    @Override
    @Transactional
    public Map<String, Object> report(AgentRunEntity run, List<TestCaseResultPort.Result> results) {
        TestRoundEntity round = run == null ? null : rounds.findByExecuteRunId(run.id());
        if (round == null) throw new AccessDeniedException("这次运行不属于任何测试轮次");
        if (!round.executing()) throw new IllegalStateException("这一轮的自动执行已经结束，不能再回写");
        int accepted = 0;
        int evidenceDropped = 0;
        List<Map<String, String>> rejected = new ArrayList<>();
        for (TestCaseResultPort.Result item : results) {
            TestRoundCaseEntity row = roundCases.find(round.getId(), item.caseId());
            if (row == null) {
                rejected.add(refusal(item, "这条用例不在本轮任务里"));
                continue;
            }
            int updated = roundCases.reportByAgent(row.getId(), item.result(), reason(item.reason()), run.id(), run.requestedBy());
            if (updated != 1) {
                rejected.add(refusal(item, "这条用例已经回写过了，不能重复回写"));
                continue;
            }
            accepted++;
            // 截图不是结果的一部分：存不下只是丢截图，不影响这条结果
            if (item.evidence() != null) {
                if (attachments.listTestRoundEvidence(row.getId()).size() >= MAX_EVIDENCE) {
                    evidenceDropped++;
                } else {
                    attachments.appendTestRoundEvidence(row.getId(), item.evidenceFileName(), item.evidenceContentType(), item.evidence());
                }
            }
        }
        int pending = pendingCount(round.getId());
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("roundNo", round.getRoundNo());
        outcome.put("accepted", accepted);
        outcome.put("rejected", rejected);
        if (evidenceDropped > 0) outcome.put("evidenceDropped", evidenceDropped);
        outcome.put("message", pending > 0
                ? "这一轮还有 " + pending + " 条用例没回写，请继续执行并回写"
                : "这一轮交给你的用例已全部回写");
        return outcome;
    }

    /** 这轮运行临时加选的技能记在轮次上，员工运行解析技能时从这里取。 */
    @Override
    public boolean supports(String source) {
        return AgentConversationEntity.TEST_EXECUTE.equals(source);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Long> skillIds(String sourceRef) {
        TestRoundEntity round = sourceRef == null ? null : rounds.findByRoundNo(sourceRef);
        if (round == null || round.getSkillIdsJson() == null || round.getSkillIdsJson().isBlank()) return List.of();
        try {
            List<Long> ids = json.readValue(round.getSkillIdsJson(), LONG_LIST);
            return ids == null ? List.of() : ids;
        } catch (Exception ex) {
            log.warn("测试轮次记的技能编号读不出来，按没有技能处理，轮次={}", round.getRoundNo());
            return List.of();
        }
    }

    /** 交给员工的任务消息。{@code assigned} 是写进消息的用例条数，其余的留给人工。 */
    static Task message(IntakeRecordEntity intake, TestRoundEntity round, List<TestCaseResponse> cases) {
        StringBuilder text = new StringBuilder();
        text.append("你是这一轮测试的执行工程师。请按下面的用例逐条执行，全部做完后调用工具 report_test_case_results 一次性回写结果。\n\n");
        text.append("需求：").append(nvl(intake.getRequirementName())).append("（#").append(intake.getId()).append("）\n");
        text.append("业务线：").append(nvl(intake.getBusinessLineCode())).append('\n');
        text.append("测试轮次：").append(round.getRoundNo()).append(' ').append(nvl(round.getTitle()))
                .append("（").append(TestRoundEntity.TYPE_LABELS.getOrDefault(nvl(round.getRoundType()), "本轮"))
                .append("），环境：").append(nvl(round.getEnvironmentCode())).append("\n\n");
        text.append("用例（caseId 回写时原样带回）：\n");
        int used = 0;
        int assigned = 0;
        List<String> omitted = new ArrayList<>();
        for (TestCaseResponse item : cases) {
            String block = caseBlock(item);
            if (used + block.length() > CASE_BUDGET_CHARS || block.length() > MAX_CASE_CHARS) {
                omitted.add(String.valueOf(item.id()));
                continue;
            }
            text.append(block);
            used += block.length();
            assigned++;
        }
        if (!omitted.isEmpty()) {
            text.append("另有 ").append(omitted.size()).append(" 条用例这次没有交给你，不要执行、也不要回写它们。\n");
        }
        text.append("""

                回写规则：
                1. 每条用例只能回写一次。result 只能是 PASS（通过）、FAIL（失败）、SKIPPED（跳过）、ERROR（执行出错）。
                2. FAIL、SKIPPED、ERROR 必须写 reason：看到了什么、为什么这样判，最多 1000 字。PASS 可以不写。
                3. 做不了就回写 ERROR 并写明原因（环境不通、没有账号、依赖没就绪、需要人工判断等）。不要猜，不要编造结果。
                4. 有截图放到工作目录里，回写时带 evidencePath（相对工作目录的路径），只支持 png、jpg、gif、webp、bmp。
                5. 只做用例要求的操作：不改配置、不删数据、不做真实的资金动作。
                """);
        return new Task(text.toString(), assigned, omitted.size());
    }

    static String caseBlock(TestCaseResponse item) {
        StringBuilder text = new StringBuilder();
        text.append("【caseId=").append(item.id()).append("】").append(nvl(item.caseNo())).append(' ').append(nvl(item.title()));
        List<String> tags = new ArrayList<>();
        if (item.priority() != null && !item.priority().isBlank()) tags.add("优先级 " + item.priority());
        if (item.caseType() != null && !item.caseType().isBlank()) tags.add(item.caseType());
        if (!tags.isEmpty()) text.append("（").append(String.join("，", tags)).append("）");
        text.append('\n');
        if (item.systemName() != null && !item.systemName().isBlank()) text.append("所属系统：").append(item.systemName()).append('\n');
        if (item.preconditions() != null && !item.preconditions().isBlank()) {
            text.append("前置条件：").append(item.preconditions()).append('\n');
        }
        text.append("步骤：\n");
        int no = 0;
        for (TestCaseStep step : item.steps()) {
            text.append(++no).append(". ").append(nvl(step.action())).append('\n');
            if (step.expected() != null && !step.expected().isBlank()) text.append("   预期：").append(step.expected()).append('\n');
        }
        if (item.expectedResult() != null && !item.expectedResult().isBlank()) {
            text.append("预期结果：").append(item.expectedResult()).append('\n');
        }
        if (item.dataRequirements() != null && !item.dataRequirements().isBlank()) {
            text.append("数据要求：").append(item.dataRequirements()).append('\n');
        }
        return text.append('\n').toString();
    }

    /** 这个人能交给她的员工：启用的、岗位是「测试」的、授权了这个业务线和环境的，并且她是归属人或者有 agent:manage。 */
    private Choices choices(String operator, AgentScope scope) {
        AgentAccessService.Actor actor = access.actor(operator);
        boolean operate = actor.has("agent:task:operate");
        boolean manager = actor.has("agent:manage");
        List<TestRoundModels.ExecuteAgent> usable = new ArrayList<>();
        int testAgents = 0;
        for (AgentDefinitionEntity agent : agents.listAgents(null, 0, 500)) {
            if (!agent.enabled() || !TEST_POSITION.equals(position(agent))) continue;
            testAgents++;
            boolean owns = agent.ownerName() != null && agent.ownerName().equals(actor.name());
            if ((owns || manager) && allows(agent, scope)) {
                usable.add(new TestRoundModels.ExecuteAgent(agent.id(), agent.name()));
            }
        }
        String hint;
        if (!operate) {
            hint = "你没有发起数字员工运行的权限（agent:task:operate），不能启动自动执行";
        } else if (testAgents == 0) {
            hint = "还没有岗位是「测试」的启用数字员工，先到数字员工里建一个";
        } else if (usable.isEmpty()) {
            hint = "岗位是「测试」的数字员工里，没有你能用的（要是员工的归属人或有数字员工管理权限，并且员工授权了这个业务线和环境）";
        } else {
            hint = null;
        }
        return new Choices(usable, hint);
    }

    private List<Long> visibleSkills(List<Long> skillIds, String operator) {
        if (skillIds == null || skillIds.isEmpty()) return List.of();
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long skillId : skillIds) {
            if (skillId != null) unique.add(skillId);
        }
        if (unique.size() > MAX_SKILLS) throw new IllegalArgumentException("一次最多加选 " + MAX_SKILLS + " 个技能");
        for (Long skillId : unique) {
            // 公司技能和自己的私人技能才看得见；别人的私人技能在这里就被拒
            SkillModels.Detail skill = skillService.detail(skillId, operator);
            if (!SkillEntity.ENABLED.equals(skill.status())) {
                throw new IllegalArgumentException("技能「" + skill.name() + "」没有启用，不能加选");
            }
        }
        return List.copyOf(unique);
    }

    /** 这一轮还没出结果的用例，带着步骤和预期。已废弃的用例跳过。 */
    private List<TestCaseResponse> pendingCases(Long roundId) {
        LinkedHashSet<Long> caseIds = new LinkedHashSet<>();
        for (TestRoundCaseEntity row : roundCases.findByRoundId(roundId)) {
            if (row.pending()) caseIds.add(row.getCaseId());
        }
        if (caseIds.isEmpty()) throw new IllegalArgumentException("这一轮没有待执行的用例");
        Map<Long, TestCaseEntity> found = new HashMap<>();
        for (TestCaseEntity entity : caseMapper.findByIds(new ArrayList<>(caseIds))) found.put(entity.getId(), entity);
        List<TestCaseResponse> items = new ArrayList<>();
        for (Long caseId : caseIds) {
            TestCaseEntity entity = found.get(caseId);
            if (entity == null || TestCaseEntity.DEPRECATED.equals(entity.getStatus())) continue;
            items.add(caseService.toResponse(entity));
        }
        if (items.isEmpty()) throw new IllegalArgumentException("这一轮没有待执行的用例");
        return items;
    }

    private int pendingCount(Long roundId) {
        for (StatusCount count : roundCases.countByResult(roundId)) {
            if (TestRoundCaseEntity.PENDING.equals(count.getStatus()) && count.getTotal() != null) {
                return count.getTotal().intValue();
            }
        }
        return 0;
    }

    private static AgentScope scope(IntakeRecordEntity intake, TestRoundEntity round) {
        String environment = round.getEnvironmentCode() == null || round.getEnvironmentCode().isBlank()
                ? DEFAULT_ENVIRONMENT : round.getEnvironmentCode().trim();
        return new AgentScope(intake.getBusinessLineCode(), environment);
    }

    private boolean allows(AgentDefinitionEntity agent, AgentScope scope) {
        try {
            return configuration(agent).allowsScope(scope);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private String position(AgentDefinitionEntity agent) {
        try {
            return configuration(agent).position();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 员工配置是平台自己写的 JSON；读不出来时抛运行时异常，调用方按「不合格」处理，不让一条坏配置拖垮整个下拉。 */
    private AgentConfiguration configuration(AgentDefinitionEntity agent) {
        try {
            return json.readValue(agent.configurationJson(), AgentConfiguration.class);
        } catch (Exception ex) {
            throw new IllegalStateException("数字员工配置读不出来", ex);
        }
    }

    private static String title(TestRoundEntity round) {
        String title = "测试执行 " + round.getRoundNo() + " · " + nvl(round.getTitle());
        return title.length() <= MAX_TITLE ? title : title.substring(0, MAX_TITLE);
    }

    private static Map<String, String> refusal(TestCaseResultPort.Result item, String reason) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("caseId", String.valueOf(item.caseId()));
        entry.put("reason", reason);
        return entry;
    }

    /** AI 给的文本是不可信文本：去掉控制字符，按长度截断。 */
    private static String reason(String text) {
        String cut = TestRoundService.cut(text, MAX_REASON_CHARS);
        return cut == null ? "" : cut;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("技能编号序列化失败", ex);
        }
    }

    private void drainAfterCommit() {
        // 运行刚入队，要等事务提交后派发循环才看得到；不留到下一次定时再领
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            coordinator.drain();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    coordinator.drain();
                } catch (RuntimeException ex) {
                    log.warn("测试自动执行入队后立即派发失败，等下一次定时派发。原因类型={}", ex.getClass().getSimpleName());
                }
            }
        });
    }

    private TestRoundEntity requireRound(Long id) {
        TestRoundEntity round = id == null ? null : rounds.findById(id);
        if (round == null) throw new IllegalArgumentException("测试轮次不存在：" + id);
        return round;
    }

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakeId == null ? null : intakes.findById(intakeId);
        if (intake == null) throw new IllegalArgumentException("需求不存在：" + intakeId);
        return intake;
    }

    record Task(String text, int assigned, int omitted) {
    }

    private record Choices(List<TestRoundModels.ExecuteAgent> usable, String hint) {
        /** 上次用的员工还在可用列表里就沿用它，否则用第一个。 */
        String agentId(String previous) {
            if (usable.isEmpty()) return null;
            for (TestRoundModels.ExecuteAgent agent : usable) {
                if (Objects.equals(agent.id(), previous)) return agent.id();
            }
            return usable.get(0).id();
        }
    }
}
