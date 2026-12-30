# Tasks：xxljob任务级失败信号事件（REQ-c7c6b289-d08c-41f4-8b6d-13b445c8c395）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码，格式 `需求名称（需求编码）`）：xxljob任务级失败信号事件（REQ-c7c6b289-d08c-41f4-8b6d-13b445c8c395）
- 涉及仓库与功能域：`workhub-server`（`service/ops/signal`、`service/ops`、`job`、`db/schema/mysql` 及测试）；`workhub-web`（`views/ops/patrol`、`types` 及测试）
- 所属项目或业务线（适用时）：沿用 Proposal：`工作台（BL000000）`
- Proposal 版本：v1.2（v1.1 把静默任务纳入本期；v1.2 于 2026-12-27 把采集通道不可用出事件纳入本期）
- Design/契约版本：v1.3（回填实施细化、运行环境联调结论、采集失败限频、采集通道不可用出事件）；不改对外契约
- 研发分支：两个仓库都在 `main` 上直接修改（需求发起人 2026-12-26 确认）
- 任务计划状态：已确认，后端与前端均已实施；自动化验证已做，T-14 的页面核对待后端重启后进行，详见各任务结果
- 负责人：实施：ZCode（本会话）；验收：需求发起人
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 指纹回归基线测试（改动前的指纹数值） | 无 | 无 | Design 1、3.3；AC-11 | 已完成 |
| T-02 | 指纹的任务成分（`SignalSupport`、`SignalFingerprint`、`SignalMergeService.newFingerprint`） | T-01 | 无 | Design 3.3；AC-02、AC-11 | 已完成 |
| T-03 | 迁移脚本与 H2 验收测试 | 无 | 可与 T-01、T-02 并行 | Design 3.1、3.9；AC-06 | 已完成 |
| T-04 | 四条 SQL 模板种子（含静默任务） | 无 | 可与 T-01 到 T-03 并行 | Design 3.4 | 已完成 |
| T-05 | 任务失败采集器（新失败的增量采集） | T-02、T-03、T-04 | — | Design 2.2、3.2、3.5；AC-01、AC-05、AC-08、AC-09、AC-10 | 已完成 |
| T-06 | 任务失败采集任务 | T-05 | — | Design 3.6 | 已完成 |
| T-07 | 卡死采集并入「XXL-JOB失败巡检」 | T-04、T-05 | 可与 T-06 并行 | Design 2.2、3.4；AC-04 | 已完成 |
| T-08 | 来源登记、事件分类、核实任务正文的“任务”标签 | T-02 | 可与 T-05 到 T-07 并行 | Design 3.1、3.3、3.7 | 已完成 |
| T-09 | 归并集成验证（任务 × 异常） | T-02、T-05 | 可与 T-10 并行 | Design 2.2；AC-01、AC-02 | 已完成 |
| T-10 | 前端：事件列、详情、平台已有来源清单 | 契约确定即可 | 可与 T-05 到 T-09 并行 | Design 2.3；AC-07 | 已完成 |
| T-11 | 静默任务按任务出事件 | T-05 | 可与 T-06 并行 | Design 2.2、6；AC-12 | 已完成 |
| T-12 | 回归与联调验收 | T-05 到 T-10 | — | AC-03、AC-06、AC-13；AC-14 的页面核对 | 自动化已完成；运行环境联调做了一部分（2026-12-26 晚至 12-27 早），未做的见任务结果 |
| T-13 | 交付：归档登记与文档更新 | T-12 | — | Design 5 | 已完成 |
| T-14 | 采集通道不可用出事件 | T-05 | 可与 T-10 到 T-13 并行 | Design 2.1 第 8 条、2.2、3.2；AC-14 | 代码与自动化测试已完成（2026-12-27）；页面核对待后端重启后进行 |

执行顺序：T-01 → T-02 →（T-05 → T-06、T-07、T-09）；T-03、T-04、T-08、T-10 可并行；T-11 待确认后插入 T-07 之后；最后 T-12、T-13。T-01 必须先于 T-02 执行，基线数值要在改动前产生。两个仓库各自独立提交；数据库只有 T-03 一个迁移脚本，没有共享写入。

## 3. 任务明细

### T-01：指纹回归基线测试

- 描述与目标：在改动任何代码之前，用现有代码算出几组 ELK 样例的指纹并固定到测试里，作为“其他来源指纹不变”的依据。
- 输入（设计章节、契约、已有代码/前置任务产物）：`SignalFingerprint` 现有实现；`SignalFingerprintTest` 的样例（带堆栈、纯文本、`Caused by` 链）。
- 输出（代码、测试、文档或其他可核实产物）：新增测试类，断言这些样例的指纹等于记录的 64 位十六进制值，另含一组降级指纹。
- 前置依赖：无。
- 允许修改范围：`workhub-service/src/test/.../ops/signal/` 下新增测试文件。
- 明确不修改范围：全部生产代码。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 基线测试在改动前的代码上通过。
- [ ] 样例覆盖带堆栈、纯文本、`Caused by` 链、降级四种情形。

计划验证方式（尚未执行）：运行新增测试类，记录输出。

状态及真实结果：已完成。新增 `workhub-service/src/test/.../ops/signal/SignalFingerprintBaselineTest.java`：7 组样例（带 Caused by 的堆栈、无 Caused by 的堆栈、纯文本、纯文本加 error_type、error_type 压过堆栈、降级指纹、不配应用包名）在改动前的 `main@2a50ec24` 上算出并固定；改动前运行 1/1 通过。

### T-02：指纹的任务成分

- 描述与目标：给指纹增加只对任务失败来源生效的任务成分，并让字典条目、事件在带堆栈时也带任务。
- 输入：Design 3.3；`SignalSupport`、`SignalFingerprint`、`SignalMergeService.ingestRows`、`newFingerprint`。
- 输出：`SignalSupport` 的按任务归并来源集合与取值方法；`SignalFingerprint.Input`、`Parts` 的任务成分，`hash`、`degraded` 带上它；`SignalMergeService` 构造 `Input` 与写字典 `logger_name` 的改动；单元测试。
- 前置依赖：T-01。
- 允许修改范围：`SignalSupport.java`、`SignalFingerprint.java`、`SignalMergeService.java` 及对应测试。
- 明确不修改范围：分流、攒批、批次、核实相关代码；`SignalIncidentMapper`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] T-01 的基线测试全部通过（既有来源指纹逐位不变）。
- [ ] 同一服务、同一异常、不同任务，指纹不同；同一任务同一异常，指纹相同。
- [ ] 带堆栈的任务失败信号，字典条目的 `logger_name` 是任务；带堆栈的 ELK 信号这一项仍为空。
- [ ] 边界：任务成分为空白时按没有处理，指纹与不带任务时相同。

计划验证方式（尚未执行）：`SignalFingerprintTest`、`SignalMergeServiceTest` 新增用例；T-01 基线测试。

状态及真实结果：已完成。改动：`SignalSupport.subjectOf`（只有 `XXL_JOB_TASK` 给任务成分）、`taskTitle`、`taskName`；`SignalFingerprint.Input`、`Parts` 加任务成分，`hash` 只在有值时追加，`degraded` 同样带上；`SignalMergeService` 构造 `Input` 时传任务成分、`newFingerprint` 把任务写到 `logger_name`。验证：`SignalFingerprintTest` 新增 2 例（17/17）、`SignalSupportTest` 新增 2 例（5/5）、基线测试改动后仍 1/1 逐位相同、`SignalMergeServiceTest` 25/25。

### T-03：迁移脚本与 H2 验收测试

- 描述与目标：登记信号源 `XXL_JOB_TASK` 并默认启用，停用整库状态来源 `XXL_JOB`。
- 输入：Design 3.1、3.9；现有迁移 `V20261220_210000__patrol_signal_slow_sql_source.sql` 与测试 `SignalSlowSqlCleanupMigrationTest` 的写法。
- 输出：`V20261226_180000__patrol_xxl_job_task_signal_source.sql`；`workhub-bootstrap` 下的 H2 验收测试。
- 前置依赖：无。
- 允许修改范围：`workhub-bootstrap/src/main/resources/db/schema/mysql/` 新增一个脚本；`workhub-bootstrap/src/test/java/cn/aslight/workhub/maintenance/` 新增测试。
- 明确不修改范围：已有迁移脚本；表结构。
- 项目补充任务字段（适用时）：迁移可重复执行。

验收条件：

- [ ] 执行后 `XXL_JOB_TASK` 存在且启用，字段值与 Design 3.1 一致。
- [ ] 原先启用的 `XXL_JOB` 变为停用；原来已停用的保持停用。
- [ ] `ELK`、`ELK_SLOW_SQL` 及人工登记的来源不变。
- [ ] 脚本重复执行结果不变。

计划验证方式（尚未执行）：运行新增迁移测试。

状态及真实结果：已完成。`V20261226_180000__patrol_xxl_job_task_signal_source.sql`：插入 `XXL_JOB_TASK`（不存在时）并把仍启用的 `XXL_JOB` 停用。验证：服务层 `XxlJobTaskSignalSourceMigrationTest` 在 H2 上真实执行与重复执行（2/2）；`workhub-bootstrap` 的 `XxlJobTaskSignalSourceMigrationTest` 核对 Flyway MySQL 解析与脚本结构（见 T-12 的回归结果）。

### T-04：三条 SQL 模板种子

- 描述与目标：提供最大日志 ID、增量异常日志、卡死日志三条只读模板。
- 输入：Design 3.4；`FuncCallSqlSeeds` 里 `OPS_XXL_*` 的写法；`XxlJobMonitorCollector` 的五态谓词与执行器过滤片段。
- 输出：`FuncCallSqlSeeds` 新增三个种子；渲染结果的单元测试。
- 前置依赖：无。
- 允许修改范围：`FuncCallSqlSeeds.java` 及其测试。
- 明确不修改范围：已有种子；`FuncCallSchemaInitializer`。
- 项目补充任务字段（适用时）：种子经启动初始化写入库里，不需要迁移。

验收条件：

- [ ] 三条模板用样例参数渲染出的 SQL 含正确的库限定、水位范围、异常条件、执行器过滤与条数上限。
- [ ] 边界：执行器过滤为空串时模板仍然成立；库名经过与现有模板相同的转义。

计划验证方式（尚未执行）：`FunctionCallService(SeedsTemplateStore, 伪造查询客户端)` 渲染后断言。

状态及真实结果：已完成。`FuncCallSqlSeeds` 新增 `OPS_XXL_TASK_SIGNAL_MAX_ID`、`OPS_XXL_TASK_SIGNAL_PAGE`、`OPS_XXL_TASK_STUCK_PAGE`、`OPS_XXL_TASK_SILENT_PAGE`（比草案多一条静默任务）。没有单独的渲染测试：四条模板经 `FunctionCallService` 真实渲染后的 SQL 在 `XxlJobTaskSignalCollectorTest` 里逐条断言（库限定、水位范围、异常条件、执行器过滤为空与不为空、条数上限）。

### T-05：任务失败采集器

- 描述与目标：按 Design 2.2、3.2 实现新失败的增量采集：水位、限量、字段映射、首行拆分、经统一入口写入。
- 输入：T-02、T-03、T-04；`SignalCursorMapper`、`SignalIngestService`、`SignalSourceService`、`OpsMonitorMapper`。
- 输出：`service/ops/signal/XxlJobTaskSignalCollector.java`；单元与集成测试（H2 上跑真实迁移与生产 Mapper，查询客户端用伪造实现）。
- 前置依赖：T-02、T-03、T-04。
- 允许修改范围：`service/ops/signal/` 新增文件及测试。
- 明确不修改范围：`SignalIngestService`、归并相关代码、`OpsMonitorService`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 首次运行只建立水位，不写信号行（AC-09）。
- [ ] 水位之后的新失败逐条写入，字段与 Design 3.2 一致；标题是 `job#ID 任务描述`（AC-01 的数据部分）。
- [ ] 同一行重复处理不产生第二行（AC-05）。
- [ ] 读到上限时水位只推进到最后一行，剩余部分下一轮继续（AC-10）。
- [ ] 信号源停用时整轮跳过且水位不动；启用后从原水位继续（AC-08）。
- [ ] 边界：首行为“中文前缀：异常类”的执行失败，写入后堆栈里异常类独占一行；某个库查询失败时该库水位不动、其他库照常。

计划验证方式（尚未执行）：新增采集器测试。

状态及真实结果：已完成。新增 `service/ops/signal/XxlJobTaskSignalCollector.java`。`XxlJobTaskSignalCollectorTest` 20/20（其中 4 条属于 T-14）：首次只建水位、两条新失败的字段映射（含首行拆分）、重复由唯一键挡住、读到上限只推进到最后一行（5000 行）、缺日志 ID 的行计为校验不通过且不挡水位、执行器条件、来源停用跳过且水位不动并在启用后继续、单库失败不影响他库而全部失败时任务抛出、首行拆分的四种情形、执行器与库名不合法；v1.2 补三条：连续失败只在第 1 轮和之后第 10 轮写审计、读成一轮后重新计数、各监测配置各数各的。偏差：水位按监测配置（`XXL_JOB_TASK_LOG:M<ID>`）而不是按库，原因见 Design 3.5。v1.2 细化：某条监测配置连续失败时，告警日志和失败审计 `SIGNAL_XXL_TASK_COLLECT_FAILED` 只在开始失败和之后每隔 10 轮写一次（带连续轮数），见 Design 第 6 节第 8 条。v1.3（T-14）：记录失败时另写一行「采集通道不可用」的信号。

### T-06：任务失败采集任务

- 描述与目标：新增 `OPS_XXL_JOB_SIGNAL_COLLECT`，默认 60 秒固定延迟，调用采集器。
- 输入：Design 3.6；`XxlJobFailureMonitorJob` 的写法。
- 输出：`job/XxlJobTaskSignalCollectJob.java`；如有任务清单类测试则同步更新。
- 前置依赖：T-05。
- 允许修改范围：`workhub-job/.../job/` 新增文件及相关测试。
- 明确不修改范围：调度框架、`DynamicJobScheduler`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 任务编码、名称、调度类型、默认调度值与 Design 3.6 一致。
- [ ] 边界：采集器抛出异常时任务向上抛出，由任务框架记为失败。

计划验证方式（尚未执行）：任务类单元测试；启动后在定时任务页核对种子。

状态及真实结果：已完成。新增 `job/XxlJobTaskSignalCollectJob.java`：`OPS_XXL_JOB_SIGNAL_COLLECT`、XXL-JOB任务失败采集、`FIXED_DELAY` 60000 毫秒、默认启用。任务类没有单独的单元测试；采集器全部失败时向上抛出的行为在 `XxlJobTaskSignalCollectorTest` 里覆盖。种子是否出现在定时任务页留到联调核对（T-12）。

### T-07：卡死采集并入「XXL-JOB失败巡检」

- 描述与目标：现有 30 分钟巡检在整库统计之外，另查卡死行并按任务写信号行。
- 输入：T-04、T-05；`XxlJobFailureAlertService.scanAndAlert`、`XxlJobFailureAlertServiceTest`。
- 输出：`scanAndAlert` 的改动；采集器提供的卡死写入方法；测试。
- 前置依赖：T-04、T-05。
- 允许修改范围：`XxlJobFailureAlertService.java`、新增的采集器、对应测试。
- 明确不修改范围：`XxlJobMonitorCollector` 的统计与状态判定；`MonitorStatusService`；服务监测页接口。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 超过卡死阈值、触发时间在回看窗口内的日志，产生一条 `source_event_id` 以 `:stuck` 结尾的信号行，消息写明卡死（AC-04）。
- [ ] 同一行在下一轮巡检再查到时不重复写入。
- [ ] 边界：整库统计查询失败时，卡死查询不执行，原有失败处理不变。

计划验证方式（尚未执行）：`XxlJobFailureAlertServiceTest` 扩展。

状态及真实结果：已完成。`XxlJobFailureAlertService.scanAndAlert` 在整库统计成功后调用 `ingestStuck`、`ingestSilent`，两者出错只记日志；采集器用延迟注入的字段接入。`XxlJobFailureAlertServiceTest` 3/3（整库统计成功后采集、失败时跳过、采集自身出错不影响监测状态），卡死行在 `XxlJobTaskSignalCollectorTest` 里覆盖（窗口、字段、重复不写）。

### T-08：来源登记、事件分类与核实任务正文

- 描述与目标：把 `XXL_JOB_TASK` 登记为平台已有来源，增加事件分类常量，核实任务里把这类事件的“logger”标成“任务”。
- 输入：Design 3.1、3.3、3.7；`SignalSourceService.BUILT_IN`、`SystemAlertEventCategory`、`SignalTurnPrompt`。
- 输出：三处小改动及测试更新。
- 前置依赖：T-02。
- 允许修改范围：`SignalSourceService.java`、`SystemAlertEventCategory.java`、`SignalTurnPrompt.java` 及测试。
- 明确不修改范围：信号源页接口；系统预警页及其查询。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] `XXL_JOB_TASK` 不能删除、可以停用（与另外三个平台已有来源一致）。
- [ ] `XXL_JOB_FAILURE` 可以作为分类值写入并通过统一入口。
- [ ] 带任务的信号在核实任务正文里显示“任务：…”；ELK 事件仍显示“logger”。

计划验证方式（尚未执行）：`SignalSourceServiceTest`、`SignalTurnPromptTest` 扩展。

状态及真实结果：已完成。`SignalSourceService.BUILT_IN` 加 `XXL_JOB_TASK`；`SystemAlertEventCategory.XXL_JOB_FAILURE`；`SignalTurnPrompt` 对该来源把“logger”一行写成“任务”。验证：`SignalSourceServiceTest` 8/8（不能删除、可停用）、`SignalTurnPromptTest` 14/14。

### T-09：归并集成验证

- 描述与目标：在 H2 基座上验证任务失败信号归并后的结果符合「系统 × 任务 × 异常」。
- 输入：T-02、T-05；`SignalMergeServiceTest`、`PatrolSignalTestBase`。
- 输出：归并测试用例。
- 前置依赖：T-02、T-05。
- 允许修改范围：`workhub-service/src/test/.../ops/signal/` 下测试。
- 明确不修改范围：生产代码。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 两个任务各自失败，得到两条事件，服务的执行器名与任务的标题各不相同（AC-01）。
- [ ] 同一任务两种异常是两条事件；同一任务同一异常多次失败是一条事件且次数累加（AC-02）。
- [ ] 这些事件的原因是「新指纹」并进入待派；事件不带硬信号原因。
- [ ] 指纹被标为噪声的任务不再建事件。

计划验证方式（尚未执行）：运行归并测试。

状态及真实结果：已完成。新增 `XxlJobTaskSignalMergeTest` 5/5：两个任务两条事件且各带任务、同一任务两种异常两条事件而同一异常累加、走「新指纹」并进批次且没有直通、ELK 事件的指纹逐位不变且 logger 仍为空、标噪声只影响那个任务。

### T-10：前端

- 描述与目标：信号事件页对任务失败事件按「任务名 · 事件描述」显示，详情标签改为「任务」；平台已有来源清单加上新来源。
- 输入：Design 2.3；`signalConfig.ts` 的 `incidentTitle`、`SignalIncidentPanel.vue`、`tests/agent-patrol-pages.test.mjs`。
- 输出：前端改动与测试。
- 前置依赖：无（契约由 Design 2.3 确定）。
- 允许修改范围：`src/views/ops/patrol/signalConfig.ts`、`src/views/ops/patrol/SignalIncidentPanel.vue`、相关类型与测试。
- 明确不修改范围：其他页面；接口调用。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 任务失败事件的标题行是 `任务名 · 事件描述`，任务名不带 `job#ID`；描述为空或与任务名相同时只显示任务名（AC-07）。
- [ ] 这类事件的副行只显示服务；详情里「任务」一项显示 `job#ID 任务描述`。
- [ ] 边界：ELK 事件的标题行、副行、详情与改动前一致；`loggerName` 为空的任务失败事件退回到通用显示。
- [ ] `BUILT_IN_SOURCES` 含 `XXL_JOB_TASK`，信号源页对它不提供删除。

计划验证方式（尚未执行）：`node --test tests/agent-patrol-pages.test.mjs tests/patrol-dashboard.test.mjs`；`npm run build`。

状态及真实结果：已完成。`signalConfig.ts`：`incidentTitle` 对任务失败事件返回「任务名 · 事件描述」（任务名不带 `job#ID`；描述为空或与任务名相同时只显示任务名；logger 位不是任务时退回通用显示），新增 `isTaskFailureIncident`、`taskName`，`BUILT_IN_SOURCES` 加 `XXL_JOB_TASK`；`SignalIncidentPanel.vue`：这类事件的副行只留系统名，详情里 logger 一项标成「任务」并显示 `job#ID 中文名`。验证：`signal-config.test.mjs` 新增 1 例、`agent-patrol-pages.test.mjs` 新增 1 例；前端全量 `node --test tests/*.test.mjs` 371/371；`npm run build`（含 vue-tsc）通过。

### T-11：静默任务按任务出事件

- 描述与目标：启用中但没有按时触发（下一次触发时间落后 10 分钟以上，或没有下一次触发时间）的任务，按任务各出一个事件；一次停摆超过 20 个任务时只出一条整库事件。
- 输入：Design 2.2、3.2、3.4（实施补充）；`OPS_XXL_TASK_SILENT_PAGE`；T-05 的采集器。
- 输出：`XxlJobTaskSignalCollector.ingestSilent`，由 T-07 的调用点接入。
- 前置依赖：需求发起人的答复（“静默任务就是该跑没跑的异常吧”，按纳入本期理解）；T-05。
- 允许修改范围：采集器与测试。
- 明确不修改范围：不新增状态类来源，不改迁移脚本里的来源行。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 没有按时触发的任务各写一行信号，标题是任务、消息写明调度停摆与落后的分钟数；同一轮重复执行不重复写。
- [x] 下一轮巡检再各写一行（来源内唯一 ID 带本轮时间键），事件靠它保持活跃并累计次数。
- [x] 边界：超过 20 个时只写一行整库事件；没有下一次触发时间、没有执行器组的任务也有合理的标题与服务名。

计划验证方式（尚未执行）：`XxlJobTaskSignalCollectorTest` 的两个静默用例。

状态及真实结果：已完成。与草案的做法不同：没有另登记状态类来源和写翻转，而是每轮巡检按任务写一行日志类信号，恢复靠“没有新行”自然停止（Design 第 6 节“实施补充”第 1、2 条）。`XxlJobTaskSignalCollectorTest` 中 2 例覆盖逐任务写入、下一轮再写、同一轮不重复与超过 20 个的整库事件。事件在不再静默后转已停止这一条依赖归并既有的停止规则（30 分钟没有新信号），没有为静默任务单独写用例。

### T-12：回归与联调验收

- 描述与目标：后端全量回归、前端测试与构建；在开发环境联调核对页面与时效。
- 输入：T-05 到 T-10。
- 输出：回归输出、联调记录（写在本文档的状态及真实结果里）。
- 前置依赖：T-05 到 T-10。
- 允许修改范围：只修复本需求引入的问题。
- 明确不修改范围：与本需求无关的存量失败（发现后单独说明）。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 后端 `mvn -o -B test -pl workhub-bootstrap -am` 无失败（AC-12）。
- [ ] 前端测试与构建通过。
- [ ] 开发环境里触发一次任务失败，从落日志到出现在信号事件列表不超过 2 分钟（AC-03）。
- [ ] 信号源页显示 `XXL_JOB_TASK` 启用、`XXL_JOB` 停用；服务监测页的状态展示照旧（AC-06）。

计划验证方式（尚未执行）：上述命令与页面核对。

状态及真实结果：自动化部分已完成；运行环境里的联调于 2026-12-26 晚至 2026-12-27 早，在需求发起人自己启动的开发环境（后端 8080、前端 9091、开发库）里做了一部分，逐项如下。

  - 后端 `mvn -o -B test -pl workhub-bootstrap -am`（v1.1，不排除任何用例）：mcp-server 129（跳过 1）、service 2820（跳过 37）、controller 215、bootstrap 126（跳过 50），0 失败，BUILD SUCCESS，2 分 11 秒。跳过的都是需要真实 MySQL、ZCode 命令行或只在 Windows 上跑的既有用例，与本需求无关。
  - 前端 `node --test tests/*.test.mjs` 371/371；`npm run build`（含 vue-tsc 类型检查）通过。
  - 过程记录：提交前的最后一处清理（去掉一个没用到的参数）在一条日志语句里留下了对它的引用，被全量回归拦下（service 模块编译失败），修正后重跑通过。
  - v1.2 回归（2026-12-27，采集失败限频之后，同一条命令、不排除任何用例）：mcp-server 129（跳过 1）、service 2823（跳过 37，比 v1.1 多的 3 条是新增的限频测试）、controller 215、bootstrap 126（跳过 50），0 失败，BUILD SUCCESS，2 分 01 秒。前端没有改动，没有重跑。
  - v1.3 回归（2026-12-27，采集通道不可用出事件之后，同一条命令、不排除任何用例）：mcp-server 129（跳过 1）、service 2829（跳过 37，比 v1.2 多的 6 条是 T-14 新增的测试）、controller 215、bootstrap 126（跳过 50），0 失败，BUILD SUCCESS，2 分 03 秒。前端没有改动，没有重跑。
  - v1.3 补记回归（2026-12-27，“堡垒机”改叫“SSH 隧道”、通道事件合成一条之后，`mvn -o -pl workhub-mcp-server,workhub-service,workhub-controller -am test`）：mcp-server 129（跳过 1）、service 2831（跳过 37，比上次多的 2 条是 T-14 新增的）、controller 215，0 失败，BUILD SUCCESS。bootstrap 与 job 没有重跑；前端只改了标签与提示文字，没有重跑构建。
  - 运行环境联调里已核实的：
    - 迁移 `V20261226_180000` 于 2026-12-26 22:03:48 执行（Flyway 记录 “Successfully applied 1 migration”）；之后每次重启校验 179 个迁移、库版本 `20261226.180000`、无需再迁移。
    - 信号源页（AC-06）：`XXL_JOB_TASK`（xxljob 任务失败，日志类，定时采集 60 秒）启用、写入计数 1 / 0 / 0；`XXL_JOB`（xxljob 执行监测）停用。服务监测接口里 8 条 XXL-JOB 监测的上次状态与检查时间（22:00 那轮，7 个 ERROR、1 个 UP）照旧，服务监测页没有再点开看。“整库状态不再产生新事件”目前只核实到来源已停用、最后一条整库状态事件是 17:30 的 #1651：改动后的巡检都因断连或堡垒机失败而没有产生状态结果，这一半要等通道恢复后才能在运行环境里看到。
    - 定时任务：`OPS_XXL_JOB_SIGNAL_COLLECT`（XXL-JOB任务失败采集，`FIXED_DELAY` 60000，启用）约每 65 秒执行一次、每次 3–5 秒、状态成功；`OPS_XXL_JOB_FAILURE_MONITOR`（XXL-JOB失败巡检，`0 */30 * * * *`）照旧。
    - 水位：22:04:11–22:04:15 为 8 条监测配置（7 个库，`lease_xxl_job_250` 上的两条配置各建各的水位）各写一条 `SIGNAL_XXL_TASK_CURSOR_INIT` 审计。
    - 真实样本（AC-01、AC-02、AC-07）：22:47:11 采集器读到 1 条真实失败并写入（`monitors=8, rows=1, written=1, duplicates=0, rejected=0, failedMonitors=0`），22:47:32 归并成事件 #1657——来源 `XXL_JOB_TASK`、任务 `job#270 个人渠道线上审核通过之后发起扣款`、服务 `thctay-marketing`、物流平台 / PROD、异常类 `AchievementException`、消息模板「【该客户卡不存在】」、原因“新问题”。信号事件列表的事件列显示「个人渠道线上审核通过之后发起扣款 · 【该客户卡不存在】」，副行只有服务名；详情抽屉里有“任务 job#270 个人渠道线上审核通过之后发起扣款”“来源 XXL_JOB_TASK”“硬信号直通 未通报”。22:48:39 进入批次 #308 派发核实；核实因当晚开发库断连而中断（“执行器失联，CLI 进程已结束但没有取得回复”），与本需求无关。事件 30 分钟后转为已停止。
  - 运行环境联调里没有做或没能做的：
    - AC-03 的 2 分钟时效没有在通道正常时量过：那条真实失败发生在 22:30:00，当时开发库断连、采集停摆，22:46 重启后的第一轮才采到。
    - AC-04 卡死与 AC-12 静默任务在运行环境里没有看到信号行：改动后第一次巡检应在 22:30，正好撞上开发库断连；之后到 12-27 07:12 开发库一直连不上。12-27 07:30 那轮是改动后第一次真正跑起来的巡检，但堡垒机认证失败，8 条监测配置的整库统计全部查询失败，日志为 `XXL-JOB failure alert scan finished. monitorCount=8, failureCandidateCount=0, stuckTaskSignals=0, silentTaskSignals=0`——新加的两个计数字段已经出现在日志里，卡死与静默的查询没有执行到（同一时段采集器每轮 8 条监测配置里 7 条查询失败）。这两项只有 H2 上的单元测试覆盖，要等堡垒机恢复后看一次巡检日志。
    - AC-08 的页面开关操作没有做（来源停用与启用的行为只有单元测试）。
  - 联调中发现并处理的（v1.2）：堡垒机认证失败期间，采集器每分钟写 7 条告警和 7 条 `SIGNAL_XXL_TASK_COLLECT_FAILED` 审计（10 分钟 70 条，操作审计没有清理任务）。需求发起人 2026-12-27 选择“状态变化时记，之后限频”，已在 T-05 修改并补测试；后端重启后生效。
  - 剩余风险：① 卡死与静默查询按时间范围取数，xxl-job 库上有没有可用索引没有核实，数据量大时可能较慢；② SQL 执行审计每库每轮两条，依赖现有的函数调用审计清理任务；③ 事件上的“首次出现 / 最近出现”是入库时间，采集停摆期间会晚于失败实际发生的时间（昨晚的样本晚了 17 分钟），通道正常时相差不超过采集加归并的间隔；④ 事件的“应用帧”是 xxl-job 的反射调用帧，见 Design 第 6 节第 7 条。

### T-14：采集通道不可用出事件

- 描述与目标：采集任务读不了某个 xxl-job 库时，在记录失败的同时写一行「采集通道不可用」的信号，归并后合成一条事件，不按库拆也不按失败原因拆（Design 第 6 节第 11 条）；核实任务正文对这种事件加一行说明，免得被当成业务任务失败去核实。全平台把“堡垒机”改叫“SSH 隧道”（Design 第 6 节第 10 条）。
- 输入：Proposal v1.2 的 AC-14；Design 2.1 第 8 条、2.2、3.2 末尾、第 6 节第 9 至 11 条。
- 输出：`service/ops/signal/SignalSupport.java`（标题、服务名、业务线三个常量与判定、固定的一句消息模板与 `fingerprintMessage`）、`XxlJobTaskSignalCollector.java`（记录失败时写信号行）、`SignalTurnPrompt.java`（说明一行）、`SignalMergeService.java`（取参与指纹的消息一处）及测试。改名（Design 第 6 节第 10 条）：mcp-server 的 `ssh/`、`db/` 两个包的异常文案、注释与日志；`service/mcp/` 下管理页相关的校验与连接测试文案、`McpRuntimeService` 给数字员工的说明及测试；前端 `McpResourceView.vue` 的标签与提示；`业务运维分析方法.md`、`mcp-server.md`。前端不改：消息模板与任务位相同，事件列按任务失败事件的规则只显示「采集通道不可用」，具体原因在详情的代表性日志与原始信号里。
- 前置依赖：T-05。
- 允许修改范围：上述类及其测试；隧道层两个类的文案；管理页相关的文案（后端与前端）；`业务运维分析方法.md`、`mcp-server.md`。
- 明确不修改范围：归并与分流的其他部分（只改取参与指纹的消息一处）；整库巡检查询失败时的处理（仍只记 `CHECK_FAILED` 流水与服务监测状态）；类名、字段名、表名与已执行的迁移脚本；前端的事件列。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 读不了某个库时写入一行通道信号：标题「采集通道不可用」、消息是失败原因、服务 `xxljob-collect`、业务线是工作台 `BL000000`、环境沿用监测配置、分类 `XXL_JOB_FAILURE`、没有堆栈（AC-14）。
- [ ] 同一轮里几条监测配置因同一条原因失败只留一行；归并后不按库拆也不按失败原因拆，是一条事件，消息模板就是「采集通道不可用」、事件列只显示这一句，失败原因在详情的代表性日志与原始信号里；事件带「采集通道不可用」、走「新指纹」、不直通（AC-14）。
- [ ] 通道信号与失败日志、审计同一个节奏：连续失败期间不每轮写，恢复后不再写（AC-14 的“保持活跃、恢复后转已停止”由归并的停止规则实现）。
- [ ] 通道信号写不进去时只记日志，失败审计照常（边界）。
- [ ] 核实任务正文对通道事件有说明，对业务任务失败没有（AC-14）。
- [ ] 产品里不再出现“堡垒机”：隧道层的异常文案、通道事件、核实提示、管理页、数字员工的 MCP 说明都叫“SSH 隧道”（Design 第 6 节第 10 条）。
- [ ] 回归通过（AC-13）。

计划验证方式：单元测试与归并集成测试；联调时在页面核对。

状态及真实结果：代码与自动化测试已完成（2026-12-27）。`XxlJobTaskSignalCollectorTest` 20/20（新增 4 条：通道信号的行字段、与失败同一个节奏并在恢复后停写、同一轮同一条原因只留一行且各监测配置的失败审计照旧、通道信号被拒时不影响失败审计）；`XxlJobTaskSignalMergeTest` 6/6（新增 1 条：两种原因的三行归进同一事件、消息模板固定且代表性消息带着原因、记在工作台名下、走「新指纹」、不直通；起初按原因各成一条，需求发起人看过运行结果后改为合成一条）；`SignalSupportTest` 6/6（新增 1 条：通道信号换成固定的一句，任务失败与其余来源原样）；`SignalTurnPromptTest` 15/15（新增 1 条：说明只出现在通道事件后面）。记在工作台名下、与失败日志同一个节奏写入是实施方定的默认，已记在 Design 第 6 节第 9 条。改名（2026-12-27，需求发起人要求全部叫“SSH 隧道”，Design 第 6 节第 10 条）：隧道层的异常文案、注释与日志，管理页的校验与连接测试文案（后端与前端 `McpResourceView.vue`），给数字员工的 MCP 说明，`业务运维分析方法.md`、`mcp-server.md` 都改了口；类名、字段名、表名与已执行的迁移脚本不动。`McpDatabaseConnectionTesterTest` 6/6（新增 1 条：隧道层报“SSH 隧道认证失败”时保留具体原因，不退成笼统的“SSH 隧道建立失败”）。回归（同日，`mvn -o -pl workhub-mcp-server,workhub-service,workhub-controller -am test`）：mcp-server 129（跳过 1）、service 2831（跳过 37，比上次多的 2 条是 T-14 新增的）、controller 215，0 失败，BUILD SUCCESS。前端只改了标签与提示文字，没有重跑构建。页面核对没有做：改动在后端重启后才生效，见 T-12。

### T-13：交付

- 描述与目标：登记归档说明的需求清单，并提示需要在外部更新的文档。
- 输入：T-12。
- 输出：`docs/研发规范/SDD/归档/README.md` 增加一行；交付说明。
- 前置依赖：T-12。
- 允许修改范围：`README.md`。
- 明确不修改范围：其他需求的目录。
- 项目补充任务字段（适用时）：系统现状与迭代日志在数据库里，由需求发起人或有权限的一方更新；数字员工平台数据指引由管理员维护。

验收条件：

- [ ] 归档说明的需求清单有本需求的链接。
- [ ] 交付说明里列明需在外部更新的三处（系统现状、迭代日志、平台数据指引）。

计划验证方式（尚未执行）：查看文件与说明。

状态及真实结果：已完成。`docs/研发规范/SDD/归档/README.md` 的需求清单加了一行。需要在外部更新的三处（数据库里的工作台系统现状与迭代日志、管理员维护的数字员工平台数据指引）不属于本仓库，写在交付说明里提醒。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 → T-05、T-09、T-12；AC-02 → T-02、T-09；AC-03 → T-12；AC-04 → T-07；AC-05 → T-05、T-07；AC-06 → T-03、T-12；AC-07 → T-10、T-12；AC-08 → T-05；AC-09 → T-05；AC-10 → T-05；AC-11 → T-01、T-02；AC-12（静默任务）→ T-11；AC-13（回归）→ T-12；AC-14（采集通道不可用）→ T-14、T-12。
- Design 接口/数据/非功能约束是否均有承接：采集与水位 → T-05、T-06；卡死 → T-07；静默任务 → T-11；指纹成分 → T-02、T-08；迁移 → T-03；模板 → T-04；前端 → T-10；采集通道不可用 → T-14；审计与日志随 T-05、T-07 实现，在各自测试里核对。
- 未覆盖项及原因：没有未覆盖的设计项。运行环境联调里还没有拿到的证据：AC-03 的 2 分钟时效（没有在通道正常时量过）、AC-04 卡死与 AC-12 静默任务的信号行（12-27 07:30 的巡检因堡垒机认证失败没有执行到）、AC-06 里“整库状态不再产生新事件”的运行证据（同上）、AC-08 的页面开关操作、AC-14 的页面核对（T-14 的改动在后端重启后才生效；重启后只要堡垒机仍不通，事件列表里应出现一条「采集通道不可用」，详情的代表性日志里是“数据库查询失败：SSH 隧道认证失败”之类的原因）。其余（迁移、任务种子、水位、来源开关、真实失败到事件与页面的链路）已在 2026-12-26 晚至 12-27 早核实，见 T-12 的结果。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-13 已登记归档索引；数据库里的系统现状与迭代日志、数字员工平台数据指引由需求发起人或有权限的一方在联调验收后更新。
- 关联 Proposal、Design 与契约的版本链接：Proposal v1.2、Design v1.3，同目录。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：Proposal v1.0、Design v1.0、Tasks v1.0 的全部范围，需求发起人于 2026-12-26 确认并指示开工。确认结论：整库状态信号停用；任务失败不直通；事件列显示「任务名 · 事件描述」，列表不带 `job#ID`，详情里显示 `job#ID` 和中文名；两个仓库都在 `main` 上修改。静默任务：需求发起人的答复是“静默任务就是该跑没跑的异常吧”，实施方按“纳入本期、排在最后”理解并据此执行，未收到相反指示；这一点在交付说明里单独标明。2026-12-27 在运行环境测试后，需求发起人对联调中发现的“采集失败每轮都写告警和审计”选择了“状态变化时记，之后限频”（Design 第 6 节第 8 条），实施方据此修改并补测试，作为 v1.2 记录。同日需求发起人看到堡垒机失败在信号事件里看不到后答复“采集通道不可用应该也要出现在里面吧，否则也不知道有问题了？”，并接受“按失败原因归并、不按库拆；失败期间保持活跃、恢复后 30 分钟自动转已停止；不直通”三点，据此补 AC-14 与 T-14，作为 Proposal v1.2、Design v1.3；其中记在工作台名下、与失败日志同一个节奏写入是实施方定的默认，需求发起人没有逐项确认。同日需求发起人看过运行结果后提出“都改叫 SSH 隧道吧”，并问“那俩问题能不能从事件的角度合并”；实施方据此把产品里的“堡垒机”统一改叫“SSH 隧道”（Design 第 6 节第 10 条），并把通道事件改为不按失败原因拆、合成一条（AC-14 相应调整，Design 第 6 节第 11 条），后者是实施方按这一问的理解执行，未收到相反指示。
