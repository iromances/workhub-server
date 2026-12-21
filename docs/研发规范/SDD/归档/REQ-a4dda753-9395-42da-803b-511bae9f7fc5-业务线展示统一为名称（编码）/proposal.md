# Proposal：业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5）

> SDD 流程的 Proposal 模板，作为 Design 的需求边界；可与 Design、Tasks 连续起草，随完整规格在实施前统一确认。AI 不得自行填写“已批准”。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 业务线展示统一为名称（编码）（REQ-a4dda753-9395-42da-803b-511bae9f7fc5） |
| 涉及仓库与功能域 | `workhub-server`：`workhub-model`（业务线展示写法的纯函数）、`workhub-service`（编码到名称的解析；巡检与信号、数字员工、工单、需求的文本；MCP 的文本与结构化返回；5 个响应模型补字段）、`workhub-mcp-server`（旧协议的目标清单与一处报错）。`workhub-web`：共享的格式化函数；通知中心、MCP 二次授权、函数调用审计、数字员工与协作、项目、需求、工作台、工单、系统预警、账务监测、MCP 资源、角色管理、支付配置页面的业务线展示与下拉 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 版本 | v1.0 |
| 状态 | v1.0；2026-12-21 需求发起人在会话中确认实施（选择「确认，按此实施」，全量范围，含下拉选项），看完汇报后指示「合并推送main」；前后端已提交、合入 `main` 并推送（提交与推送事实见 Tasks §7）；未部署，规格与证据未入工作台文档库 |
| 目标系统 | WorkHub 后端、WorkHub 前端；MCP 工具返回给数字员工与其他智能体的内容 |
| 原始需求来源及版本 | 2026-12-21 需求发起人在会话中提出：「系统里或者报告，巡检等地方涉及到业务线的地方不要只用业务线编码，看不懂，改用业务线名称（业务线编码）的方式。优化下」，v1 |
| 研发分支 | `workhub-server` 与 `workhub-web` 的 `fix/business-line-label-a4dda753`，2026-12-21 15:51 在两个仓库的主检出上各自自 `main`（08e8f51d、00614dcc）创建；改动未提交 |
| 负责人 | ZCode（实施） |
| 评审人 | 需求发起人 |

## 1. Why：背景与问题

- 当前问题及证据（2026-12-21 在本地 `main` 上核对；`workhub-server` 08e8f51d，`workhub-web` 00614dcc，两个工作区都没有未提交改动）：
  1. 后端写给人看的文本里，业务线多数只写编码。盘点到 31 处，集中在巡检与信号：巡检通报正文「业务线：BL000001  环境：PROD」（`PatrolAlertRouting.java:239`）、硬信号通报与恢复（`SignalMergeService.java:548`、`:564`）、巡检积压（`SignalDispatchService.java:325`）、信号核实兜底与多次无结论（`SignalBatchService.java:257`、`:279`）、信号核实的会话标题与任务正文（`SignalTurnPrompt.java:23`、`:37`）、应检清单「业务线 BL000001 在 PROD 必须…」（`PatrolTaskService.java:119`）、巡检对账与超时摘要（`PatrolReconcileService.java:183`、`:386`、`:397`、`:417`、`:423`）。数字员工、工单、MCP 的提示词与报错同理（`AgentOrgTasks.java:534`、`AgentOrganizationService.java:432-433`、`AgentWorkspaceService.java:195`、`TicketRecheckPrompt.java:30`、`McpAuthorizationService.java:267` 等，全表见 Design §1 表 A）。
  2. 写法不统一。`IterationTicketAutomationService.java:369-370` 写成「编码（名称）」，与目标正好相反；需求分析提示词与需求改线记录 6 处只写名称（`CodexCliDevelopmentAnalysisGenerator.java:271`、`:279`、`IntakeService.java:2412-2415` 等）。
  3. 页面只显示编码。通知中心「BL000001 · PROD · 时间」（`AppLayout.vue:517`）、MCP 二次授权的列表与详情（`McpApprovalPanel.vue:109`、`:144`，`McpApprovalDetailView.vue:99`）、函数调用审计（`FunctionCallView.vue:100`、`:186`）、支付配置里商户的绑定表（`PaymentConfigView.vue:1462`、`:1625`，取值顺序写反，落到编码）、数字员工组织关系与协作的范围「BL000012/PROD」（`AgentOrganizationView.vue:233`、`:272`、`:295`，`CollaborationView.vue:381`、`:443`、`:464`、`:480`，`CollaborationControls.vue:175`，`CollaborationSetup.vue:118`，`OrganizationChanges.vue:67`）。
  4. 其余页面各写各的：只写名称（项目列表、需求列表与看板、工作台统计与进度报告、工单列表、系统预警、账务监测），「编码 · 名称」（MCP 资源页），半角括号「名称 (编码)」（迭代工单的创建弹窗、角色管理），业务线的下拉选项只写名称。只有巡检四个面板、工单详情抽屉、问题驾驶舱、结构化报告已经是目标写法（`patrolConfig.ts:40-43` 的 `businessLineLabel`）。前端没有全站共享的格式化入口，业务线名称的取得方式有七种页面内的写法。
  5. MCP 返回给智能体的内容同样只有编码。`list_mcp_targets` 的每个目标只有 `businessLineCode`、`businessLineCodes`（`McpRuntimeService.java:2159-2160`、`:2175-2176`），本会话实测返回 `{"businessLineCode":"BL000001","businessLineCodes":["BL000001"],…}`；数字员工照此写报告，仓库 `docs/notes.md:274` 记下的巡检报告要点就是「BL000001 预警采集自 11-09 17:36 起…」。
  6. 后端没有共享的格式化方法。`PatrolScopes.displayName`（`PatrolScopes.java:49-52`）只返回名称；`OncallRosterService`、`NotifyPolicyService`、`IterationTicketService`、`IntakeService`、`ProjectService`、`McpResourceService`、`OpsMonitorService` 各有一份私有的编码到名称的查找。
  7. 主数据：2026-12-21 经 MCP 只读查询生产库 `pm_business_line`，共 14 条，全部启用，名称目前互不重复；`BL000012` 不在表里，是历史编码（单测夹具与旧文档目录仍在用）。所以名称查不到时必须能退回编码。
- 受影响用户/角色：看站内信、巡检通报、数字员工会话与报告、工单、MCP 二次授权的页面用户；企微群里收到巡检通报的人；经 MCP 读取 WorkHub 的数字员工与其他智能体。
- 不解决的后果：通报和报告里的 `BL00000x` 要对照业务线页面才知道是哪条线，通报到了人却看不懂是哪条线的问题；页面、通报、报告各写各的，一旦两条业务线重名就分不清；以后新增的页面与文本继续各写各的。

## 2. What：目标与范围

### 本期目标

1. 统一写法：凡是给人看的业务线，一律写成「业务线名称（业务线编码）」，如「工作台（BL000000）」；查不到名称时只写编码。
2. 后端生成的文本（通报、提示词、对账、报错）和 MCP 的结构化返回由后端按同一规则拼；页面只拿到编码的接口补上名称，由前端按同一规则显示。
3. 前后端各留一个共享入口，后续新增的页面与文本不再各写各的。

### 本期交付范围

1. `workhub-server`：新增展示写法的纯函数与编码到名称的解析组件；改造 Design §1 表 A 所列的文本位置；MCP 目标清单等结构化返回补 `businessLineLabel`；`NotificationResponse`、`McpApprovalResponse`、`FuncCallAuditItem` 补 `businessLineName`，`ProgressReportDemand`、`ProgressReportReleasedDemand` 补 `businessLineCode`。
2. `workhub-web`：新增共享的 `businessLineLabel`（从 `patrolConfig.ts` 提出来，原处改为再导出）；改造 Design §1 表 B 所列的展示位置与下拉选项。
3. 单测、类型检查、页面核对；`workhub-web/docs/frontend-architecture.md` 与 `docs/研发规范/mcp-server.md` 补充约定；Tasks 记录证据与迭代日志补记。

### 明确不做

1. 机器读的字段一律不动：表字段、接口入参、去重 key、审计记录（JSONL 与清理任务的筛选快照）、文件与目录名（归档目录仍是「编码-名称」）、配置键、日志语句里的业务线编码。
2. 通知正文原本就不带业务线的 6 处（巡检恢复、数字员工报告、工单超时、工单复查、工单流转、数字员工开发完成）不改正文，靠通知列表里的业务线一栏显示（`PatrolAlertRouting.java:247-254` 等）。
3. 响应里分开的 `businessLineCode`、`businessLineName` 两个字段保持分开，不合成一个；`PatrolScopes.displayName` 的返回值不变。
4. 库里管理员可维护的提示词与数据指南（`agent.chat.context`、`agent.runtime/dataGuide`）不改库，不做迁移。数字员工报告正文里怎么称呼业务线由模型决定，本次只保证平台交给它的任务文本和工具返回是「名称（编码）」。
5. 历史数据不回填：已发出的站内信、已建的会话标题、已写的工单日志与需求改线记录保持原样。
6. 既有的 7 处私有的编码到名称查找不合并；不新增业务线字典接口，不新增权限码。
7. 需求原始材料的元信息（`ProjectKnowledgeBaseService.java:649`、`:654`）保持「业务线：名称」。这份文件的 SHA-256 是评估输入的版本指纹（`:283`），改写法会让每条需求在下一次评估时都多出一个版本。
8. 输入框的占位提示（如「如 BL000004」「BL000001」）不改；服务监测、账务监测表格里名称与编码分两行显示的版式不改（两样都已经显示）。
9. GitLab 集成页的「业务线覆盖」（`GitlabIntegrationPanel.vue:126`）不改：它是配置里的覆盖组名，不是业务线编码。

### 约束与依赖

- 依赖的代码和文档：`BusinessLineMapper.findAll`、`findByCode`；`PatrolScopes`；`McpResourceCatalog`；前端 `patrolConfig.ts` 的 `businessLineLabel`；前端指引与 `workhub-web/docs/frontend-architecture.md` §5、§7（枚举值传 code、页面展示用 label，字典与通用枚举属全局状态）；后端代码风格 §1（轻量展示格式化在前端）。
- 业务/合规约束：不新增接口、不新增权限码，不扩大任何数据的可见范围。业务线名称本来就在通报标题、下拉选项和各页面里。
- 既有系统/接口/数据约束：只新增响应字段，不改、不删既有字段；没有数据库变更；MCP 结构化返回只增键。
- 外部依赖与前置条件：无。

## 3. Done：成功标准

| 编号 | 可观察的验收条件 | 核对方式 | 来源/确认人 |
| --- | --- | --- | --- |
| AC-01 | 后端的展示写法：有名称时是「名称（编码）」；名称为空、名称与编码相同、编码不在主数据里时只输出编码；`*` 输出「全部业务线」 | 单测 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-02 | 巡检通报、硬信号通报、巡检恢复、巡检积压、信号核实兜底、事件多次无结论六类通报的正文里，业务线是「名称（编码）」 | 单测（接入名称后断言正文） | 需求发起人，2026-12-21 确认 v1.0 |
| AC-03 | 信号核实的会话标题、任务正文、应检清单、巡检对账、超时摘要、派发给下属的任务里的业务线是「名称（编码）」；`*` 仍是「全部授权范围」 | 单测 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-04 | 数字员工工位指引的范围摘要与组织关系段、业务监测配置行、工单的开发/验收/上线后复查/复查任务四类提示词、提交测试的 AI 评审里的业务线是「名称（编码）」 | 单测 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-05 | MCP：`list_mcp_targets` 的数据库与服务器目标带 `businessLineLabel`（绑定多条业务线的另带 `businessLineLabels`），两代协议一致；`get_agent_organization`、`create_issue`、`list_issues` 的条目带 `businessLineLabel`；Design 表 A 列出的 MCP 报错文案写「名称（编码）」 | 单测与本机 MCP 实测 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-06 | `GET /api/notifications` 每条带 `businessLineName`；通知中心显示「名称（编码） · 环境 · 时间」 | 单测与页面 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-07 | MCP 二次授权的列表与详情、函数调用审计的列表与详情显示「名称（编码） / 环境」 | 单测与页面 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-08 | 数字员工组织关系、协作工作台、协作设置、治理变更里的范围写「名称（编码）/环境」，取不到名称时仍是「编码/环境」；下拉与表单提交的值仍是编码 | 单测与页面 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-09 | Design 表 B 列出的只写名称、「编码 · 名称」、半角括号的位置统一成「名称（编码）」；工作台进度报告的两类需求带 `businessLineCode`，导出的进度报告图片里写「名称（编码）」 | 单测与页面 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-10 | 业务线下拉与筛选的选项文字统一成「名称（编码）」（「全部业务线」不变），选项的值不变 | 单测与页面 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-11 | 机器字段不变：去重 key、审计记录、归档目录名、日志语句仍用编码；既有响应字段的名字与取值不变 | 既有单测不变加代码核对 | 需求发起人，2026-12-21 确认 v1.0 |
| AC-12 | 回归：`mvn -o test` 没有失败；前端 `vue-tsc`、`tsc` 没有错误，`node --test tests/*.test.mjs` 没有失败 | 命令 | 需求发起人，2026-12-21 确认 v1.0 |

应覆盖主流程、关键边界和失败场景；涉及性能、金额、时效等指标时给出可核实口径与数值，不能写“尽量快”“基本正确”。
