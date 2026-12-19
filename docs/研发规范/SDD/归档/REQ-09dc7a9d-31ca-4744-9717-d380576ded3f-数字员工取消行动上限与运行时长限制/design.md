# Design：数字员工取消行动上限与运行时长限制（REQ-09dc7a9d-31ca-4744-9717-d380576ded3f）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 沿用 Proposal 的固定名称与编码，格式：`数字员工取消行动上限与运行时长限制（REQ-09dc7a9d-31ca-4744-9717-d380576ded3f）` |
| 涉及仓库与功能域 | 沿用 Proposal：`workhub-server` 负责配置契约、执行逻辑、额度预留与迁移，`workhub-web` 只负责配置表单与类型。额度预留涉及 `PatrolExecution`、`PeerRegistry`、`QuotaLedger` 三个类 |
| 所属项目或业务线 | 沿用 Proposal，格式：`工作台（BL000000）` |
| 对应 Proposal 版本 | v1.0、v1.1（均已确认） |
| 状态 | v1.0、v1.1 均已确认并实施，本地验证通过；未提交、未合入、未发布 |
| 当前事实核对环境、分支、时间 | 2026-12-18 23:35 CST，本机；工作树 `/Users/aslight/.zcode/worktrees/agent-run-limits-09dc7a9d/`，分支 `fix/agent-remove-run-limits`，基于 `workhub-server` `main@a87ad6bb`、`workhub-web` `main@5d103cf`（2026-12-18 晚别的会话合入了 REQ-2f35ccc2，起草期间的行号以合入后的代码为准重新核对） |

## 1. 现状与证据

- 当前流程、模块和代码位置（2026-12-18 在 `main@a87ad6bb` 上重新核对）：

| 生效点 | 位置 | 现状 |
| --- | --- | --- |
| 配置字段与入参校验 | `workhub-model/.../model/agent/AgentConfiguration.java:15-16`、`:34-38` | `@Min(1) @Max(200) int maxSteps`、`@Min(30) @Max(14400) int maxRunSeconds`；另有一个带这两项的兼容构造器 |
| 入队快照 | `AgentWorkbenchService.java:304-307` | 把员工配置连同这两项快照进轮次 |
| 步数上限 | `AgentRunStore.java:166`、`:196` | 发起模型调用、启动 CLI 前，`stepCount >= maxSteps` 即抛 `BudgetExceeded("Agent 行动步数已达上限")` |
| 时间预算 | `AgentRunStore.java:417-419`，调用点 `:110`、`:131`、`:139`、`:162`、`:192` | 取运行上下文、调用工具、续租检查、发起调用前，`elapsedMillis >= maxRunSeconds*1000` 即抛 `BudgetExceeded("Agent 运行时间预算已耗尽")` |
| 心跳超时中断 | `AgentExecutionCoordinator.java:121` | 心跳每 5 秒检查，请求停止或累计耗时达到预算就中断执行线程 |
| API 轮次时限 | `AgentChatExecutionService.java:157` | 单次模型调用超时取 `min(300, 预算 − 已耗时)` 秒 |
| CLI 轮次时限 | `AgentChatExecutionService.java:268-278` | 截止时间取 `min(剩余预算, 接入的调用超时)`，到点抛 `BudgetExceeded("CLI 运行时间预算已耗尽")` |
| 失联兜底 | `AgentRunStore.java:329-331` | 执行器失联且 CLI 进程无法探测时，调用意图登记超过 `maxRunSeconds + 600` 秒即按无结果收尾 |
| 协作额度预留 | `service/collaboration/PatrolExecution.java:137`；`service/collaboration/PeerRegistry.java:251`；`QuotaLedger.java:29-31` | 治理启用时本地派发 `quota.reserve(attempt, zone, config.maxRunSeconds())`，跨对端派发写死预留 15 秒；台账要求预留秒数大于 0 |
| 前端表单 | `workhub-web/src/views/agent/AgentConfigForm.vue:16`、`:27`、`:97-98`；`src/types/agent.ts:8-9` | 两个数字输入框和类型字段 |

- 当前接口、数据及配置：员工保存接口按 `AgentConfiguration` 接收和返回 JSON，两个键随 `pm_agent_definition.configuration_json` 保存，入队时快照到 `pm_agent_run.configuration_json`。
- 事实来源（路径、提交、环境或只读证据）：上表代码位置；存量 JSON 的键清理写法参照已应用的 `V20261110_130000__remove_agent_tool_layer.sql` 与 `V20261202_100000__agent_description.sql`（两张表都做过原地重写）。
- 目标系统当前实现证据及本次重新核对结果：
  1. 协作额度的结算侧 `PatrolEvidence.finish` 用 `run.elapsedMillis()` 折算实际秒数，与 `maxRunSeconds` 无关，本次不动。
  2. 步数计数（`step_count`、`incrementStep`）用于模型调用的请求与回执关联键（`step:N`），不是限制，本次不动。
  3. 同一员工串行只看执行中的轮次（`AgentMapper.findQueuedRunIds`，状态 `RUNNING`、`CANCELLING`），待确认的轮次不阻塞该员工的新轮次。
- 尚未核实的假设：没有直接查询已发布库，按代码路径推断所有经表单保存的员工定义都带这两个键。

## 2. 系统架构

- 总体方案和设计目标：只做删除，不引入新的配置项、开关或时限。员工配置去掉两个成员；执行链路上所有引用这两个成员的判断一并删除；唯一不能直接删空的下游（协作额度预留）改为不预留秒数。
- 主要流程、数据流和状态流：轮次状态机不变（排队、执行中、取消中、等待输入、等待资源、终态）。变化有三点：执行中的轮次不再因步数或耗时进入失败；CLI 轮次没有截止时间；失联待确认的轮次不再按时间收尾。
- 前端页面、交互与后端规则边界：前端只删两个输入框和类型字段，“并行轮次：同一员工串行”的说明行保留。后端负责忽略请求体里多出的两个键。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `AgentConfiguration` | 定义员工配置，不再含两项 | 忽略未知键（由 JSON 反序列化默认行为负责） | 保存接口入参与出参 | Jackson |
| `AgentRunStore` | 轮次领取、租约、回执、失联恢复；不再做预算校验 | 终止超时的轮次；按时间收尾失联的 CLI 轮次 | 轮次与事件 | `AgentMapper` |
| `AgentChatExecutionService` | API 与 CLI 轮次执行；API 单次调用超时固定 300 秒，CLI 无截止时间 | 员工级或接入级的运行时限 | 回复与事件 | `AgentRunStore`、AI 网关、CLI 协议 |
| `AgentExecutionCoordinator` | 派发循环与心跳；只在请求停止时中断 | 按耗时中断 | — | `AgentRunStore` |
| `PatrolExecution`、`PeerRegistry`、`QuotaLedger` | 协作派发时预留次数、不预留秒数，按实际耗时结算 | 员工运行时限 | 额度台账 | 治理开关 |
| 迁移脚本 | 清理两张表存量 JSON 的两个键 | 其他字段 | — | Flyway |
| `workhub-web` 表单 | 收集并提交配置 | 运行规则 | 保存请求 | 后端接口 |

## 3. 契约与数据模型

- API/事件提供方与消费者：员工保存与详情接口（提供方：`AgentController`；消费方：配置页）。运行详情里的 `stepCount`、`elapsedMillis` 不变。
- 新增、修改或废弃的契约及权威文件路径：废弃 `AgentConfiguration` 的 `maxSteps`、`maxRunSeconds` 两个成员（`workhub-model/.../model/agent/AgentConfiguration.java`）。
- 请求、响应、字段语义、默认值/空值、错误码和状态：
  1. 保存与详情响应不再返回这两个键。
  2. 请求体带这两个键时后端忽略，不报错。旧前端在新后端上仍能保存，只是填写的值不再生效。
  3. 三条报错文案随之消失：“Agent 行动步数已达上限”“Agent 运行时间预算已耗尽”“CLI 运行时间预算已耗尽”。`BudgetExceeded` 这个异常类一并删除，不新增报错。
  4. 失联恢复里“执行器失联且超过运行预算仍无结果；已按无结果收尾”这条失败原因随之消失；CLI 轮次只在探测到进程已结束时收尾，原因仍是“执行器失联，CLI 进程已结束但没有取得回复；过程记录保留”。
- 幂等、并发、重试和重复执行行为：领取、租约、回执的幂等键与锁不变。删除的只是调用前的拒绝条件，不改变任何状态迁移的前置锁与校验顺序。
- 数据归属、关键约束、迁移及历史兼容：
  1. 存量 JSON 多出的两个键在读取时被忽略，实施时用单测证明（旧 JSON、新代码）。
  2. 唯一保留的时间常量是 `AgentChatExecutionService.API_CALL_TIMEOUT_SECONDS = 300`：原公式 `min(300, 预算 − 已耗时)` 的上限。它是单次 HTTP 调用的传输超时，不是运行时长限制；请求事件里的 `timeoutSeconds` 仍记录 300，失联恢复的 API 分支继续按“超时加 120 秒宽限”收尾。
  3. 轮次不再因累计耗时被强制失败，CLI 进程也不再有截止时间。执行器反复失联导致的重新排队次数因此不再有上限，依靠使用者停止和停用员工收尾。这是按“不要做此类限制”的指示接受的结果。
- 协作额度的口径变化：
  1. 两处派发入口都改为以 0 秒预留：本地派发 `PatrolExecution.enqueue` 调用 `quota.reserve(attempt, zone, 0)`；跨对端派发 `PeerRegistry` 原先写死预留 15 秒，同样改为 0。台账仍各记一条 `RESERVE`，只是秒数为 0。`QuotaLedger.reserve` 的入参校验从“大于 0”放宽为“大于等于 0”。
  2. `PeerRegistry` 这一处是起草时漏查的：最初只按 `quota.reserve` 检索，实施中按 `.reserve(` 重新检索才发现。验收标准 AC-07 写的是“每次协作派发不预留秒数”，所以一并纳入，不算范围变更。
  2. 派发准入仍校验 `used_seconds + reserved_seconds <= max_seconds`，秒数额度因此从“事前预留”变成“事后封顶”：本期已用秒数达到上限后拒绝新派发。
  3. 结算不变：实际耗时向上取整到秒计入 `used_seconds`，预留的秒数（0）原样释放。
  4. 改动前已预留、尚未结算的台账行不受影响，结算时按各自记下的预留秒数释放。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：
  1. 脚本：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_233000__agent_remove_run_limits.sql`。
  2. 内容：对 `pm_agent_definition` 和 `pm_agent_run` 各一条 `UPDATE`，`JSON_REMOVE(configuration_json, '$.maxSteps', '$.maxRunSeconds')`，带 `JSON_VALID` 与 `JSON_CONTAINS_PATH` 过滤。写法与已应用的 `V20261202_100000__agent_description.sql` 相同。
  3. 执行：随应用启动由 Flyway 执行，只新增迁移，不改历史迁移。
  4. 可重复性：按键存在性过滤，重复执行不改动任何行。
  5. 代价：`pm_agent_run` 是全表扫描加 JSON 函数，行数多时耗时较长，建议低峰发布。
  6. 回滚：不可逆。各员工原先自定义的两个值不会保留。应用回退到旧版本前必须先写回默认值，SQL 见 §5。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：不涉及权限与授权变更。测试沿用现有的合成员工与内存库。
- 性能、容量和时效：执行路径少了几次配置读取与比较，无性能影响。迁移的一次性代价见 §3。
- 失败处理、降级与补偿：
  1. CLI 轮次：没有任何截止时间，进程运行到自行结束或使用者停止（停止请求经心跳中断执行线程并停掉进程树）。
  2. API 轮次：单次模型调用超过 300 秒按失败收尾，与原上限一致。
  3. 失联恢复：API 分支不变（调用超时加 120 秒宽限后按无结果收尾）。CLI 分支只在探测到本机进程已不存在或进程号被复用时收尾；进程仍在运行，或无法探测（未登记进程号、其他主机、取不到进程身份）时保持待确认，不按时间推断。
  4. 后果：执行器失联且进程始终无法探测的轮次会一直停在“已中断、待核实”，期间它的工具调用被拒绝，直到能探测到进程已结束。它不阻塞该员工的新轮次（见 §1），但该轮消息不会自动重试，使用者可以重发。需求发起人在确认规格时选择不保留按时间收尾的兜底，接受这一后果。
- 日志、监控、告警与审计：不变。员工配置的保存审计（`AGENT` / `UPDATE`）照常记录。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：
  1. 后端（含迁移）先于前端发布。新前端配旧后端时，保存请求缺少两个必填数值，会被 `@Min` 校验拒绝；旧前端配新后端可以正常保存。
  2. 迁移执行后，旧版本实例读不到两个键会得到 0，把轮次立即判为超限。滚动发布造成新旧实例混跑的窗口内，旧实例处理的轮次会失败。需要整体切换，或者选在没有执行中轮次的窗口发布。
- 灰度或开关：无开关。这是彻底删除，不支持按员工灰度。
- 数据备份与前后校验：发布前备份 `pm_agent_definition`；发布后核对员工配置 JSON 不含这两个键，抽查一个员工能保存、能发起一轮对话。
- 回滚条件、步骤与不可逆部分：
  1. 应用回退到本次改动之前的版本前，先执行下面的修复语句，否则所有轮次立即“已达上限”：

     ```sql
     UPDATE pm_agent_definition
     SET configuration_json = CAST(JSON_SET(configuration_json, '$.maxSteps', 40, '$.maxRunSeconds', 900) AS CHAR)
     WHERE JSON_VALID(configuration_json);
     ```

  2. 在途与排队的轮次同理，需要对 `pm_agent_run` 中非终态的行执行相同语句。
  3. 各员工原先自定义的值不保留，回滚后统一是 40 与 900，需要人工改回。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：工作台现状里数字员工配置与执行约束的描述、迭代日志本次条目、本需求目录的验证证据。现状与迭代日志以数据库为准，本机缓存里没有这两份文档，本会话也没有可用的 WorkHub MCP 文档工具，实施后如实记录为待补。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 对应 §3 契约与迁移；目标 2 对应 §2 执行链路的删除与 §3 第 3 条；目标 3 对应 §3“协作额度的口径变化”。
- 明确非范围是否被保持：保持。步数与耗时的事实记录、协作治理模型、其他功能的时限都没有改动。
- 已确认的关键方案（2026-12-18 需求发起人，见 Proposal §2.2）：
  1. 协作派发不预留秒数。
  2. 只保留模型单次调用 300 秒超时；CLI 轮次不再受接入“调用超时”约束；失联且无法探测时不按时间收尾。
  3. 在独立工作树的 `fix/agent-remove-run-limits` 分支上实施。
- 待确认问题及影响：无。
- 契约、ADR 及 Tasks 的关联链接：无独立契约与 ADR；任务见同目录 `tasks.md`。

## 7. v1.1 补充设计：协作团队额度与组织任务派发上限

### 7.1 现状与证据（2026-12-19 在 `main@a87ad6bb` 加 v1.0 改动上核对）

- 产品里没有面向数字员工普通对话的用量配额。唯一的配额是受控协作的团队额度，只在 `workhub.collaboration.governance` 开启时生效，开关默认关闭。
- 团队额度的组成：

| 组成 | 位置 | 说明 |
| --- | --- | --- |
| 表 | `pm_collab_quota`（团队、周期、额度池的次数与秒数上限及已用、预留）、`pm_collab_ledger`（每次执行的预留、结算、释放，可带计价） | 由 `V20261216_180400__agent_collab_governance.sql` 建立 |
| 台账 | `service/collaboration/QuotaLedger.java` | `reserve` 派发前预留，`settle` 收尾结算或释放 |
| 本地派发 | `PatrolExecution.enqueue`（治理开启时预留）、`PatrolExecution.start`（治理开启时要求已有预留） | |
| 跨对端派发 | `PeerRegistry.java:252`（v1.0 起以 0 秒预留） | |
| 收尾 | `PatrolEvidence.finish`（有预留时结算） | |
| 组织变更 | `OrganizationChanges`：申请类型 `QUOTA`（调整额度）与 `USAGE`（人工核销用量）；`Request` 记录里的周期、额度池、次数、秒数、执行号、是否启动、回执编号 | |
| 试点判断 | `Governance.requirePilot`：团队是否配过额度，作为“曾受治理”的依据之一 | |
| 审计视图 | `CollaborationAudit.quotas`（团队额度与计量、计价覆盖率）、`report`、`csv` 的用量分支 | |
| 接口 | `GET /api/agent-collaboration/quotas`、`GET /api/agent-collaboration/{kind:audit\|usage}` | |
| 事件 | `USAGE_SETTLED`（结算后发到协作收件箱） | |
| 前端 | `CollaborationControls.vue` 的团队额度区块与“审计 / 用量”切换；`OrganizationChanges.vue` 的两个变更类型；`CollaborationView.vue` 的事件文案 | |
| 测试 | `CollaborationMysqlTest` 4 个、`PatrolRuntimeMysqlTest` 2 个、`R6ReviewRegressionTest` 1 个隔离库用例依赖台账 | 全部需要隔离 MySQL，本机不可用 |

- 组织任务派发上限（`service/agent/AgentOrgTasks.java`，由 REQ-2f35ccc2 于 2026-12-18 合入，无开关）：`MAX_PER_RUN=5`（一轮创建的任务）、`MAX_OPEN_PER_RELATION=3`（单条关系同时未结束）、`MAX_PER_DAY=20`（单条关系每个 UTC 自然日，含自动回报）、`MAX_HOP=2`（派发向下层数），以及上级未结束汇报数量上限（复用 3）。断言它们的用例在 `AgentOrgTasksTest` 的三个方法里，H2 上可本地运行。

### 7.2 方案

**团队额度。** 只做删除，不引入替代机制。

1. 删除 `QuotaLedger`。`PatrolExecution.enqueue` 不再预留，`start` 不再要求已有预留；治理关闭时的试点判断保持不变。`PeerRegistry` 不再预留。`PatrolEvidence.finish` 不再结算。
2. `OrganizationChanges`：申请类型只剩 `ZONE`、`GRANTS`。`Request` 记录去掉额度与核销专用的七个字段（周期、额度池、次数、秒数、执行号、是否启动、回执编号）。校验、指纹、执行三处的 `QUOTA`、`USAGE` 分支一并删除。历史遗留的待审批额度申请因此不能再被批准执行，会以“无权操作”失败；这类申请 24 小时后本来就过期。已执行的历史记录仍可列出和查看。
3. `Governance.requirePilot` 去掉“团队是否配过额度”这一项，其余三项（策略、治理变更、上级归属）保留。
4. `CollaborationAudit` 去掉 `quotas`；`report`、`csv` 只保留审计分支。
5. `GovernanceController` 去掉 `/quotas`；报表路径由 `/{kind:audit|usage}` 改为 `/audit`。
6. `CollaborationInbox` 的事件分类去掉 `USAGE_SETTLED`。
7. 两张表不动，不写迁移。代码对两张表的读写全部删除。
8. 前端：`CollaborationControls.vue` 去掉团队额度区块、用量切换和台账专用的列；`OrganizationChanges.vue` 去掉两个变更类型及其表单，变更类型只剩组织时区，历史的额度类申请显示为“已下线的变更”；`CollaborationView.vue` 的 `USAGE_SETTLED` 文案保留，用于显示历史事件。

**组织任务派发。**

1. 删除 `requireQuota` 与 `MAX_PER_RUN`、`MAX_OPEN_PER_RELATION`、`MAX_PER_DAY`、`MAX_HOP` 四个常量，删除上级未结束汇报数量的判断。
2. 层级数值 `hop` 继续计算并保存在任务上，只是不再据此拒绝。
3. 组织关系定义层的层级上限（`AgentOrganizationService.MAX_DEPTH=5`）不变，所以任务向下传递仍受关系链长度约束。

### 7.3 契约变化

- 删除的接口：`GET /api/agent-collaboration/quotas`。
- 变更的接口：`GET /api/agent-collaboration/audit`（原 `/{kind:audit|usage}`，`usage` 不再存在）；`POST /api/agent-collaboration/changes` 的请求体不再含七个额度与核销字段，`kind` 只接受 `ZONE`、`GRANTS`。
- 消失的报错：“额度不足或尚未配置”“预留时长无效”“无待核销预留”“核对周期及额度”“须先取得终态，未启动须有拒绝回执”“本轮创建的组织任务不能超过 5 个”“这条关系同时未结束的任务不能超过 3 个”“这条关系今天创建的任务不能超过 20 个”“派发最多向下传 2 层”“上级未结束的汇报不能超过 3 个”。

### 7.4 失败处理与后果

- 治理开启的团队派发不再有次数与秒数约束。加上 v1.0 去掉的运行时长限制，受控协作不再有任何成本约束，只剩审批策略、人工接管与停止。
- 组织任务可以在上下级之间连续传递，数量不再受限。一个行为异常的员工可能向下属大量派发任务，或沿关系链一直传下去。链条长度受组织关系定义的上限（一条链 5 条关系）约束。
- 执行器失联的轮次仍按 v1.0 的口径处理，本节不涉及。

### 7.5 交付与回滚

- 没有数据库迁移，两张表保持原样。
- 发布顺序与 v1.0 相反：前端先于后端。新前端配旧后端完全正常；旧前端配新后端时，治理页会请求已下线的 `/quotas` 和 `usage`，相应区块报读取失败，其余功能不受影响。
- 回滚：代码回退即可，两张表里改动前的数据没有变化。v1.1 期间产生的协作执行没有台账记录，回滚后这些执行的用量为空。
- 隔离库用例改写后无法在本机执行。首次在隔离库环境运行时需要重点看 `CollaborationMysqlTest`、`PatrolRuntimeMysqlTest`、`R6ReviewRegressionTest`。
- 需要更新的文档：`docs/研发规范/WorkHub-A2A双向协作方案.md`、`docs/研发规范/协作工具与恢复.md` 里关于额度预留、核销、团队余额的描述。REQ-2307ca22 与 REQ-2f35ccc2 的归档方案是历史记录，不改写，由本节说明被替代的部分。
