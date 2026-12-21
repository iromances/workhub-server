# Tasks：业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5）
- 涉及仓库与功能域：`workhub-server`（`workhub-model`、`workhub-service`、`workhub-mcp-server`）；`workhub-web`（通知中心、数字员工与协作、项目、需求、工作台、工单、系统预警、账务监测、服务监测、MCP 资源、角色管理、支付配置）
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（无接口新增或变更，只有新增字段与新增键）
- 研发分支：`workhub-server` 与 `workhub-web` 的 `fix/business-line-label-a4dda753`，2026-12-21 15:51 在两个仓库的主检出上各自自 `main`（08e8f51d、00614dcc）创建
- 任务计划状态：v1.0 已于 2026-12-21 确认并实施；2026-12-21 需求发起人看过汇报后指示「合并推送main」，已提交、合入 `main` 并推送（事实见 §7）；未部署，规格与证据入工作台文档库仍待入库
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 后端共享入口：`BusinessLineLabels`、`BusinessLineNames` 与单测 | 统一确认 | — | Design §2、AC-01 | 已实施，单测通过，待评审 |
| T-02 | 巡检与信号的文本改为「名称（编码）」（A1–A14） | T-01 | 与 T-03、T-04、T-05、T-06 可并行 | Design 表 A、AC-02、AC-03 | 已实施，单测通过，待评审 |
| T-03 | 数字员工、工单、需求的文本（A15–A27） | T-01 | 同上 | Design 表 A、AC-03、AC-04 | 已实施，单测通过，待评审 |
| T-04 | MCP 的文本与结构化返回（A28–A34、表 D） | T-01 | 同上 | Design 表 A、表 D、AC-05 | 已实施，单测通过，待评审 |
| T-05 | 账务告警文本（A35）与响应模型补字段（表 C） | T-01 | 同上 | Design 表 A、表 C、AC-06、AC-07、AC-09 | 已实施，单测通过，待评审 |
| T-06 | 前端共享格式化函数与范围文字，及单测 | 统一确认 | 与 T-01 到 T-05 可并行 | Design §2、AC-01 | 已实施，单测与类型检查通过，待评审 |
| T-07 | 前端只显示编码的页面（B1–B6） | T-06；B1–B3 另需 T-05 | 与 T-08 可并行 | Design 表 B、AC-06、AC-07、AC-08 | 已实施，类型检查与页面核对通过，待评审 |
| T-08 | 前端其余展示位置与下拉选项（B7–B12） | T-06；进度报告另需 T-05 | 与 T-07 可并行 | Design 表 B、AC-09、AC-10 | 已实施，类型检查与页面核对通过，待评审 |
| T-09 | 回归验证、页面核对、证据回填、文档与迭代日志补记 | T-01 到 T-08 | — | AC-11、AC-12 | 回归与页面核对已执行，证据已回填，待评审 |

执行顺序：T-01 →（T-02、T-03、T-04、T-05）与 T-06 →（T-07、T-08）→ T-09。改动都在各自的源码文件里，没有数据库对象或外部环境的写入。两个仓库各建一个分支，不提交到 `main`。

## 3. 任务明细

### T-01：后端共享入口

- 描述与目标：定下「名称（编码）」唯一的后端写法，并提供按编码查名称的组件。
- 输入：Design §2 的展示写法表；`BusinessLineMapper.findAll`。
- 输出：`workhub-model` 的 `cn.aslight.workhub.model.project.BusinessLineLabels`（纯函数 `format(code, name)`，常量 `ALL_BUSINESS_LINES`、`ALL_BUSINESS_LINES_NAME`）；`workhub-service` 的 `cn.aslight.workhub.service.project.BusinessLineNames`（`label(code)`、`nameOf(code)`，60 秒缓存，失败退回编码并 5 秒后重试，`none()` 空实现与供测试用的固定对照表实例）；单测 `BusinessLineLabelsTest`、`BusinessLineNamesTest`。
- 前置依赖：统一确认。
- 允许修改范围：上述两个新类与两个新测试；`PatrolScopes` 的两个常量改为引用 `BusinessLineLabels` 的常量（取值不变）。
- 明确不修改范围：其它既有代码；7 处私有的编码到名称查找。

验收条件：

- [ ] 条件 1：Design §2 展示写法表的五行输入输出逐行成立。（AC-01）
- [ ] 条件 2：缓存到期后重查；查询抛异常时 `label` 返回编码、不抛出，保留旧对照表，5 秒内不再查库。（覆盖失败情形）
- [ ] 条件 3：`none()` 对任何编码都返回编码本身，不访问映射器。

计划验证方式（已执行，结果见各任务的「状态及真实结果」）：

- `mvn -o -pl workhub-service -am test -Dtest='BusinessLineLabelsTest,BusinessLineNamesTest'`，随后 T-09 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-21）。

- 产物：`workhub-model` 新增 `project/BusinessLineLabels.java`（`format(code, name)`、常量 `ALL_BUSINESS_LINES`、`ALL_BUSINESS_LINES_NAME`）；`workhub-service` 新增 `project/BusinessLineNames.java`（`label`、`nameOf`，`none()`、`fixed(Map)`）；`PatrolScopes` 的两个常量改为引用 `BusinessLineLabels`，取值不变。
- 与规格的两处出入：
  1. 两个单测放在 `workhub-service`（`cn.aslight.workhub.service.project`），没有放在 `workhub-model`：那个模块没有测试目录，也没有测试依赖，给它加 `spring-boot-starter-test` 属于改构建配置，本次没有做。
  2. 多加了一个 `BusinessLineLabels.of(code, name)`：编码为空而名称存在时写名称。需求结构化字段与项目快照里有编码缺失的旧数据，A24–A27 用它，旧数据的输出与改动前逐字相同；`format` 仍严格按 Design §2（编码为空时原样返回）。
- 测试：`BusinessLineLabelsTest` 5 项（其中 1 项是与 MCP 目录类的一致性对照，归 T-04）、`BusinessLineNamesTest` 5 项（解析与退回、60 秒缓存与到期重查、查询失败沿用旧表并 5 秒后重试、首次就失败只写编码、`fixed` 与 `none` 不碰映射器）全部通过；`PatrolScopesTest` 3 项未改、通过。

### T-02：巡检与信号的文本

- 描述与目标：A1–A14 的业务线改成「名称（编码）」，三处括号套括号的句子按 Design 表 A 调整。
- 输入：Design 表 A 的 A1–A14；T-01 的解析组件。
- 输出：`PatrolAlertRouting`、`SignalMergeService`、`SignalDispatchService`、`SignalBatchService`、`SignalTurnPrompt`、`PatrolTaskService`、`PatrolReconcileService` 的改动；在这几个服务的既有测试类里各补用例（注入固定对照表后断言文本），既有断言「查不到名称时是编码」的用例不动。
- 前置依赖：T-01。
- 允许修改范围：上述 7 个主类与它们的测试类。
- 明确不修改范围：去重 key、审计、会话来源引用、`recoverContent` 等本来不带业务线的正文。

验收条件：

- [ ] 条件 1：注入「BL000001 → 保费分期」后，六类通报的正文含「业务线：保费分期（BL000001）」或 Design 表 A 给出的句子。（AC-02）
- [ ] 条件 2：信号核实的标题与任务正文、应检清单、对账文本、超时与积压摘要里是「保费分期（BL000001）」；任务范围是 `*` 时对账文本里仍是「全部授权范围」。（AC-03，含边界）
- [ ] 条件 3：不注入名称时，上述文本与改动前逐字相同或只差 Design 表 A 规定的句子调整。（覆盖失败情形：主数据不可用）

计划验证方式（已执行，结果见各任务的「状态及真实结果」）：

- `mvn -o -pl workhub-service -am test -Dtest='PatrolAlertRouting*Test,Signal*Test,Patrol*Test'`，随后 T-09 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-21）。

- 产物：`PatrolAlertRouting`、`SignalMergeService`、`SignalDispatchService`、`SignalBatchService`、`SignalTurnPrompt`、`PatrolTaskService`、`PatrolReconcileService`。A4、A5 的句子改成「业务线 名称（编码）在 PROD 有 N 个事件…」「…在 PROD 的信号核实批次 #N 需要人工处理…」，环境为空时不出「在」字；A11、A12 的外层括号改成逗号分隔。`SignalTurnPrompt.title`、`build` 各加一个带业务线文字的重载，原签名保留并退回编码。
- 接法：七个服务各加一个默认 `BusinessLineNames.none()` 的字段和一个 `@Autowired(required = false)` 的包内 setter；`PatrolTaskService`、`PatrolReconcileService` 的 setter 是 public，因为它们由 `ops.signal` 包的测试基座构造。`PatrolReconcileService.scope(task)` 由静态改成实例方法。
- 测试（每类新增 1 项，既有用例不改断言）：`PatrolAlertRoutingTest` 12 项、`SignalTurnPromptTest` 13 项、`SignalDispatchServiceTest` 18 项（标题、任务正文、积压通报）、`SignalBatchServiceTest` 18 项（兜底通报）、`SignalHardSignalTest` 6 项（硬信号通报与恢复）、`PatrolReconcileServiceTest` 15 项（对账文本、即时回报、超时摘要）、`PatrolTaskServiceTest` 16 项（应检清单），全部通过。去重 key、审计目标与会话来源引用的断言（如 `PATROL_ALERT:BL000012:PROD:sig-elk:run-1`、`SIGNAL_BACKLOG:BL000012:PROD:`）原样通过。

### T-03：数字员工、工单、需求的文本

- 描述与目标：A15–A27 改为「名称（编码）」，A19 由「编码（名称）」纠正过来。
- 输入：Design 表 A 的 A15–A27。
- 输出：`AgentOrgTasks`、`AgentOrganizationService`、`AgentWorkspaceService`、`AgentPlatformGuide`、`IterationTicketAutomationService`、`TicketRecheckPrompt`（及其调用处 `TicketRecheckService`）、`IntakeService`、`CodexCliDevelopmentAnalysisGenerator`、`CodexCliClarificationAnalysisGenerator`、`CodexCliSqlDraftGenerator` 的改动与补测。
- 前置依赖：T-01。
- 允许修改范围：上述主类与它们的测试类。
- 明确不修改范围：`ProjectKnowledgeBaseService`（原始材料元数据参与版本指纹）；数字员工选项、组织关系等结构化响应里的 `businessLineCode`、`businessLineName`。

验收条件：

- [ ] 条件 1：派发给下属的任务写「业务线与环境：保费分期（BL000001）/PROD」；工位指引的范围摘要与组织关系段写「保费分期（BL000001）/TEST、保费分期（BL000001）/PROD」。（AC-03、AC-04）
- [ ] 条件 2：工单的开发、验收、上线后复查、复查任务四类提示词与提交测试的 AI 评审里是「业务线：保费分期（BL000001）」，不再出现「BL000001（保费分期）」。（AC-04）
- [ ] 条件 3：需求改线记录写「旧名称（旧编码） -> 新名称（新编码）」，新旧编码相同或为空时按展示写法退回。（AC-04，含边界）

计划验证方式（已执行，结果见各任务的「状态及真实结果」）：

- `mvn -o -pl workhub-service -am test -Dtest='Agent*Test,IterationTicket*Test,Ticket*Test,Codex*Test,IntakeService*Test'`，随后 T-09 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-21）。

- 产物：`AgentOrgTasks`、`AgentOrganizationService`、`AgentWorkspaceService`、`AgentPlatformGuide`、`IterationTicketAutomationService`、`TicketRecheckPrompt`、`TicketRecheckService`、`IntakeService`、三个 `CodexCli*Generator`。A19 由「BL000001（保费分期）」纠正为「保费分期（BL000001）」。
- 与规格的出入：A16 的名称取自解析组件（带缓存），没有按表 A 的备注每次查 `businessLines` 映射器；输出的文字与规格一致。`IterationTicketAutomationService` 的三个提示词构造方法由 private 放开到包内可见，与同类的 `buildReviewVariables`、`SignalTurnPrompt.build` 做法一致，单测直接断言。
- 测试：`AgentOrgTasksTest` 新增 1 项（派发任务写「业务线与环境：测试业务线（BL000012）/PROD」，范围仍是编码与环境）；`AgentOrganizationServiceTest` 新增 1 项（工位指引的组织关系段与读工具条目），并更新读工具的键集合断言（多出 `businessLineLabel`）；`AgentWorkspaceServiceTest` 新增 1 项（范围摘要 A17 与业务监测配置行 A18）；`IterationTicketAutomationServiceTest` 新增 1 项（开发、验收、上线后复查、提测评审四处，以及查不到名称时退回编码）；`TicketRecheckServiceTest` 新增 1 项（复查任务提示词）；`IntakeServiceTest` 的改线用例让夹具带上编码，断言改为「业务线：供应链科技 -> 资产业务（BL000009）」（改前的旧数据没有编码，只写名称）；`CodexCliPromptConsistencyTest` 新增 1 项（结构化字段带编码时写「资产业务（BL000002）」，不带编码仍是名称）。全部通过。

### T-04：MCP 的文本与结构化返回

- 描述与目标：MCP 的报错与提示词变量写「名称（编码）」；目标清单与三个工具的条目按表 D 增键。
- 输入：Design 表 A 的 A28–A34、表 D。
- 输出：`McpRuntimeService`、`TroubleshootingContextService`、`McpAuthorizationService`、`McpXxlJobDatabaseQueryClient`、`McpAiRiskReviewer`、`AgentChatBridgeService`、`AgentOrganizationService.toolView` 的改动；`workhub-mcp-server` 里 `McpResourceCatalog` 新增按编码取展示文字的方法，`McpToolRegistry` 的两个目标摘要与 `DatabaseDiagnosticService` 的报错改用它；两边写法一致的单测（放在 `workhub-service`）。
- 前置依赖：T-01。
- 允许修改范围：上述主类、`McpResourceCatalog` 与它们的测试类。
- 明确不修改范围：审计 JSONL 的字段（`ServerDiagnosticService`、`DatabaseDiagnosticService` 的审计方法）；工具入参 `businessLine` 的匹配规则（编码、名称、GitLab 组名都能匹配，不改）。

验收条件：

- [ ] 条件 1：两代协议的 `list_mcp_targets` 对同一个目标给出相同的 `businessLineLabel` 与 `businessLineLabels`，顺序与 `businessLineCodes` 一致；公共资源（没有业务线）时 `businessLineLabel` 是空串、`businessLineLabels` 是空列表。（AC-05，含边界）
- [ ] 条件 2：`get_agent_organization`、`create_issue`、`list_issues` 的条目带 `businessLineLabel`；不限业务线的关系为 `null`。
- [ ] 条件 3：A28–A34 的报错文案含「名称（编码）」；`DatabaseDiagnosticServiceTest:492` 现有的断言同步更新。
- [ ] 条件 4：`McpResourceCatalog` 的写法与 `BusinessLineLabels.format` 对 Design §2 五行用例的结果逐一相同。（覆盖两边不一致的风险）

计划验证方式（已执行，结果见各任务的「状态及真实结果」）：

- `mvn -o test -Dtest='Mcp*Test,Troubleshooting*Test'`；后端起来后在浏览器里打开 MCP 页核对 `list_mcp_targets` 的返回（拿不到运行环境时如实记为未验证）。

状态及真实结果：已实施，单测通过，待评审（2026-12-21）。

- 产物：`McpRuntimeService`（A28、A29 与两处目标摘要）、`TroubleshootingContextService`（A30）、`McpAuthorizationService`（A31）、`McpXxlJobDatabaseQueryClient`（A32）、`McpAiRiskReviewer`（A33）、`AgentChatBridgeService`（建单与列表条目）、`AgentOrganizationService.toolView`（读工具条目）；`workhub-mcp-server` 的 `McpResourceCatalog` 新增 `businessLineLabel(code)`、`businessLineLabels(codes)`，`McpToolRegistry` 的两处目标摘要带上这两个键，`DatabaseDiagnosticService.requireOwnership` 由静态改成实例方法并改用目录取文字。
- 实施中处理的两点：
  1. `workhub-mcp-server` 不依赖 `workhub-model`，也没有为此加模块依赖；展示写法在 `McpResourceCatalog` 里照同一条规则写了一遍，由 `BusinessLineLabelsTest` 的一则用例对照两边对同一组输入的输出。
  2. `DatabaseDiagnosticService` 的既有单测有一批用 `null` 目录构造服务，`requireOwnership` 里对目录为空时退回编码。
- 测试：`McpRuntimeServiceTest` 75 项（新增 2 项：`list_mcp_targets` 的数据库与服务器目标带 `businessLineLabel`、公共资源为空串与空列表、绑定多条业务线的目标按 `businessLineCodes` 的顺序给出 `businessLineLabels`；另把 2 处既有的报错断言改成「物流平台（BL000006）」「汇浦（BL000007）」，夹具的目录里本来就有名称）；`McpToolRegistryTest` 6 项（新增 1 项，旧协议同样的键）；`DatabaseDiagnosticServiceTest` 17 项（新增 1 项：目录里有名称时写「账单管理（BL000002）」；既有的「不属于业务线 BL000002」断言是无名称的回退路径，未改）；`McpOpenPlatformIntegrationTest` 17 项（两处「无权访问业务线」的断言收紧为「无权访问业务线: 保费分期（BL000008）」）；新建 `McpAiRiskReviewerTest` 1 项（提示词变量 `businessLine` 是「保费分期（BL000001）」）；`AgentChatBridgeServiceTest` 7 项（建单条目多一项 `businessLineLabel` 的断言）；`TroubleshootingContextServiceTest` 12 项（新增 1 项：目录里有名称时写「测试业务线（BL1）」）。全部通过。
- 没有专门断言的一处：A32（`McpXxlJobDatabaseQueryClient` 的两句报错）只做了代码改动，它的既有用例不改断言、通过；文字来自同一个 `catalog.businessLineLabel`，由上面的对照用例覆盖。
- 未验证：没有在运行中的后端上实测 `list_mcp_targets` 的返回（本机后端没有运行），AC-05 的「本机 MCP 实测」一项以单测代替，见 T-09。

### T-05：账务告警文本与响应模型补字段

- 描述与目标：账务告警的业务线一行改成「名称（编码）」；页面只拿到编码的 3 个响应模型补名称，进度报告的两类需求补编码。
- 输入：Design 表 A 的 A35、表 C。
- 输出：`AccountingScenarioCheckExecutor`；`NotificationResponse`、`McpApprovalResponse`、`FuncCallModels.FuncCallAuditItem`、`IntakeDashboardResponse.ProgressReportDemand`、`ProgressReportReleasedDemand` 各加一个字段及对应构造处；补测。
- 前置依赖：T-01。
- 允许修改范围：上述模型、`NotificationService`、`McpApprovalService`、`FunctionCallSqlService`、`IntakeService` 的两处构造，以及因此需要补参数的既有测试。
- 明确不修改范围：既有字段的顺序、名字与取值；通知的落库与去重。

验收条件：

- [ ] 条件 1：账务告警正文是「> 业务线：保费分期（BL000001） <监测配置名>」。（AC-04）
- [ ] 条件 2：`NotificationService.list` 对主数据里有的编码给出 `businessLineName`，对不在主数据里的编码（如 `BL000012`）给出 `null`。（AC-06，含边界）
- [ ] 条件 3：MCP 审批与函数调用审计的响应同样带 `businessLineName`；进度报告的两类需求带 `businessLineCode`。（AC-07、AC-09）

计划验证方式（已执行，结果见各任务的「状态及真实结果」）：

- `mvn -o test -Dtest='Accounting*Test,Notification*Test,McpApproval*Test,FunctionCall*Test,IntakeControllerTest'`，随后 T-09 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-21）。

- 产物：`AccountingScenarioCheckExecutor`（A35：`> 业务线：名称（编码） 配置名`，配置名留在原位）；`NotificationResponse`、`McpApprovalResponse`、`FuncCallModels.FuncCallAuditItem`、`IntakeDashboardResponse.ProgressReportDemand`、`ProgressReportReleasedDemand` 各在最后加一个字段，构造处是 `NotificationService.toResponse`、`McpApprovalService.toResponse`、`FunctionCallSqlService.toAuditItem`（由静态改成实例方法）、`IntakeService` 的两处；`IntakeControllerTest` 的夹具补上两个编码参数。`NotificationService`、`McpApprovalService`、`FunctionCallSqlService` 各接上解析组件。
- 测试：新建 `NotificationServiceTest` 1 项（主数据里有的编码给名称，`BL000012` 与没有业务线的通知为空）；新建 `FunctionCallSqlServiceAuditNameTest` 2 项；`AccountingScenarioCheckExecutorTest` 7 项（新增 1 项：告警正文含「> 业务线：叉车（BL000008） 批量代扣」）；`IntakeServiceListFilterTest` 13 项（进度报告的需求都带 `businessLineCode`）；`IntakeControllerTest` 22 项未改断言、通过；`McpOpenPlatformIntegrationTest` 里审批单的 `businessLineName` 断言为「物流平台」。全部通过。

### T-06：前端共享格式化函数与范围文字

- 描述与目标：全站只用一个 `businessLineLabel`；范围文字有一个带名称对照的纯函数。
- 输入：Design §2；`patrolConfig.ts:40-43` 现有的 `businessLineLabel`。
- 输出：新文件 `src/constants/businessLine.ts`；`patrolConfig.ts` 改为从它再导出 `ALL_BUSINESS_LINES`、`ALL_BUSINESS_LINES_LABEL`、`businessLineLabel`（走相对路径，单测的加载器只认相对导入）；`agentOrganization.ts` 的 `relationScopeText` 增加业务线选项参数并新增 `scopeText`；新测试 `tests/business-line.test.mjs`；更新 `tests/agent-organization.test.mjs:51-53` 对范围文字的断言。
- 前置依赖：统一确认。
- 允许修改范围：上述文件。
- 明确不修改范围：`scopeKey`、`scopesFromKeys`（值仍是 `编码/环境`）；四个巡检面板。

验收条件：

- [ ] 条件 1：Design §2 展示写法表的五行在 `businessLineLabel` 上逐行成立。（AC-01）
- [ ] 条件 2：`relationScopeText` 在给了「BL000001 → 保费分期」时输出「保费分期（BL000001）/TEST、保费分期（BL000001）/PROD」；不给选项时输出与改动前相同。（AC-08，含取不到名称的情形）
- [ ] 条件 3：`tests/patrol-config.test.mjs`、`tests/signal-config.test.mjs`、`tests/patrol-check.test.mjs` 不改断言仍然通过。

计划验证方式（已执行，结果见「状态及真实结果」）：

- Node 22 下 `node --test tests/business-line.test.mjs tests/agent-organization.test.mjs tests/patrol-config.test.mjs tests/signal-config.test.mjs tests/patrol-check.test.mjs`，随后 T-09 的全量与类型检查。

状态及真实结果：已实施，单测与类型检查通过，待评审（2026-12-21）。

- 产物：新文件 `src/constants/businessLine.ts`（`ALL_BUSINESS_LINES`、`ALL_BUSINESS_LINES_LABEL`、`businessLineLabel(code, name)`，逻辑与原 `patrolConfig.ts` 里的实现相同，签名不变）；`patrolConfig.ts` 改为先 `import` 再 `export { … } from` 再导出这三个名字，四个巡检面板没动；`agentOrganization.ts` 新增 `LineNames` 类型与 `scopeText(code, env, lines)`，`relationScopeText(view, lines = [])` 用它拼范围；新测试 `tests/business-line.test.mjs`。
- 与规格的出入：
  1. 再导出的路径是 `../../../constants/businessLine`。Design §2 写的 `../../` 少了一层（`patrolConfig.ts` 在 `src/views/ops/patrol/` 下三层），按实际目录更正。
  2. `tests/load-ts-module.mjs` 加了一条正则，用来去掉转译结果里的相对再导出（依赖被拼进同一个模块作用域后，再导出一次会重名）。这个文件不在允许修改范围内；没有改动任何断言，改动后既有测试全部通过。
  3. 范围文字只有一种写法：`scopeText(code, env, lines)` 不提供分隔参数，业务线与环境之间一律是不带空格的「/」，与 Design §2 和后端工位指引的范围文字一致。实施中曾给 `scopeText` 加过一个可选的 `separator`，让协作工作台四处保留原来带空格的「 / 」（显示为「名称（编码） / 环境」），汇报时作为待定项提出；2026-12-21 需求发起人看过实施汇报后回复「确定改吧」，确认调整统一成不带空格的「/」，分隔参数随之去掉。
  4. `relationScopeText` 在「关系限定了一条业务线但没有任何有效范围」时也带上了名称（原输出是裸编码）；不给名称对照时输出逐字不变。
  5. `tests/agent-organization.test.mjs`、`tests/iteration-ticket.test.mjs` 改用 `loadTsModule` 加载：这两个模块现在在运行时依赖 `constants/businessLine`。
- 测试：`tests/business-line.test.mjs` 4 项（展示写法表、再导出、范围文字的回退、只有一种分隔写法）；`tests/agent-organization.test.mjs` 原有 5 条范围断言保留，新增 6 条带名称对照的断言；条件 3 的三个测试文件（`patrol-config`、`signal-config`、`patrol-check`）没有改动、通过。

### T-07：前端只显示编码的页面

- 描述与目标：B1–B6 显示「名称（编码）」。
- 输入：Design 表 B 的 B1–B6；T-05 的响应字段；T-06。
- 输出：`AppLayout.vue`、`McpApprovalPanel.vue`、`McpApprovalDetailView.vue`、`FunctionCallView.vue`、`PaymentConfigView.vue`、`ProjectListView.vue`、`AgentOrganizationView.vue`、`CollaborationView.vue`、`CollaborationControls.vue`、`CollaborationSetup.vue`、`OrganizationChanges.vue` 的改动；类型 `NotificationItem`、`McpApproval`、`FuncCallAuditItem` 加 `businessLineName`，进度报告类型加 `businessLineCode`。
- 前置依赖：T-06；B1–B3 依赖 T-05 的字段（没有字段时显示编码）。
- 允许修改范围：上述组件与 `src/types/` 里对应的类型。
- 明确不修改范围：表单提交的值、下拉的值、路由参数 `businessLineCode`。

验收条件：

- [ ] 条件 1：通知中心每条显示「名称（编码） · 环境 · 时间」，没有业务线时仍是「-」。（AC-06，含空值）
- [ ] 条件 2：MCP 二次授权、函数调用审计、支付绑定表显示「名称（编码）」及其后的环境或项目。（AC-07）
- [ ] 条件 3：数字员工组织关系与协作的范围显示「名称（编码）/环境」；选项请求失败时显示「编码/环境」，页面其余部分照常；保存后提交的业务线仍是编码。（AC-08，含失败情形）

计划验证方式（已执行，结果见「状态及真实结果」）：

- 类型检查；用内置浏览器对着本机的前端开发服务与模拟接口核对通知中心、MCP 二次授权、组织关系三处的渲染（见 T-09）。

状态及真实结果：已实施，类型检查与页面核对通过，待评审（2026-12-21）。

- 产物：B1 `AppLayout.vue` 的通知中心；B2 `McpApprovalPanel.vue`（挂在 MCP 资源页的「二次授权审批」页签里）与 `McpApprovalDetailView.vue`（`/mcp/approvals/:approvalNo`）；B3 `FunctionCallView.vue` 的列表与详情；B4 `PaymentConfigView.vue` 的两张绑定表——原表达式先取 `row.projectGroup`（前端归一化后它就是编码），所以改前显示的是编码，现在显示「名称（编码）」；B5 `ProjectListView.vue` 新增 `businessLineText(code)`，用于业务线系统清单弹窗的标题与涉及系统表单的只读框，`formatBusinessLine` 改用 `businessLineLabel`；B6 `AgentOrganizationView.vue` 三处，`CollaborationView.vue` 四处，`CollaborationControls.vue`、`CollaborationSetup.vue`、`OrganizationChanges.vue` 各一处。类型上 `NotificationItem`、`McpApprovalItem`、`FuncCallAuditItem` 加可选的 `businessLineName`，`ProjectProgressReportDemandBase` 加可选的 `businessLineCode`（两个记录类型共用这个基类，一处覆盖两个）。
- B6 的取数方式：`CollaborationView` 进入时调一次 `fetchAgentOptions`，用 `provide('agentLineScopes')` 交给三个子组件 `inject`，请求失败时静默、范围显示编码；`AgentOrganizationView` 直接用页面已加载的 `options.scopes`。Design 说「这些路由本就要求 `agent:view`」不准确：组织关系页的路由权限是 `agent:org:view`，协作页才是 `agent:view`。组织关系页原本就在调 `fetchAgentOptions`，失败时已有提示、不影响查看关系，行为没有变化。
- 列宽（T-09 页面核对时发现）：`PaymentConfigView.vue` 两张绑定表的「业务」列由固定 130 改为最小 190，`McpApprovalPanel.vue` 的「业务线 / 环境」列由固定 150 改为最小 240。
- 条件 3 里「选项请求失败时显示编码」只由单测覆盖（名称对照为空时的输出），页面上没有模拟请求失败；「保存后提交的业务线仍是编码」由代码核对确认：diff 里带 `:value=` 的改动行，值的部分都没有变，表单字段与提交函数没有改动。
- 页面核对：通知抽屉、审批页签与弹窗、审批独立页、执行记录、支付绑定表、组织关系页、协作页的团队与事项，显示都符合规格，详见 T-09。

### T-08：前端其余展示位置与下拉选项

- 描述与目标：B7–B12 统一成「名称（编码）」，选项的值不变。
- 输入：Design 表 B 的 B7–B12。
- 输出：表 B 列出的各页面组件、`dashboardReport.ts`、`iterationTicket.ts` 的改动；受影响的既有单测断言同步更新。
- 前置依赖：T-06；进度报告依赖 T-05。
- 允许修改范围：Design 表 B 列出的文件。
- 明确不修改范围：两行显示的版式；巡检面板；`formatPendingBindingBusiness` 以外各页自己取名称的方式。

验收条件：

- [ ] 条件 1：MCP 资源页、迭代工单创建弹窗、角色管理、账务配置详情显示「名称（编码）」，不再有「编码 · 名称」「名称 (编码)」「编码（编码）」。（AC-09）
- [ ] 条件 2：项目列表、需求列表与看板、工作台统计与时间线、工单列表、系统预警、服务监测的 MQ 详情显示「名称（编码）」；名称为空的行只显示编码。（AC-09，含边界）
- [ ] 条件 3：进度报告图片里的「业务线：」后面是「名称（编码）」；拿不到编码时（旧后端）仍是名称。（AC-09）
- [ ] 条件 4：B11、B12 的选项文字是「名称（编码）」加原有的后半段，选项的值与改动前相同；「全部业务线」「全部环境」不变。（AC-10）

计划验证方式（已执行，结果见「状态及真实结果」）：

- 类型检查与单测；用内置浏览器核对项目列表、工作台、工单列表、服务监测筛选、MCP 资源页的渲染（见 T-09）。

状态及真实结果：已实施，类型检查与页面核对通过，待评审（2026-12-21）。

- 产物：B7 `McpResourceView.vue` 三处「编码 · 名称」改成「名称（编码）」（共享函数以别名 `lineLabel` 导入，本文件已有一个同名的本地函数）；B8 `IterationTicketListView.vue` 创建弹窗与 `RoleManagementView.vue` 策略表单的半角括号改全角；B9 `AccountingMonitorView.vue` 的详情（名称为空不再出现「编码（编码）」）与手动核对的配置下拉；B10 `OpsMonitorView.vue` 的 MQ 详情、`SystemAlertView.vue` 的关注业务线表与删除确认、`IterationTicketListView.vue` 的列表行、`IntakeListView.vue` 三处（新增 `formatIntakeBusinessLine`、`formatStageProjectGroup`）、`IntakeBoardView.vue` 的卡片、`ProjectListView.vue` 的业务线表格与删除确认、`DashboardView.vue` 的统计表与时间线、`dashboardReport.ts` 的报告图片；B11 两份 `formatProjectGroupOption` 与需求列表的业务线筛选；B12 服务监测、系统预警、支付配置、迭代工单、账务监测、组织关系、员工配置表单的选项文字。
- 审查时补上的五处（表 B 没有列，是扫描模板里残留的裸编码找到的）：`CollaborationControls.vue`「管理审批策略」列表（原 `line_code / env_code`）、`IterationTicketDetailDrawer.vue` 的「业务线/环境」（原写法在名称为空时显示成「（编码）」）、`PatrolDashboardView.vue` 的业务线下拉（同样的问题）、`SignalIncidentPanel.vue` 与 `PatrolReconcilePanel.vue` 各自实现的 `lineText` 改用共享函数（显示不变，只是去掉重复实现）。
- 与规格的出入：
  1. `iterationTicket.ts` 的系统筛选项由「系统（名称）」改成「系统 · 名称（编码）」：照原样会变成「系统（保费分期（BL000001））」括号套括号。`tests/iteration-ticket.test.mjs` 的两条断言随之更新，另新增 1 项「名称为空只显示编码」。
  2. 下拉里自定义插槽的文字一并改了（`ProjectListView.vue`、`IntakeListView.vue`、`PaymentConfigView.vue` 两处）：这些下拉展开后显示的是插槽里的纯名称，只改 `label` 看不到变化。
  3. 需求、工作台的 `businessLineCode` 可能为空，而 `businessLineLabel` 的第一个参数是 `string`，所以 `DashboardView`、`IntakeListView` 各加了一个「有编码用 `businessLineLabel`，没有仍是名称」的本地函数；`IntakeBoardView` 的显示条件同时放宽为「有名称或有编码」。
  4. `WecomApprovalPicker.vue:244` 没有改动：它的选项文字来自 `IntakeListView` 传入的 `groups`，随 `formatProjectGroupOption` 变化。
  5. 「不限业务线」但有效范围有限的关系写成「不限业务线：保费分期（BL000001）/TEST、…」，不再用括号包住范围（范围里已经有一层括号）。实施中一度保留原来的「不限业务线（…）」并在汇报时作为待定项提出；2026-12-21 需求发起人看过实施汇报后回复「确定改吧」，确认调整。核对后确认后端工位指引对这类关系是直接写范围、没有这层括号，所以只改了前端 `relationScopeText`，`tests/agent-organization.test.mjs` 的两条断言随之更新，并加了一条「括号只来自业务线本身」的断言。
- 页面核对：项目列表、业务线清单、需求看板、工作台、工单列表与抽屉、系统预警的表与下拉、服务监测 MQ 详情、账务详情、MCP 资源表、支付绑定表、需求清单与工单驾驶舱的下拉，显示都符合规格，详见 T-09。
- 没有在页面上核对的位置（模拟数据里没有对应记录，或要点开额外的弹窗）：角色管理的策略表单下拉、项目列表的三个弹窗、需求列表的详情与阶段弹窗、工单创建弹窗、员工配置表单的范围选项、协作设置的授权范围单选、治理变更的授权行、导出的进度报告图片（画在 canvas 上）。这些位置的表达式与已核对的位置相同，由类型检查覆盖。

### T-09：回归验证、页面核对、证据回填、文档与迭代日志补记

- 描述与目标：核对全部验收条件，把证据写回本文件，补文档与迭代日志补记。
- 输入：T-01 到 T-08 的改动；Proposal §3。
- 输出：本文件的证据与 §6 的迭代日志补记；`workhub-web/docs/frontend-architecture.md` 新增一节；`docs/研发规范/mcp-server.md`「资源与目标模型」补一句。
- 前置依赖：T-01 到 T-08。
- 允许修改范围：本文件与上述两份文档。
- 明确不修改范围：业务代码（验证中发现问题另记）。

验收条件：

- [ ] 条件 1：AC-01 到 AC-12 逐条有验证结果，或写明未验证的原因。
- [ ] 条件 2：后端全量 `mvn -o test` 没有失败、错误，数量不少于基线（2267 项，69 项跳过）；前端 `vue-tsc`、`tsc` 没有错误，`node --test tests/*.test.mjs` 没有失败，数量不少于基线（199 项）。（AC-12）

计划验证方式（已执行，结果见「状态及真实结果」）：

- 基线（2026-12-21，改动前）：后端 `mvn -o test` 在 `main` 08e8f51d 上 BUILD SUCCESS，`workhub-mcp-server` 113、`workhub-service` 1939（跳过 19）、`workhub-controller` 113、`workhub-bootstrap` 102（跳过 50），合计 2267 项、0 失败、0 错误、69 项跳过，用时 114 秒；前端在 `main` 00614dcc 上 `vue-tsc` 与 `tsc` 退出码 0，Node 22.22.0 下 `node --test tests/*.test.mjs` 199 项全过。改动后在分支上跑同样的命令对比。
- 页面核对：本机后端与前端开发服务当前都没有运行。前端开发服务可以起在本机 9091（不动用户占用的 9099），接口用只监听回环地址的临时模拟服务（虚构的编码、名称与记录），在内置浏览器里登录后逐页看渲染；模拟数据里放一条不在主数据里的编码，核对退回编码。后端生成的文本（通报、提示词）不启动真实后端，靠单测断言；MCP 返回在拿不到运行环境时记为未验证。测完关闭开发服务与模拟服务，清掉临时文件与浏览器里的模拟登录资料。
- 代码核对 AC-11：`git diff` 里去重 key、审计字段、目录名、日志语句没有改动（搜索 diff 中含 `dedupe`、`audit`、`log.`、`DirSegment` 的行）。

状态及真实结果：回归与页面核对已执行，证据已回填，两份文档已更新；当时未提交、未合入、未部署（2026-12-21）。之后按需求发起人的指示提交、合入并推送，见 §7。

**回归数字**

- 后端（分支上的最终代码，2026-12-21 16:36–16:38）：`mvn -o -q test` 退出码 0，用时 110 秒。`workhub-mcp-server` 115、`workhub-service` 1970（跳过 19）、`workhub-controller` 113、`workhub-bootstrap` 102（跳过 50），合计 2300 项、0 失败、0 错误、69 项跳过。数字取自这次运行写出的 surefire 报告；目录里另有 2 个早前运行留下的报告类共 5 项，不计入。基线 2267 → 2300，多 33 项，全部是新增用例。
- 前端（页面核对中补改之后又跑了一遍）：`vue-tsc --noEmit -p tsconfig.app.json` 与 `tsc --noEmit -p tsconfig.node.json` 退出码都是 0；Node 22.22.0 下 `node --test tests/*.test.mjs` 204 项全过。基线 199 → 204，多 5 项。17:41 按需求发起人的确认调整两处写法后再跑：类型检查退出码 0，单测 206 项全过——本需求的仍是 204 项（替换了 1 项、数量不变），多出的 2 项来自同一工作区里另一条需求的并行改动（见 §5）。
- 没有执行 `npm run build`：它会重写 `dist/`。`workhub-web` 的 AGENTS.md 要求较大改动交付前跑一次，留给需求发起人在提交前执行。

**页面核对**

- 做法：前端开发服务起在 `127.0.0.1:9091`，用环境变量 `VITE_PROXY_TARGET` 把 `/api` 指到只监听回环地址的临时模拟接口（`127.0.0.1:19090`，脚本放在仓库外的临时目录）；没有改任何配置文件，没有安装任何依赖。模拟数据是虚构的：业务线 `BL910001 示例保单`、`BL910002 示例账单`、`BL910003 示例清结算`，另有一个不在主数据里的历史编码 `BL000012`。登录态是模拟接口签发的假 token。在内置浏览器里通过路由做页内跳转；这套布局下内置浏览器的真实点击总是超时，页签、弹窗和下拉是按页面脚本触发点击的。核对后两个服务已停止，临时目录与文件已删除，核对页面已关闭；9099 上需求发起人自己的进程没有动。
- 已核对、显示符合规格、没有运行时报错的位置：

| 位置 | 页面上看到的 |
| --- | --- |
| 工作台统计表与时间线 | 示例保单（BL910001）；BL000012 |
| 站内信抽屉 | 示例保单（BL910001） · PROD · 时间；BL000012 · TEST · 时间；没有业务线的是「-」 |
| 项目列表、业务线清单 | 示例保单（BL910001）；BL000012；清单三行都是「名称（编码）」 |
| 迭代工单列表、详情抽屉 | 示例保单（BL910001） / 示例系统 / PROD；BL000012 / 旧系统 / PROD |
| 需求看板卡片 | 示例保单（BL910001）；BL000012 |
| Function Call 执行记录 | 示例清结算（BL910003） / PROD；BL000012 / PROD |
| 系统预警「关注业务线」表、业务线筛选下拉 | 示例保单（BL910001） PROD …；BL000012 PROD …；下拉三项「名称（编码）」 |
| 服务监测 MQ 详情 | 业务线 示例账单（BL910002） |
| 账务监测配置详情（两条） | 业务线 示例保单（BL910001）；业务线 BL000012（改前是「BL000012（BL000012）」） |
| 组织关系页 | 范围 示例保单（BL910001）/PROD、示例保单（BL910001）/TEST；范围 BL000012；任务表相同（不限业务线的关系当时是「不限业务线（…）」，之后按需求发起人的确认改成「不限业务线：…」，由单测断言） |
| 协作工作台的团队、事项、治理页审批策略 | 示例保单（BL910001） / PROD；BL000012 / PROD（核对时协作页还带着空格；之后按需求发起人的确认统一成「示例保单（BL910001）/PROD」，这一步没有再上页面看，由单测断言） |
| MCP 资源表、二次授权审批页签与弹窗、审批独立页（两张） | 示例账单（BL910002） / PROD；BL000012 / PROD |
| 支付商户详情的项目用途绑定表 | 示例保单（BL910001）；BL000012 |
| 需求清单筛选下拉、工单驾驶舱下拉 | 三项「名称（编码）」 |

- 页面核对中发现并已处理：支付绑定表「业务」列固定 130px，「示例保单（BL910001）」被截成「示例保单（BL9101…」，改为最小 190；审批页签「业务线 / 环境」列在 220px 时折成两行，改为最小 240。两处改后重新截图确认完整显示。
- 页面核对里出现过的报错都来自模拟数据不完整（支付页在补数据前、工单驾驶舱的总览接口只返回了空对象），不是本需求的改动引起的；补齐数据后这些页面不再报错。

**验收条件逐条**（勾选留给评审人）

| 验收 | 结果 | 证据 |
| --- | --- | --- |
| AC-01 | 通过 | 后端 `BusinessLineLabelsTest`、前端 `business-line.test.mjs`；两边对同一组输入结果相同 |
| AC-02 | 通过（单测） | `PatrolAlertRoutingTest`、`SignalBatchServiceTest`、`SignalHardSignalTest` 等新增用例；没有启动真实后端看通报 |
| AC-03 | 通过（单测） | `SignalTurnPromptTest`、`SignalDispatchServiceTest`、`PatrolTaskServiceTest`、`PatrolReconcileServiceTest`、`AgentOrgTasksTest` |
| AC-04 | 通过（单测） | `AgentWorkspaceServiceTest`、`AgentOrganizationServiceTest`、`IterationTicketAutomationServiceTest`、`TicketRecheckServiceTest`、`AccountingScenarioCheckExecutorTest` |
| AC-05 | 单测通过；本机 MCP 实测未做 | `McpRuntimeServiceTest`、`McpToolRegistryTest`、`McpOpenPlatformIntegrationTest` 等。本机后端没有运行，当前连着的 MCP 服务跑的仍是未包含本次改动的版本，实测要等部署后 |
| AC-06 | 通过 | `NotificationServiceTest`；站内信抽屉的页面核对 |
| AC-07 | 通过 | `FunctionCallSqlServiceAuditNameTest`、`McpOpenPlatformIntegrationTest`；审批页签、审批独立页、执行记录的页面核对 |
| AC-08 | 通过；请求失败的降级只有单测 | `agent-organization.test.mjs`；组织关系页与协作页的页面核对 |
| AC-09 | 通过；报告图片未在页面上看 | 类型检查；项目、需求看板、工作台、工单、系统预警、服务监测、账务、MCP 资源、支付配置的页面核对；进度报告画在 canvas 上，没有导出核对，`businessLineCode` 由 `IntakeServiceListFilterTest` 覆盖 |
| AC-10 | 通过 | 系统预警、需求清单、工单驾驶舱的下拉在页面上核对；其余下拉用同一个表达式，由类型检查覆盖；值没有变（代码核对） |
| AC-11 | 通过 | 后端全量回归；最终代码上 `git diff -- workhub-*/src/main` 里涉及 audit、日志、去重、目录名的改动行只有 `toAuditItem` 由静态改实例方法的两行（审计记录的落盘没有碰），新增的日志只有 `BusinessLineNames` 刷新失败时的一条 WARN；结构化返回只有新增的键 |
| AC-12 | 通过 | 上面的回归数字 |

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 由 T-01、T-06 实施与验证；AC-02、AC-03 由 T-02、T-03；AC-04 由 T-03、T-05；AC-05 由 T-04；AC-06、AC-07 由 T-05、T-07；AC-08 由 T-06、T-07；AC-09、AC-10 由 T-08；AC-11、AC-12 由 T-09。
- Design 接口/数据/非功能约束是否均有承接：表 C、表 D 由 T-04、T-05；解析组件的缓存与降级由 T-01；前端取选项失败的降级由 T-07；发布顺序与文档更新在 T-09 与 §6。
- 未覆盖项及原因：见 T-04（A32 没有专门的名称断言）与 T-09。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-09 产出；入库内容见 §6。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.0](proposal.md)、[Design v1.0](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-21 需求发起人在会话里确认规格 v1.0，选择「确认，按此实施」，范围为 Proposal 与 Design 的全部内容（含下拉选项的统一，Design §6 的两个待确认问题按原方案实施）。

## 5. 并行改动与操作记录

- 2026-12-21 15:46（本需求起草规格期间），`workhub-web` 工作区里的 `src/views/auth/LoginView.vue` 出现一处未提交的改动（登录框自动填充的留白与圆角样式，7 行新增、1 行删除），不是本需求的内容，也不是实施方做的；实施方 15:38 取前端基线时它还不存在。15:51 在主检出上建分支后它随工作区留在 `fix/business-line-label-a4dda753` 上。实施方没有改动、暂存、回退或提交它；本需求的差异统计与提交都把它排除在外，处置由需求发起人决定。
- 2026-12-21 15:51 在 `workhub-server` 与 `workhub-web` 的主检出上各自执行 `git switch -c fix/business-line-label-a4dda753`（自 `main`，同一提交，不带 `-f` 等参数），没有提交、推送。
- 2026-12-21 15:53–15:54，上面那处 `LoginView.vue` 的改动由它的作者提交为 `e82b687`（分支 `fix/login-input-autofill-border`，`main` 上也已经有了），`workhub-web` 工作区里的这个文件随之恢复为未修改状态。实施方全程没有改动、暂存、回退或提交它。`main` 因此比本分支多一个提交，合入时会一并带上，与本需求的改动没有文件重叠。
- 2026-12-21 16:55–17:25 页面核对：启动过前端开发服务（`127.0.0.1:9091`）与一个临时的模拟接口（`127.0.0.1:19090`，仓库外），结束都已停止，临时文件已删除；没有提交、推送。
- 2026-12-21 16:38–17:19，`workhub-server` 工作区里 `docs/研发规范/SDD/归档/REQ-8537152e-f758-4e65-bdd9-d625715f4bd1-数字员工巡检团队问题发现与通报闭环/` 下的 `design.md`、`proposal.md`、`tasks.md` 出现未提交的改动（3 个文件，173 行新增、5 行删除），属于另一条需求，不是本需求的内容，也不是实施方做的；实施方没有改动、暂存、回退或提交它们。它们随工作区留在 `fix/business-line-label-a4dda753` 上，本需求的提交要把它排除在外，处置由需求发起人决定。
- 2026-12-21 17:21–17:22，`workhub-server` 工作区里又出现一批未提交的改动，同样不是本需求的内容、不是实施方做的：`TicketDashboardController.java`、`TicketDashboardControllerTest.java`、`IterationTicketMapper.java`、`TicketDashboardOverview.java`、`TicketDashboardService.java`、`TicketDashboardServiceTest.java`（修改），`V20261221_120000__patrol_center_menu.sql`、`PatrolCenterMenuMigrationTest.java`（新增）。它们出现在 16:38 最终回归之后，所以 §3 T-09 的后端回归数字不包含这批改动；本需求的文件没有被动过。实施方没有改动、暂存、回退或提交它们；提交本需求时同样要排除。
- 2026-12-21 17:26–17:30，`workhub-web` 工作区里也出现同一批并行改动（问题驾驶舱改名「巡检中心」）：`src/router/index.ts`、`tests/agent-patrol-pages.test.mjs`、`tests/menu-tree.test.mjs`、`docs/implementation-roadmap.md`、`src/views/intake/patrolDashboard.ts`，以及 `PatrolDashboardView.vue`、`IterationTicketListView.vue` 里的改动。后两个文件本需求也改过（下拉选项文字与列表行的业务线写法），核对后本需求的改动仍在。实施方没有改动、暂存、回退或提交这批内容；提交本需求时，这两个共享文件需要按改动块分开提交。
- 2026-12-21 需求发起人看过实施汇报后回复「确定改吧」，确认调整两处写法：范围文字统一成不带空格的「/」（去掉 `scopeText` 的分隔参数，协作工作台四个组件与组织关系页相同），「不限业务线」的关系改成「不限业务线：范围」。只涉及前端 5 个源文件与 2 个测试文件，后端没有要改的地方。

## 6. 现状与迭代日志补记（待入库）

入库内容（状态由需求发起人确定，这里不写「已完成」）：

- 2026-12-21｜REQ-a4dda753 业务线展示统一为名称（编码）｜工作台（BL000000）｜分支 `fix/business-line-label-a4dda753`（`workhub-server`、`workhub-web` 各一个），已提交、合入 `main` 并推送（见 Tasks §7），未部署。
- 来历：需求发起人提出「系统里或者报告、巡检等地方涉及业务线的地方不要只用编码，看不懂，改用业务线名称（业务线编码）」。规格 v1.0 在会话里确认后实施。
- 内容：给人看的业务线一律写「名称（编码）」，查不到名称时只写编码，`*` 仍是「全部业务线」。后端 `workhub-server` 新增 `BusinessLineLabels`（纯函数）与 `BusinessLineNames`（60 秒缓存、失败退回编码），35 处文本（巡检与信号通报、数字员工提示词与指引、工单提示词、需求改线记录与结构化字段、账务告警）与 MCP 的报错改用它；`list_mcp_targets` 的数据库与服务器目标新增 `businessLineLabel`、`businessLineLabels`，`get_agent_organization`、`create_issue`、`list_issues` 的条目新增 `businessLineLabel`；通知、MCP 审批、函数调用审计的响应新增 `businessLineName`，进度报告的两类需求新增 `businessLineCode`。前端 `workhub-web` 新增 `src/constants/businessLine.ts` 作为唯一写法（原 `patrolConfig.ts` 的 `businessLineLabel` 移到这里并再导出），表 B 的 B1–B12 全部统一，另有审查时补的 5 处；下拉与单选的选项文字 19 处改成「名称（编码）」，值不变；范围文字全站只有「名称（编码）/环境」一种写法，「不限业务线」的关系写「不限业务线：范围」（这两处是需求发起人看过汇报后确认的）；支付绑定表「业务」列与 MCP 审批表「业务线 / 环境」列放宽。
- 没有变的：去重 key、审计记录、归档目录名、日志语句、表单项与下拉的值、工具入参的匹配规则；GitLab 集成里的「业务线覆盖」分组名；`ProjectKnowledgeBaseService` 的原始材料元数据（它参与版本指纹）。
- 验证：后端 `mvn -o test` 2300 项通过（基线 2267）；前端类型检查通过、单测 204 项（基线 199）；在内置浏览器里对着临时模拟接口核对了 20 余处显示（含一个查不到名称的编码），列宽问题在核对中发现并已处理。
- 待办：规格、证据与迭代日志入工作台文档库；部署后实测 `list_mcp_targets`（后端先发、前端后发：前端对缺失的新字段有回退，反过来拿不到名称）。

## 7. 提交与合入 main（2026-12-21）

2026-12-21 17:50 前后，需求发起人看完实施与两处调整的汇报后指示「合并推送main」。此时两个仓库里另一条需求（REQ-8537152e v1.16「巡检中心」）的并行改动已经由它的会话提交并合入 `main`，本分支被一并快进到 `main`，工作区只剩本需求的改动；§5 记的两批并行改动因此不需要再拆分提交，提交里也没有它们。

**合入前的重新验证。** `main` 在 16:38 的回归之后前进过，所以在「`main` 最新加本需求」的代码上重新跑了一遍：

- 后端：`mvn -o test` BUILD SUCCESS，用时 112 秒；`workhub-mcp-server` 115、`workhub-service` 1972（跳过 19）、`workhub-controller` 113、`workhub-bootstrap` 103（跳过 50），合计 2303 项、0 失败、0 错误、69 项跳过。比 16:38 多出的 3 项来自 v1.16。
- 前端：`vue-tsc` 与 `tsc` 退出码都是 0；`node --test tests/*.test.mjs` 206 项全过（本需求 204 项，另 2 项来自 v1.16）；生产构建通过（`vue-tsc`、`tsc` 与 `vite build`，即 `npm run build` 的三步），产物写到临时目录后已删除，没有重写现有的 `dist/`。

**提交。** 功能分支 `fix/business-line-label-a4dda753`（两个仓库各一个，基线都是当时的 `main`：`workhub-server` f251d256、`workhub-web` e939068）：

- `workhub-web`：`242ebab`（代码与测试，38 个文件）、`a2aa5f9`（`docs/frontend-architecture.md`）。
- `workhub-server`：`63256e8b`（代码、测试与 `docs/研发规范/mcp-server.md`，67 个文件）、`075a7818`（本目录三份规格的归档与 `README.md` 登记）。

**合入与推送。**

- `workhub-web`：`main` 在分支建立后前进过（登录页修正与 v1.16），分支已经包含这些提交，合并后的文件树与分支相同（都是 `a2aa5f9` 的内容），所以没有另跑回归。在主检出用 `--no-ff` 合入 `main`，合并提交 `07f7d17`，合并信息「merge: 合入 业务线展示统一为名称（编码）（REQ-a4dda753）」。2026-12-21 17:58 推送 `e939068..07f7d17`，推送后本地 `main` 与 `origin/main` 一致。
- `workhub-server`：`main` 在分支建立后前进过（v1.16 的代码与归档），分支已经包含这些提交；合并后的文件树与分支相同（都是 `075a7818` 的内容），合入前的回归就跑在这份代码上，所以没有另跑。在主检出用 `--no-ff` 合入 `main`，合并提交 `6405c016`，合并信息「merge: 合入 业务线展示统一为名称（编码）：文本、MCP 返回、响应补字段与规格归档（REQ-a4dda753）」。2026-12-21 18:02 推送 `f251d256..6405c016`（71 个文件），推送后本地 `main` 与 `origin/main` 一致。
- 这段补记本身所在的提交随后的合入与推送（`workhub-server` 的 `main`）不再另记。
- 功能分支没有推送到远端，与这两个仓库以往的做法一致（远端只有 `main`）。

**归档。** 按本仓库归档指引的规则（需求合入 `main` 时复制到这里），把本目录的三份规格复制到 `workhub-server` 的 `docs/研发规范/SDD/归档/REQ-a4dda753-9395-42da-803b-511bae9f7fc5-业务线展示统一为名称（编码）/`，并在该目录的 `README.md` 登记，作为 `workhub-server` 的 `main` 上的一个提交 `075a7818`（提交说明以「docs(sdd): 归档」开头）。页面核对的两张截图只留在会话产物里，不进 Git。

**没有做的。**

- 规格、证据与迭代日志入工作台文档库（数据库）：本会话的 WorkHub MCP 只有只读工具，没有写入入口；入库内容见 §6。
- 工作台现状文档：默认缓存没有生成，MCP 里也没有读取文档的工具，没有核对。本次改动是展示写法与新增字段，受影响的两处文档（`workhub-web/docs/frontend-architecture.md`、`docs/研发规范/mcp-server.md`）已更新；现状文档里如果有业务线展示的描述，入库时需要顺带核对。
- 部署：没有部署。部署后要实测 `list_mcp_targets` 的新键（AC-05）。
- 验收条件的勾选：留给需求发起人，逐条结果见 §3 T-09。
