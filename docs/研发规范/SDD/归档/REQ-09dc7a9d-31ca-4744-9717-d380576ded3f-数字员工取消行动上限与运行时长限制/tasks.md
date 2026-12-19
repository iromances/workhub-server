# Tasks：数字员工取消行动上限与运行时长限制（REQ-09dc7a9d-31ca-4744-9717-d380576ded3f）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：`数字员工取消行动上限与运行时长限制（REQ-09dc7a9d-31ca-4744-9717-d380576ded3f）`
- 涉及仓库与功能域：`workhub-server` 的 `model/agent`、`service/agent`、`service/collaboration`、`db/schema/mysql` 及对应测试；`workhub-web` 的 `views/agent/AgentConfigForm.vue`、`types/agent.ts`
- 所属项目或业务线：沿用 Proposal，`工作台（BL000000）`
- Proposal 版本：v1.0、v1.1（均已确认）
- Design/契约版本：v1.0、v1.1（均已确认），无独立契约
- 研发分支：两个仓库均为 `fix/agent-remove-run-limits`，工作树 `/Users/aslight/.zcode/worktrees/agent-run-limits-09dc7a9d/`；基线 `workhub-server` `main@a87ad6bb`、`workhub-web` `main@5d103cf`
- 任务计划状态：T-01 至 T-10 已实现。原实施会话结束时改动未提交；2026-12-19 由另一会话提交并合入 `main`（见 §5），未发布、待验收
- 负责人：执行人 ZCode
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 后端模型与执行：删除两个配置成员及全部生效点，CLI 不再设截止时间，失联恢复不再按时间收尾，单测 | 无 | 与 T-03、T-04 并行 | 设计 §2、§3；AC-01 至 AC-06 | 已完成，本地验证通过 |
| T-02 | 协作派发不再预留秒数，隔离库测试同步改写 | T-01 | 与 T-03、T-04 并行 | 设计 §3 协作额度；AC-07 | 已完成代码与断言改写；隔离库用例未执行 |
| T-03 | 迁移脚本：清理两张表存量配置 JSON 的两个键 | 无 | 与 T-01、T-02、T-04 并行 | 设计 §3 迁移；AC-05 | 已完成；未在 MySQL 上执行 |
| T-04 | 前端：删除两个表单项与类型字段 | 无 | 与后端任务并行 | 设计 §2 前端边界；AC-01 | 已完成，`npm run build` 通过 |
| T-05 | 全量回归、证据回填、方案归档 | T-01 至 T-04 | — | 设计 §5；AC-08 | 全量回归已完成；归档副本待合入 `main` 时复制 |
| T-06（v1.1） | 组织任务派发上限：删除五项上限，改写三个上限用例 | 无 | 与 T-07、T-08 并行 | 设计 §7.2；AC-12 | 已完成，本地验证通过 |
| T-07（v1.1） | 协作团队额度后端：删除台账类、预留与结算、两类组织变更、审计视图与接口 | 无 | 与 T-06、T-08 并行 | 设计 §7.2、§7.3；AC-09、AC-10 | 已完成，编译通过；行为未在隔离库验证 |
| T-08（v1.1） | 协作团队额度前端：团队额度区块、用量视图、两个变更类型 | 无 | 与 T-06、T-07 并行 | 设计 §7.2；AC-11 | 已完成，`npm run build` 通过 |
| T-09（v1.1） | 两份研发规范的额度描述；三个隔离库测试类的同步改写 | T-07 | — | 设计 §7.5；AC-09 | 已完成；隔离库用例只保证编译 |
| T-10（v1.1） | 全量回归、前端构建、证据回填 | T-06 至 T-09 | — | 设计 §7.5；AC-08 至 AC-12 | 已完成 |

v1.1 的执行顺序：T-06、T-07、T-08 互不改同一文件，可以并行；T-09 依赖 T-07 的接口变化；T-10 收尾。T-06 改的是别的会话当晚合入的 `AgentOrgTasks`，那个需求在 `workhub-web` 侧还有未合并的工作树，合并时需要留意冲突。

执行顺序：T-01 先于 T-02（`PatrolExecution` 引用的配置成员在 T-01 删除）。T-03、T-04 只动各自的文件，与后端任务并行。合入 `main` 时把三份方案复制到 `docs/研发规范/SDD/归档/REQ-09dc7a9d-31ca-4744-9717-d380576ded3f-数字员工取消行动上限与运行时长限制/`，并在该目录 `README.md` 登记；这一步尚未执行。

## 3. 任务明细

### T-01：后端模型与执行

- 描述与目标：`AgentConfiguration` 删除 `maxSteps`、`maxRunSeconds` 与对应校验，兼容构造器去掉这两个参数；执行链路删除步数上限、时间预算、心跳超时中断、CLI 轮次的截止时间；API 轮次单次调用超时固定 300 秒；失联恢复的 CLI 分支不再按时间收尾。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design §1 生效点表、§3；`AgentConfiguration.java:15-16`、`:34-38`；`AgentRunStore.java:110`、`:131`、`:139`、`:162`、`:166`、`:192`、`:196`、`:329-331`、`:417-419`、`:447`；`AgentChatExecutionService.java:157`、`:268-278`；`AgentExecutionCoordinator.java:121`；`AgentWorkbenchService.java:304-307`；`AgentConversationService.java:23` 的注释。
- 输出（代码、测试、文档或其他可核实产物）：
  1. 上述文件的改动；新增常量 `AgentChatExecutionService.API_CALL_TIMEOUT_SECONDS=300`；删除 `BudgetExceeded`、`requireBudget`、`CLI_LOST_GRACE_SECONDS`。
  2. 单测（新增 6 个，改写 1 个）：
     - `AgentWorkbenchServiceTest.stepsAndElapsedTimeAreRecordsNotLimits`：步数置为 200、累计耗时置为一天后，`requireActive`、`toolContext`、`lockActiveContext` 正常返回，`beginModel` 进入第 201 步、`beginNative` 进入第 202 步。
     - `AgentWorkbenchServiceTest.configurationCarryingTheRemovedLimitsStillLoadsAndSaves`：带两个旧键的保存请求能解析并保存，落库配置不含两个键；带旧键的轮次快照能解析，缺省字段照常归一化。
     - `AgentWorkbenchServiceTest.lostExecutorWithLiveProcessKeepsWaitingUntilTheProcessIsConfirmedGone`（改写）：进程在运行、取不到身份、在其他主机三种探测结果下，过两天仍待确认，不写回执；探测到进程已不存在后按失败收尾并记录探测结果。
     - `AgentWorkbenchServiceTest.lostExecutorWithoutRegisteredProcessNeverSettlesByTime`：未登记进程号时失联，过一天仍待确认，且不调用探测。
     - `AgentExecutionCoordinatorTest.heartbeatInterruptsOnlyWhenStopIsRequested`：未请求停止时心跳续租后不读取配置、不中断执行线程；请求停止后中断。
     - `AgentChatExecutionServiceTest.apiTurnAlwaysRequestsTheFixedCallTimeout`：已耗时 800 秒时，网关请求与请求事件里的超时都是 300（旧实现是 100）。
     - `AgentChatExecutionServiceTest.cliTurnIsNotCutByTheProviderCallTimeout`：接入的调用超时设为 1 秒，CLI 进程挂起 2.5 秒后轮次仍在执行，请求停止后被中断并解除外部句柄（旧实现在 1 秒到点时抛“CLI 运行时间预算已耗尽”）。
  3. 改写既有的 30 处 `new AgentConfiguration(...)` 调用（`workhub-service` 与 `workhub-bootstrap` 的测试），去掉两个实参。这一步用一次性脚本按括号配对删除第 6、7 个实参完成，脚本放在工作树外的 `/Users/aslight/.zcode/worktrees/agent-run-limits-09dc7a9d/tools/`，不属于仓库；改完后逐文件看过差异，30 处都是只少两个数字。
- 前置依赖：无。
- 允许修改范围：`workhub-model` 的 `AgentConfiguration.java`；`workhub-service` 的 `service/agent` 下 `AgentRunStore`、`AgentChatExecutionService`、`AgentExecutionCoordinator`、`AgentWorkbenchService`、`AgentConversationService`（仅注释）；两个模块里引用这两个成员或兼容构造器的测试。
- 明确不修改范围：`AgentMapper` 与表结构里的 `step_count`、`elapsed_millis`；模型调用请求与回执的关联键；`AgentRunResponse` 的 `stepCount`、`elapsedMillis`；AI 接入配置；失联恢复的 API 分支；其他功能自己的时限。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：`stepCount` 与 `elapsedMillis` 超过原上限（200 步、14400 秒）后，`beginModel`、`beginNative`、`toolContext`、`requireActive` 都正常返回。
- [x] 条件 2：心跳在未请求停止时不中断执行线程、不读取配置，请求停止后照常中断。
- [x] 条件 3：API 轮次记录的调用超时恒为 300 秒。
- [x] 条件 4：接入配置了调用超时的 CLI 轮次运行超过该时长不被中断，请求停止后照常停止。
- [x] 条件 5：失联且进程无法探测的轮次，长时间后仍为待确认；探测到进程已结束后按失败收尾，过程记录里写明探测结果。
- [x] 条件 6：带 `"maxSteps":40,"maxRunSeconds":900` 的旧 JSON 反序列化成功，其余字段不变。
- [x] 边界：条件 5 的两个用例覆盖“执行器失联”这一失败情形；条件 6 覆盖“迁移尚未执行时读到旧快照”的情形。

计划验证方式（已执行）：

- 定向：`mvn -o -B test -pl workhub-service -am -Dtest='Agent*Test' -Dsurefire.failIfNoSpecifiedTests=false`。
- 全量：见 T-05。

状态及真实结果：已完成，本地验证通过。

定向结果（2026-12-18 23:45 至 23:46，改动后的工作树，JDK 25.0.2、Maven 3.9.14 离线）：219 个用例，0 失败 0 错误，跳过 2（需要真实模型的用例）。其中 `AgentWorkbenchServiceTest` 25 个、`AgentExecutionCoordinatorTest` 4 个、`AgentChatExecutionServiceTest` 19 个，全部通过。

### T-02：协作派发不再预留秒数

- 描述与目标：两处派发入口都以 0 秒预留；`QuotaLedger.reserve` 的入参校验允许 0。
- 输入：Design §3“协作额度的口径变化”；`PatrolExecution.java:137`；`PeerRegistry.java:251`；`QuotaLedger.java:29-31`。
- 输出：
  1. `PatrolExecution.enqueue`：`quota.reserve(a.id(), ZoneId.of(agent.zoneId()), 0)`。
  2. `PeerRegistry`：跨对端派发原先写死预留 15 秒，改为 0。这一处是起草时漏查的（当时只按 `quota.reserve` 检索），实施中按 `.reserve(` 重新检索才发现；AC-07 写的是“每次协作派发不预留秒数”，所以一并修改，并在 Design §3 记录。
  3. `QuotaLedger.reserve`：`seconds>=0 && seconds<=86400`。
  4. 隔离库用例：`PatrolRuntimeMysqlTest.governedLedgerAndAudit` 改为断言派发后 `reserved_runs=1`、`reserved_seconds=0`，结算后两者都是 0；`PatrolRuntimeMysqlTest.governedRevocation` 改为断言团队与上级合计 `reserved_runs=2`、`reserved_seconds=0`，释放后合计为 0；`CollaborationMysqlTest` 的断线用例两处 `reserved_seconds` 从 45、30 改为 0。直接调用 `ledger.reserve(..., 60)` 的用例测的是台账自身的能力，不改。
- 前置依赖：T-01。
- 允许修改范围：`service/collaboration/PatrolExecution.java`、`PeerRegistry.java`、`QuotaLedger.java`；`workhub-bootstrap` 测试里经实际派发且断言预留秒数的用例。
- 明确不修改范围：`pm_collab_quota`、`pm_collab_ledger` 表结构；结算逻辑；治理页；组织变更契约。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1（代码层面）：两处派发入口都以 0 秒调用 `reserve`，台账仍记 `RESERVE` 行、`reserved_runs` 加 1。对应隔离库用例已按此改写，但未执行。
- [ ] 条件 1（运行验证）：隔离库用例实际跑通。未执行，原因见下。
- [x] 条件 2（代码层面）：结算逻辑未改动，仍按实际耗时计入 `used_seconds`、释放预留。
- [ ] 条件 3（运行验证）：直接调用 `ledger.reserve(attempt, zone, 0)` 不被“预留时长无效”拒绝。只做了代码核对（校验条件已放宽），没有可运行的用例。

计划验证方式（部分执行）：

- 隔离库测试需要 `127.0.0.1:33319` 与 `WH319_RUNTIME=isolated`。本机 2026-12-18 23:30 探测该端口不通，也没有 MySQL 与 Docker，`CollaborationMysqlTest`（30 个用例）与 `PatrolRuntimeMysqlTest`（11 个用例）在本次全量回归中保持跳过。

状态及真实结果：代码与断言改写完成并通过编译（全量回归的 `test-compile` 覆盖 `workhub-bootstrap` 的测试源码）；隔离库用例未执行，改写后的断言没有经过实际运行。风险：`CollaborationMysqlTest` 断线用例里 45、30 这两个数来自此前三次各 15 秒的远端预留，按代码推演改为 0；如果有任何一次预留走了别的路径，这两处断言会不准，需要在有隔离库的环境跑一次确认。

### T-03：迁移脚本

- 描述与目标：新增迁移，移除 `pm_agent_definition` 与 `pm_agent_run` 的 `configuration_json` 中的 `$.maxSteps`、`$.maxRunSeconds`。
- 输入：Design §3 迁移小节；`V20261202_100000__agent_description.sql` 的写法。
- 输出：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_233000__agent_remove_run_limits.sql`，头部注释写明用途、全表扫描代价、不可混跑与回滚办法。版本号 `V20261218_233000` 晚于现有最新的 `V20261218_200000`，未被占用。
- 前置依赖：无。
- 允许修改范围：仅新增这一个文件。
- 明确不修改范围：历史迁移；其他表。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：两条 `UPDATE` 都带 `JSON_VALID` 与 `JSON_CONTAINS_PATH` 过滤，只移除两个键。
- [ ] 条件 2（运行验证）：重复执行不改动任何行。只做了逻辑核对（按键存在性过滤），没有实际执行。

计划验证方式（部分执行）：

- 逐字对照已应用的 `V20261202_100000__agent_description.sql`：语句结构相同，只有表内路径不同（`'$.maxSteps'`、`'$.maxRunSeconds'` 对应原来的 `'$.instructions'`、`'$.position'`）。本机没有 MySQL、Docker，H2 不支持 `JSON_REMOVE`，迁移原文没有在本地执行过。全量回归里没有任何用例读取这个新文件。

状态及真实结果：脚本已写，人工核对通过；未在 MySQL 上执行。首次在已发布环境启动时由 Flyway 执行，执行后按 Design §5 核对。

### T-04：前端表单

- 描述与目标：配置表单删除“行动上限”“时长（秒）”两个输入框，类型与表单默认值删除两个字段。
- 输入：`workhub-web/src/views/agent/AgentConfigForm.vue:16`、`:27`、`:96-100`、`:105-109`；`src/types/agent.ts:8-9`。
- 输出：上述两个文件。两个输入框删除后，`.limits` 容器里只剩“并行轮次：同一员工串行”，因此去掉这层容器和它的网格样式、窄屏媒体查询，这一行作为普通表单项保留。
- 前置依赖：无。
- 允许修改范围：上述两个文件。
- 明确不修改范围：运行详情里的步数与耗时展示；其他页面。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：表单不再渲染两个输入框，保存请求体不再带两个键（表单对象里没有这两个字段，提交时整体展开）。
- [x] 条件 2：`npm run build`（`vue-tsc` 与 `vite build`）通过。

计划验证方式（已执行）：

- 在工作树里执行 `npm run build`，`node_modules` 是指向主目录已安装依赖的软链接，没有新装依赖。

状态及真实结果：已完成，本地验证通过。`npm run build` 2026-12-18 23:46 通过，`vue-tsc` 0 错误，`vite build` 成功（4.57 秒）。全仓库检索 `maxSteps`、`maxRunSeconds`、“行动上限”和 `.limits` 均无残留。没有在浏览器里实际打开配置页看渲染结果。

### T-05：全量回归、证据回填、方案归档

- 描述与目标：全量回归并与同环境基线对比，把结果写回本文件；合入 `main` 时归档方案副本。
- 输入：T-01 至 T-04 的改动。
- 输出：回归结果表；本文件的状态与证据；归档副本与 `README.md` 登记（2026-12-19 合入 `main` 时已做，见 §5）。
- 前置依赖：T-01 至 T-04。
- 允许修改范围：本文件；`docs/研发规范/SDD/归档/`。
- 明确不修改范围：业务代码。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：各模块 0 失败 0 错误；用例数相对同环境基线的差异逐项能解释（见下表，只有 `workhub-service` 多 6 个，正是 T-01 新增的 6 个用例）。
- [x] 条件 2：未执行与未验证的项写明原因（见 §4）。
- [x] 条件 3：合入 `main` 时归档方案副本并登记。2026-12-19 已做，见 §5。

计划验证方式（已执行）：

- `mvn -o -B test -fae -Dmaven.test.failure.ignore=true`，JDK 25.0.2、Maven 3.9.14 离线。

状态及真实结果：全量回归已完成；归档已于 2026-12-19 合入 `main` 时完成。

全量回归（2026-12-18 23:48 至 23:49，`main@a87ad6bb` 加本需求改动，工作树内，JDK 25.0.2、Maven 3.9.14 离线，用时 1 分 26 秒，`BUILD SUCCESS`）：

| 模块 | 基线（`main@a87ad6bb`） | 本需求改动后 | 差异说明 |
| --- | --- | --- | --- |
| `workhub-mcp-server` | 100 / 0 / 0 / 0 | 100 / 0 / 0 / 0 | 不变 |
| `workhub-service` | 1577 / 0 / 0 / 19 | 1583 / 0 / 0 / 19 | 多 6 个：`AgentWorkbenchServiceTest` 3 个、`AgentExecutionCoordinatorTest` 1 个、`AgentChatExecutionServiceTest` 2 个 |
| `workhub-controller` | 91 / 0 / 0 / 0 | 91 / 0 / 0 / 0 | 不变 |
| `workhub-bootstrap` | 88 / 0 / 0 / 51 | 88 / 0 / 0 / 51 | 不变；跳过的 51 个是依赖 MySQL 环境的用例，T-02 改写的用例在其中 |

表中数字依次为用例数 / 失败 / 错误 / 跳过。回归期间工作树没有变化。

改动规模：`workhub-server` 26 个文件修改、1 个文件新增（252 行新增、93 行删除，不含迁移脚本）；`workhub-web` 2 个文件修改（3 行新增、11 行删除）。

### T-06（v1.1）：组织任务派发上限

- 描述与目标：删除 `AgentOrgTasks` 里的每轮、单条关系未结束、单条关系每日、向下层数四项上限，以及上级未结束汇报数量上限。
- 输入：Design §7.1、§7.2；`AgentOrgTasks.java:48-55`、`:131-133`、`:174-177`、`:413-423`；类注释第 38 行。
- 输出：上述改动；`AgentOrgTasksTest` 里 `capsOpenTasksPerRelationCreationsPerRunAndOpenReportsToASuperior`、`capsCreationsPerRelationPerUtcDayIncludingReports`、`tasksTravelDownAtMostTwoLevelsWhileReportsStillGoUp` 三个用例改写为“超过原上限仍可派发与汇报”。
- 前置依赖：无。
- 允许修改范围：`AgentOrgTasks.java`；`AgentOrgTasksTest.java`。
- 明确不修改范围：`AgentOrganizationService` 的关系数量与层级上限、读报告条数；任务的 `hop` 字段及其计算；截止时间 5 至 1440 分钟的输入校验；文本长度校验。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：同一轮创建第 6 个组织任务、同一条关系第 4 个未结束任务、当天第 21 个任务、第 3 层派发、上级第 4 个未结束汇报，都不再报错。
- [x] 条件 2：任务的层级数值照常记录（第 3 层任务记为 3）。
- [x] 边界：组织关系未覆盖的业务线、非直接上下级等准入校验照常拒绝（同一测试类里原有的准入用例仍然通过）。

计划验证方式（已执行）：

- `mvn -o -B test -pl workhub-service -am -Dtest='AgentOrg*Test' -Dsurefire.failIfNoSpecifiedTests=false`。

状态及真实结果：已完成，本地验证通过。2026-12-19 00:17：32 个用例，0 失败 0 错误，其中 `AgentOrgTasksTest` 18 个（含改写的 3 个）、`AgentOrganizationServiceTest` 14 个。四个只为上限服务的计数查询（`countByOriginRun`、`countOpenByRelation`、`countByRelationSince`、`countOpenReportsTo`）在主代码里已无调用，一并从 `AgentOrgTaskMapper` 删除。

### T-07（v1.1）：协作团队额度后端

- 描述与目标：删除台账类与所有预留、结算；组织变更去掉 `QUOTA`、`USAGE`；审计去掉额度与用量视图；接口相应删除或收窄。
- 输入：Design §7.1 的组成表、§7.2、§7.3。
- 输出：
  1. 删除 `QuotaLedger.java`。
  2. `PatrolExecution`：去掉 `quota` 字段、`enqueue` 的预留、`start` 的“已有预留”要求。`PeerRegistry`：去掉预留。`PatrolEvidence`：去掉 `quota` 字段与结算。
  3. `OrganizationChanges`：`Request` 去掉七个字段；`fingerprint`、`stage`、`validate`、`apply` 去掉两个分支。
  4. `Governance.requirePilot` 去掉额度那一项。
  5. `CollaborationAudit` 去掉 `quotas`，`report`、`csv` 只留审计。
  6. `GovernanceController` 去掉 `/quotas`，报表路径改为 `/audit`。
  7. `CollaborationInbox` 去掉 `USAGE_SETTLED`。
- 前置依赖：无。
- 允许修改范围：`service/collaboration` 下上述文件；`GovernanceController`。
- 明确不修改范围：两张表及历史数据；审批策略、审批、质量抽检、组织时区与授权变更；`runtime319.sql`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：全仓库检索 `QuotaLedger`、`pm_collab_quota`、`pm_collab_ledger`、`USAGE_SETTLED`、`"QUOTA"`、`"USAGE"`，主代码 0 处。按“额度”检索只剩 `PatrolExecution` 里一句说明额度已删除的注释，以及企微审批同步里一句无关的“剩余额度”注释。
- [x] 条件 2：全模块编译通过，测试源码也编译通过。
- [ ] 边界：治理关闭时的试点判断照常拒绝曾受治理的团队。只做了代码核对（去掉了“是否配过额度”一项，策略、治理变更、上级归属三项保留），覆盖它的隔离库用例没有运行。

计划验证方式（已执行）：

- `mvn -o -B -q test-compile -pl workhub-bootstrap -am`；检索。

状态及真实结果：已完成，编译通过。删除 `QuotaLedger.java`；`PatrolExecution` 去掉预留与“已有预留”要求；`PeerRegistry` 去掉预留；`PatrolEvidence` 去掉结算；`OrganizationChanges` 的 `Request` 从 13 个字段减到 6 个；`CollaborationAudit.report`、`csv` 去掉用量分支；`GovernanceController` 删除 `/quotas`，报表路径改为 `/audit`。治理开启时派发的实际行为没有在隔离库上验证。

### T-08（v1.1）：协作团队额度前端

- 描述与目标：治理页去掉团队额度区块与用量视图；组织变更页去掉两个变更类型。
- 输入：Design §7.2 第 8 条。
- 输出：`CollaborationControls.vue`、`OrganizationChanges.vue` 的改动。
- 前置依赖：无。
- 允许修改范围：上述两个文件。
- 明确不修改范围：`CollaborationView.vue` 的事件文案（保留给历史事件）；其他页面。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：治理页不再请求 `quotas` 与 `usage`；组织变更只剩组织时区。检索 `额度`、`核销`、`预留`、`quotas`，前端只剩三处与协作额度无关的“预留”（禅道同步、企微登录平替的占位说明）和 `CollaborationView.vue` 里给历史事件用的 `USAGE_SETTLED` 文案。
- [x] 条件 2：`npm run build` 通过。

计划验证方式（已执行）：

- 工作树内 `npm run build`；另按《协作工具与恢复》跑了前端现有的 node 测试。

状态及真实结果：已完成，本地验证通过。`npm run build` 2026-12-19 00:20 通过，`vue-tsc` 0 错误。前端 node 测试 74 个里 66 个通过、8 个失败；在未改动的主干（临时检出的 `main@5d103cf`）上跑同样的命令也是 66 通过、8 失败，失败原因都是本机 Node 18 无法加载 `.ts` 源文件，涉及的账号管理、GitLab 设置、菜单树、企微等模块本次没有改动。临时检出已删除。没有在浏览器里实际打开治理页看渲染结果。

### T-09（v1.1）：文档与隔离库用例

- 描述与目标：两份研发规范里关于额度的描述与代码对齐；三个隔离库测试类去掉对台账的依赖。
- 输入：Design §7.5。
- 输出：`docs/研发规范/WorkHub-A2A双向协作方案.md`、`docs/研发规范/协作工具与恢复.md` 的对应句子；`CollaborationMysqlTest`、`PatrolRuntimeMysqlTest`、`R6ReviewRegressionTest`。
- 前置依赖：T-07。
- 允许修改范围：上述文件。
- 明确不修改范围：已归档需求的方案文档。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：两份文档不再描述额度预留、核销与团队余额，并写明该能力已删除。
- [x] 条件 2：三个测试类编译通过。逻辑与删除后的行为一致这一条只经过推演。

计划验证方式（部分执行）：

- 文档靠人工核对。隔离库用例只能保证编译，本机没有隔离 MySQL，改写后的断言不会实际运行。

状态及真实结果：已完成，隔离库用例未执行。文档共改 9 处（A2A 方案 4 处、协作工具与恢复 5 处）。隔离库用例的改动：
  1. `PatrolRuntimeMysqlTest`：初始化里不再给执行器和证据服务注入台账；`governedLedgerAndAudit` 改名为 `governedAuditAndSamples`，去掉额度行的插入与已用、预留断言，保留审计、抽检部分；`governedRevocation` 去掉额度相关三处。
  2. `CollaborationMysqlTest`：断线用例去掉额度更新、台账计数和人工核销那段；`c18Changes` 的申请重放与表决改用组织时区，并断言已删除的两类变更不能再申请；删除台账并发用例 `c18`；`monthBoundaryAndAudit` 去掉跨月结算，改名 `auditExportExcludesOtherTeamsAndIsRevocable`；`approvedRemote` 不再插入额度行。
  3. `R6ReviewRegressionTest`：去掉一处台账计数断言。
风险：这些断言没有实际运行过。`c18Changes` 里新加的两条“已删除的变更类型被拒绝”依赖 `validate` 抛出的异常仍是 `Rejected`，是按代码推演的。

### T-10（v1.1）：全量回归与证据回填

- 描述与目标：全量回归并与 v1.0 改动后的结果对比；前端构建；证据回填。
- 输入：T-06 至 T-09。
- 输出：回归结果表；本文件的状态与证据。
- 前置依赖：T-06 至 T-09。
- 允许修改范围：本文件。
- 明确不修改范围：业务代码。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：各模块 0 失败 0 错误；用例数相对 v1.0 改动后的差异逐项能解释（见下表）。
- [x] 条件 2：未执行与未验证的项写明原因（见 §4）。

计划验证方式（已执行）：

- `mvn -o -B test -fae -Dmaven.test.failure.ignore=true`；`npm run build`；`node --test tests/*.test.mjs`。

状态及真实结果：已完成。

v1.1 全量回归（2026-12-19 00:23 至 00:25，`main@a87ad6bb` 加 v1.0 与 v1.1 改动，工作树内，JDK 25.0.2、Maven 3.9.14 离线，用时 1 分 28 秒，`BUILD SUCCESS`）：

| 模块 | v1.0 改动后 | v1.1 改动后 | 差异说明 |
| --- | --- | --- | --- |
| `workhub-mcp-server` | 100 / 0 / 0 / 0 | 100 / 0 / 0 / 0 | 不变 |
| `workhub-service` | 1583 / 0 / 0 / 19 | 1583 / 0 / 0 / 19 | 不变；三个上限用例原地改写，数量不变 |
| `workhub-controller` | 91 / 0 / 0 / 0 | 91 / 0 / 0 / 0 | 不变 |
| `workhub-bootstrap` | 88 / 0 / 0 / 51 | 87 / 0 / 0 / 50 | 少 1 个：删除了依赖台账的 `CollaborationMysqlTest.c18`，它本来就因没有隔离库而跳过 |

表中数字依次为用例数 / 失败 / 错误 / 跳过。回归期间工作树没有变化。

v1.1 改动规模：在后端 36 个修改文件、1 个删除文件、1 个新增文件（合计 299 行新增、460 行删除，不含迁移脚本）；前端 4 个文件修改（20 行新增、64 行删除）。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 由 T-01、T-04 承接；AC-02 至 AC-04、AC-06 由 T-01 承接；AC-05 由 T-01（旧 JSON 可解析）与 T-03 承接；AC-07 由 T-02 承接，v1.1 起被 T-07 取代（不再有任何预留）；AC-08 由 T-05、T-10 承接；AC-09 由 T-07、T-09 承接；AC-10 由 T-07 承接；AC-11 由 T-08 承接；AC-12 由 T-06 承接。
- Design 接口/数据/非功能约束是否均有承接：契约在 T-01、T-02；迁移在 T-03；发布顺序与回滚属于交付说明，写入迁移头注释与本文件。
- 未覆盖项及原因：
  1. 迁移未在真实 MySQL 上执行，本机没有 MySQL 与 Docker（见 T-03）。
  2. 协作额度的隔离库用例（含 T-02 改写的三处断言）未执行，环境不可用（见 T-02）。
  3. 前端没有在浏览器里实际打开配置页核对渲染（见 T-04）。
  4. 没有在已发布环境验证发布顺序（后端先于前端、不可混跑）和回滚语句，这两项只是设计说明。
  5. 工作台现状与迭代日志以数据库为准，本机没有缓存也没有可用的 WorkHub MCP 文档工具，需要补记。
  6. （v1.1）协作额度删除后的实际行为没有在隔离库上验证：治理开启时派发、试点判断、组织变更、审计导出都只经过编译和推演，三个隔离库测试类里改写的断言没有运行（见 T-07、T-09）。
  7. （v1.1）治理页和组织变更页没有在浏览器里看渲染结果（见 T-08）。
  8. （v1.1）发布顺序（v1.1 要求前端先于后端，与 v1.0 的后端先于前端相反）没有在已发布环境验证。两项一起发布时：v1.0 的迁移要求后端整体切换、不能混跑，v1.1 删掉的接口会让旧前端的治理页报读取失败。建议后端整体切换后紧接着发前端，接受治理页在这之间的短暂报错；或者先发前端再整体切换后端，窗口内旧后端上 v1.1 的前端完全可用。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：本需求尚未合入、未发布，目标系统设计暂不更新；合入后需更新工作台现状里数字员工配置与执行约束的描述、迭代日志本次条目。
- 关联 Proposal、Design 与契约的版本链接：同目录 `proposal.md` v1.0、`design.md` v1.0，无独立契约。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：范围为本需求全部改动（`workhub-server` 与 `workhub-web`），规格版本 v1.0，结论为确认实施；确认人需求发起人，2026-12-18，在本会话回答四个问题完成：协作派发不预留秒数；只保留模型单次调用 300 秒超时；在独立工作树的 `fix/` 分支上实施；按 v1.0 实施。
- 确认之后的一处补充：跨对端派发的 15 秒预留（`PeerRegistry`）是实施中才发现的，按已确认的 AC-07 一并改为 0。这不是需求发起人当时看到的信息，交付说明里单独指出。
- v1.1 的确认（2026-12-19，需求发起人，在本会话回答两个问题完成）：受控协作的团队额度“彻底删除”；组织任务派发的次数上限“全部去掉”。执行人当时说明了不建议删除团队额度的理由（治理开关默认关闭、它是受控协作唯一的成本约束、改动大且本机验证不了），需求发起人仍选择删除。v1.1 没有再单独确认规格文档，范围与做法以两个选项的描述为准，补充设计见 Design §7。
- 同环境基线（2026-12-18 23:36 至 23:38，`main@a87ad6bb`，工作树内，JDK 25.0.2、Maven 3.9.14 离线，用时 1 分 25 秒，`BUILD SUCCESS`）：

  | 模块 | 用例数 / 失败 / 错误 / 跳过 |
  | --- | --- |
  | `workhub-mcp-server` | 100 / 0 / 0 / 0 |
  | `workhub-service` | 1577 / 0 / 0 / 19 |
  | `workhub-controller` | 91 / 0 / 0 / 0 |
  | `workhub-bootstrap` | 88 / 0 / 0 / 51 |

## 5. 合入 main（2026-12-19）

需求发起人指示把其余分支的改动都合入 `main`。原实施会话结束时改动留在工作树里没有提交，由另一会话完成提交、对齐与合入。

**提交。** 后端 `976aa39`（本需求的全部改动，含迁移）、`9e967f0`（合入 `main`）、`b15ff89`（对齐，见下）；前端 `5cfc9a0`。合入 `main` 的提交：后端见合并记录「merge: 合入 数字员工取消行动上限与运行时长限制（REQ-09dc7a9d）」，前端同名的合并提交。

**与 REQ-8537152e（巡检团队问题发现与通报闭环）的交叠。** 两个需求在并行会话里实施，巡检闭环先一天合入 `main`，用到了本需求删除的两个成员和一项上限。合入时做了三处适配，都在 `b15ff89`：

1. 巡检任务的截止时间原来按员工的单轮最长执行时间上抬（`PatrolTaskService`），员工已没有这个值，改为固定取配置：定时巡检 `workhub.patrol.task.due-minutes`（默认 60 分钟），信号核实 30 分钟。截止时间只用于对账时列出「过了截止时间还没交报告」，不会打断轮次；轮次跑得比时限长时会出现在负责人的对账里。实测参考：2026-12-19 19:00 的定时巡检在 `glm-5.4` 上跑了 28.5 分钟。
2. 平台替下属向负责人发的巡检回报（`AgentOrgTasks.platformReport`）去掉了「上级未结束的汇报数」上限，该上限随本需求删除；发不出的情形只剩上级停用或没有归属人。每个对账窗口只唤起一次的约束在调用方，没有变。
3. `AgentOrgTaskMapper` 冲突按两边意图合并：删除四个只为上限服务的计数查询，保留巡检对账用的 `countReportsToSince`。三个单测改写（`PatrolTaskServiceTest`、`SignalDispatchServiceTest`、`PatrolReconcileServiceTest`）。

**验证。**

- 后端全量回归（2026-12-19 19:32 至 19:33，合入 `main` 并适配之后，JDK 25.0.2、Maven 离线，`BUILD SUCCESS`）：`workhub-mcp-server` 100 / 0 / 0 / 0，`workhub-service` 1817 / 0 / 0 / 19，`workhub-controller` 113 / 0 / 0 / 0，`workhub-bootstrap` 97 / 0 / 0 / 50（用例数 / 失败 / 错误 / 跳过）。相对 §4 的同环境基线（`main@a87ad6bb`，`workhub-service` 1577、`workhub-bootstrap` 88）：`workhub-service` 多 240 个，其中 234 个来自其后合入 `main` 的巡检闭环，6 个是本需求 v1.0 新增的；`workhub-bootstrap` 多 9 个来自巡检闭环，少 1 个跳过的是 `CollaborationMysqlTest` 改写时去掉的一个用例（30 → 29）。
- 迁移 `V20261218_233000`：在开发库所在 MySQL 上的临时库（复制表结构，不含数据）执行通过。带这两个键的行被移除、其余键不变；没有这两个键的行和不是 JSON 的行原样保留；再执行一遍影响 0 行。临时库已删除。迁移没有在开发库上执行。
- 前端：`node --test` 180 项通过，`vue-tsc` 0 错误，`npm run build` 通过。

**没有验证的。** §4 列的各项仍然有效：三个隔离库测试类里改写的断言没有运行；没有用新代码启动实例做运行环境验证——迁移一旦执行，仍在运行的旧版本会把轮次立即判为超限，所以没有在旧实例（8080）运行时执行迁移；前端页面没有在浏览器里核对渲染。

**发布注意。** 后端整体切换，不能新旧版本混跑；v1.1 删掉的接口会让旧前端的治理页报读取失败，建议后端整体切换后紧接着发前端（见 §4 第 8 项）。迁移在开发库上会在第一个用新代码启动的实例启动时执行，届时仍在用旧代码连这个库的实例会受影响。
