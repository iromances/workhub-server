# Tasks：数字员工配置简化为通用员工（REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：数字员工配置简化为通用员工（REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0）
- 涉及仓库与功能域：`workhub-web` 数字员工表单、类型、保存接口函数、列表与文案；`workhub-server` 数字员工配置模型与保存链路、轮次结束后的通报、岗位、两处业务线判定、迁移与文案
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v2.0
- Design/契约版本：v2.0（无独立契约文件；实施期间的细化见 Design §6 与本文件 §4）
- 研发分支：`workhub-web` 与 `workhub-server` 各一条 `feature/agent-generic-config-33693caf`，2026-12-22 在主检出上自 `main` 创建（`workhub-web` 基于 07f7d17，`workhub-server` 基于 023fc316）
- 任务计划状态：v2.0 已于 2026-12-22 确认并实施，自验通过，待需求发起人评审；2026-12-22 需求发起人指示「合并推送到main」，已提交、合入 `main` 并推送（事实见 §7）；未部署、未执行迁移，规格与证据未入工作台文档库
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 后端：配置模型瘦身与保存链路（去掉预警级别、预警方式、并行轮次、预警地址；旧键容忍；员工模块报错文案） | 统一确认 | 与 T-06 可并行 | Design §2 后端、§3；AC-11、AC-15 的后端部分 | 已实施，自验通过，待评审 |
| T-02 | 后端：轮次结束后的通报只走通报策略 | T-01 | — | Design §2 后端、§4；AC-13、AC-14 | 已实施，自验通过，待评审 |
| T-03 | 后端：迁移（清旧键、删预警地址列）与迁移测试 | T-01 | — | Design §2 迁移、§3、§5；AC-12 | 已实施，自验通过，待评审 |
| T-04 | 后端：岗位字段、选项、保存校验、工位指引岗位说明段、模板 v6、字典恢复迁移 | — | — | Design §2 岗位；AC-05、AC-06、AC-10 | v1.1 已实施，v2.0 保留；已随全量回归重新验证 |
| T-05 | 后端：两处业务线判定对齐 `allowsScope` | — | — | Design §2；AC-07 | v1.1 已实施，v2.0 保留；已随全量回归重新验证 |
| T-06 | 前端：类型、保存接口函数、纯逻辑模块与单测 | 统一确认 | 与后端任务可并行 | Design §2 `agentModelChoice.ts`；AC-02、AC-08 的文案规则 | 已实施，自验通过，待评审 |
| T-07 | 前端：表单（五项，含业务线）、配置页文案、列表（岗位列、业务线列）、组织关系页文案 | T-06 | — | Design §2 表单流程、提交换算表、业务线文案；AC-01、AC-03、AC-04、AC-08、AC-15 的前端部分 | 已实施，自验通过，待评审 |
| T-08 | 验证、证据回填、文档同步与迭代日志补记 | T-01~T-07 | — | AC-01~AC-15 | 已实施，自验通过，待评审 |

执行顺序：T-01 → T-02 → T-03（后端，同一仓库按顺序做）与 T-06 → T-07（前端）并行 → T-08。T-04、T-05 的代码是 v1.1 留在工作区的，T-01 改 `AgentConfiguration` 的构造器后相关测试跟着改，全部在 T-08 重新回归。两个仓库各自只有本需求的分支在写；迁移脚本只随应用启动执行，本会话不执行。

## 3. 任务明细

### T-01：后端配置模型瘦身与保存链路

- 描述与目标：`AgentConfiguration` 只保留 名称、描述、接入配置、模型、业务线、岗位 六项；保存请求、响应、实体与 Mapper 去掉预警地址；员工模块四条报错改叫「业务线」。
- 输入：Design §2 后端、业务线文案表、§3；`AgentConfiguration.java`、`AgentSaveRequest.java`、`AgentDefinitionResponse.java`、`AgentDefinitionEntity.java`、`AgentMapper.java`、`AgentWorkbenchService.java`；四条报错所在位置。
- 输出：
  - `workhub-model`：`AgentConfiguration`（六个组件，无兼容构造器）、`AgentSaveRequest`（`expectedVersion`、`configuration`）、`AgentDefinitionResponse`（七项）、`AgentDefinitionEntity`（去掉 `alertWebhook` 与 `withAlertWebhook`）。
  - `workhub-dao`：`AgentMapper` 的列清单、插入与更新语句去掉 `alert_webhook`。
  - `workhub-service`：`AgentWorkbenchService` 去掉 `WEBHOOK_CIPHER_PREFIX`、地址的加解密、`PaymentCryptoService` 依赖与地址审计，保存审计的 `UPDATE` 条目改记员工名称；`AgentOrgTasks`、`AgentOrganizationService`、`IterationTicketService`、`IntakeAiDevelopmentService` 各一条报错改为业务线的说法；主代码里提到员工级预警的九处注释同步改写（`AgentTurnHooks`、`AgentExecutionCoordinator`、`AgentChatExecutionService`、`AgentReportToolService`、`AgentReportService`、`AgentReportContract`、`IterationTicketService`、`WecomRobotMessageSender`）。
  - 测试：新增 `AgentConfigurationTest`（`workhub-service/src/test/java/cn/aslight/workhub/model/agent/`）；全部构造 `AgentConfiguration`、`AgentDefinitionEntity`、`AgentSaveRequest`、`AgentWorkbenchService` 的调用点改写；`AgentWorkbenchServiceTest` 三个用例调整；`AgentOrgTasksTest`、`AgentOrganizationServiceTest` 各一条断言改为新文案；八个测试类删掉已无用的预警地址加解密准备代码。
- 前置依赖：统一确认。
- 允许修改范围：与计划一致。
- 明确不修改范围：与计划一致；给模型看的文案（`AgentOrganizationService.java:447` 与 `HEADER`、MCP 工具说明、模板）没有改。

验收条件：

- [x] 条件 1：`AgentConfiguration` 是六个组件的记录类型，没有 `maxConcurrentRuns`、`alertLevel`、`alertChannels`；`allowsScope` 行为不变。
- [x] 条件 2：带旧键的 JSON 能反序列化，旧键被忽略；请求体里多带旧键和 `alertWebhook` 时保存成功，落库的配置只有六个键。（AC-11，含兼容情形）
- [x] 条件 3：保存请求与响应里没有 `alertWebhook`；`AgentDefinitionEntity`、`AgentMapper` 没有 `alertWebhook`。
- [x] 条件 4：四条报错文案与 Design 业务线文案表一致，原有校验逻辑不变。（AC-15 的后端部分，含失败情形）

计划验证方式：新增单测覆盖条件 2；运行相关测试；`grep` 确认主代码里四个旧名字只剩迁移脚本与注释里的历史说明。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

- `AgentConfigurationTest` 2 项：带 `alertLevel`、`alertChannels`、`maxConcurrentRuns` 旧键的 JSON 读出后只有六个组件（名称、描述、接入配置、业务线、岗位）；写出的 JSON 恰好是六个键，空业务线表示不限，空白岗位归一化为未设置。
- `AgentWorkbenchServiceTest` 27 项：原 `configurationCarryingTheRemovedLimitsStillLoadsAndSaves` 改为 `configurationCarryingTheRemovedKeysStillLoadsAndSaves`（请求体带 `alertWebhook` 与三个旧键 → 保存成功，落库 JSON 恰好是 `name`、`description`、`providerConfigId`、`model`、`scopes`、`position` 六个键；带旧键的轮次快照照常读出）；删除 `alertWebhookIsEncryptedAtRestAndRevealedOnDetail`，新增 `alertWebhookIsNoLongerPartOfTheEmployee`（旧页面多带的地址被忽略；保存审计的 `UPDATE` 条目只有 `name`）；岗位用例里对 `alertLevel` 的断言去掉。
- 文案断言：`AgentOrgTasksTest` 改为「该员工未配置这个业务线与环境」，`AgentOrganizationServiceTest` 改为「所选员工未配置该业务线」。
- 调用点改写：主代码 1 处；测试 17 个文件里的 `AgentConfiguration` 构造，以及 `AgentSaveRequest`、`AgentDefinitionEntity`、`AgentWorkbenchService`、`AgentRunNotifier`、`PatrolAlertRouting.alert` 的调用，由一个按括号配对解析实参、按位置删除或替换的脚本完成（脚本在仓库外运行，没有入库），之后编译并逐个文件核对差异。
- 过程差错：脚本第二次运行时把 9 处 `AgentWorkbenchService` 构造里的 `json` 参数也删掉了（把已经是新签名的 5 参调用当成还要再删第 4 个参数），编译报错后发现并补回。
- 主代码检索：`alertLevel`、`alertChannels`、`maxConcurrentRuns`、`alertWebhook`、`alert_webhook`、`WEBHOOK_` 在 `workhub-service`、`workhub-model`、`workhub-dao`、`workhub-controller`、`workhub-mcp-server`、`workhub-job` 的主代码里没有命中；`员工预警`、`预警级别`、`触发预警` 只剩说明删除事实的注释。

### T-02：轮次结束后的通报只走通报策略

- 描述与目标：`AgentRunNotifier` 去掉员工级预警分支，只把发现交给巡检的通报策略；`PatrolAlertRouting.alert` 去掉未使用的参数；`PatrolEvidence` 登记 ALERT 候选不再取员工预警级别；报告提交工具的返回说明去掉「按员工预警级别推送」。
- 输入：Design §2 后端代码示意、§4；`AgentRunNotifier.java`、`PatrolAlertRouting.java`、`PatrolEvidence.java`、`AgentReportToolService.java`。
- 输出：`AgentRunNotifier`（构造器只剩 `AgentMapper`、`AgentReportService`、`ObjectMapper`；删除 `levelHit`、`alerting`、`content`、`sendInbox`、`sendWecom`、`webhookUrl`、`recipients`；`routeQuietly` 只收员工名）；`PatrolAlertRouting.alert` 五个参数；`PatrolEvidence` 阈值固定为 2；`AgentReportToolService.note(boolean)`；`AgentRunNotifierTest` 重写；`PatrolAlertRoutingTest` 的 20 处调用去掉末位参数；新增 `AgentReportToolServiceTest`。
- 前置依赖：T-01。
- 允许修改范围：与计划一致。
- 明确不修改范围：与计划一致（通报策略的解析、收件人与渠道、路由开关、巡检自动建单都没有改）。

验收条件：

- [x] 条件 1：路由开关开启、轮次范围非空、发现命中策略 → 按策略通报；判定已解决且已核实的发现发恢复通知。（AC-13）
- [x] 条件 2：发现没有策略覆盖 → 不通报、不写审计；轮次范围为空 → 不判定策略、不通报；路由开关关闭 → 同上。（AC-13，含边界）
- [x] 条件 3：不再引用员工的预警级别、预警方式、预警地址；`AgentRunNotifier` 不再依赖站内信、企微与加解密服务；主代码里没有 `WEBHOOK_` 开头的审计动作。
- [x] 条件 4：`PatrolEvidence` 对 P0、P1、P2 的已核实未解决发现都登记 ALERT 候选；报告提交工具的说明不再含「预警」。（AC-14）

计划验证方式：运行 `AgentRunNotifierTest`、`AgentReportToolServiceTest`、`AgentTurnHooksTest`、`AgentExecutionCoordinatorTest`、`PatrolSignalTestBase` 派生的测试；协作平台的 MySQL 集成测试需要专用合成库，本机不具备时如实记录未运行。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

- `AgentRunNotifierTest` 重写为 11 项，全部通过：命中策略的发现按策略通报并写 `routed=true` 的审计（员工名取员工定义的名称，配置里的名称不被使用）；静默期内没发出去的不记「已通知」但打标记；没有策略覆盖的发现不通报、不写审计；未核实的不通报，只有「已核实且判定已解决」的发恢复通知；范围为空的轮次只问开关、不碰策略判定；开关关闭时不碰路由器；没有装配路由器时不报错；未完成或没有报告的轮次不通报；一条发现路由出错不影响其余发现并记 `PATROL_ROUTE_FAILED`；协作平台效果闸门不放行的发现不进路由、放行的回写回执；同一轮次只处理一次。
- `PatrolAlertRoutingTest` 12 项通过（只去掉了未使用的末位参数，断言不变）。
- `AgentReportToolServiceTest` 1 项：存档说明以「报告已存档：」开头、含自动建单的去向、不含「预警」；重复提交的说明不变。
- `PatrolEvidence` 的阈值只有一处调用点，由协作平台的 MySQL 集成测试覆盖；本机没有专用合成库，没有运行（见 T-08 的未验证项）。
- 一处测试写法的修正：第一版 `runWithoutABusinessLineIsNotNotified` 用「与路由器零交互」断言，实际实现先问开关再判范围，改为断言「不判定策略、不通报、不恢复」。

### T-03：清旧键与删预警地址列的迁移

- 描述与目标：新增一条迁移，清掉员工定义与运行快照里的三个旧键，删除 `alert_webhook` 列；H2 迁移测试覆盖。
- 输入：Design §2 迁移、§5；`V20261202_100000__agent_description.sql:11-22`；`V20261112_150000__drop_intake_review_user_name.sql:7`；`AgentChatOnlyMigrationTest`（H2 上为 MySQL 函数建别名的写法）。
- 输出：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261222_110000__agent_employee_without_alert_config.sql`；`AgentAlertConfigRemovalMigrationTest`；`AlertConfigRemovalSchema`（H2 别名）。
- 前置依赖：T-01。
- 允许修改范围：新增的迁移脚本与测试。
- 明确不修改范围：已有迁移脚本（含 v1.1 的 `V20261222_100000__agent_generic_employee.sql`）；`pm_agent_run` 的其他列。

验收条件：

- [x] 条件 1：在带旧键与 `alert_webhook` 列的库上执行后，两张表的 JSON 里没有三个旧键，其余键与值不变；`alert_webhook` 列不存在。（AC-12）
- [x] 条件 2：两条 UPDATE 再次执行不报错、不改变结果；没有旧键的行和不是 JSON 的行原样不动。
- [x] 条件 3：迁移由三条语句组成（两条 UPDATE 加一条删列），注释写明可重复执行的范围与回滚办法。

计划验证方式：迁移单测；真实 MySQL 上由 Flyway 执行后按 Design §5 的核对 SQL 验证（部署后）。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

- `AgentAlertConfigRemovalMigrationTest` 2 项通过：带全部旧键的（巡检助手的形态）、只带并行轮次的（「研发工程师」的形态）、没有旧键的（新版页面保存的形态）和不是 JSON 的四行数据，迁移后前两种去掉旧键、后两种逐字不变，员工表剩余 `id`、`name`、`configuration_json`、`enabled` 四列；两条 UPDATE 重复执行结果不变。
- 与真实 MySQL 的差异（测试里做了等价替换，迁移原文不变）：H2 没有 `JSON_VALID`、`JSON_CONTAINS_PATH`、`JSON_REMOVE`，以 `AlertConfigRemovalSchema` 的静态方法建别名（用 Jackson 解析和重写 JSON，键的顺序保持不变）；H2 里 `CAST(x AS CHAR)` 是定长 1 个字符，测试换成 `VARCHAR`。真实 MySQL 上重写后键的顺序由 MySQL 决定，可能与原文不同。
- 过程修正两处：别名类第一版是包内可见，H2 反射调用时报不可访问，改为公开类；第一版按 `id` 排序的期望值把 `bad` 行的位置写错，改为按 `a`、`b`、`bad`、`c`。

### T-04：岗位（v1.1 已实施，v2.0 保留）

- 描述与目标：`AgentConfiguration.position`（可选）；选项接口返回岗位字典；保存时填了才校验；工位指引的岗位说明段；`agent.chat.context` 升 v6；恢复 22 条岗位字典。
- 输出：与 v1.1 相同；v2.0 里 `AgentConfiguration` 的构造器变化后，相关测试里的构造调用跟着改，逻辑不变。
- 验收条件：AC-05、AC-06、AC-10，同 v1.1。

状态及真实结果：v1.1 实施，v2.0 随全量回归重新验证通过（2026-12-22）。

- `AgentWorkbenchServiceTest` 的两个岗位用例、`AgentOptionsServiceTest` 5 项（含岗位选项）、`AgentWorkspaceServiceTest` 11 项（含 3 个岗位说明段用例）、`AgentGenericEmployeeMigrationTest` 2 项（字典恢复与可重复性；模板升 v6、校验和、去掉占位后与 v5 逐字相同）、`PromptTemplateMigrationConsistencyTest` 5 项，全部通过。
- 模板：v5 1526 字符，SHA-256 `50e6f635…51c3`，与运行库校验和一致；v6 1544 字符，只在「员工描述（」之前多了 `${positionSection}`，SHA-256 `eb08e162…cc32`。

### T-05：两处业务线判定对齐 `allowsScope`（v1.1 已实施，v2.0 保留）

- 描述与目标：`CollaborationAccess.member`、`PatrolExecution.enqueue` 对空业务线的员工放行，有明确业务线的不变。
- 输出：与 v1.1 相同（两处各一行改为 `allowsScope`；`enqueue` 包内可见；`CollaborationScopeAlignmentTest` 5 项）。
- 验收条件：AC-07，同 v1.1。

状态及真实结果：v1.1 实施，v2.0 随全量回归重新验证通过（2026-12-22）。`CollaborationScopeAlignmentTest` 5 项通过（存储、授权与对话服务用 mock）。真实 MySQL 上的协作链路没有运行。

### T-06：前端类型、保存接口函数与纯逻辑模块

- 描述与目标：`AgentConfiguration` 类型去掉三个属性，`AgentDefinition` 去掉 `alertWebhook`，`saveAgent` 不再传预警地址；`agentModelChoice.ts` 增加业务线的选项与列表文案，并补单测。
- 输入：Design §2 `businessLineText` 代码示意；`src/types/agent.ts`、`src/api/agent.ts`；`src/constants/businessLine` 的 `businessLineLabel`。
- 输出：`src/types/agent.ts`（六个属性；`AgentDefinition` 七项）、`src/api/agent.ts`（请求体 `{ expectedVersion, configuration }`）、`src/views/agent/agentModelChoice.ts`（新增 `BusinessLineScopeOption`、`businessLineScopeOptions`、`businessLineText`，引入 `businessLineLabel`）、`tests/agent-model-choice.test.mjs`（改用 `loadTsModule` 加载带相对依赖的模块，4 项 → 7 项）。
- 前置依赖：统一确认。
- 允许修改范围：上述文件。
- 明确不修改范围：表单组件与页面（T-07）；`AgentOptions` 的结构。

验收条件：

- [x] 条件 1：`saveAgent` 的请求体只有 `expectedVersion` 与 `configuration`。
- [x] 条件 2：`businessLineText` 对未限定返回「不限」；多条同业务线的只出一次；显示「名称（编码）」；业务线不在启用列表里时显示编码；顺序与入参一致。（AC-08 的文案规则，含边界）
- [x] 条件 3：模型选项与岗位名称翻译的既有 4 项用例不变。

计划验证方式：`/opt/homebrew/bin/node`（22.x）运行 `node --test tests/*.test.mjs`。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

- `tests/agent-model-choice.test.mjs` 7 项通过：原 4 项不变；新增「业务线下拉：启用的每条业务线的每个环境一项，值是「业务线编码/环境」，显示「名称（编码） / 环境」」（含没有名称的业务线只显示编码、未加载时为空数组）、「员工列表的业务线文案：去重后的「名称（编码）」，顺序跟随员工配置」、「未限定显示「不限」，业务线已不在启用列表里时按编码显示」。
- 全量 `node --test tests/*.test.mjs` 在 Node 22.22.0 下 213 项通过（基线 206 + 7）。

### T-07：前端表单、配置页文案、列表与组织关系页文案

- 描述与目标：表单渲染 名称、岗位、业务线、描述、模型 五项；列表的「授权」列改为「业务线」；配置页与组织关系页的文案改为「业务线」。
- 输入：T-06；Design §2 表单流程、提交换算表、业务线；`agentPresentation.ts` 的 `scopeKey`、`scopesFromKeys`。
- 输出：`AgentConfigForm.vue`（五项；`defaults()` 只有六个属性；业务线多选用 `selectedScopes`，保存时换回 `scopes`）、`AgentSettingsView.vue`（注释与提示）、`AgentWorkbenchView.vue`（「岗位」列后加「业务线」列，原「授权」列删除）、`AgentOrganizationView.vue`（一段说明与两处标签）、`agentOrganization.ts`（三处注释）。
- 前置依赖：T-06。
- 允许修改范围：与计划一致（另含 `agentOrganization.ts` 的三处注释，计算逻辑没有改）。
- 明确不修改范围：`AgentConfigDialog.vue`（外壳与保存按钮不变）；组织关系页任务表的「范围」列；对话页；协作平台页面里的「授权范围」（那是协作授权，不是员工的业务线）。

验收条件：

- [x] 条件 1：创建抽屉与配置页的表单只有五项，业务线一项的标签是「业务线」，占位「可选；留空表示不限业务线」；没有预警级别、预警方式、预警机器人、并行轮次。（AC-01）
- [x] 条件 2：业务线可多选、可搜索、可清空；不选也能保存。（AC-03）
- [x] 条件 3：新建保存的请求体符合 AC-03；编辑保存的请求体符合 AC-04。
- [x] 条件 4：员工原有的业务线不在选项里时，编辑后保存仍原样回传。
- [x] 条件 5：列表的「岗位」列与「业务线」列符合 AC-08；配置页提示与组织关系页三处文案符合 Design 业务线文案表。（AC-08、AC-15）

计划验证方式：`vue-tsc --noEmit -p tsconfig.app.json`、`tsc --noEmit -p tsconfig.node.json`；只启动前端开发服务做页面验证，保存请求在浏览器内拦截。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

- `vue-tsc --noEmit -p tsconfig.app.json` 退出码 0，`tsc --noEmit -p tsconfig.node.json` 退出码 0（最后一次在全部改动之后执行）。
- 页面验证见 T-08 的验证记录。
- 前端检索：`src/views/agent` 里给人看的文案不再有「业务范围」「授权范围」「不限范围」「个范围」；剩下的是协作平台页面（`CollaborationControls.vue`、`CollaborationSetup.vue`、`OrganizationChanges.vue`）里指协作授权的「授权范围」，不属于本需求的范围。`maxConcurrentRuns`、`alertLevel`、`alertChannels`、`alertWebhook` 在 `src` 与 `tests` 里没有命中。

### T-08：验证、证据回填、文档同步与迭代日志补记

- 描述与目标：核对全部验收条件，把证据写回本文件；同步前端架构文档；整理工作台迭代日志补记。
- 输入：T-01~T-07；Proposal §3。
- 输出：本文件的证据和 §6 的迭代日志补记；`workhub-web/docs/frontend-architecture.md` 配置页条目（`:201`）与文末的 REQ-33693caf 记录（按 v2.0 改写）。
- 前置依赖：T-01~T-07。
- 允许修改范围：本文件；`workhub-web/docs/frontend-architecture.md`；三份需求文档。
- 明确不修改范围：业务代码（验证中发现问题在对应任务里修，见各任务的过程记录）。

验收条件：

- [x] 条件 1：AC-01~AC-15 逐条有验证结果，或写明未验证的原因。
- [x] 条件 2：前端架构文档与 v2.0 的实现一致。

状态及真实结果：已实施，自验通过，待评审（2026-12-22）。

后端回归（最终代码状态）：

- 命令：`mvn -o -q -pl workhub-service -am test`（离线，不下载依赖），退出码 0，2026-12-22 14:10 结束。
- 结果：248 个测试类、1986 个用例，0 失败、0 错误、19 项跳过（需要专用环境的用例，按注解跳过）；报告文件全部由这次运行生成。
- 与本次直接相关的测试类：`AgentConfigurationTest` 2、`AgentAlertConfigRemovalMigrationTest` 2、`AgentReportToolServiceTest` 1、`AgentRunNotifierTest` 11、`AgentWorkbenchServiceTest` 27、`PatrolAlertRoutingTest` 12、`AgentOrgTasksTest` 21、`AgentOrganizationServiceTest` 15、`AgentOptionsServiceTest` 5、`AgentWorkspaceServiceTest` 11、`AgentGenericEmployeeMigrationTest` 2、`CollaborationScopeAlignmentTest` 5、`AgentScheduleDispatcherTest` 10、`AgentConversationServiceTest` 16、`AgentChatExecutionServiceTest` 21、`IterationTicketServiceTest` 18、`SignalDispatchServiceTest` 18、`PatrolTaskServiceTest` 16、`PatrolReconcileServiceTest` 15、`PromptTemplateMigrationConsistencyTest` 5，全部通过。
- 没有运行：`workhub-bootstrap` 的测试模块（协作平台的 MySQL 集成测试、压测等都在那里，需要专用合成库）。

合入前补跑的全部模块回归（变基到 `main` 之后的代码，见 §7）：

- 命令：仓库根目录 `mvn -o -q test`，退出码 0，2026-12-22 14:31–14:33。
- 结果：`workhub-service` 248 个测试类 1986 项（跳过 19）、`workhub-bootstrap` 103 项（跳过 50，需要专用合成库的用例按注解跳过）、`workhub-mcp-server` 115 项、`workhub-controller` 117 项，合计 2321 项，0 失败、0 错误。
- 14:08–14:10 的那次回归只跑了 `workhub-service` 及其上游模块；这次补上了依赖 `workhub-model` 的控制器、MCP 服务与启动模块，它们都编译通过。`workhub-controller` 的报告目录里有两份 23 天前的旧报告（`AgentVerificationReadControllerTest`、`AgentToolControllerTest`），对应的测试类已不存在，没有计入。

页面验证（2026-12-22，本机；只启动了前端开发服务 `vite --host 127.0.0.1 --port 9091`，分支 `feature/agent-generic-config-33693caf` 的代码；内置浏览器里把 `XMLHttpRequest` 换成页面内的替身，对 `/api/**` 返回固定数据：登录与当前用户（含 `agent:org:view` 等权限）、员工选项（5 条接入配置，含 1 条停用、1 条没配默认模型；3 条业务线，其中 1 条有两个环境；3 个岗位）、4 个员工、定时、组织关系；保存请求只记录请求体并返回固定结果，没有发出；本机后端没有启动，运行库没有任何写入）：

| 步骤 | 操作 | 结果 | 对应 |
| --- | --- | --- | --- |
| V1 | 进入 `/agents` | 列头为 Agent、岗位、业务线、模型、状态、操作；业务线列依次为「保费分期（BL000001）」「不限」「账单管理（BL000002）」（同一条业务线的两个环境只出一次）「BL000099」（业务线不在启用列表里，按编码显示）；岗位列「运维」「—」「项目管理」「REMOVED」 | AC-08 |
| V2 | 点「创建 Agent」 | 抽屉表单依次为 名称（必填）、岗位（占位「可选；说明员工的岗位类别」）、业务线（占位「可选；留空表示不限业务线」）、描述（必填）、模型（必填）；抽屉里没有「预警」「并行」「业务范围」「授权」字样 | AC-01 |
| V3 | 展开「业务线」下拉 | 4 项：`保费分期（BL000001） / PROD`、`账单管理（BL000002） / PROD`、`账单管理（BL000002） / UAT`、`消费分期（BL000004） / PROD`；截图确认两条已选的以标签显示、选项高亮 | 设计 §2 业务线 |
| V4 | 空表单点保存；只填名称与描述后点保存 | 分别提示「请填写名称」「请选择模型」，都没有发出保存请求 | AC-01、AC-03 |
| V5 | 选岗位「运维」、模型 `glm-5.4`，不选业务线，保存 | 请求体 `{"expectedVersion":null,"configuration":{"name":"通用巡检助手","description":"负责各业务线的日常巡检并输出报告","providerConfigId":3,"model":null,"scopes":[],"position":"OPS"}}`；再建一个并选「账单管理（BL000002） / PROD」「账单管理（BL000002） / UAT」，请求体里 `scopes` 是这两项、`position` 为 null；两次都提示「Agent 已创建，启用后即可对话」 | AC-03 |
| V6 | 打开 `/agents/agent-ops/settings`（1 条业务线、岗位 OPS），只改描述后点「保存配置」 | 表单五项，业务线显示标签「保费分期（BL000001） / PROD」；请求体 `expectedVersion:4`，`scopes:[{BL000001,PROD}]`、`position:"OPS"`、`providerConfigId:3`、`model:null`，只有描述变了；提示「Agent 配置已保存」 | AC-01、AC-04 |
| V7 | 在同一页去掉业务线后保存；再选回同一条后保存 | `scopes:[]`、`expectedVersion:5`；选回后 `scopes:[{BL000001,PROD}]`、`expectedVersion:6` | AC-04 |
| V8 | 打开 `/agents/agent-legacy/settings`（单独指定过模型、业务线已停用、岗位已删除）后点保存 | 模型下方有沿用提示与「改用默认模型」；岗位显示 `REMOVED`，业务线显示 `BL000099/PROD`；请求体里 `model:"glm-5.3"`、`scopes:[{BL000099,PROD}]`、`position:"REMOVED"` 原样回传 | T-07 条件 4 |
| V9 | 打开 `/agents/organization?agentId=agent-ops`（两条下属关系） | 说明为「…关系不改变员工自身的业务线；…」；下属行显示「业务线 消费分期（BL000004）/PROD」和「业务线 消费分期（BL000004）」加标签「不在该员工当前的业务线里」；页面上没有「授权范围」字样 | AC-15 |

- 六次保存请求的请求体都只有 `expectedVersion` 与 `configuration` 两个键，`configuration` 都只有 `description`、`model`、`name`、`position`、`providerConfigId`、`scopes` 六个键。
- 浏览器操作限制：内置浏览器里模拟的点击与按键没有落到页面元素上（与 REQ-58962666、v1.1 的验证记录一致），输入、选择与保存都是在页面内触发 `input` 事件和元素的 `click()` 完成的；页面间跳转用 `history.pushState` 加 `popstate`，避免整页重载丢掉接口替身。组织关系页的权限 `agent:org:view` 第一版固定数据里漏了，页面没有渲染，补上后重新验证。
- 验证结束后清除了该站点在浏览器里的 `workhub_*` 本地存储，关闭了标签页，停掉了前端开发服务。没有执行 `npm run build`（会重写 `dist/`），只跑了其中的类型检查部分。

验收条件汇总：

| 编号 | 结果 | 证据 |
| --- | --- | --- |
| AC-01 | 通过 | V2、V6 |
| AC-02 | 通过 | `tests/agent-model-choice.test.mjs`（v1.1 的 V3 页面记录仍然适用，模型下拉逻辑未改） |
| AC-03 | 通过 | V4、V5 |
| AC-04 | 通过 | V6、V7 |
| AC-05 | 通过 | `AgentWorkbenchServiceTest` 两个岗位用例 |
| AC-06 | 通过（H2 迁移测试与选项单测）；真实 MySQL 上由 Flyway 执行后待核对 | `AgentGenericEmployeeMigrationTest`、`AgentOptionsServiceTest` |
| AC-07 | 通过（纯单测）；真实 MySQL 上的协作链路未运行 | `CollaborationScopeAlignmentTest` |
| AC-08 | 通过 | V1、`tests/agent-model-choice.test.mjs` |
| AC-09 | 通过 | 后端全量回归（248 / 1986 / 0 失败）、前端类型检查与单测（213） |
| AC-10 | 通过（单测）；部署后用工位里的 `AGENTS.md` 待核对 | `AgentWorkspaceServiceTest`、`AgentGenericEmployeeMigrationTest` |
| AC-11 | 通过 | `AgentConfigurationTest`、`AgentWorkbenchServiceTest.configurationCarryingTheRemovedKeysStillLoadsAndSaves`、`alertWebhookIsNoLongerPartOfTheEmployee`；主代码检索 |
| AC-12 | 通过（H2 迁移测试）；真实 MySQL 上由 Flyway 执行后待核对 | `AgentAlertConfigRemovalMigrationTest` |
| AC-13 | 通过 | `AgentRunNotifierTest` 11 项 |
| AC-14 | 通过 | `AgentReportToolServiceTest` |
| AC-15 | 通过 | 前端检索与 V1、V2、V9；后端四条文案与 `AgentOrgTasksTest`、`AgentOrganizationServiceTest` 的断言 |

未验证项：

- 两条迁移在真实 MySQL 上的执行、部署后 `GET /api/agents/options` 实际返回的 22 条岗位、`pm_agent_definition` 的列与两张表里的 JSON，都要等本需求部署、后端重启之后核对。本会话没有启动后端，也没有执行迁移。
- 协作平台的 MySQL 集成测试（`CollaborationMysqlTest`、`PatrolRuntimeMysqlTest` 等）没有运行，两处业务线判定只有纯单测覆盖，`PatrolEvidence` 的 ALERT 阈值没有在本机执行过。
- 工位指引的岗位说明段只验证了渲染函数与模板，没有在真实的 CLI 轮次里看工位 `AGENTS.md`。
- 通报只走策略的行为只验证了 `AgentRunNotifier` 的单测；部署后第一次巡检结束时通报审计里应只有 `routed=true` 的 `NOTIFIED`，待核对。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01~AC-15 由 T-01~T-07 实施、T-08 验证。
- Design 接口/数据/非功能约束是否均有承接：契约由 T-01、T-04、T-06 承接；迁移由 T-03、T-04；授权对齐由 T-05；岗位说明段由 T-04；通报只走策略由 T-02；文案由 T-01、T-07；文档更新由 T-08。
- 未覆盖项及原因：见 T-08 的「未验证项」。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-08 产出，见 §6。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v2.0](proposal.md)、[Design v2.0](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：
  - 2026-12-22，需求发起人在当前会话对 Proposal、Design、Tasks v1.0 选择「确认，按此实施」，范围是：表单收成四项；后端岗位字段与字典迁移；两处范围判定改为 `allowsScope`；列表加「岗位」列；新建不预选模型；编辑时业务范围保持原值。
  - 同一轮，需求发起人对「岗位是否影响运行」选择「也写进提示词」。这是对 v1.0 默认值的变更，据此升为 v1.1：新增工位指引的岗位说明段、`agent.chat.context` 升 v6、验收条件 AC-10。
  - 2026-12-22，v1.1 实施完成后，需求发起人指出：要从 Agent 上删除预警级别、业务范围、预警方式、预警机器人、并行轮次这些设计，而不是保留默认值，并要求评估影响。评估只读完成并汇报（§5）。
  - 2026-12-22，需求发起人看了影响评估后定下三点：① 业务范围保留，文案改为「业务线」；② 预警级别、预警方式不配置在员工级别，巡检员工按通报策略里配置的来，员工如何向创建人预警不在此次范畴；③ 巡检相关功能与数字员工是两个体系，数字员工可以是巡检员，但面向整个公司。据此升为 v2.0。
  - 2026-12-22，需求发起人对 v2.0 规格（Proposal、Design、Tasks）回复「确认改吧」。确认的范围是 v2.0 全部内容，包括实施方判断的三点：预警机器人与并行轮次一并删除；没有策略覆盖的发现不再有员工级兜底；「业务线」改名在数字员工模块内统一（表单、员工列表、组织关系页三处、后端四条报错）。
- 实施期间对设计的细化（不改变范围、关键方案与验收条件，详见 Design §6）：
  1. v1.1 的五项细化在 v2.0 里继续有效。
  2. 迁移测试在 H2 上为三个 JSON 函数建别名，并把 `CAST(… AS CHAR)` 换成 `VARCHAR`；迁移原文不变。
  3. 报告提交工具的返回说明抽成 `AgentReportToolService.note(boolean)`，用单测固定文案。
  4. `agentOrganization.ts` 的三处注释随界面文案改为「业务线」，计算逻辑没有改。
- 未授权的事项：部署、执行迁移、修改运行库数据没有授权，也没有做。提交、合入 `main` 与推送已由需求发起人于 2026-12-22 指示「合并推送到main」，事实见 §7。

## 5. 确认前准备记录

此阶段没有修改业务代码、没有创建分支，只做了不依赖确认结论的准备。

- 需求澄清（2026-12-22，会话内）：
  - 需求发起人先要求把创建 Agent 表单的「AI 接入」文案改为「模型」，并询问系统可用模型是否就是接入配置。核对后说明：下拉列的是接入配置（通道），API 还是 CLI 是通道的类型，每条带一个默认模型；表单另有手输的「模型」。随后需求发起人明确：不要选通道，直接用接入配置里配好的。
  - 需求发起人追加：不再选择业务范围、预警级别、预警方式、并行轮次（由具体任务约束，如巡检的通报策略）；增加岗位，非必选。
  - v1.1 实施后，需求发起人要求把这五项从 Agent 的设计里删除而不是保留默认值，并评估影响；看完评估后定下 §4 里 v2.0 的三点。
- 运行库只读查询（WorkHub MCP `run_readonly_query`，目标 `bl000012-prod-db-10-10-116-32-3306`，只读档）：
  - `ai_provider_config`：3 条，均为启用的 CLI 通道。id 1「Codex CLI通道」默认模型 `gpt-5.6-sol`，命令是本机 Mac 路径；id 3「先行通-GLM CLI通道」默认模型 `glm-5.4`；id 4「本机 Windows ZCode（黑盒测试） CLI通道」默认模型 `new-provider/glm-5.3`，2026-12-05 创建后未修改。10 个员工全部绑定 id 3。
  - 影响评估阶段的查询（数据见 Design §1）：`pm_agent_definition` 的业务线、预警取值与配置 JSON 的键；`pm_agent_run` 318 条及其旧键；`ops_patrol_notify_policy` 1 行；`ops_patrol_task` 按触发类型与业务线的分布；`ops_patrol_signal_config` 1 行（全部业务线 / PROD，没有绑定员工）；`pm_agent_org_relation` 7 行（「业务线巡检负责人」到 7 个巡检助手的下属关系，各限定一条业务线，与助手的业务线一致）；`pm_agent_audit` 的通知审计分布。
  - 查询过程中的差错：把 `modify_time` 误写成 `update_time`、把员工表误写成 `agent`、把审计列误写成 `target_type`/`payload_json`，各报错一次后改正；带 `REPLACE()`、`CASE WHEN` 的两条只读查询被 MCP 的关键字校验拒绝，改写后通过；预警地址相关的列被脱敏，改用聚合函数取计数。没有写入。
- 代码只读核对（影响评估阶段）：员工业务线的全部读取点（后端主代码 17 个文件、前端 6 处）；预警三项与并行轮次的读取点；定时巡检链路对员工业务线的四处依赖；通报路由、协作平台效果登记、报告提交工具说明里对预警配置的引用；改造前表单的业务范围写法；历史上清配置旧键与删列的迁移写法。
- 反序列化的默认行为（2026-12-22，只读核实）：离线导出 `workhub-service` 的类路径（Spring Boot 4.0.5、`jackson-databind` 3.1.0），在仓库外用默认配置的 `JsonMapper` 读一个带旧键、缺 `position` 的记录类型：未知键被忽略，缺的组件读出 null，未设置岗位时写出 `"position":null`；`FAIL_ON_UNKNOWN_PROPERTIES` 默认关闭。应用配置里的 `spring.jackson` 只设了时区与日期格式。探针文件已删除，仓库没有任何改动。
- 前端基线（`workhub-web` `main` 07f7d17）：`vue-tsc --noEmit -p tsconfig.app.json` 退出码 0；`tsc --noEmit -p tsconfig.node.json` 退出码 0；`/opt/homebrew/bin/node`（22.22.0）运行 `node --test tests/*.test.mjs`，206 项全部通过。
- 环境：本机 9091（前端）与 8080（后端）在 v1.1 页面验证前均未响应；页面验证只启动过前端开发服务，验证后已停掉。

## 6. 现状与迭代日志补记（待入库）

工作台文档以数据库为准，当前会话没有加载 WorkHub MCP 的文档工具；以下内容待需求发起人评审后入库。

入库内容（状态由需求发起人确定，这里不写「已完成」）：

- 2026-12-22｜REQ-33693caf 数字员工配置简化为通用员工｜工作台（BL000000）｜分支 `feature/agent-generic-config-33693caf`（`workhub-web` 与 `workhub-server`），已提交、合入 `main` 并推送（见 Tasks §7），未部署。
- 迭代日志（2026-12-22，数字员工配置简化为通用员工 REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0，分支 `workhub-web` 与 `workhub-server` 的 `feature/agent-generic-config-33693caf`，开发完成、已自验，已提交、合入 `main` 并推送（见 Tasks §7），未部署、迁移未执行）：

- 数字员工的配置只有 名称、岗位（可选）、业务线（可选，留空表示不限）、描述、模型 六项，创建与配置表单也是这五项。「模型」逐条列出各接入配置配好的默认模型，选中即绑定该接入配置并跟随它的默认模型；不再选通道，也不再手输模型。业务线是一条业务线在一个环境里算一项，数据结构不变；界面上的叫法统一为「业务线」（原「业务范围」「授权范围」），员工列表的「授权」列改为「业务线」列。
- 预警级别、预警方式、预警机器人、并行轮次从数字员工上删除：配置模型、保存接口、响应、`pm_agent_definition.alert_webhook` 列、表单都不再有它们。数字员工与巡检是两个体系：员工可以是巡检员，也可以是其他岗位；轮次结束后对报告发现的通报只由巡检的通报策略决定，没有策略覆盖的发现不再有员工级兜底。按运行库当前数据（一条全局默认策略覆盖全部业务线 PROD 的 P0–P2）通报结果不变；员工级通知自 2026-12-21 下午起已不再触发。
- 岗位加回为可选字段：后端 `AgentConfiguration.position`、选项接口返回岗位字典 `agentPosition`、保存时填了才校验；设置了岗位的员工，工位指引在身份句之后多一段「岗位：{名称}。按该岗位的常规职责口径判断该做什么、怎么交付；与员工描述不一致时以员工描述为准。」；未设置时逐字不变。
- 协作平台成员校验（`CollaborationAccess.member`）与巡检派发入队（`PatrolExecution.enqueue`）对空业务线的员工改为按「不限」放行，与其余链路的 `allowsScope` 同口径；有明确业务线的员工行为不变。
- 迁移两条：`V20261222_100000__agent_generic_employee.sql`（恢复被 REQ-e9ff9caf 软删的 22 条岗位字典，`agent.chat.context` 升到 v6）；`V20261222_110000__agent_employee_without_alert_config.sql`（清掉员工定义与运行快照配置里的 `maxConcurrentRuns`、`alertLevel`、`alertChannels`，删除 `alert_webhook` 列）。
- 发布顺序：后端先于前端。旧页面多带的旧键被新后端忽略；前端先发而后端未发时岗位选不了、缺失的预警字段被旧后端归一化为默认值。迁移只在应用启动时由 Flyway 执行；部署后核对：`SHOW COLUMNS FROM pm_agent_definition LIKE 'alert_webhook'` 为空，两张表里带旧键的行数为 0，`agentPosition` 字典 22 条在用，`agent.chat.context` 为 v6，第一次巡检结束后的通报审计里只有 `routed=true` 的 `NOTIFIED`。代码回退时需补回 `alert_webhook` 列（旧代码的查询引用这一列）。
- 未处理：员工如何向创建人预警不在本次范畴（需求发起人明确）；「本机 Windows ZCode（黑盒测试） CLI通道」是一条遗留的测试接入配置，仍处于启用状态，会出现在模型下拉里，是否停用由需求发起人决定；范围（轮次范围）为空的轮次提交含发现的报告时不通报（与 v2.0 之前不限范围的员工一致）。

## 7. 提交与合入 main（2026-12-22）

2026-12-22 需求发起人看过实施汇报后指示「合并推送到main」。

**合入前的核对。** `git fetch origin` 之后：`workhub-server` 的本地 `main` 与 `origin/main` 都是 62120bc5，比本分支的基线 023fc316 多 5 个提交（REQ-f5c2ebde 业务线列表查询改为登录即可访问，改的是 `ProjectController`、它的测试和归档文档），与本需求改动的 57 个文件没有交集；`workhub-web` 的 `main` 与 `origin/main` 都是 07f7d17，与本分支的基线相同。

**提交。**

- `workhub-server`，分支 `feature/agent-generic-config-33693caf`：`9d8f54ec`「feat(agent): 数字员工配置简化为通用员工：岗位、模型与业务线，删除预警与并行轮次（REQ-33693caf）」，57 个文件（49 个修改、8 个新增路径）。随后变基到 `main`（62120bc5）之上，成为 `f24aacbf`，内容不变（与 `main` 的差异仍是 57 个文件，+1180、−619）。变基前工作区干净，`git diff --check` 没有空白问题。
- `workhub-web`，分支 `feature/agent-generic-config-33693caf`：`1578228`「feat(agent-web): 数字员工配置简化为通用员工：表单改为名称、岗位、业务线、描述、模型（REQ-33693caf）」与 `691b1f2`「docs(agent-web): 同步数字员工配置简化为通用员工的前端文档（REQ-33693caf）」。

**合入后的回归。** `workhub-server` 变基后在仓库根目录对全部模块执行 `mvn -o -q test`（14:31–14:33，退出码 0）：2321 项，0 失败、0 错误（分模块数字见 T-08）。`workhub-web` 合入前在待合入的代码上重跑 `vue-tsc`、`tsc`（退出码都是 0）与 `node --test tests/*.test.mjs`（213 项通过）。合并后的文件树与各分支末端相同，没有另跑。

**合入与推送。**

- `workhub-web`：`main` 在分支建立后没有前进。在主检出用 `--no-ff` 合入，合并提交 `b119613`，合并信息「merge: 合入 数字员工配置简化为通用员工（REQ-33693caf）」。2026-12-22 14:34 推送 `07f7d17..b119613`，推送后本地 `main` 与 `origin/main` 一致。
- `workhub-server`：分支变基到 `main` 之后 `main` 没有再前进，合并后的文件树与分支末端相同（都是 `3ccab693` 的内容）；全部模块的回归在归档提交之前执行，归档提交只增加文档。在主检出用 `--no-ff` 合入，合并提交 `408466bd`，合并信息「merge: 合入 数字员工配置简化为通用员工：岗位、模型与业务线，删除预警级别、预警方式与并行轮次（含规格归档）（REQ-33693caf）」。2026-12-22 14:36 推送 `62120bc5..408466bd`（61 个文件：57 个代码与测试文件、3 份归档规格、归档索引 `README.md`），推送后本地 `main` 与 `origin/main` 一致。
- 这段补记本身所在提交随后的合入与推送（`main`）不再另记。
- 功能分支没有推送到远端，与两个仓库以往的做法一致（远端只有 `main`）。

**归档。** 按本仓库归档指引的规则（需求合入 `main` 时复制到这里），把文档缓存里的三份规格复制到 `workhub-server` 的 `docs/研发规范/SDD/归档/REQ-33693caf-ade8-4996-a2bd-d7dfb433e0c0-数字员工配置简化为通用员工/`，并在该目录的 `README.md` 登记，作为本分支上的提交 `3ccab693`（提交说明以「docs(sdd): 归档」开头）。

**没有做的。**

- 规格、证据与迭代日志入工作台文档库（数据库）：本会话的 WorkHub MCP 只有只读工具，没有写入入口；入库内容见 §6。
- 工作台现状文档：本会话没有读取文档的工具，没有核对。本次改动涉及数字员工的配置项、员工级通报与预警地址列，现状文档里如果有相关描述，入库时需要一并更新。
- 部署与迁移执行：没有部署，两条迁移没有执行。
- 验收条件的勾选：T-01~T-08 的条件已按自验结果勾选，评审由需求发起人完成。

## v2.1 补充：数字员工列表精简（2026-12-22）

T-09 对应 [Proposal v2.1](proposal.md) 和 [Design v2.1](design.md)，沿用本需求编号及工作台（BL000000）归属。本轮仅改 `workhub-web` 的 `feature/agent-generic-config-33693caf` 分支。

- 2026-12-22，需求发起人在当前会话回复“确认”，统一确认 Proposal、Design、Tasks v2.1。移除数字员工列表的模型与业务线（原授权）两列，保留表单和权限。
- 实施计划：确认后修改列表、清理列专用逻辑，更新相关用例与前端架构说明。无需更改后端。
- [x] AC-08 列表仅保留 Agent、岗位、状态、操作，岗位空值仍显示「—」。已在 `tests/agent-model-choice.test.mjs` 增加列名及顺序检查。
- [x] AC-16 使用 Vue 编译器及服务端渲染核验列表组件，模拟接口、权限与 Element Plus 组件。四组场景验证了列定义、岗位空值、操作权限、空列表、行点击跳转和分页参数。核对代码差异，创建与配置共用的 `AgentConfigForm.vue` 仍有业务线及模型字段，接口与权限逻辑未改。
- 2026-12-22 本地自验通过。`node --test tests/*.test.mjs` 通过 212 项，失败及跳过均为 0。`vue-tsc --noEmit -p tsconfig.app.json`、`tsc --noEmit -p tsconfig.node.json`、Vite 生产构建（内存输出）及 `git diff --check` 均通过。未做浏览器实测，未部署。
- 迭代日志补记（待入库）　2026-12-22 工作台前端数字员工列表移除模型、业务线（原授权）两列，配置和授权逻辑保持不变。已同步 `workhub-web/docs/frontend-architecture.md`。当前 MCP 未提供工作台文档读写工具，现状与迭代日志未在文档库核对或更新，本轮规格和证据暂存于本地需求目录。
- 2026-12-22，需求发起人要求“合并到main”。`workhub-web` 提交 `2e272d2` 已合入本地 `main`，合并提交 `704c18a`，合并前本地及远程主线均为 `b119613`。合并后的文件树与 `2e272d2` 一致，复跑 212 项测试、两项类型检查、Vite 内存构建与差异格式检查均通过。本轮未推送、未部署。`workhub-server` 仅同步本需求三份规格的归档副本。

## v2.2 补充：模型下拉框只显示模型名（2026-12-22）

T-10 沿用本需求编号及工作台（BL000000）归属。拟从 `workhub-web` 的 main（704c18a）创建 `codex/agent-model-label-33693caf`，仅修改共用表单、选项逻辑、对应测试和前端说明。

- 2026-12-22，需求发起人要求“同名模型也只显示一行，先确定选哪个接入”。已据此修订 [Proposal v2.2](proposal.md)、[Design v2.2](design.md) 和 Tasks v2.2，待统一确认接入选择规则与本轮规格。
- [ ] AC-02 核验展开、选中、按模型名搜索和禁选显示。
- [ ] AC-17 核验去重、同名接入选择、顺序变化、全部停用与缺失占位。
- [ ] AC-18 核验编辑时保留原绑定、停用重选及历史自定义模型，运行相关测试及类型检查。
- 实际结果：v2.2 草案已暂停，未实施，后续由 v2.3 取代。

## v2.3 补充：数字员工直接选择模型和推理强度（2026-12-22）

工作台（BL000000）沿用本需求编号。v2.2 于需求发起人要求暂停后未实施。根据本轮截图及“不要AI接入，直接选择模型和推理强度”调整为 v2.3，已从两仓本地 main 创建 `codex/agent-model-reasoning-33693caf` 分支。

- 2026-12-22 需求发起人回复“确认，按这版实施”，统一确认 [Proposal v2.3](proposal.md)、[Design v2.3](design.md) 和 Tasks v2.3。两个下拉框，同名模型去重，按模型和强度自动匹配，优先原接入，否则取可用最小 ID。既有员工未改设置时保持原样。
- [x] T-11　`AgentConfigurationModelsControllerTest`、`AgentConfigurationModelServiceTest` 和 `AgentOptionsServiceTest` 覆盖查询权限、目录并发与部分失败、同名去重、匹配顺序、失效及刷新（AC-19 至 21）。
- [x] T-12　`AgentWorkbenchServiceTest`、`AgentConversationServiceTest`、`AgentChatExecutionServiceTest` 和 `DefaultAiGatewayClientTest` 覆盖模型与强度保存、旧员工、版本冲突、会话覆盖、CLI 和 API 快照、API 强度透传（AC-21、22）。
- [x] T-13　创建和配置页共用 `AgentConfigForm.vue`，更新类型、接口、对话默认值回显、`tests/agent-model-choice.test.mjs` 和前端架构说明。使用内置浏览器和模拟接口核对真实 Vue 与 Element Plus 表单。选中 glm-5.4 后为 max，切换样例模型后为 medium 且只有 low、medium 可选，无档位时显示“默认”且禁选。新建提交空接入 ID，编辑只改描述保留原 ID、完整模型标识及 high（AC-19 至 22）。
- [x] T-14　2026-12-22 前端 `node --test tests/*.test.mjs` 共 214 项通过，类型检查和 Vite 内存生产构建通过。后端最初因沙箱限制 Mockito 无法附加测试 JVM，改用沙箱外离线测试。更新旧配置字段数量断言并验证历史推理强度为空，最终 Maven 运行 18 个相关测试类，186 项通过，无失败或跳过。两仓 `git diff --check` 均通过。
- 迭代日志补记（待入库）　数字员工可以直接选择模型和推理强度，后台按组合匹配接入。同名只列一次，既有员工未修改模型设置时沿用原绑定。已完成本地开发和验证，未连接真实 AI 服务或业务库，未部署。当前工作台 MCP 无文档写入工具，规格和证据暂存本地，工作台现状与迭代日志未入库。
