# Design：业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5） |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-server` 负责后端生成的文本、MCP 返回与响应模型；`workhub-web` 负责页面的展示格式化与下拉 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已于 2026-12-21 确认实施（确认记录见 Tasks §4）；实施中 |
| 当前事实核对环境、分支、时间 | 本地工作区；`workhub-server` `main`（08e8f51d）与 `workhub-web` `main`（00614dcc），都没有未提交改动；后端 8080 与前端 9091 都没有运行；JDK 25.0.2、Maven 3.9.14（离线可构建）、Node 22.22.0；2026-12-21 |

## 1. 现状与证据

- 当前流程、模块和代码位置：业务线主数据在 `pm_business_line`（`BusinessLineEntity`，编码 `business_line_code`、名称 `business_line_name`），`BusinessLineMapper.findAll(null)` 返回全部（含停用的），`findByCode` 按编码取一条。多数业务表只存编码。页面与后端文本需要名称时各自查。
- 当前接口、数据及配置：没有共享的格式化方法（后端与前端各只有巡检面板用的一个，见下）；页面只拿到编码的响应模型有 3 个（表 C）；没有全站的业务线字典接口，业务线列表接口 `GET /api/projects/business-lines` 需要 `project:business-line:view` 或 `manage`，通知中心等所有登录用户都会看的页面用不上它。
- 事实来源（路径、提交、环境或只读证据）：下表的行号是 2026-12-21 在两个仓库 `main` 上读代码得到的，实施时以实际代码为准；主数据来自当天经 MCP 对生产库的只读查询（14 条，全部启用，名称互不重复，`BL000012` 不在表里）；`list_mcp_targets` 的返回形态来自当天在本会话里的实测。
- 目标系统当前实现证据及本次重新核对结果：表 A、表 B、表 C 的每一行都读过源码；盘点中两处经核对后排除，见「尚未核实的假设」下面的说明。
- 尚未核实的假设：
  1. 数字员工收到「名称（编码）」的任务文本后，报告正文会跟着写「名称（编码）」。这一点取决于模型，平台不做约束，也不在验收范围内。
  2. 没有在运行的系统里核对过任何一处显示，全部是读代码得出的；页面核对在实施后的验证里做（见 Tasks T-09）。
  - 盘点后排除的两处：GitLab 集成页的「业务线覆盖」是配置里的覆盖组名（`IntegrationConfigResponse.GitlabConfig.businessLineOverrides`，取自 `configs.gitlabOverrideGroups()`），不是业务线编码；需求原始材料的元信息参与版本指纹（Proposal「明确不做」第 7 点）。两处都不改。

### 表 A：后端写给人看的文本（31 处只写编码、1 处写反、6 处只写名称）

路径省略前缀 `workhub-service/src/main/java/cn/aslight/workhub/service/`。「名称」一栏写明名称从哪里来：「查」表示经 §2 的解析组件按编码查主数据；「现成」表示所在代码里已经有名称，不用查。

| 编号 | 位置 | 现在 | 改后 | 名称 |
| --- | --- | --- | --- | --- |
| A1 | `ops/PatrolAlertRouting.java:239` `alertContent` | `业务线：BL000001  环境：PROD` | `业务线：保费分期（BL000001）  环境：PROD` | 查 |
| A2 | `ops/signal/SignalMergeService.java:548` `directNotify` | `业务线：BL000001` | `业务线：保费分期（BL000001）` | 查 |
| A3 | `ops/signal/SignalMergeService.java:564` `recover` | 同上 | 同上 | 查 |
| A4 | `ops/signal/SignalDispatchService.java:325` `backlogNotice` | `业务线 BL000001（PROD）有 N 个事件…` | `业务线 保费分期（BL000001）在 PROD 有 N 个事件…`（括号套括号，环境改成「在 …」） | 查 |
| A5 | `ops/signal/SignalBatchService.java:257` `fallback` | `业务线 BL000001（PROD）的信号核实批次…` | `业务线 保费分期（BL000001）在 PROD 的信号核实批次…` | 查 |
| A6 | `ops/signal/SignalBatchService.java:279` `giveUp` | `业务线 BL000001 的服务 X…` | `业务线 保费分期（BL000001）的服务 X…` | 查 |
| A7 | `ops/signal/SignalTurnPrompt.java:23` `title` | `信号核实 BL000001 PROD #7` | `信号核实 保费分期（BL000001） PROD #7` | 调用处查（`SignalDispatchService.java:235`） |
| A8 | `ops/signal/SignalTurnPrompt.java:37` `build` | `【信号核实任务】业务线 BL000001，环境 PROD，…` | `【信号核实任务】业务线 保费分期（BL000001），环境 PROD，…` | 调用处查（`:236`） |
| A9 | `ops/patrol/PatrolTaskService.java:119` `checklistText` | `应检清单：业务线 BL000001 在 PROD 必须…` | `应检清单：业务线 保费分期（BL000001） 在 PROD 必须…` | 查 |
| A10 | `ops/patrol/PatrolReconcileService.java:183` `reconcileText` | `- 业务线 BL000001/PROD（下属：…）` | `- 业务线 保费分期（BL000001）/PROD（下属：…）` | 查 |
| A11 | `ops/patrol/PatrolReconcileService.java:386`（经 `scope(task)`，`:475-477`） | `任务 T1（业务线 BL000001/PROD）没有正常结束。` | `任务 T1，业务线 保费分期（BL000001）/PROD，没有正常结束。`（外层括号改逗号） | 查 |
| A12 | `ops/patrol/PatrolReconcileService.java:397`（经 `scope(task)`） | `任务 T1（业务线 BL000001/PROD）报告里有 P0 发现…` | `任务 T1，业务线 保费分期（BL000001）/PROD，报告里有 P0 发现…` | 查 |
| A13 | `ops/patrol/PatrolReconcileService.java:417`（经 `scope(task)`） | `，业务线 BL000001/PROD，状态 …` | `，业务线 保费分期（BL000001）/PROD，状态 …` | 查 |
| A14 | `ops/patrol/PatrolReconcileService.java:423` `digestContent` | `- 业务线 BL000001/PROD 有 N 个事件等待核实…` | `- 业务线 保费分期（BL000001）/PROD 有 N 个事件等待核实…` | 查 |
| A15 | `agent/AgentOrgTasks.java:534` `assignmentMessage` | `业务线与环境：BL000001/PROD` | `业务线与环境：保费分期（BL000001）/PROD` | 查 |
| A16 | `agent/AgentOrganizationService.java:430-435` `scopeText`（工位指引 `:288`、`:292` 与 `describe` `:425` 都用它） | `BL000001/TEST、BL000001/PROD`；`BL000001（不在该员工当前授权范围内）` | `保费分期（BL000001）/TEST、…`；`保费分期（BL000001）（不在该员工当前授权范围内）` | 现成（注入的 `businessLines` 映射器） |
| A17 | `agent/AgentWorkspaceService.java:191-197` `scopeSummary`（工位指引变量） | `BL000001/TEST、…` | `保费分期（BL000001）/TEST、…` | 查 |
| A18 | `agent/AgentPlatformGuide.java:66-67` | `业务监测配置 12 / 配置名 / BL000001/PROD / …` | `… / 保费分期（BL000001）/PROD / …` | 现成（`config.businessLineName()`） |
| A19 | `ticket/IterationTicketAutomationService.java:369-370` `buildDevPrompt` | `业务线：BL000001（保费分期）` | `业务线：保费分期（BL000001）` | 现成（`line`） |
| A20 | `ticket/IterationTicketAutomationService.java:402` `buildAcceptancePrompt` | `业务线：BL000001 / 测试环境：…` | `业务线：保费分期（BL000001） / 测试环境：…` | 现成（同一服务已注入 `businessLines` 映射器） |
| A21 | `ticket/IterationTicketAutomationService.java:415` `buildPostReleasePrompt` | `业务线：BL000001 / 上线版本：…` | `业务线：保费分期（BL000001） / 上线版本：…` | 现成 |
| A22 | `ticket/IterationTicketAutomationService.java:193`、`:233`（提交测试的 AI 评审） | `- 业务线：保费分期` | `- 业务线：保费分期（BL000001）` | 现成（`line`） |
| A23 | `ticket/TicketRecheckPrompt.java:30` `build` | `业务线：BL000001 / 环境：…` | `业务线：保费分期（BL000001） / 环境：…` | 调用处查（`TicketRecheckService` 已注入映射器） |
| A24 | `intake/IntakeService.java:2408-2415` `buildBusinessLineHistory`（调用处 `:1563-1566`） | `业务线：旧名称 -> 新名称` | `业务线：旧名称（旧编码） -> 新名称（新编码）` | 现成（调用处有新旧两个编码） |
| A25 | `intake/CodexCliDevelopmentAnalysisGenerator.java:271`、`:279` | `- 业务线：名称` | `- 业务线：名称（编码）` | 现成 |
| A26 | `intake/CodexCliClarificationAnalysisGenerator.java:118`、`:124` | 同上 | 同上 | 现成 |
| A27 | `intake/CodexCliSqlDraftGenerator.java:176` | 同上 | 同上 | 现成 |
| A28 | `mcp/McpRuntimeService.java:1846` | `该业务线环境没有数据库目标：BL000001 prod` | `…：保费分期（BL000001） prod` | 现成（`matched.name()`） |
| A29 | `mcp/McpRuntimeService.java:1933` | `需求 88 不属于业务线 BL000006` | `需求 88 不属于业务线 消费分期（BL000004）` | 现成 |
| A30 | `mcp/TroubleshootingContextService.java:91` | `环境 X 不能读取业务线 BL000001 的代码仓库` | `…不能读取业务线 保费分期（BL000001）的代码仓库` | 现成（注入的 `reader.lines`） |
| A31 | `mcp/McpAuthorizationService.java:267` | `当前角色无权访问业务线: BL000001` | `当前角色无权访问业务线: 保费分期（BL000001）` | 现成（目录里的业务线带名称） |
| A32 | `ops/McpXxlJobDatabaseQueryClient.java:74`、`:75` | `…MCP 数据库目标：BL000001.PROD` | `…MCP 数据库目标：保费分期（BL000001）.PROD` | 现成（方法参数里有目录） |
| A33 | `mcp/McpAiRiskReviewer.java:68`（提示词变量 `businessLine`） | 编码 | `名称（编码）` | 查 |
| A34 | `workhub-mcp-server` 的 `db/DatabaseDiagnosticService.java:447` | `数据库目标 X 不属于业务线 BL000002` | `…不属于业务线 账单管理（BL000002）` | 现成（`McpResourceCatalog` 里的业务线带名称） |
| A35 | `ops/AccountingScenarioCheckExecutor.java:295`、`:301-302`（企微告警） | `> 业务线：BL000001 <监测配置名>` | `> 业务线：保费分期（BL000001） <监测配置名>`（配置名留在原位） | 现成（`config.businessLineName()`） |

A1–A14、A17、A33 里编码来自任务、事件或主数据，名称要查；A15、A23 的名称由调用处查好后传进静态方法。A16、A20、A21、A30、A31 所在服务本来就有编码到名称的来源，直接用，不新增依赖。

改了写法后会括号套括号的三处（A4、A5、A11、A12）按表里给的句子调整。去重 key、审计目标、会话来源引用（`SIGNAL:业务线:环境:班次:代次`）仍用编码，不受影响；没有任何代码解析会话标题（全仓库只有 `SignalTurnPrompt.java:23` 一处拼「信号核实 」）。

### 表 B：前端展示位置

路径相对 `workhub-web/`。

| 编号 | 类别 | 位置 | 改法 |
| --- | --- | --- | --- |
| B1 | 只显示编码，接口里没有名称 | `src/layouts/AppLayout.vue:517`（通知中心） | `businessLineLabel(item.businessLineCode, item.businessLineName) · 环境 · 时间`；类型 `NotificationItem` 加 `businessLineName` |
| B2 | 同上 | `src/views/system/McpApprovalPanel.vue:109`、`:144`；`src/views/mcp/McpApprovalDetailView.vue:99` | `名称（编码） / 环境` |
| B3 | 同上 | `src/views/system/FunctionCallView.vue:100`、`:186` | `名称（编码） / 环境` |
| B4 | 只显示编码，数据里有名称 | `src/views/payment/PaymentConfigView.vue:1462`、`:1625` | 去掉排在最前的 `row.projectGroup`（它是编码，`src/api/payment.ts:266`），改为 `businessLineLabel(row.businessLineCode, row.businessLineName)` |
| B5 | 同上 | `src/views/project/ProjectListView.vue:924`（弹窗标题）、`:955-956`（涉及系统弹窗的只读框） | 该页已加载业务线列表，按编码取名称后写「名称（编码）」 |
| B6 | 同上 | `src/views/agent/agentOrganization.ts:30-34` `relationScopeText`；`AgentOrganizationView.vue:233`、`:272`、`:295`；`CollaborationView.vue:381`、`:443`、`:464`、`:480`；`CollaborationControls.vue:175`；`CollaborationSetup.vue:118`；`OrganizationChanges.vue:67` | `名称（编码）/环境`。编码与名称的对照取数字员工选项（`GET /api/agents/options`，需 `agent:view`；协作页的路由权限就是 `agent:view`，组织关系页的路由权限是 `agent:org:view`，但它原本就在调这个接口，失败时已有提示、不影响查看关系。2026-12-21 实施时更正，原文写的是「这些路由本就要求 `agent:view`」，见 §7）。取不到或请求失败时仍是「编码/环境」。选项的值、表单提交的都是编码，不变 |
| B7 | 写法不一 | `src/views/system/McpResourceView.vue:990`、`:1055`、`:1441` | 「编码 · 名称」改「名称（编码）」 |
| B8 | 写法不一 | `src/views/intake/IterationTicketListView.vue:491`；`src/views/system/RoleManagementView.vue:444` | 半角括号改全角 |
| B9 | 写法不一 | `src/views/ops/AccountingMonitorView.vue:1083` | 改用 `businessLineLabel`，名称为空时不再出现「编码（编码）」 |
| B10 | 只写名称 | `src/views/ops/OpsMonitorView.vue:1106`（MQ 详情弹窗）；`AccountingMonitorView.vue:940`（手动运行的配置选项）；`SystemAlertView.vue:1036-1037`、`:412-413`；`IterationTicketListView.vue:412`；`src/views/intake/iterationTicket.ts:136`、`:139`（括号套括号，分隔符改「 · 」）；`IntakeListView.vue:4006`、`:4886`、`:4375`；`IntakeBoardView.vue:217-218`；`ProjectListView.vue:649`（`formatBusinessLine`）、`:741`（业务线管理表格加编码）、`:524`（删除确认）；`DashboardView.vue:220`、`:260`；`src/views/dashboard/dashboardReport.ts:179`、`:216`（进度报告的两类需求由后端补 `businessLineCode`，见表 C） | 改为 `businessLineLabel(编码, 名称)`，数据里编码与名称都有 |
| B11 | 下拉与筛选的选项只写名称 | `IntakeListView.vue:3916`；`ProjectListView.vue:629`、`:705-710`；`WecomApprovalPicker.vue:244`；后三处与 `IntakeListView.vue:4281`、`:5942` 用的是同一个 `formatProjectGroupOption`（`ProjectListView.vue:397-399`、`IntakeListView.vue:439-441`） | `formatProjectGroupOption` 输出「名称（编码） / GitLab 组」；`:3916` 的选项文字改「名称（编码）」 |
| B12 | 同上 | `OpsMonitorView.vue:743-746`、`:837-840`、`:929-932`、`:1067-1070`；`SystemAlertView.vue:867-870`、`:944-947`、`:1129-1132`；`PaymentConfigView.vue:1341`、`:238-240`（`名称 / N 个项目`）；`IterationTicketListView.vue:354`；`AccountingMonitorView.vue:857`；`AgentOrganizationView.vue:253`；`AgentConfigForm.vue:18-20`（`名称 / 环境`） | 选项文字改「名称（编码）」，原有的后半段（GitLab 组、项目数、环境）保留；选项的值不变（`AgentConfigForm` 的值仍是 `编码/环境`，`scopeKey` 不改） |

已经是目标写法、本次不动的：巡检四个面板（`OncallRosterPanel`、`NotifyPolicyPanel`、`SignalConfigPanel`、`PatrolChecklistPanel`）、`SignalIncidentPanel` 与 `PatrolReconcilePanel` 的 `lineText`、`IterationTicketDetailDrawer.vue:374`、`PatrolDashboardView.vue:181`、`structuredAgentReport.ts:168-171`；名称与编码分两行显示的 `OpsMonitorView.vue:786-787`、`:867-868`、`:965-966` 与 `AccountingMonitorView.vue:871-872`。`CollaborationSetup.vue:105` 手填业务线编码的输入框与各处占位提示不动。

### 表 C：响应模型（只加字段）

| 编号 | 模型 | 新增 | 构造处 |
| --- | --- | --- | --- |
| C1 | `model/notification/NotificationResponse` | `businessLineName` | `NotificationService.toResponse` |
| C2 | `model/mcp/McpApprovalResponse` | `businessLineName` | `McpApprovalService.toResponse`（`:450-452`） |
| C3 | `model/ops/FuncCallModels.FuncCallAuditItem` | `businessLineName` | `FunctionCallSqlService.toAuditItem`（`:157-164`） |
| C4 | `model/intake/IntakeDashboardResponse.ProgressReportDemand`、`ProgressReportReleasedDemand` | `businessLineCode` | `IntakeService.java:3437`、`:3465`；`IntakeControllerTest.java:74`、`:85` |

新字段一律加在记录的最后一位。`businessLineName` 在主数据里查不到时为 `null`，前端按「只写编码」处理。

盘点到但不改的响应模型（页面不展示业务线，或页面已另行取到名称）：`SignalIncidentResponse`、`SignalBatchResponse`、`PatrolTaskResponse`、`LineReconcile`、`SystemAlertEventResponse` 等 19 个。

## 2. 系统架构

- 总体方案和设计目标：一条规则，两个入口。规则是 §3 的「展示写法」；后端入口是一个纯函数加一个按编码查名称的组件，前端入口是一个纯函数。机器字段与展示文字分开：存储、入参、去重 key、审计永远是编码，只在拼给人看的文本和页面渲染的那一刻才变成「名称（编码）」。
- 主要流程、数据流和状态流：
  1. 后端拼文本时调 `BusinessLineNames.label(code)`：编码是 `*` 返回「全部业务线」；否则按编码查缓存里的名称，交给纯函数 `BusinessLineLabels.format(code, name)`。缓存过期时同步重查一次主数据。
  2. 后端返回页面或智能体的结构化数据时不动 `businessLineCode`，只按表 C、表 D 另加字段。
  3. 前端渲染时调 `businessLineLabel(code, name)`：名称来自接口（表 C）或该页已经加载的选项（表 B 的 B5、B6），没有名称时是编码。

展示写法（前后端两个纯函数逐条一致，各有一份单测钉住同一组用例）：

| 输入 | 输出 |
| --- | --- |
| `BL000001`、`保费分期` | `保费分期（BL000001）` |
| `BL000012`、名称为空 | `BL000012` |
| `BL000001`、名称也是 `BL000001` | `BL000001` |
| 编码不在主数据里 | 编码本身 |
| `*` | `全部业务线` |

全角括号，中间没有空格。编码与环境的组合保持各处原有的分隔符（`/` 或空格），只替换业务线那一段。

- 前端页面、交互与后端规则边界：后端负责自己生成的文本（通报、提示词、报错）和给智能体的结构化返回；页面上的格式化在前端（后端代码风格 §1），后端只负责把名称补进接口。两边都不新增接口。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `workhub-model` 新增 `project/BusinessLineLabels`（纯函数） | 「名称（编码）」的写法与 `*` 的特例 | 查名称 | 编码、名称 → 展示文字 | 无 |
| `workhub-service` 新增 `project/BusinessLineNames`（`@Component`） | 按编码查名称并缓存；`label(code)`、`nameOf(code)` | 写法 | 编码 → 名称或展示文字 | `BusinessLineMapper` |
| `PatrolAlertRouting`、`SignalMergeService`、`SignalDispatchService`、`SignalBatchService`、`SignalTurnPrompt`、`PatrolTaskService`、`PatrolReconcileService`、`AgentOrgTasks`、`AgentWorkspaceService`、`McpAiRiskReviewer`、`NotificationService`、`McpApprovalService`、`FunctionCallSqlService` | 表 A、表 C 里各自的文本与字段 | 别的模块的文本 | `BusinessLineNames` | 新增的解析组件 |
| `AgentOrganizationService`、`IterationTicketAutomationService`、`TicketRecheckService`、`McpRuntimeService`、`TroubleshootingContextService`、`McpAuthorizationService`、`McpXxlJobDatabaseQueryClient`、`AccountingScenarioCheckExecutor`、`AgentPlatformGuide`、`IntakeService`、三个 `CodexCli*Generator` | 表 A 里各自的文本，用现成的名称 | 查名称 | — | 无新增 |
| `workhub-mcp-server` 的 `McpResourceCatalog`、`McpToolRegistry`、`DatabaseDiagnosticService` | 旧协议目标清单的 `businessLineLabel(s)`；A34 的报错 | 写法的定义（模块不依赖 `workhub-model`，在目录类里照同一规则写一份，由 `workhub-service` 的一则单测核对两边一致） | 目录里的业务线 | 无新增 |
| `workhub-web` 新增 `src/constants/businessLine.ts` | `businessLineLabel`、`ALL_BUSINESS_LINES`、`ALL_BUSINESS_LINES_LABEL` | 取名称 | 编码、名称 → 展示文字 | 无 |
| `workhub-web` 的 `src/views/ops/patrol/patrolConfig.ts` | 原样再导出上面三个名字（它的单测与四个面板不用改） | — | — | `../../../constants/businessLine`（2026-12-21 实施时更正，原文少一层，见 §7） |
| `workhub-web` 的 `src/views/agent/agentOrganization.ts` | `relationScopeText`、新增的 `scopeText`：范围文字「名称（编码）/环境」 | 取选项 | 关系或范围、业务线选项 → 文字 | `../../constants/businessLine`（相对路径，单测的加载器只认相对导入；2026-12-21 实施时更正） |
| 表 B 的各页面组件 | 各自的渲染与选项文字 | 写法 | — | 上两行 |

解析组件接到服务上的方式：字段默认是一个「只返回编码」的空实现，另有一个 `@Autowired(required = false)` 的包内 setter。这样约百个手工 `new` 出服务的单测不用改构造参数，仍然断言「查不到名称时是编码」；需要断言「名称（编码）」的用例在测试里调 setter 注入一个固定对照表的实例。这与 `OncallRosterService.audit`、`PatrolConfigAudit` 现在的接法一致。主应用里 `BusinessLineNames` 是组件扫描到的 bean，一定会被注入；独立 MCP 进程里没有这个 bean 时退回编码。

- 解析组件的行为：
  - 缓存：一次 `findAll(null)` 的结果（含停用的业务线）做成「编码 → 名称」，有效期 60 秒；到期后下一次调用时重查。同一进程每分钟最多查一次，与调用次数无关。
  - 失败：查询抛异常时保留上一份对照表，记一条 WARN，5 秒后才再试；`label` 不向调用方抛异常。主数据不可用时通报、提示词照常发出，业务线是编码。
  - 重名：两条业务线同名时对照表取先查到的那条，展示文字里的编码仍然能区分。
  - 业务线改名、停用或删除后最多 60 秒生效；删除后退回编码。
  - 没有负缓存：编码不在表里时每次都只查内存，不查库。

## 3. 契约与数据模型

- API/事件提供方与消费者：页面接口的消费者是 `workhub-web`；MCP 工具的消费者是数字员工与其他智能体；通知正文的消费者是站内信与企微机器人。
- 新增、修改或废弃的契约及权威文件路径：没有新增或废弃的接口。新增字段如下，权威定义在 `workhub-model` 的各记录与 `McpRuntimeService`、`McpToolRegistry` 的返回组装处。
  - 表 C 的 5 个响应记录各加一个字段（页面接口）。
  - MCP 结构化返回只增键，见下表 D。

### 表 D：MCP 结构化返回新增的键

| 工具 | 位置 | 新增键 | 取值 |
| --- | --- | --- | --- |
| `list_mcp_targets`（现用协议） | `McpRuntimeService.databaseTargetSummary`（`:2154-2168`）、`serverTargetSummary`（`:2170` 起） | `businessLineLabel` | 主业务线的「名称（编码）」；公共资源为空串 |
| 同上 | 同上 | `businessLineLabels` | `businessLineCodes` 逐个对应的「名称（编码）」列表，顺序一致 |
| `list_mcp_targets`（旧协议） | `workhub-mcp-server` 的 `McpToolRegistry.databaseTargetSummary`（`:277-291`）、`serverTargetSummary`（`:293` 起） | 同上两键 | 同上 |
| `get_agent_organization` | `AgentOrganizationService.toolView`（`:408-420`） | `businessLineLabel` | 不限业务线时为 `null` |
| `create_issue`、`list_issues` | `AgentChatBridgeService`（`:146` 附近） | `businessLineLabel` | 工单业务线的「名称（编码）」 |

- 请求、响应、字段语义、默认值/空值、错误码和状态：既有字段的名字、类型、取值都不变。`businessLineName` 在主数据里查不到时为 `null`；`businessLineLabel` 查不到名称时是编码本身。
- 幂等、并发、重试和重复执行行为：不变。解析组件的缓存刷新是同步互斥的，并发调用只会查一次。
- 数据归属、关键约束、迁移及历史兼容：没有数据归属变化。旧前端拿到新后端的响应多出一个字段，忽略即可；新前端在旧后端上拿不到 `businessLineName`，显示编码，与改动前相同。
- 关键业务数据的来源、口径与质量边界：名称来自 `pm_business_line.business_line_name`，以后台「业务线」页维护的为准。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：无数据库变更，无迁移。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：不新增接口与权限码。补进响应的名称来自主数据，与页面已有的下拉选项是同一份数据，不涉及按业务线授权的内容。验证只用单测夹具与本机的模拟接口，不用真实账号的业务数据。
- 性能、容量和时效：解析组件每进程每分钟最多一次主数据查询（14 行）；前端没有新增请求，B6 的四个组件进入页面时多取一次数字员工选项（`AgentOrganizationView` 原本就取）。
- 失败处理、降级与补偿：主数据查询失败时退回编码并记 WARN，5 秒后重试；前端取选项失败时范围显示编码，页面照常可用。
- 日志、监控、告警与审计：不新增业务日志；日志语句里的业务线仍是编码。审计记录不变。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：先发后端，再发前端。前端先发也不会出错，只是在后端发布前新补的名称拿不到，显示与改动前相同。
- 灰度或开关：无。
- 数据备份与前后校验：不需要。
- 回滚条件、步骤与不可逆部分：出现展示或文本异常时两个仓库分别回退本次提交。没有数据库变更，没有不可逆部分；回退后已发出的通报与已建的会话标题保持当时的文字。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：`workhub-web/docs/frontend-architecture.md` 加一节「业务线展示」的约定；`docs/研发规范/mcp-server.md` 的「资源与目标模型」补一句返回里的 `businessLineLabel`；工作台迭代日志补记一条（入库内容写在 Tasks 里）。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 由 §2 的展示写法与两个纯函数承接；目标 2 由表 A、表 C、表 D 承接；目标 3 由 `BusinessLineLabels`、`BusinessLineNames`、`src/constants/businessLine.ts` 承接。
- 明确非范围是否被保持：是。机器字段、通知正文、分开的两个字段、库里的提示词、历史数据、私有查找、原始材料元信息、占位提示、两行版式、GitLab 覆盖组名都没有改动。
- 待确认问题及影响（2026-12-21 随规格一并确认，两条都按原方案实施）：
  1. 下拉与筛选的选项文字（表 B 的 B11、B12）统一成「名称（编码）」后选项会变长，例如「嘉泰租赁资产保理（BL000009） / 未配置 GitLab 组」。如果只想改展示、不想动下拉，去掉 B11、B12 即可，其余不受影响。
  2. 给数字员工的任务文本（信号核实、应检清单、对账、派发）改了业务线的写法后，模型在报告里怎么称呼业务线不由平台控制；验收只到平台交出的文本与工具返回。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v1.0](proposal.md)、[Tasks v1.0](tasks.md)；无 ADR。

## 7. 实施补记（2026-12-21，不改变已确认的范围）

以下是实施与审查过程中发现的规格笔误和需要补的位置，逐条记在这里；§1 到 §6 的其余内容按确认的 v1.0 执行。

- 规格更正两处：§2 表里 `patrolConfig.ts` 的再导出路径少一层目录；表 B 的 B6 对路由权限的描述不准确（组织关系页是 `agent:org:view`）。两处都已在原文上标注。
- 表 B 之外补的位置（扫描模板里残留的裸编码找到的，都是同一类问题）：
  1. `CollaborationControls.vue`「管理审批策略」列表，原 `line_code / env_code`。
  2. `IterationTicketDetailDrawer.vue:374`、`PatrolDashboardView.vue:181`：§1 写的是「已经是目标写法、本次不动」，但它们在名称为空时会显示成「（编码）」，改用 `businessLineLabel` 后退回编码。
  3. `SignalIncidentPanel.vue` 与 `PatrolReconcilePanel.vue` 各自实现的 `lineText` 改用共享函数，显示不变，只是去掉重复实现。
  4. 下拉里自定义插槽的文字（`ProjectListView.vue`、`IntakeListView.vue`、`PaymentConfigView.vue` 两处）：这些下拉展开后显示的是插槽里的纯名称，只改 `label` 看不到变化。
- 列宽（页面核对时发现）：`PaymentConfigView.vue` 两张绑定表的「业务」列由固定 130 改为最小 190，否则「示例保单（BL910001）」被截断；`McpApprovalPanel.vue` 的「业务线 / 环境」列由固定 150 改为最小 240，否则折成两行。
- 范围文字只有一种写法：`scopeText(code, env, lines)` 不提供分隔参数，业务线与环境之间一律是不带空格的「/」，协作工作台四处与组织关系页相同，也与后端工位指引的范围文字一致。实施中曾让协作页保留原来带空格的「 / 」，汇报时作为待定项提出；2026-12-21 需求发起人看过实施汇报后回复「确定改吧」，确认调整统一。
- 系统筛选项：`iterationTicket.ts` 由「系统（名称）」改成「系统 · 名称（编码）」，避免括号套括号。
- 「不限业务线」但有效范围有限的关系写成「不限业务线：保费分期（BL000001）/TEST、…」，不再用括号包住范围。实施中一度保留原来的「不限业务线（…）」；2026-12-21 需求发起人看过实施汇报后回复「确定改吧」，确认调整。后端工位指引对这类关系是直接写范围、没有这层括号，所以只改了前端。
- 测试基础设施：`tests/load-ts-module.mjs` 多一条正则，用来去掉转译结果里的相对再导出；没有改动任何断言。
- 后端：`BusinessLineLabels` 的单测放在 `workhub-service`（`workhub-model` 没有测试目录与测试依赖）；多加一个 `BusinessLineLabels.of(code, name)` 给编码可能缺失的旧数据用，`format` 仍按 §2。
