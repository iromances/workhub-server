# Design：数字员工配置简化为通用员工（REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工配置简化为通用员工（REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0） |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-web` 负责表单、类型、保存接口函数、列表与文案；`workhub-server` 负责配置模型、保存链路、通报、岗位、两处范围判定、迁移与文案 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v2.0 |
| 状态 | v1.1 已于 2026-12-22 确认并实施；v2.0 已于 2026-12-22 确认并实施，自验通过，待需求发起人评审（确认记录见 Tasks §4） |
| 当前事实核对环境、分支、时间 | 本地工作区；`workhub-web` 与 `workhub-server` 的 `feature/agent-generic-config-33693caf`，带着 v1.1 的未提交改动（分别基于 `main` 07f7d17、023fc316）；运行库 `10.10.116.32:3306/workhub` 经 WorkHub MCP 只读查询；本机前端（9091）与后端（8080）开发服务均未运行；2026-12-22 |

## 1. 现状与证据

- 当前流程、模块和代码位置（行号取自当前工作区，带 v1.1 改动）：
  - 表单：`workhub-web/src/views/agent/AgentConfigForm.vue`。当前是 v1.1 的四项实现（名称、岗位、描述、模型），业务范围与预警三项不在表单里，`defaults()` 给默认值、编辑时原值回传。改造前（`main`）的表单另有 业务范围（多选，选项是「业务线 / 环境」，值是 `业务线编码/环境`，`:19-21、77`）、预警级别、预警方式、预警机器人、并行轮次五项。创建抽屉 `AgentConfigDialog.vue` 与配置页 `AgentSettingsView.vue` 共用这个组件。
  - 保存接口：`src/api/agent.ts:23-25`，`POST /api/agents` 与 `PUT /api/agents/{id}`，请求体 `{ expectedVersion, configuration, alertWebhook }`。
  - 后端保存：`AgentWorkbenchService.create`（`:102-111`）与 `update`（`:114-130`）用请求里的配置整体覆盖 `configuration_json`，另把 `alertWebhook` 加密后写入 `pm_agent_definition.alert_webhook`（`encryptWebhook`，`:511-520`）；`response`（`:497-500`）回显解密后的地址（`revealWebhook`，`:523-526`）。`AgentSaveRequest`、`AgentDefinitionResponse`、`AgentDefinitionEntity`、`AgentMapper`（`:16、41-50`）都带 `alertWebhook`。
  - 配置模型：`AgentConfiguration`（`workhub-model/.../agent/AgentConfiguration.java`）九个组件：`name`、`description`、`providerConfigId`、`model`、`scopes`、`maxConcurrentRuns`、`alertLevel`、`alertChannels`、`position`。紧凑构造器把 `alertLevel` 归一化为 P0、`alertChannels` 归一化为仅站内信。`maxConcurrentRuns` 没有读取点：主代码里只有定义和轮次快照里的一份拷贝（`AgentWorkbenchService.java:322`）。真正的并发闸是「待执行轮次 100 条」（`:319`）。
  - 通报：`AgentRunNotifier.notifyOnce`（`:82-131`）。轮次完成且提交过正式报告时：路由开关开启且轮次范围非空（`:96`）→ 命中通报策略的发现按策略发给值班人（`routeQuietly`，`:134-164`），判定已解决且已核实的发恢复通知；其余发现回到员工级（`:109`）：级别不低于员工的预警级别、且员工预警方式含站内信或企微时，发给业务线成员（`sendInbox`，`:216-229`）或员工级机器人（`sendWecom`，`:232-247`，地址来自 `alert_webhook`）。员工级分支读的是员工**当前**的配置（`:93`），不是轮次快照。
  - 协作平台登记效果：`PatrolEvidence.java:256-260` 登记发现的影响时，用轮次快照里的 `alertLevel` 当 ALERT 的阈值。
  - 报告提交工具：`AgentReportToolService.java:69` 返回给模型的说明里写「未解决且已核实的发现按员工预警级别推送」。
  - 工位指引、岗位、提示词模板的管理方式：与 v1.1 Design §1 相同（`AgentWorkspaceService.renderAgentsMd`，变量 `agentName`、`agentInstructions`、`scopeSummary`、`platformGuide`、`positionSection`；模板版本写在迁移脚本的 `SET @tpl := '…';` 块里）。v6 模板里与通报有关的句子是「预警仅依据已提交的报告」「平台按发现逐条通报值班人并自动建单」，没有员工预警级别的说法。
  - 业务线判定：`allowsScope`（空即不限）用于对话轮次与需求指派（`AgentWorkbenchService.java:297、307、448`）、工具执行复核（`AgentAccessService.java:115-128`）、组织任务与组织关系（`AgentOrgTasks.java:132-135`、`AgentOrganizationService.java:148、260`）、工位指引（`AgentWorkspaceService.java:212-216`）、信号派发（`SignalConfigService.java:310-315`）、定时巡检建任务（`PatrolTaskService.java:193-196`，空范围记一条「*/*」）。v1.1 已把 `CollaborationAccess.member`（`:59-60`）和 `PatrolExecution.enqueue`（`:134-135`）改为同一口径。
  - 定时巡检对员工业务线的依赖：定时轮次不带范围，轮次范围取员工业务线（`AgentWorkbenchService.java:307`）；应检清单按员工业务线逐条追加（`PatrolTaskService.java:120`、`AgentScheduleDispatcher.patrolText`）；巡检任务按员工业务线每条记一条（`PatrolTaskService.java:188-202`）；自动建单与通报路由取轮次范围的首项当业务线（`IterationTicketService.java:364`、`AgentRunNotifier.java:96`）。
- 当前接口、数据及配置（2026-12-22 运行库只读查询）：
  - `pm_agent_definition`：10 个员工。8 个各有 1 条业务线（7 个定时巡检员工，其中 6 个每天 8 点、1 个每 2 小时；另 1 个手动），2 个为空。`alert_webhook`：0 个员工配置。`alertLevel`：P0 × 8、P1 × 1（「WorkHub 异常巡检与自愈工程师」）、没有这个键 × 1。`alertChannels`：全部是 `["INBOX"]`，没有员工启用企微。`maxConcurrentRuns`：全部是 1。
  - `pm_agent_run`：318 条（2 条执行中），快照都带 `maxConcurrentRuns`、`alertLevel`、`alertChannels`。
  - `ops_patrol_notify_policy`：1 行，全部业务线（`*`）/ PROD / P0、P1、P2 各一条记录，渠道均为站内信。7 个定时巡检员工的业务线都是 PROD，发现全部命中策略。
  - `ops_patrol_task`：SCHEDULE 任务按业务线记录（BL000000、BL000001、BL000002、BL000004、BL000005、BL000006、BL000008），都是 PROD。
  - `pm_agent_audit`：`NOTIFIED` 里带 `routed=true` 的 302 条，最后一条 2026-12-22 11:27；不带的（员工级）279 条，最后一条 2026-12-21 13:41。`WEBHOOK_SENT`、`WEBHOOK_FAILED`、`WEBHOOK_SKIPPED` 没有记录。时间已换算为北京时间。
  - `ai_provider_config` 3 条，均为启用的 CLI 通道；`dict` 表 `agentPosition` 22 条均为软删；`agent.chat.context` 为 v5。
- 事实来源（路径、提交、环境或只读证据）：
  - WorkHub MCP `run_readonly_query`（目标 `bl000012-prod-db-10-10-116-32-3306`，只读档）查询 `ai_provider_config`、`ai_use_case_config`、`pm_agent_definition`、`pm_agent_run`、`pm_agent_audit`、`dict`、`ops_patrol_notify_policy`、`ops_patrol_task`、`ops_patrol_signal_config`、`pm_agent_org_relation`。预警地址相关的查询结果被脱敏，改用 `SUM(alert_webhook IS NOT NULL)` 取计数（0）。
  - `git show HEAD:src/views/agent/AgentConfigForm.vue`（前端 `main`）：改造前表单的业务范围写法。`git show 7a64787e`：岗位的删除范围。
- 目标系统当前实现证据及本次重新核对结果：以上代码位置均为本次重新阅读的结果。
- 已核实的事实（2026-12-22，仓库外的只读探针）：用 `workhub-service` 的真实类路径（Spring Boot 4.0.5、`jackson-databind` 3.1.0）跑默认配置的 `JsonMapper`，记录类型遇到 JSON 里的未知键不报错，`FAIL_ON_UNKNOWN_PROPERTIES` 默认关闭；缺 `position` 时读出 null；未设置岗位时写出 `"position":null`。应用配置里的 `spring.jackson` 只设了时区与日期格式（`application.yml:15-17`），主代码里没有改这个默认的地方。所以迁移没清到的旧键、以及后端先于前端发布时旧页面多带的旧键，都能正常读取；T-01 仍用单测把这条锁住。
- 尚未核实的假设：
  - 运行实例的协作开关状态；仓库配置默认关闭。

## 2. 系统架构

- 总体方案和设计目标：数字员工的配置只保留员工自身的属性（名称、岗位、业务线、描述、模型）。巡检体系的约束留在巡检的配置里：通报由通报策略决定。后端做五件事——配置模型瘦身并去掉预警地址；轮次结束后的通报只走通报策略；岗位字段、选项、校验与工位指引的岗位说明段；两处业务线判定与 `allowsScope` 对齐；两条迁移。界面上这个属性统一叫「业务线」。
- 主要流程、数据流和状态流：
  1. 打开创建抽屉或配置页 → `GET /api/agents/options` 取 `providers`、`scopes`、`positions`；配置页另取员工详情。
  2. 表单状态 `form` 是完整的 `AgentConfiguration`。新建时取默认值（`scopes: []`、`position: null`、`model: null`、`providerConfigId: 0`）；编辑时整体载入员工配置。
  3. 页面渲染 名称、岗位、业务线、描述、模型 五项。
  4. 保存 → 前端校验 → 按下表组装请求体 → `POST/PUT /api/agents`，请求体 `{ expectedVersion, configuration }`。
  5. 运行时渲染工位指引 → 后端按员工是否设置岗位组装 `positionSection` → 套模板 → 写入工位 `AGENTS.md` 并作为回放上下文。
  6. 轮次结束 → 提交过正式报告且路由开关开启、轮次有业务线 → 发现按通报策略通报。

| 字段 | 新建 | 编辑 |
| --- | --- | --- |
| `name` | 去首尾空白，必填 | 同左 |
| `position` | 所选岗位编码；未选为 null | 同左；原值没有对应字典项时显示编码，保存时原样回传 |
| `scopes` | 所选的业务线与环境；未选为 `[]` | 员工原值，可增删；不在选项里的原值原样保留并回传 |
| `description` | 必填 | 同左 |
| `providerConfigId` | 所选接入配置，必选 | 员工原值 |
| `model` | null | 员工原值；点「改用默认模型」或换一个模型后变为 null |

  - `model` 传 null 表示「用接入配置的默认模型」：以后在接入配置里改默认模型，员工自动跟随。历史上单独指定过模型的员工在模型下拉下方看到提示和一个「改用默认模型」操作（同 v1.1）。运行库当前没有这样的员工。
  - 不再有 `alertLevel`、`alertChannels`、`maxConcurrentRuns`、`alertWebhook`。

- 前端页面、交互与后端规则边界：

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `AgentConfigForm.vue` | 五项的渲染、校验、请求体组装、提示 | 接入配置、业务线与岗位字典的内容 | 表单输入 → `saveAgent` | `agentModelChoice.ts`、`agentPresentation.ts`、`AgentOptions` |
| `agentModelChoice.ts`（纯逻辑） | 由 `providers` 生成模型选项；岗位编码翻成名称；员工业务线翻成列表文案 | — | `AgentOptions` → 选项与文案 | 无运行时依赖，供单测直接加载 |
| `AgentWorkbenchView.vue` | 「岗位」列、「业务线」列 | — | 员工配置、选项 → 文案 | `agentModelChoice.ts` |
| `AgentOrganizationView.vue` | 页内文案改为「业务线」 | 关系的有效范围计算 | — | `agentOrganization.ts`（不变） |
| `GET /api/agents/options` | 返回 `providers`、`scopes`、`positions` | 字典与业务线的维护 | — | `DictService` |
| `AgentConfiguration`（后端） | 六个组件；空业务线判定 `allowsScope` | — | — | — |
| `AgentWorkbenchService` | 保存时校验岗位；不再处理预警地址 | — | 配置 → 校验结果 | `DictService` |
| `AgentWorkspaceService` | 组装 `positionSection` 并渲染进工位指引 | 模板文字 | 员工配置、岗位字典 → 岗位说明段 | `DictService`、`AiPromptTemplateRenderer` |
| `AgentRunNotifier` | 把报告里的发现交给巡检的通报策略 | 通报策略、收件人、渠道 | 报告、轮次范围 → 通报 | `PatrolAlertRouting` |
| `PatrolAlertRouting`、通报策略 | 决定通报给谁、走哪个渠道、是否静默 | — | — | — |
| `CollaborationAccess.member`、`PatrolExecution.enqueue` | 员工业务线是否覆盖目标范围，口径为 `allowsScope` | 团队授权、操作人权限、轮次范围快照 | — | — |
| 迁移脚本 | 恢复岗位字典；模板升 v6；清旧键；删预警地址列 | 维护字典内容 | — | Flyway |

模型下拉、岗位：与 v1.1 Design §2 相同，不再重复。

业务线：

- 多选、可搜索、可清空。选项由 `options.scopes` 展开，一条是一个「业务线 / 环境」，显示「名称（编码） / 环境」，值是 `业务线编码/环境`，沿用改造前的 `scopeKey` 与 `scopesFromKeys`（`agentPresentation.ts:23-27`）。占位「可选；留空表示不限业务线」。
- 数据结构不变：`scopes` 是 `{ businessLineCode, environmentCode }` 的列表，后端校验与各链路的读取都不变。
- 留空提交 `[]`，后端口径是不限：对话轮次的范围是全部启用业务线（`AgentWorkbenchService.java:307`）；定时巡检记一条「*/*」任务、不附应检清单（`PatrolTaskService.java:193-196`）；报告里的发现不通报（轮次范围为空）。
- 编辑时员工原有的业务线已不在选项里（业务线停用或环境取消）→ 这一项保留并原样回传，下拉里显示编码。与改造前一致。
- 位置：名称、岗位之后，描述之前。名称、岗位、业务线是员工的身份属性，描述与模型是工作方式。

业务线文案（只改数字员工模块里给人看的）：

| 位置 | 现在 | 改为 |
| --- | --- | --- |
| `AgentConfigForm.vue` 字段标签与占位 | 「业务范围」「留空允许所有已启用业务线及其环境」 | 「业务线」「可选；留空表示不限业务线」 |
| `AgentSettingsView.vue:80` 提示 | 「名称、岗位、描述与模型；…」 | 「名称、岗位、业务线、描述与模型；…」 |
| `AgentWorkbenchView.vue:106` 列 | 「授权」，显示「N 个范围」「不限范围」 | 「业务线」，显示业务线的「名称（编码）」，去重、顿号分隔；未限定显示「不限」 |
| `AgentOrganizationView.vue:205` 说明 | 「关系不改变员工自身的授权范围；」 | 「关系不改变员工自身的业务线；」 |
| `AgentOrganizationView.vue:234、273` | 「范围 {relationScopeText}」「不在该员工当前授权范围内」 | 「业务线 {relationScopeText}」「不在该员工当前的业务线里」 |
| `AgentOrgTasks.java:134` | 「业务线与环境不在该员工的授权范围内」 | 「该员工未配置这个业务线与环境」 |
| `AgentOrganizationService.java:150` | 「该业务线不在所选员工的授权范围内」 | 「所选员工未配置该业务线」 |
| `IterationTicketService.java:971` | 「所选业务线超出当前数字员工授权范围: 」 | 「所选业务线不在本轮的业务线范围内: 」 |
| `IntakeAiDevelopmentService.java:314` | 「需求未关联业务线，无法确定 Agent 授权范围」 | 「需求未关联业务线，无法确定 Agent 的业务线范围」 |

  - 组织关系页任务表里的「范围」列（`AgentOrganizationView.vue:296`）是派发任务的范围，不是员工的属性，不改。`AgentOrganizationService.java:447` 的「（不在该员工当前授权范围内）」同时写给模型的组织关系指引段，不改。
  - 列表文案的纯逻辑：

```ts
/** 员工负责的业务线：去重后的「名称（编码）」，顿号分隔；不在启用业务线里的按编码显示；未限定返回「不限」。 */
export function businessLineText(scopes: AgentScope[] | undefined, lines: AgentOptions['scopes']): string {
  if (!scopes?.length) return '不限'
  const seen = new Set<string>()
  const names: string[] = []
  for (const scope of scopes) {
    if (seen.has(scope.businessLineCode)) continue
    seen.add(scope.businessLineCode)
    const line = lines.find(item => item.businessLineCode === scope.businessLineCode)
    names.push(line ? businessLineLabel(line.businessLineCode, line.businessLineName) : scope.businessLineCode)
  }
  return names.join('、')
}
```

后端其余改动：

```java
/** 工作台 Agent 的配置；凭据始终留在既有 AI 接入配置中。AI 能力由员工描述引导、经平台 MCP 自行选择。 */
public record AgentConfiguration(
        @NotBlank @Size(max = 128) String name,
        /** 员工描述：说明该员工是谁、主要职责是什么；对话轮次与任务运行的提示词均据此行动。 */
        @NotBlank @Size(max = 12000) String description,
        @NotNull @Positive Long providerConfigId,
        @Size(max = 128) String model,
        /** 员工负责的业务线与环境；空列表表示不限。 */
        @NotNull @Size(max = 100) List<@Valid AgentScope> scopes,
        /** 岗位字典 agentPosition 的编码；可选，空表示未设置。 */
        @Size(max = 64) String position) {
    public AgentConfiguration {
        scopes = scopes == null ? null : List.copyOf(scopes);
        position = position == null || position.isBlank() ? null : position.trim();
    }

    public boolean allowsScope(AgentScope scope) {
        return scopes != null && (scopes.isEmpty() || scopes.contains(scope));
    }
}
```

  - 不保留兼容构造器：两个兼容构造器都是为预警字段和并行轮次存在的，组件减少后按位置对不上，调用点（主代码 1 处、测试 17 个文件 39 处）一并改。
  - `AgentSaveRequest` 变为 `(expectedVersion, configuration)`；`AgentDefinitionResponse` 去掉 `alertWebhook`；`AgentDefinitionEntity`、`AgentMapper` 去掉 `alertWebhook` 与 `withAlertWebhook`；`AgentWorkbenchService` 去掉 `WEBHOOK_CIPHER_PREFIX`、`encryptWebhook`、`revealWebhook`、`plainWebhook` 和 `PaymentCryptoService` 依赖，`create`/`update` 不再处理地址；保存审计的 `UPDATE` 条目原来只记预警地址的变化，改为记员工名称。

```java
/**
 * REQ-8537152e 巡检通报路由：轮次完成且提交过正式报告时，把发现交给巡检的通报策略——所在业务线与环境配了该级别的策略就按策略
 * 发给值班人，静默期内不重复通报，判定已解决的发一次恢复通知。
 * REQ-33693caf：数字员工没有预警级别、预警方式与预警机器人。没有策略覆盖的发现、轮次没有明确业务线、路由开关关闭时都不通报。
 */
private boolean notifyOnce(String runId) {
    var run = mapper.findRun(runId);
    if (run == null || !"COMPLETED".equals(run.status())) return true;
    if (mapper.findEventByKey(runId, MARKER) != null) return true;
    AgentDefinitionEntity agent = mapper.findAgent(run.agentId());
    if (agent == null) return true;
    JsonNode report = reports.findings(runId);
    if (report == null) {
        mark(runId);
        return true;
    }
    var scopes = json.readValue(run.specificationJson(), AgentRunSpec.class).scopes();
    if (patrolRouting == null || !patrolRouting.enabled() || scopes.isEmpty()) {
        mark(runId);
        return true;
    }
    // 业务线与环境取本轮范围的首项，与巡检自动建单的口径一致。
    var routed = new ArrayList<JsonNode>();
    var recovered = new ArrayList<JsonNode>();
    for (var finding : report.path("findings")) {
        boolean resolved = "RESOLVED".equals(finding.path("disposition").asText());
        boolean verified = "VERIFIED".equals(finding.path("verificationStatus").asText());
        if (resolved && verified) recovered.add(finding);
        if (resolved || !verified) continue;
        if (patrolEvidence != null && !patrolEvidence.permits(runId, finding.path("key").asText(), "ALERT")) continue;
        if (patrolRouting.covers(scopes.getFirst().businessLineCode(), scopes.getFirst().environmentCode(),
                finding.path("severity").asText())) routed.add(finding);
    }
    routeQuietly(runId, agent.name(), scopes.getFirst().businessLineCode(),
            scopes.getFirst().environmentCode(), routed, recovered);
    mark(runId);
    return true;
}
```

  - 删除 `levelHit`、`alerting`、`content`、`sendInbox`、`sendWecom`、`webhookUrl`、`recipients`，构造器去掉 `UserMapper`、`NotificationService`、`WecomRobotMessageSender`、`PaymentCryptoService`。`routeQuietly` 不再需要员工实体，只收员工名；员工名取 `agent.name()`（员工定义的 `name` 列，创建时取自配置里的名称）。
  - `PatrolAlertRouting.alert` 去掉未使用的 `wecomWebhook` 参数和对应注释。
  - `PatrolEvidence.java:256-260`：不再读轮次快照的配置，阈值固定为 2（P0、P1、P2 都登记为 ALERT 候选；是否通报由通报策略决定）：

```java
var severity = List.of("P0", "P1", "P2");
// REQ-33693caf：数字员工没有预警级别，P0–P2 的已核实未解决发现都登记为 ALERT 候选，是否通报由巡检通报策略决定。
for (var channel : PatrolPolicy.effects(true, true,
        cn.aslight.workhub.service.agent.AgentReportContract.ticketable(f), !signature.isBlank(), false,
        severity.indexOf(f.path("severity").asText()), 2)) {
```

  - `AgentReportToolService.java:69` 的说明去掉预警那半句，并抽成包内可见的 `note(boolean created)` 以便单测固定文案：「报告已存档：本轮回复下方会显示报告卡片；其中带稳定签名的 P0–P2 监测域问题会在本轮结束后自动在「需求管理 → 工单中心」建单。」
  - 岗位与两处范围判定对齐：与 v1.1 Design §2 相同（`positionSection`、`requirePositionIfPresent`、`AgentOptionsService` 返回 `positions`、`CollaborationAccess.member` 与 `PatrolExecution.enqueue` 改用 `allowsScope`）。

迁移（两个文件；v1.1 的一个不变，新增一个）：

```sql
-- V20261222_100000__agent_generic_employee.sql（v1.1，不变）：恢复岗位字典；agent.chat.context 升 v6。

-- V20261222_110000__agent_employee_without_alert_config.sql（新增）
-- REQ-33693caf：数字员工去掉预警级别、预警方式、并行轮次与预警机器人。
-- 存量配置里的旧键清掉（员工定义表与运行快照表各一条，口径同 V20261202_100000）；
-- 预警机器人地址列不再使用（运行库 10 个员工均未配置），删除。
-- 回滚：代码回退后需补回 alert_webhook 列（ALTER TABLE pm_agent_definition ADD COLUMN alert_webhook VARCHAR(600) NULL）；
-- 旧键不需要恢复，旧代码读不到时按默认值处理（P0、仅站内信、1）。
UPDATE pm_agent_definition
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels');

UPDATE pm_agent_run
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels');

ALTER TABLE pm_agent_definition DROP COLUMN alert_webhook;
```

## 3. 契约与数据模型

- API/事件提供方与消费者：`GET /api/agents/options`、`POST /api/agents`、`PUT /api/agents/{id}`、`GET /api/agents`、`GET /api/agents/{id}`（提供方：`workhub-server`；消费者：`workhub-web` 数字员工表单与列表）；工位指引模板 `agent.chat.context`（提供方：迁移脚本；消费者：`AgentWorkspaceService`）；轮次完成后的通报（提供方：`AgentRunNotifier`；消费者：巡检通报策略）。
- 新增、修改或废弃的契约及权威文件路径：
  - `AgentConfiguration`（`workhub-model/.../agent/AgentConfiguration.java`，前端对应 `workhub-web/src/types/agent.ts`）：六个组件 `name`、`description`、`providerConfigId`、`model`、`scopes`、`position`。废弃 `maxConcurrentRuns`、`alertLevel`、`alertChannels`。
  - `AgentSaveRequest`（`workhub-model/.../agent/AgentSaveRequest.java`）：`expectedVersion`、`configuration`。废弃 `alertWebhook`。
  - `AgentDefinitionResponse`（`workhub-model/.../agent/AgentDefinitionResponse.java`）：废弃 `alertWebhook`。
  - `AgentOptionsResponse`：`providers`、`scopes`、`positions`（v1.1）。
  - `agent.chat.context` 模板：v5 → v6（v1.1）。
  - 表：`pm_agent_definition` 废弃 `alert_webhook` 列。
- 请求、响应、字段语义、默认值/空值、错误码和状态：
  - `scopes: []` 表示不限业务线。`position` 空串与缺省都按 null 处理；填了但字典里没有 → `HTTP 400`，「岗位不存在或已停用，请重新选择」。
  - 请求里多带 `alertLevel`、`alertChannels`、`maxConcurrentRuns`、`alertWebhook`（后端先于前端发布时，旧页面的保存请求）→ 忽略，不报错。
  - 轮次结束后的通报：范围非空且路由开关开启时，命中策略的发现通报；其余情况不通报，也不写审计。
- 幂等、并发、重试和重复执行行为：保存仍以 `expectedVersion` 做乐观锁。`notifyOnce` 仍以 `report:notified` 事件保证每轮只处理一次。迁移三条语句都可重复执行（前两条重复时不再命中，第三条由 Flyway 只执行一次；在 H2 迁移测试里只验证前两条的重复执行）。
- 数据归属、关键约束、迁移及历史兼容：
  - 员工配置里的 `position` 只在保存时写入，未设置时序列化为 `null`。
  - 旧键：迁移清掉员工定义与运行快照里的三个旧键。没清到的行依赖反序列化忽略未知属性（§1 已核实，T-01 用单测锁住）。MySQL 的 `JSON_REMOVE` 重写 JSON 文本后，键的顺序由 MySQL 决定，可能与原文不同；键和值不变。
  - 预警地址：没有员工配置，删列不丢数据。
- 关键业务数据的来源、口径与质量边界：业务线与环境的可选值以选项接口为准（启用的业务线及其环境）；岗位名称以字典为准。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：`workhub-bootstrap/src/main/resources/db/schema/mysql/` 下的 `V20261222_100000__agent_generic_employee.sql`（v1.1）与 `V20261222_110000__agent_employee_without_alert_config.sql`（新增），应用启动时由 Flyway 按版本顺序执行。字典恢复与模板升版的回滚同 v1.1；清旧键与删列的回滚见迁移注释。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：
  - 业务线在表单里明示，保存的就是使用者看到的；`scopes` 的后端校验（`access.validateScopes`）不变。两处范围判定对齐的影响同 v1.1：只影响空业务线的员工，团队授权、操作人权限、轮次范围快照与执行期复核不变。
  - 员工模块不再保存预警机器人地址，`AgentWorkbenchService` 不再依赖加解密服务，少一处敏感数据的存取。
  - 通报的收件人、渠道、静默期完全由巡检通报策略决定；策略路由使用系统级机器人，不使用员工个人配置的地址。
  - `positionSection` 的文字由后端固定模板拼出，岗位名取自字典；员工配置里只能放编码（最长 64，且必须是字典在用项），不能借此向提示词注入任意文字。
  - 页面验证只起前端开发服务，接口在浏览器内拦截并返回固定数据，保存请求只核对请求体、不发出；不在本机启动后端（开发与生产共用运行库，本机启动会执行迁移并运行调度）。后端行为用单测验证。
- 性能、容量和时效：选项接口多一次字典查询（22 行）；每轮渲染工位指引多一次字典查询，仅在设置了岗位时发生。迁移更新 10 行员工定义与 318 行运行快照，都是小表。
- 失败处理、降级与补偿：岗位字典取不到时选项接口整体失败，与现有 `providers` 取不到时的表现一致。通报路由出错只记日志与审计（`PATROL_ROUTE_FAILED`），不影响轮次结果，与现在相同。
- 日志、监控、告警与审计：不再产生员工级的 `NOTIFIED` 审计与 `WEBHOOK_*` 审计；策略路由的 `NOTIFIED`（`routed=true`）、`PATROL_ROUTE_FAILED`、`NOTIFY_FAILED` 保留。保存审计的 `UPDATE` 条目改为记员工名称。
- 行为变化（需求发起人知悉）：没有通报策略覆盖的发现不再有员工级兜底。按运行库当前数据（全局默认策略覆盖全部业务线 PROD 的 P0–P2），通报结果不变；以后如果有人删掉默认策略、把路由开关关掉、或在非 PROD 环境跑巡检，发现将没有通知。

## 5. 交付与回滚

- 影响系统和前后端/数据库/发布顺序：后端先于前端发布。后端先发时，旧页面的保存请求多带旧键，新后端忽略；旧页面读不到 `alertWebhook`，按空处理。前端先发时，旧后端不返回 `positions`，并且会在保存时把缺失的预警字段归一化为默认值，功能可用但岗位选不了。
- 灰度或开关：无。
- 数据备份与前后校验：迁移执行前用 `SELECT COUNT(*) FROM pm_agent_definition WHERE alert_webhook IS NOT NULL` 核对应为 0。执行后用 `SHOW COLUMNS FROM pm_agent_definition LIKE 'alert_webhook'` 核对应为空；用 `SELECT COUNT(*) FROM pm_agent_definition WHERE JSON_CONTAINS_PATH(configuration_json, 'one', '$.alertLevel', '$.alertChannels', '$.maxConcurrentRuns')` 与 `pm_agent_run` 上的同一查询核对应为 0；`agentPosition` 字典与 `agent.chat.context` 的核对同 v1.1。
- 回滚条件、步骤与不可逆部分：页面或保存异常时回退前端表单；通报、岗位校验、岗位说明段或范围判定异常时回退后端代码，并补回 `alert_webhook` 列（旧代码的查询语句引用这一列）。清掉的旧键与删掉的列不可自动恢复；旧键的值在运行库里全是默认值（P0 或 P1、仅站内信、1），已记录在 §1。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：`workhub-web/docs/frontend-architecture.md` 配置页条目与文末的 REQ-33693caf 记录；工作台迭代日志补记（当前会话没有加载 WorkHub MCP 的文档工具，补记内容先写在 Tasks）。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1、2 由 §2 的表单流程与提交换算表承接；目标 3 由 `allowsScope` 对齐承接；目标 4 由 `AgentConfiguration` 瘦身、预警地址的删除与迁移承接；目标 5 由 `AgentRunNotifier.notifyOnce`、`PatrolEvidence` 阈值、报告工具说明承接；目标 6 由岗位字段、选项、校验、`positionSection` 与迁移承接；目标 7 由业务线文案表承接。
- 明确非范围是否被保持：是。不改已有员工的业务线数据；不做员工向创建人预警；不改通报策略；不改模板文字；不改给模型看的文案和其他体系的用词；不改接入配置页与对话页的模型选择器；不改运行级范围；不调整代码归属。
- 待确认问题及影响：v1.0 的四项与 v1.1 的岗位问题已由需求发起人定下。v2.0 由需求发起人在影响评估后定下：业务范围保留并改叫业务线；预警级别、预警方式从员工上删除，通报按通报策略；数字员工与巡检是两个体系。v2.0 里由实施方判断、需要随规格一起确认的三点：
  1. 预警机器人（预警方式里企微渠道的地址）与并行轮次按需求发起人最初的删除清单一并删除。
  2. 没有策略覆盖的发现不再有员工级兜底（通报策略是唯一来源）。
  3. 文案改名的范围是数字员工模块里给人看的（§2 业务线文案表）；给模型看的与其他体系的不改。
- 实施期间对设计的细化（不改变范围、关键方案与验收条件，记录在 Tasks §4）：
  1. v1.1 的五项细化（模型沿用提示旁的「改用默认模型」操作、接入配置已删除的占位规则、`DictService` 按需装配、`enqueue` 包内可见、未设置岗位时写 `"position":null`）在 v2.0 里继续有效。
  2. 迁移测试在 H2 上为 `JSON_VALID`、`JSON_CONTAINS_PATH`、`JSON_REMOVE` 建别名（等价实现用 Jackson 重写 JSON），并把 `CAST(… AS CHAR)` 换成 `VARCHAR`：H2 里 `CHAR` 是定长 1 个字符，MySQL 是变长字符串。迁移原文不变。
  3. 报告提交工具的返回说明抽成 `AgentReportToolService.note(boolean)`，用单测固定文案（AC-14）。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v2.0](proposal.md)、[Tasks v2.0](tasks.md)；无独立契约文件和 ADR。

## v2.1 补充：数字员工列表精简（2026-12-22，已确认）

对应 [Proposal v2.1](proposal.md) 的 AC-08、AC-16 和 [Tasks v2.1](tasks.md) 的 T-09。工作台前端 `feature/agent-generic-config-33693caf`（691b1f2）和本地 main（b119613）均显示六列。提交 1578228 把基于 `configuration.scopes` 的「授权」列改为「业务线」。

从 `AgentWorkbenchView.vue` 移除「模型」「业务线」两个列定义，清理专用于该列的展示函数及相应用例，保留岗位、创建表单的选项加载及所有权限判断。同步前端架构文档，核验四列表头及表单配置。无接口、存储、错误处理或部署依赖变更。回滚可恢复本轮前端差异。

## v2.2 补充：模型下拉框只显示模型名（2026-12-22，草案已由 v2.3 取代）

对应 [Proposal v2.2](proposal.md) AC-02、AC-17 与 [Tasks v2.2](tasks.md) T-10。基线为 `workhub-web` 本地 main（704c18a）。`AgentConfigForm.vue` 当前用自定义选项展示模型和接入名称，另在选中标签拼接两者及停用后缀。

共用表单用同一标签展示、回显和搜索，删除接入名称和停用后缀。按去除首尾空格后的完整默认模型名分组，保留大小写和首次出现顺序。缺失时显示“未配置默认模型”或“原接入配置已不存在”。

补充 AC-18。现有 `/api/agents/options` 没有默认接入优先级。建议同组优先保留员工已绑定的可用接入，其他情况使用已启用且 ID 最小的接入，避免后端排序变化影响选择。全部停用时置灰。原接入停用时保留原值并提示重选，只有主动选择才变更绑定。保存仍使用 `providerConfigId`，保留历史模型处理逻辑。无后端、权限、接口、存储或对话页变更。回滚仅需恢复本次前端差异。

## v2.3 补充：数字员工直接选择模型和推理强度（2026-12-22，已确认）

对应 [Proposal v2.3](proposal.md) 和 [Tasks v2.3](tasks.md)，取代 v2.2 草案。基线为 `workhub-web` main（704c18a）和 `workhub-server` main（6c544f6d）。现有 `AgentConfigForm` 按接入 ID 选默认模型。`AgentOptionsService.modelOptions` 仅为已存在的员工加载单个 CLI 接入目录。`AgentConfiguration` 可保存模型，缺少员工默认推理强度。当前 CLI 从会话或接入取强度，API 从接入取值。

1. **选项（AC-19、20）**　增加供创建和编辑共用的模型目录查询，沿用 `agent:view`，编辑时校验归属或管理权限。表单按需加载，支持刷新，复用 CLI 目录的缓存和并发控制，隔离单个接入失败。只读启用接入。CLI 取模型目录及各模型支持的强度，API 没有逐模型能力目录，只使用已配置的默认模型与强度组合。按去除首尾空白的模型显示名分组，保留大小写，按模型合并去重档位。后台保留每条候选的完整模型标识（包括 ZCode 供应商前缀），同一接入内优先原模型，否则按目录顺序取首个匹配项。保持受控任务仅允许 API 的限制。仅返回模型、档位及必要的默认值和状态，不泄露命令、凭据、路径或接入名称。全量失败不得自动覆盖原值。
2. **交互与匹配（AC-19 至 21）**　两个下拉框共用相同的模型标识。切换模型后更新档位，适配默认或可选值，防止迟到结果覆盖。服务端校验精确组合，优先使用员工原有且匹配的启用接入，再按最小接入 ID 确定，禁止跨接入拼接不存在的组合。停用、缺失或无匹配时明确提示。编辑未触碰模型设置时保留原值，不因目录刷新重新绑定。
3. **保存与执行（AC-21、22）**　沿用创建、更新的归属校验与乐观锁，服务端解析明确选择并保存绑定 ID、模型、可空的 `reasoningLevel` 到配置 JSON。保持旧请求和历史 JSON 兼容，无需批量迁移。运行按有效会话覆盖、员工选择、接入默认的优先顺序解析，保证模型与档位匹配。更新会话默认值读取和轮次快照，核对 CLI 执行及 API 请求透传，保持已有会话可配置范围。配置不改变已生成快照。
4. **交付**　先发布兼容后端再发布前端。核验目录、保存和两类执行路径，使用模拟数据，不实际调用模型。回滚时先回退前端，保留兼容读取新字段的后端，核对已有配置。更新前端说明和工作台迭代记录。

### v2.3 接口和实现记录

- `GET /api/agents/configuration-models` 可传 `agentId`（编辑）和 `forceRefresh`（主动刷新）。返回 `models[{name,reasoningLevels,defaultReasoningLevel}]`、`partial`、`currentModel`、`currentReasoningLevel` 和 `currentAvailable`。服务端沿用 CLI 的五分钟缓存，单次查询并行读取最多四份目录，等待预算 40 秒，收集成功项。API 配置的档位按小写归并，模型名保留大小写。
- 创建、更新均沿用 `{expectedVersion, configuration}`。用户选择模型或强度时传 `providerConfigId=null`、`model=模型显示名` 和 `reasoningLevel=所选档位`，无可调档位时强度为空。后端校验组合并解析实际 ID 与模型全名。编辑未修改模型设置时回传原绑定、模型和强度，兼容老客户端缺少强度字段的请求。已删除的接入仍受原有存在性校验约束，需要重选后保存。
- 员工默认推理强度可空，轮次生成时解析会话覆盖和员工默认值。未单独设置强度时沿用既有回退行为。轮次快照与 API 调用透传解析结果，历史空值仍可读取。原有运行授权复核及受控任务的通道限制保留。
