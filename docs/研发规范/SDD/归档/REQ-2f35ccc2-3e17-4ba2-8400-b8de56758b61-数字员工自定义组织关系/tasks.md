# Tasks：数字员工自定义组织关系（REQ-2f35ccc2-3e17-4ba2-8400-b8de56758b61）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：`数字员工自定义组织关系（REQ-2f35ccc2-3e17-4ba2-8400-b8de56758b61）`
- 涉及仓库与功能域：沿用 Proposal。后端 `model/agent`、`dao/agent`、`service/agent`、`controller/agent/AgentController`、`service/mcp/McpRuntimeService` 与 `McpCapabilityCatalog`、迁移脚本、`docs/研发规范/mcp-server.md`；前端 `src/views/agent/`、`src/api/agent.ts`、`src/types/agent.ts`、`docs/`
- 所属项目或业务线：`工作台（BL000000）`
- Proposal 版本：v1.1
- Design/契约版本：v1.1，无独立契约
- 研发分支：两仓各从 `main` 建分支 `feature/agent-org-relation-2f35ccc2`，在独立工作树中实施；验证通过后由执行人合入 `main` 并推送远端。基线：后端 `main@263d6de4`，前端 `main@be78600`
- 任务计划状态：v1.1 已确认（2026-12-18）；2026-12-18 实施完成并通过单测、全量回归与前端构建，页面与真实 CLI 的验证未做（见 T-09）
- 负责人：执行人 ZCode
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 迁移、关系与任务的实体及 Mapper | 完整规格统一确认 | — | Design §3 数据库变更；AC-09 | 已实施，单测通过 |
| T-02 | 关系维护服务与三个接口 | T-01 | — | Design §2、§3 接口与关系校验规则；AC-01、AC-02 | 已实施，单测通过 |
| T-03 | 指引段注入与删除级联 | T-01 | 与 T-02 并行，先固定服务的公开方法 | Design §3 指引段；AC-03、AC-04、AC-06、AC-08 | 已实施，单测通过 |
| T-04 | 会话来源与准入复核 | T-01 | 与 T-03 并行 | Design §3 准入复核；AC-12、AC-08 | 已实施，单测通过 |
| T-05 | 组织任务：派发、汇报、结果落库、自动回报、对账、清理 | T-02、T-04 | — | Design §3 两个写工具的校验、结果落库、防循环；AC-11、AC-13、AC-14、AC-15、AC-17 | 已实施，单测通过 |
| T-06 | MCP 内部工具的注册、登记与裁剪 | T-05 | 与 T-07 并行 | Design §3 工具公共约束；AC-05 | 已实施，单测通过 |
| T-07 | 上级读下属报告 | T-02 | 与 T-05、T-06 并行 | Design §3 `list_subordinate_reports`；AC-10 | 已实施，单测通过 |
| T-08 | 前端配置页「组织关系」区块与会话来源文案 | T-02、T-05（接口字段定稿） | 与 T-06、T-07 并行 | Design §2 前端边界；AC-01、AC-16 | 已实施，单测与构建通过；页面交互未验证 |
| T-09 | 文档、回归、页面验证与证据 | T-03 至 T-08 | — | Design §4、§5；全部 AC | 文档已同步、回归已跑；运行环境验证未做 |

执行顺序：T-01 → T-02 →（T-03 与 T-04 并行）→ T-05 →（T-06、T-07 与 T-08 并行）→ T-09。T-03 与 T-04 都改 `service/agent` 下的文件，但不改同一个：T-03 只改 `AgentWorkspaceService`、`AgentWorkbenchService` 的删除部分，T-04 只改 `AgentConversationEntity`、`AgentWorkbenchService` 的入队部分、`AgentAccessService`。两者共用 `AgentWorkbenchService`，所以入队分流（T-04）先合入，删除级联（T-03）在其后改动，或者由同一人在同一工作树里顺序完成，不并行修改这个文件。迁移版本号由 T-01 开工时按当时最新迁移确定，之后不再变更。

共享变更协调：`McpRuntimeService`、`AgentWorkspaceService`、`AgentWorkbenchService`、`AgentAccessService`、`AgentConversationService`、`AgentTurnHooks`、`AgentExecutionCoordinator` 都有别的需求在改，开工前先核对两仓基线与未提交改动，在独立工作树里从最新 `main` 起步。前端仓库当前目录有别的分支的未提交改动，不切换该目录的分支。

## 3. 任务明细

### T-01：迁移、实体与 Mapper

- 描述与目标：建关系表与任务表，提供两边的增删查。
- 输入：Design §3 的两条建表语句；`AgentMapper` 的注解式写法。
- 输出：`V20261218_200000__agent_org_relation.sql`（版本号开工时复核）；`AgentOrgRelationEntity`、`AgentOrgTaskEntity`；`AgentOrgRelationMapper`（列出某员工的上级、下属，按标识查找、插入、删除，删除某员工一方的全部关系并返回条数）；`AgentOrgTaskMapper`（按标识、按轮次、按会话查找，列出某员工发出或收到的任务，统计数量，插入、更新终态，删除某会话或某员工的任务并返回条数，扫出未结束的任务）；迁移测试。
- 前置依赖：完整规格统一确认。
- 允许修改范围：上述新增文件与迁移测试。
- 明确不修改范围：已有迁移脚本、`pm_agent_definition`、`pm_agent_conversation`、`pm_agent_run` 及其 Mapper。

验收条件：

- [x] 条件 1：迁移只有两条建表语句；都显式声明 `DEFAULT CHARSET=utf8mb4`。关系表的唯一键为上级、下属、业务线三列，`line_code` 非空、默认空串；任务表的 `run_id` 唯一。在测试基座上原样执行后，列与索引和设计一致。
- [x] 条件 2：同一上级、下属可以有多条不同业务线的关系；业务线为空串的重复插入被唯一键拒绝；同一轮次不能挂两条任务。

计划验证方式：新增迁移测试，沿用 `WecomApprovalContentStatusMigrationTest` 的做法在 H2 上执行迁移原文并核对列与索引。

状态及真实结果：已实施，单测通过。

- 迁移 `V20261218_200000__agent_org_relation.sql`，版本号开工时按当时最新迁移（`V20261218_193000`）确定。
- 证据：`AgentOrgRelationMigrationTest`（bootstrap，1 项）用 Flyway 的 MySQL 解析器解析迁移原文，断言 2 条语句、两个唯一键、`utf8mb4` 出现 2 次、不含 `ALTER`/`DROP`、不含既有表名。
- 条件 2 的证据在 H2 的真实表上：`AgentOrganizationServiceTest.uniqueKeyClashReadsAsDuplicate`（空串重复被拒）、`unlimitedRelationUsesTheWholeScopeOfTheCounterpart`（同一对员工的第二条关系）、`AgentOrgTasksTest.aRunCarriesAtMostOneOrgTask`（同一轮次挂第二条任务被拒）。
- 未验证：迁移没有在 MySQL 上实际执行，只在 H2（MySQL 模式）上执行过。

### T-02：关系维护服务与三个接口

- 描述与目标：实现 `AgentOrganizationService` 的关系维护部分和 `AgentController` 的三个接口，按 Design §3 的顺序做权限与校验，写审计。列表里的 `tasks` 由 T-05 接上，本任务先返回空数组。
- 输入：Design §3 接口表、返回结构、错误文案与关系校验规则；`AgentAccessService.requireAgent`、`validateScopes`；`BusinessLineMapper.findByCode`。
- 输出：`AgentOrganizationService`（列出、添加下属、解除；计算关系视图里的有效范围）；`AgentSubordinateRequest`、`AgentRelationView`、`AgentOrgTaskView`、`AgentOrganizationResponse`；`AgentController` 的三个方法；单元测试。
- 前置依赖：T-01。
- 允许修改范围：上述新增文件、`AgentController` 及其测试。
- 明确不修改范围：`AgentAccessService` 的管理权限口径、员工配置保存接口、协作平台的任何类。

验收条件：

- [x] 条件 1（AC-01）：归属人给自己名下的两名员工添加下属并限定业务线、填写职责说明后，列表在上级的 `subordinates` 和下属的 `superiors` 里各出现一次，有效范围只含该业务线下的授权范围；不限业务线时范围是对方的全部授权范围。
- [x] 条件 2（AC-02）：自己指自己、成环、超过五级、业务线不存在或已停用、业务线不在下属授权范围内、职责说明超过 200 字、重复关系、下属超过 50 条、上级超过 10 条，各自被拒并返回设计里的原因。
- [x] 条件 3（AC-02）：没有 `agent:manage` 的归属人把自己的员工和别人的员工建立关系时被拒；持 `agent:manage` 可以；解除可以从上级或下属任一侧进行，与路径员工无关的关系返回「组织关系不存在」。
- [x] 条件 4：添加与解除各写一条审计；并发插入撞到唯一键时返回「该关系已存在」而不是 500。
- [x] 条件 5：关系限定的业务线已不在对方当前授权范围内时，视图里 `scopeAvailable` 为假、`scopes` 为空，列表照常返回。

计划验证方式：`AgentOrganizationServiceTest` 与 `AgentOrganizationControllerTest`。

状态及真实结果：已实施，单测通过。

- 测法与计划不同：没有用 Mockito 模拟 Mapper，而是新建了共用的 H2 测试基座 `AgentOrgTestBase`（真实迁移、生产 Mapper、Spring 事务代理，只模拟权限服务与业务线 Mapper），更接近生产装配。
- 证据：`AgentOrganizationServiceTest`（service，14 项）里的 `limitedRelationShowsOnBothSidesAndCanBeRemovedFromEitherSide`、`unlimitedRelationUsesTheWholeScopeOfTheCounterpart`、`rejectsInvalidRelationsWithTheAgreedReasons`、`rejectsCyclesAndChainsLongerThanFiveRelations`、`capsSubordinatesAtFiftyAndSuperiorsAtTen`、`requiresManagementOverBothAgentsWhileOwnersStayWithinTheirOwn`、`uniqueKeyClashReadsAsDuplicate`、`writesAuditForAddAndRemove`、`scopeFollowsTheCounterpartsCurrentAuthorization`。
- 接口：`AgentOrganizationControllerTest`（controller，4 项）覆盖三个接口的路径与返回结构、`agentId` 必填、400/403 带回原因、`@PreAuthorize("hasAuthority('agent:view')")`。
- 实施中发现并更正了设计里的成环检测方向（见 Design §3「实施中的更正」），更正后由上面的成环与层级用例验证。
- 列表里的 `tasks` 已由 T-05 接上，没有经历「先返回空数组」的中间状态。

### T-03：指引段注入与删除级联

- 描述与目标：有组织关系的员工，每轮指引多出「组织关系」段；没有关系的员工指引不变。删除员工时一并删除其关系与组织任务。
- 输入：Design §3 指引段文本（带工具与不带工具两种写法）与拼接位置；`AgentWorkspaceService.renderAgentsMd`、`prepareAgentsMd`；`AgentWorkbenchService.deleteAgent`；`AgentWorkspaceServiceTest` 现有的六参构造方式。
- 输出：`AgentOrganizationService.guideSection`（按员工、通道、当前会话来源生成指引段，无关系返回空串）；`AgentWorkspaceService` 可选注入该服务并在模板之后、通道说明之前拼接；`AgentWorkbenchService.deleteAgent` 调用两个级联删除，条数写进删除审计；单元测试。
- 前置依赖：T-01；与 T-02、T-04 并行时按 §2 的说明错开 `AgentWorkbenchService`。
- 允许修改范围：`AgentWorkspaceService`、`AgentWorkbenchService` 及其测试。
- 明确不修改范围：`agent.chat.context` 模板与白名单变量、`AgentPlatformGuide`、`AgentChatExecutionService.dispatch` 的分支（受控协作轮次仍只走 `PatrolExecution.prompt`）。

验收条件：

- [x] 条件 1（AC-03）：上级的指引含「你负责以下数字员工的工作」、下属名称、范围与职责说明，以及「作为上级」一条；下属的指引含「你的上级」与「作为下属」一条；两种身份都有时两条都在，只有一种身份时只出对应的一段和一条。
- [x] 条件 2：带工具的 CLI 通道里两条要求提到 `list_subordinate_reports`、`assign_subordinate_task`、`report_to_superior`；API 通道与未接入 MCP 的 CLI 通道里没有工具名；当前轮次所在会话来源为 `ORG_REPORT` 时多出「汇报会话只读」一条。
- [x] 条件 3（AC-04）：服务未注入，或员工没有任何关系时，API、CLI、CLI 带工具三种通道的指引与改动前逐字一致（现有 `AgentWorkspaceServiceTest` 全部用例不改即通过）。
- [x] 条件 4：对方已停用时名称后带「（已停用）」；关系限定的业务线已不在对方授权范围内时范围带提示；只有带工具的 CLI 通道出现 `get_agent_organization` 的提示句。
- [x] 条件 5（AC-06）：关系变化后再次渲染，文本随之变化，工位 `AGENTS.md` 被重写；关系没有变化时不重写（沿用现有的修改时间断言）。
- [x] 条件 6（AC-07）：删除员工时其作为上级或下级的关系、它发出或收到的组织任务全部删除，删除审计的载荷里有两个条数；服务未注入时删除流程与原来一致。
- [x] 条件 7（AC-08）：受控协作轮次的提示词文本不变（`PatrolExecution.prompt` 无改动，相关用例照常通过）。

计划验证方式：扩展 `AgentWorkspaceServiceTest`，新增指引段的用例；删除级联的用例放在 `AgentOrgTasksTest`（沿用同一套 H2 基座，比只模拟 Mapper 的 `AgentWorkbenchServiceTest` 更完整）。

状态及真实结果：已实施，单测通过。

- 指引段文本：`AgentOrganizationServiceTest.guideSectionCarriesTheAuthoritativeTextOnTheMcpChannel`（与 Design §3 的权威文本逐字相等）、`guideSectionDropsToolsOnChannelsWithoutMcp`、`guideSectionKeepsOnlyTheRolesTheEmployeeHasAndMarksReportConversationsReadOnly`。
- 拼接位置与不变性：`AgentWorkspaceServiceTest.organizationSectionIsAppendedAfterTheTemplateAndBeforeTheChannelNote`（无关系时与原输出逐字相等、段落在模板之后通道说明之前、写入工位文件）；该类原有 6 项用例未改动，照常通过。
- 删除级联：`AgentOrgTasksTest.deletingAConversationOrAnAgentRemovesItsTasksAndRelations`（关系与任务的条数写进删除审计）。
- 条件 7：`PatrolExecution.prompt` 与受控协作相关代码无改动，全量回归里协作相关用例照常通过。

### T-04：会话来源与准入复核

- 描述与目标：新增两种会话来源；组织任务的轮次在入队和执行时按关系准入，不要求发起人是目标员工的归属人；关系解除、员工停用或任务结束后未结束的轮次在下一次校验时失败。
- 输入：Design §3 准入复核；`AgentConversationEntity`；`AgentWorkbenchService.enqueueScoped` 现有的分流（`requireAgent` 与 `PatrolEvidence.validateDispatch`）；`AgentAccessService.requireRunAuthorization` 里 `patrol.delegated` 的豁免写法。
- 输出：`AgentConversationEntity.ORG_TASK`、`ORG_REPORT` 并加入已知来源；`AgentOrgTasks.validateDispatch`、`delegated`；`enqueueScoped` 的来源分流；`requireRunAuthorization` 的豁免；单元测试。
- 前置依赖：T-01。
- 允许修改范围：`AgentConversationEntity`、`AgentWorkbenchService`（仅入队部分）、`AgentAccessService`、新增的 `AgentOrgTasks` 及其测试。
- 明确不修改范围：人工对话、定时、需求开发、工单等既有来源的准入；受控协作轮次的准入（`PatrolEvidence` 不改）。

验收条件：

- [x] 条件 1：来源 `ORG_TASK`、`ORG_REPORT` 可以发起系统会话；其他未登记的来源仍被拒绝。
- [x] 条件 2（AC-12）：派发任务的轮次入队与执行都不要求发起人是下属的归属人：发起人是上级的归属人即可；任务不存在、已结束、接收方不符、会话不符、已有轮次、范围不符时入队被拒。
- [x] 条件 3（AC-12）：执行中的复核在关系解除、员工停用、任务结束、本轮范围被改时拒绝；都满足时放行。发起人仍须持 `agent:task:operate`，员工须启用。
- [x] 条件 4：不属于组织任务的轮次照旧要求发起人是员工的归属人或持 `agent:manage`；受控协作轮次的豁免不受影响（沿用既有用例）。
- [x] 条件 5（AC-08）：人工在任务会话里追问产生的新轮次走原有准入，不因会话来源获得豁免。

计划验证方式：`AgentOrgTasksTest`（H2 基座）里的准入用例；没有新建 `AgentAccessServiceTest`，也没有改 `AgentConversationServiceTest`。

状态及真实结果：已实施，单测通过。

- 证据：`AgentOrgTasksTest.firstRunOfAnOrgTaskIsAdmittedByTheRelationNotByOwnership`（上级的归属人 carol 不是下属的归属人：任务轮次入队与执行复核都放行；发起人失去 `agent:task:operate` 后被拒；关系解除后执行复核与工具上下文都被拒；发起人追问被拒、下属归属人可以追问）、`firstRunDispatchIsValidatedAgainstTheTaskAndTheRelation`（逐项入队校验；会话第二条轮次回到受控协作校验被拒；未登记来源的拒绝沿用既有用例）。
- 条件 3 里「员工停用」只在入队校验上验证；执行中的停用由 `AgentAccessService.requireRunAuthorization` 既有口径处理，没有单独再写用例。
- 条件 4：受控协作轮次的豁免代码路径未改，既有用例照常通过。

### T-05：组织任务

- 描述与目标：实现派发、汇报、结果落库、自动回报、对账和清理，以及工具背后的全部规则。
- 输入：Design §3 两个写工具的入参与校验、首条消息文本、结果落库、自动回报、防循环与用量上限；`AgentConversationService.startPatrolTurn`；`AgentTurnHooks.afterTurn`；`AgentExecutionCoordinator.tick`；`AgentConversationService.delete`。
- 输出：`AgentOrgTasks` 的派发、汇报、任务列表、`afterTurn`、`reconcile`、按会话与按员工清理；`AgentChatRunLocator` 新增只认本轮令牌的定位方法（五个工具共用）；`AgentTurnHooks` 可选注入并调用；`AgentExecutionCoordinator.tick` 里尽力调用对账；`AgentConversationService.delete` 清理其任务；`AgentOrganizationService` 的列表接上近期任务；单元测试。
- 前置依赖：T-02、T-04。
- 允许修改范围：`AgentOrgTasks`、`AgentChatRunLocator`、`AgentOrganizationService`、`AgentTurnHooks`、`AgentExecutionCoordinator`、`AgentConversationService` 及其测试。
- 明确不修改范围：`AgentRunStore` 的轮次状态机、预警与工单摄取、协作平台的派工与复查。

验收条件：

- [x] 条件 1（AC-11）：派发后任务、会话、轮次一一对应；下属得到来源为 `ORG_TASK` 的会话，首条消息含上级名称、业务线与环境、截止、任务内容与回报说明；本轮范围只有这一个业务线与环境。
- [x] 条件 2：对方不是直接下属、关系限定的业务线与所指业务线不符、业务线与环境不在下属授权范围内、任一方已停用、任务为空或超过 4000 字时被拒并返回原因。
- [x] 条件 3（AC-14）：汇报后上级得到来源为 `ORG_REPORT` 的会话，首条消息含下属名称、内容与只读说明；上级不是直接上级、上级已停用、关系限定业务线而本轮范围不全在其内时被拒。
- [x] 条件 4（AC-15）：汇报会话内派发与汇报被拒；单轮第 6 个、单条关系第 4 个未结束任务、当天第 21 个、层级第 3 层的派发分别被拒并说明原因；层级 2 的任务仍可汇报。
- [x] 条件 5（AC-13）：任务轮次 `COMPLETED` 后任务为 `SUCCEEDED`，结果是员工回复（超过 4000 字截断）；`FAILED`、等待输入、等待资源对应 `FAILED` 并记原因；`CANCELLED` 对应 `CANCELLED`。
- [x] 条件 6（AC-13）：`reportBack` 为真时，收尾时写一条 `REPORT` 任务并在上级新开会话、入队一轮，原任务记 `reported=SENT`；回报发不出时原任务终态与结果保留、记 `SKIPPED`、不抛错；`reportBack` 为假时记 `OFF`，不产生回报。
- [x] 条件 7（AC-17）：轮次在排队中被停止（不经过钩子）后，对账把任务置为 `CANCELLED`；钩子与对账同时触发时只收尾一次、只回报一次。
- [x] 条件 8（AC-16）：任务列表返回当前员工发出与收到的任务，含方向、对方、范围、状态、轮次状态、是否逾期与结果摘要；按状态筛选生效。
- [x] 条件 9（AC-07）：删除会话时其组织任务一并删除；服务重启后派发循环照常对账，不依赖内存状态。

计划验证方式：新增 `AgentOrgTasksTest`（H2 基座，用真实的会话服务、运行存储与事务，不模拟会话服务）；`AgentTurnHooksTest`、`AgentExecutionCoordinatorTest` 各补一条。

状态及真实结果：已实施，单测通过。

- 证据：`AgentOrgTasksTest`（service，18 项）。派发 `assignmentCreatesTaskConversationAndScopedRunForAnotherOwnersEmployee`、`assignmentRejectsWhatTheRelationOrAuthorizationDoesNotAllow`、`titleDefaultsToTheFirstThirtyCharactersOfTheTask`、`assignmentLeavesNoTaskWhenTheTurnCannotBeQueued`（入队失败时任务、会话、消息一起回滚）；汇报与只读 `reportOpensAReadOnlyConversationOnTheSuperior`、`reportToALineLimitedSuperiorNeedsTheWholeTurnInsideThatLine`；上限 `capsOpenTasksPerRelationCreationsPerRunAndOpenReportsToASuperior`、`capsCreationsPerRelationPerUtcDayIncludingReports`、`tasksTravelDownAtMostTwoLevelsWhileReportsStillGoUp`；结果与回报 `runOutcomeBecomesTheTaskResultAndIsReportedBackToTheSuperior`、`failureCancellationAndLengthLimitsFollowTheRunStatus`、`reportBackCanBeTurnedOffOrSkippedWithoutLosingTheResult`；对账 `reconcileOnlyTouchesTasksWhoseRunHasEnded`；列表 `listToolShowsSentAndReceivedTasksAndFeedsTheSettingsPage`；清理 `deletingAConversationOrAnAgentRemovesItsTasksAndRelations`。
- 钩子与对账的接线：`AgentTurnHooksTest.orgTaskSettlementRunsForEveryTerminalTurnAndItsFailureDoesNotBlockTheRest`、`AgentExecutionCoordinatorTest.tickReconcilesOrgTasksAndSurvivesItsFailure`。
- 单测抓到并修掉一个真实缺陷：初版自动回报把任务的收发双方写反了，回报会话被开在下属名下、被准入复核拒绝后记为「未能发出」。更正后由 `runOutcome…` 等用例验证。
- 与设计文本的两处差异（已记入 Design §3「实施中的更正」）：收尾与回报分两步各自提交（条件 6 的文字已按实现改写，去掉了「同一事务里」）；「单条关系同时未结束」含等待上级消化的结果回报。
- 条件 2 里「上级已停用」由工具入口的轮次复核（`AgentRunStore.toolContext`）拒绝，没有单独写派发用例；下属停用有单独用例。

### T-06：MCP 内部工具的注册、登记与裁剪

- 描述与目标：五个工具登记为数字员工内部专用并注册；必须带本轮令牌；汇报会话里不列、不可调两个写工具。
- 输入：Design §3 工具公共约束；`McpCapabilityCatalog` 里「数字员工内部专用」分组的登记写法；`McpRuntimeService.buildRegistry`、`visibleToolsForCurrentCaller`、`toolsCallResult`；`AgentChatRunLocator.currentTurnToken`；`AgentRunStore.toolContext`。
- 输出：`McpCapabilityCatalog` 新增五行登记；`McpRuntimeService` 的注册、按会话来源的裁剪与可选注入；`AgentOrganizationService.readForChatTurn`；单元测试。
- 前置依赖：T-05。
- 允许修改范围：`McpCapabilityCatalog`（只加五行）、`McpRuntimeService`、`AgentOrganizationService` 及其测试。
- 明确不修改范围：`McpRolePolicyService` 的授权计算、`CollaborationTools.PERMISSION`、受控协作轮次的裁剪逻辑。

验收条件：

- [x] 条件 1（AC-05）：带本轮令牌调用 `get_agent_organization` 返回当前员工的 `agent`、`superiors`、`subordinates` 与 `rules`；结果里没有对方员工的描述、定时或预警配置。
- [x] 条件 2（AC-05）：没有令牌时不回落到唯一进行中的轮次，直接报「只能在数字员工的对话轮次中调用」；令牌对应的轮次已结束同样报错；五个工具口径一致。
- [x] 条件 3（AC-05、AC-08）：五个工具在能力目录里属于「数字员工内部专用」，写工具标为写、`HIGH`，只读工具标为只读、`LOW`；外部调用者的 `tools/list` 里没有它们，`tools/call` 被拒，把工具名写进角色的工具覆盖清单也一样；受控协作轮次的 `tools/list` 里没有它们，调用返回「受控轮次禁止调用此工具」。
- [x] 条件 4（AC-15）：普通轮次的 `tools/list` 含五个工具，`toolNames()` 含它们；当前轮次所在会话来源为 `ORG_REPORT` 时 `tools/list` 不列两个写工具，直接调用也返回「汇报会话内不能再派发或汇报」。

计划验证方式：`McpRuntimeServiceTest` 新增用例，沿用该类里对话内工具与受控轮次的现有测法。

状态及真实结果：已实施，单测通过。

- 证据：`McpRuntimeServiceTest.organizationTools_areInternalFollowTurnTokensAndAreHiddenInReportConversations`（service）覆盖目录登记、注解、入参类型、只认令牌、数值与布尔参数的两种传法、汇报会话里两个写工具不列出、受控协作轮次里调用返回「受控轮次禁止调用此工具」。
- 条件 1、2 的服务侧行为在 `AgentOrganizationServiceTest.readToolNeedsTheTurnTokenAndReturnsFreshRelations` 与 `AgentOrgTasksTest` 里验证（无令牌、轮次结束、汇报会话只读）。
- 条件 3 里「把工具名写进角色的工具覆盖清单也一样」：`McpRolePolicyService` 的授权计算没有改动，它对目录里标为内部专用的工具一律跳过；本次只断言了五个工具在目录里是内部专用，没有另写角色策略的用例。
- 登记口径：五个工具登记在「数字员工内部专用」分组，角色策略靠这个标记跳过它们。

### T-07：上级读下属报告

- 描述与目标：`list_subordinate_reports` 返回直接下属最近已结束轮次的正式报告投影，范围限于关系约定的业务线。
- 输入：Design §3 `list_subordinate_reports` 的结果结构、筛选规则与投影字段；`AgentReportMapper` 的分表查询；`AgentReportService.read`；`report-v2.schema.json` 的字段。
- 输出：`AgentReportMapper` 新增按员工列出最近有正式报告的轮次；`AgentOrganizationService` 的投影方法与工具结果；单元测试。
- 前置依赖：T-02。
- 允许修改范围：`AgentReportMapper`、`AgentOrganizationService` 及其测试。
- 明确不修改范围：报告的存储结构与提交接口；工单摄取和预警对报告的读取。

验收条件：

- [x] 条件 1（AC-10）：指定下属时返回其最近 `limit` 份报告；不指定时对每个直接下属各取最近 `limit` 份；按轮次结束时间倒序；没有正式报告的轮次不出现。
- [x] 条件 2（AC-10）：关系限定业务线时只返回执行范围全部落在该业务线内的轮次；一次巡检跨多条业务线的报告不返回；不限业务线时全部返回。
- [x] 条件 3（AC-10）：投影含报告头、检查项、问题、行动与证据引用；不含证据的原始结果与定位，不含问题引入人；文本字段超过 2000 字时截断。
- [x] 条件 4（AC-10）：指定的员工不是直接下属时被拒；没有下属时返回空列表。

计划验证方式：`AgentOrganizationServiceTest.reportsToolReturnsDirectSubordinatesFinishedReportsAsAProjection`，在 H2 基座上用真实的报告服务存入 report-v2 样例（含 3000 字结论），再经工具读取。

状态及真实结果：已实施，单测通过。

- 覆盖：每名下属各自的份数与倒序、限定业务线的筛选与「先筛选后截断」、跨业务线的轮次不返回、非下属被拒、没有下属返回空列表、投影字段集合、证据引用不带 `result` 与 `locator`、问题行不带 `introducer` 与签名、文本截断到 2000 字、任务轮次带 `taskId`。
- 实施中更正了两处（见 Design §3「实施中的更正」）：限定业务线时先筛选后截断；合计最多 20 份。

### T-08：前端配置页「组织关系」区块与会话来源文案

- 描述与目标：在配置子页添加下属、解除关系、展示上级、下属与近期组织任务；两种新来源的会话带标签。
- 输入：Design §2 前端边界与 §3 接口；`AgentSettingsView.vue` 现有区块结构与样式；`src/api/agent.ts`、`src/types/agent.ts`；`agentConversation.ts` 的 `sourceLabels`；`tests/agent-conversation.test.mjs` 的纯函数测法。
- 输出：`src/types/agent.ts` 新增类型并把 `AgentConversationSource` 加上两个来源；`src/api/agent.ts` 新增三个调用，并给 `fetchAgents` 加可选的每页条数；`src/views/agent/agentConversation.ts` 的两个文案；`src/views/agent/agentOrganization.ts`（由所选员工的授权范围推出业务线选项、范围文案、候选员工过滤、任务状态文案）；`AgentSettingsView.vue` 新区块；`tests/agent-organization.test.mjs`。
- 前置依赖：T-02、T-05 的接口字段定稿。
- 允许修改范围：上述文件。
- 明确不修改范围：路由、`AgentConfigForm.vue`、协作工作台页面；`fetchAgents` 的默认每页条数（仍是 20）。

验收条件：

- [ ] 条件 1（AC-01）：选择员工后业务线选项只列该员工授权范围内的业务线，留空表示不限；候选里没有员工自己；填写后点「添加」，下属列表立即出现新关系。
- [ ] 条件 2：上级与下属列表显示名称、范围、职责说明；对方已停用带标签；`scopeAvailable` 为假时带提示；点「解除」后列表更新。
- [ ] 条件 3（AC-16）：「近期组织任务」显示最近 10 条，含方向、对方、标题、状态、逾期标记与结果摘要。
- [ ] 条件 4：`canEdit` 为假时没有添加表单与解除按钮；接口失败时显示服务端的原因，不显示成「没有关系」。
- [x] 条件 5：来源为 `ORG_TASK`、`ORG_REPORT` 的会话在列表与标题上分别显示「上级派发」「下属汇报」，归入系统会话分组。
- [x] 条件 6：`node --test tests/*.test.mjs` 与 `npm run build` 通过（不安装依赖，用现有环境）。

计划验证方式：纯函数单测加构建；页面交互需要运行环境，按 T-09 的说明处理。

状态及真实结果：已实施，单测与构建通过；条件 1 至 4 的页面交互未验证。

- 条件 1 至 4：逻辑部分由 `tests/agent-organization.test.mjs`（6 项）覆盖——业务线选项由所选员工的授权范围推出、候选下属排除自己、请求体归一、范围文案与「不在授权范围内」判断、任务方向与状态文案。模板里的展示、添加与解除后的列表刷新、只读与失败态都已实现，但没有在浏览器里走过，不计为通过。
- 条件 5：同一测试文件断言两种来源的文案与系统会话分组。
- 条件 6：`npm run build`（`vue-tsc`、`tsc`、`vite build`）通过。`node --test tests/*.test.mjs`：74 项里 66 项通过、8 个文件失败；这 8 个文件（账号管理、GitLab 设置、MCP 个人令牌、菜单树、权限管理、企微审批与扫码登录相关）在改动前的 `main` 上同样失败（68 项里 60 通过、8 失败），原因是它们直接 `import` `.ts` 文件，本机的 Node 18 不支持类型剥离，与本次改动无关。依赖用的是主检出目录的 `node_modules`（软链接），没有安装。
- 解除关系前加了确认框，提示这段关系上未结束的任务会按失败收尾；Design §2 没有规定这一交互。

### T-09：文档、回归、页面验证与证据

- 描述与目标：同步文档，跑全量回归并与基线对比，记录证据、未验证项与剩余风险。
- 输入：Design §4、§5；REQ-47e72fa4 记录的全量回归结果作为基线参考。
- 输出：`docs/研发规范/mcp-server.md` 工具清单新增「数字员工组织关系工具」一节；前端 `docs/frontend-architecture.md`、`docs/implementation-roadmap.md` 各补一段；本文件的回归记录与补记。
- 前置依赖：T-03 至 T-08。
- 允许修改范围：上述文档与本文件。

验收条件：

- [x] 条件 1（AC-09）：后端全量回归相对基线无新增失败，新增用例数逐项对上；前端测试与构建通过。
- [ ] 条件 2（AC-01、AC-11、AC-13、AC-16）：在运行环境里走一遍添加下属、派发任务、查看回报会话、解除关系；没有运行环境时记为未验证项，不写成通过。
- [x] 条件 3：文档与实现一致，工作台现状与迭代日志的补记写在本文件。

计划验证方式：

```sh
mvn -o -B test                                           # 后端，离线
node --test tests/*.test.mjs && npm run build              # 前端
```

基线参考（REQ-47e72fa4 v1.3 在 `main@263d6de4` 的记录，开工前重跑一次）：`workhub-mcp-server` 100、`workhub-service` 1541（跳过 19）、`workhub-controller` 87、`workhub-bootstrap` 87（跳过 51），都是 0 失败 0 错误。开工前在本机重跑的结果与这份记录一致。

状态及真实结果：文档已同步，回归已跑并通过；运行环境里的验证没有做。

- 后端全量回归（2026-12-18，功能分支，`mvn -o -B test`）：`workhub-mcp-server` 100、`workhub-service` 1577（跳过 19）、`workhub-controller` 91、`workhub-bootstrap` 88（跳过 51），`BUILD SUCCESS`，0 失败 0 错误。相对基线新增 41 项：service +36（`AgentOrganizationServiceTest` 14、`AgentOrgTasksTest` 18、`AgentWorkspaceServiceTest` +1、`AgentTurnHooksTest` +1、`AgentExecutionCoordinatorTest` +1、`McpRuntimeServiceTest` +1），controller +4（`AgentOrganizationControllerTest`），bootstrap +1（`AgentOrgRelationMigrationTest`）。没有新增失败，跳过数不变。
- 前端：见 T-08（新增 6 项通过，构建通过，8 个既有文件在改动前后同样失败）。
- 文档：`docs/研发规范/mcp-server.md` 增「数字员工组织关系工具」一节并在工具注解表加一行；前端 `docs/frontend-architecture.md`、`docs/implementation-roadmap.md` 各补一段；Design §3 记「实施中的更正」。
- 未验证项（不计为通过）：
  - 页面交互：添加下属、解除、近期任务列表与跳转都没有在浏览器里走过。本机没有运行中的服务；从工作树启动后端会对本地数据库执行新建两张表的迁移，这一步需要用户授权，没有擅自执行。
  - 真实 CLI：续接原生会话时是否重读 `AGENTS.md` 未核实（Design §6 第 6 项）。
  - 真实模型：是否会按指引调用派发、汇报与读报告工具未核实。
  - 迁移：只在 H2（MySQL 模式）上执行过，没有在 MySQL 上实际执行。

### 现状及迭代日志补记（待入库）

入库需经平台，本会话没有可写的工作台 MCP 工具；以下内容待有权限时补入。

工作台现状（数字员工）：

- 数字员工之间可以配置上下级组织关系（表 `pm_agent_org_relation`，迁移 `V20261218_200000`），在员工配置页「组织关系」区块维护：添加下属（可限定业务线、附职责说明）、解除、查看上级、下属与近期组织任务。关系只说明责任分工，不进入鉴权链路；跨归属人的关系由持 `agent:manage` 的管理员配置。
- 配置了关系的员工，每轮工位指引在模板之后带「组织关系」段（写明所负责的员工、上级与行为要求）；没有关系的员工指引不变。
- 数字员工的 CLI 轮次多五个内部工具：`get_agent_organization`、`list_subordinate_reports`、`list_org_tasks`、`assign_subordinate_task`、`report_to_superior`。外部调用者与受控协作轮次看不到也调不到。
- 新增两种会话来源「上级派发」（`ORG_TASK`）与「下属汇报」（`ORG_REPORT`）。上级派发的任务在下属的新会话里运行一轮，范围限定为一个业务线与环境；任务结束后的结果默认作为汇报回到上级的新会话。汇报会话只读，其中不能再派发或汇报。
- 组织任务的轮次按关系准入，不要求发起人是目标员工的归属人（发起人仍须持 `agent:task:operate`），执行中持续复核任务与关系。
- 用量上限：一轮里经工具创建的组织任务 5 个，一条关系同时未结束 3 个、每个 UTC 自然日 20 个，派发向下 2 层。
- 表：`pm_agent_org_relation`、`pm_agent_org_task`。审计动作：`ADD_SUBORDINATE`、`REMOVE_SUBORDINATE`、`ASSIGN_TASK`、`REPORT_TO_SUPERIOR`、`TASK_FINISHED`、`TASK_REPORT_BACK`。

迭代日志：

- 2026-12-18，REQ-2f35ccc2 v1.1：按已确认的规格实施完成。后端全量回归 100 / 1577 / 91 / 88（0 失败，较基线新增 41 项）；前端新增 6 项单测，TypeScript 检查与 Vite 构建通过。实施中更正的设计点见 Design §3「实施中的更正」，其中一处是单测抓到的缺陷（自动回报的收发双方写反）。页面交互、真实 CLI 与真实模型的行为、迁移在 MySQL 上的执行均未验证。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 → T-02、T-08、T-09；AC-02 → T-02；AC-03、AC-04、AC-06、AC-08 → T-03；AC-05 → T-06；AC-07 → T-03、T-05；AC-09 → T-01、T-09；AC-10 → T-07；AC-11 → T-05；AC-12 → T-04；AC-13、AC-14、AC-15、AC-17 → T-05、T-06；AC-16 → T-05、T-08。
- Design 接口/数据/非功能约束是否均有承接：建表语句 → T-01；接口与关系校验规则 → T-02；指引段 → T-03；准入复核 → T-04；两个写工具、结果落库、自动回报、对账、防循环 → T-05；工具公共约束与登记 → T-06；报告投影 → T-07；前端边界 → T-08；审计、用量上限、回滚与文档 → T-05、T-09。
- 未覆盖项及原因：页面交互、真实 CLI 是否重读 `AGENTS.md`、真实模型是否会按指引调用派发与汇报工具，都需要运行环境，本机未运行服务（启动后端会对本地库执行迁移，需用户授权）；迁移只在 H2 上验证，不在 MySQL 上实际执行。已在 T-09 如实记录，不计为通过。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-09 同步三份文档；工作台现状与迭代日志先在上文补记，入库需经平台，本会话没有可写的工作台 MCP 工具。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.1](proposal.md)、[Design v1.1](design.md)，无独立契约。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：
  - v1.0（基线）：2026-12-18 起草，未单独确认。需求发起人在三档里选择了「基线 + 读报告 + 派发汇报」，基线内容并入 v1.1。
  - v1.1：**已确认**。2026-12-18，需求发起人回复「确认，按 v1.1 开工」，并选定三项：组织任务的轮次按关系准入（发起人不必是下属的归属人）；自动回报默认开启；两仓各从 `main` 建分支 `feature/agent-org-relation-2f35ccc2`，在独立工作树中实施，验证通过后由执行人合入 `main` 并推送远端。Design §6 的第 1 项（跨归属人的关系由管理员配置）与第 4 项（报告投影不含原始证据）按草案口径保留，第 5 项的数值未调整。
