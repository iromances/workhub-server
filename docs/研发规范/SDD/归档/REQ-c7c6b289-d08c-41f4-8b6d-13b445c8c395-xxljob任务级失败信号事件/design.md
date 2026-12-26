# Design：xxljob任务级失败信号事件（REQ-c7c6b289-d08c-41f4-8b6d-13b445c8c395）

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 沿用 Proposal 的固定名称与编码：`xxljob任务级失败信号事件（REQ-c7c6b289-d08c-41f4-8b6d-13b445c8c395）` |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-server` 负责采集、写入、指纹成分与迁移；`workhub-web` 只负责信号事件页的显示 |
| 所属项目或业务线（适用时） | 沿用 Proposal：`工作台（BL000000）` |
| 对应 Proposal 版本 | v1.1 |
| 状态 | v1.0 于 2026-12-26 经需求发起人确认并开工；v1.1 同日回填实施中的细化（静默任务的做法、水位按监测配置、四条模板），都在第 6 节“实施补充”里逐条列出，不改变已确认的验收标准 |
| 当前事实核对环境、分支、时间 | 本机源码，`workhub-server` `main@2a50ec24`、`workhub-web` `main@5d63fc1`，2026-12-26；只读核对，未连运行库 |

## 1. 现状与证据

以下事实于 2026-12-26 只读核对。源码路径省略前缀 `workhub-service/src/main/java/cn/aslight/workhub/service/`。

- 当前流程、模块和代码位置：

  1. **检查。** `workhub-job/.../job/XxlJobFailureMonitorJob.java:34` 的 cron 默认 `0 */30 * * * *`，`ops/XxlJobFailureAlertService.scanAndAlert()` 对每条启用的 `XXL_JOB` 服务监测配置调用一次 `ops/XxlJobMonitorCollector.collect(monitor)`。
  2. **判定。** `collect` 统计最近 7 天的执行日志（`DEFAULT_LOG_DAYS = 7`，`XxlJobMonitorCollector.java:26`）：`triggerFailedCount = executionFailedCount + stuckCount`，`abnormal = triggerFailedCount > 0 || silentJobCount > 0`，据此给出 `ERROR` 或 `UP`（`:182-183`）。统计按整个库聚合，执行器条件只作用于失败明细列表（`:147`）。
  3. **落库。** `ops/signal/MonitorStatusService.recordResult` 锁监测行并比较上一次状态，状态变了才写一行 `ops_monitor_status_transition`（`MonitorStatusService.java:60`）。状态不变不写。
  4. **归并。** `ops/signal/SignalMergeService.ingestTransitions` 读未处理的流水，`applyTransition`（`:497`）按监测类型与监测对象找事件；`hard-signal-types` 默认含 `XXL_JOB`，翻到 ERROR 的事件判为硬信号。
  5. **日志类信号链路（本方案复用）。** ELK 采集写 `ops_system_alert_event`；`SignalMergeService.ingestRows` 为每行构造 `Input(service, environment, errorType, stackTrace, message, title)`（`:224`），`SignalFingerprint.parts` 解析异常、应用帧与消息模板，`hash(Parts)` 由 `service、environment、topException、rootCause、messageTemplate、appFrame、fromStack、logger` 算出（`ops/signal/SignalFingerprint.java:134-137`）。
  6. **标题不进带堆栈信号的指纹。** `parts` 在堆栈可解析的分支里把 logger 传成 `null`（`SignalFingerprint.java:122`），字典与事件上的 logger 也因此为空；只有纯文本错误（没有可解析的堆栈）才靠标题区分出处。`SignalFingerprint.Input` 只在 `SignalMergeService.java:224` 一处构造。
  7. **统一入口。** `ops/signal/SignalIngestService.ingestLog(LogInput)`（`:57`）校验来源（`SignalSourceService.requireWritable`，来源须已登记、已启用、形态一致）、范围与必填项，超宽截断，按唯一键拒绝重复并返回 `DUPLICATE`。
  8. **分流与直通。** `absorb` 调分流时硬信号参数固定为 `false`（`SignalMergeService.java:315`），日志类事件不直通。
  9. **核实任务正文。** `ops/signal/SignalTurnPrompt` 对日志类事件列出服务、异常、应用帧、logger、消息模板与代表性原始日志（`:86-94`）。

- 当前接口、数据及配置：

  | 对象 | 现状 |
  | --- | --- |
  | 信号源 `ops_signal_source` | 种子里 `ELK`（日志类，启用）、`XXL_JOB`（状态类，启用），`MQ`、`SENTRY`、`SERVER`、`SERVICE` 只登记、停用；v1.9 加 `ELK_SLOW_SQL`（日志类，停用）。`BUILT_IN = {ELK, ELK_SLOW_SQL, XXL_JOB}` 不能删除，可以停用（`SignalSourceService.java:41`） |
  | 信号表 `ops_system_alert_event` | 唯一键 `(source_event_id, business_line_code, environment_code, service_name)`；`event_category` 目前只有 `SYSTEM_ERROR`、`SLOW_SQL` 两个值 |
  | 水位表 `ops_signal_cursor` | `name` 为主键（64 位）、`last_id`、`updated_at`；现有 `SIGNAL_ROW`、`MONITOR_TRANSITION` 两个水位 |
  | SQL 模板 | 生产从库里读（`FunctionCallService.DbTemplateStore`）。`ops/FuncCallSchemaInitializer.ensureInitialized()` 把 `FuncCallSqlSeeds.SEEDS` 里库中没有的编码插入，已有且未被页面改过的刷新为种子（`:103-131`）。测试用 `SeedsTemplateStore` 直接读种子 |
  | 指纹回归 | 现有 `SignalFingerprintTest` 只断言指纹长度和相等、不等关系，没有固定数值，不能直接证明改动前后一致 |
  | 定时任务 | 实现 `WorkhubJob` 的任务首次种子时默认启用，调度以 `sys_job_config` 为准 |
  | 系统预警页 | 固定按分类查询：`activeTab === 'slowSql' ? 'SLOW_SQL' : 'SYSTEM_ERROR'`（`workhub-web/src/views/ops/SystemAlertView.vue:176`），其他分类的行不会出现在这个页面 |
  | 信号事件页事件列 | 标题行 `incidentTitle`：日志类取消息模板首行，其次代表日志首行、异常简名、logger（`workhub-web/src/views/ops/patrol/signalConfig.ts:109-117`）；副行是 `服务 · 监测类型 · 异常简名`（`SignalIncidentPanel.vue:492-502`）。详情里 logger 单独一项（`:882`） |
  | 平台已有来源的前端清单 | `BUILT_IN_SOURCES = ['ELK', 'ELK_SLOW_SQL', 'XXL_JOB']`（`signalConfig.ts:307`） |

- 事实来源（路径、提交、环境或只读证据）：本机源码与迁移脚本，逐个人工核对。
- 目标系统当前实现证据及本次重新核对结果：与上表一致。
- 尚未核实的假设：

  1. 各业务线 xxl-job 库 `xxl_job_log.handle_msg`、`trigger_msg` 的实际格式和每天的失败量。本方案按 xxl-job 2.x 的常见格式设计（执行失败的首行是中文前缀后接异常与堆栈；调度失败的 `trigger_code` 不是 200、`handle_msg` 为空），实施时用真实样本核对 3.2 的首行拆分规则。
  2. `xxl_job_log` 在 `trigger_time` 上有没有索引。它决定 3.4 卡死查询的成本。
  3. 各业务线实际配了几条 `XXL_JOB` 监测、执行器条件有没有填。
  4. 两个采集任务在各环境 `sys_job_config` 里的启停与调度值。
  5. 信号表现有的清理规则对 `XXL_JOB_FAILURE` 分类的行是否生效。

## 2. 系统架构

### 2.1 总体方案和设计目标

1. **把 xxl-job 的失败执行日志接成日志类信号。** 每条异常执行日志经统一入口写成一行信号，后面的分流、攒批、核实、通报、建单、标噪声、应检清单回流全部沿用错误日志那条链路。
2. **任务进指纹。** 信号行的标题写 `job#ID 任务描述`。现有指纹在信号带堆栈时不算标题，所以给指纹增加一个“任务”成分，只对任务失败来源生效：有这个成分时它参与计算，其他来源没有这个成分，指纹逐位不变。事件因此按「系统 × 任务 × 异常」归并：同一任务同一异常累计到一个事件，不同异常或不同任务是不同事件。
3. **不直通。** 日志类事件本来就不走硬信号直通，不需要为此改代码。
4. **整库状态信号停用，历史保留。** 只改信号源的启用开关，服务监测页与整库看板不动，已有事件不删。
5. **任务标识用库内稳定的任务 ID。** 任务描述改了不影响归类；同一执行器下描述相同的两个任务也不会混在一起。
6. **卡死和静默任务走同一条链路。** 卡死（执行结果一直不回传）与静默任务（启用中但没有按时触发）也都写成任务失败来源的信号行，归并、分流、核实与新失败完全一样，不另建状态类来源。（实施补充）
7. **一次停摆不刷屏。** 静默任务超过 20 个时多半是调度器本身异常，只写一条整库事件。（实施补充）

### 2.2 主要流程、数据流和状态流

```mermaid
flowchart LR
    A["xxl_job_log 新增的失败日志"] -->|"采集任务每 60 秒按日志 ID 增量读"| B["统一信号入口 ingestLog"]
    S["xxl_job_log 卡死的日志"] -->|"XXL-JOB失败巡检每 30 分钟查一次"| B
    T["xxl_job_info 静默的任务"] -->|"XXL-JOB失败巡检每 30 分钟按任务各写一行"| B
    B --> C["ops_system_alert_event（来源 XXL_JOB_TASK）"]
    C -->|"归并任务每 30 秒"| D["事件：系统 × 任务 × 异常"]
    D --> E["分流、攒批、派巡检员工核实"]
    E --> F["通报、建单、标噪声、应检清单回流"]
```

**新失败的采集（每轮，对每条启用的 `XXL_JOB` 监测配置）：**

1. 信号源 `XXL_JOB_TASK` 没启用时整轮跳过，不动水位。
2. 查这个库当前最大的日志 ID。这个库还没有水位时，以它建立水位、写一条审计，本轮结束，不回填历史。
3. 按水位增量读取已结束的异常日志，单次最多 5000 行。
4. 逐条经统一入口写入；重复的行被唯一键拒绝，计数后继续。
5. 把水位推进到本轮读到的上界。读到 5000 行时上界是最后一行的 ID，其余留给下一轮；否则是第 2 步的最大 ID。推进失败（别的执行器先推进了）时本轮放弃，下一轮重读，重复的行由唯一键挡住。

**卡死的采集（并入「XXL-JOB失败巡检」，每 30 分钟）：** 卡死的日志在刚写入时还是“执行中”，按 ID 增量读不到。所以在现有巡检里按时间窗口另查一次：触发成功、超过卡死阈值仍没有执行结果、且触发时间在卡死阈值之前 6 小时以内。同一行反复查到时由唯一键挡住。

**静默任务的采集（并入「XXL-JOB失败巡检」，每 30 分钟，实施补充）：** 静默任务没有执行日志，所以每轮巡检对每个静默任务写一行，来源内唯一 ID 带本轮的时间键（`库名:job任务ID:syyyyMMddHHmm`），消息写明下一次触发时间已经过去多久。事件靠这些行保持活跃、累计次数；任务不再静默后没有新行，事件按停止时间自然转为已停止，不需要另外记恢复。静默任务超过 20 个时只写一行整库事件（标题「整库任务」，服务是监测对象）。

**归并与分流（复用，不改动）：**

| 情形 | 既有行为 |
| --- | --- |
| 新指纹（24 小时内首现且没核实过） | 原因「新指纹」，待派，攒批窗口 60 秒后进批次 |
| 10 分钟内超过 50 次 | 原因「量激增」，待派 |
| 已有未关闭工单（签名等于指纹） | 原因「已知问题」，只累加工单的发生次数，不派人 |
| 指纹被标为噪声 | 不建事件 |
| 连续 30 分钟没有新失败 | 事件转「已停止」；同一任务同一异常再失败时另建事件并关联前一个 |

业务线在信号配置里没有启用、或没有可接收批次的巡检员工时，事件照常记录，只是不派人。

### 2.3 前端页面、交互与后端规则边界

- 后端接口与返回字段不变。事件行上已有 `sourceCode`、`loggerName`、`messageTemplate`、`representativeMessage`、`exceptionClass`。
- 前端只按 `sourceCode === 'XXL_JOB_TASK'` 改变显示：

  | 位置 | 现在 | 改后（仅任务失败事件） |
  | --- | --- | --- |
  | 事件列标题行 | 消息模板首行等 | `任务名 · 事件描述`。任务名取 `loggerName` 去掉 `job#ID ` 前缀；事件描述沿用现在的算法（消息模板首行，其次代表日志首行、异常简名）。两者相同或描述为空时只显示任务名 |
  | 事件列副行 | `服务 · 监测类型 · 异常简名` | 只显示服务（执行器 app 名），描述已在标题行，不重复 |
  | 详情 | 「logger」一项 | 标签改为「任务」，值是 `job#ID 任务描述` |

- 其他来源的事件显示不变。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| 任务失败采集器（`service/ops/signal`，新增） | 新失败的增量读取、卡死与静默任务的查询、字段映射、经统一入口写信号行、维护水位 | 归并与分流 | 输入监测配置与水位；输出信号行 | `SignalIngestService`、`SignalCursorMapper`、`FunctionCallService` |
| 任务失败采集任务（`job`，新增） | 每 60 秒调用采集器 | 任何判定 | 无 | 采集器 |
| XXL-JOB失败巡检（既有） | 整库看板统计（不变），另外采集卡死行与静默任务并写信号行 | 卡死、静默之外的失败 | 监测配置；信号行 | 采集器提供的写入方法 |
| 指纹计算（`SignalFingerprint`、`SignalSupport`、`SignalMergeService.newFingerprint`） | 为任务失败来源增加任务成分，并把它写到字典与事件的 logger 位 | 其他来源的指纹 | 输入信号行 | — |
| SQL 模板种子（`service/ops`） | 提供四条只读模板 | — | 种子 | `FuncCallSchemaInitializer` |
| 迁移（`db/schema/mysql`） | 登记新来源、停用整库状态来源 | 清理历史 | — | — |
| 信号事件页（`workhub-web`） | 事件列与详情的显示 | 数据 | 事件行 | — |

## 3. 契约与数据模型

- API/事件提供方与消费者：提供方是任务失败采集器（经统一入口）；消费者是既有的归并任务与信号事件页。没有新增或修改对外接口。

### 3.1 信号源

| 字段 | 值 |
| --- | --- |
| `source_code` | `XXL_JOB_TASK` |
| `source_name` | xxljob 任务失败 |
| `signal_type` / `collect_mode` | `LOG` / `SCHEDULED` |
| `default_interval_seconds` | 60 |
| `enabled` | 1 |

加入 `SignalSourceService.BUILT_IN` 与前端 `BUILT_IN_SOURCES`：不能删除，可以停用。

### 3.2 信号行字段映射

信号行的业务线、环境取自监测配置。

| 信号行字段 | 取值 |
| --- | --- |
| `source_type` | `XXL_JOB_TASK` |
| `source_event_id` | 新失败 `库名:日志ID`；卡死 `库名:日志ID:stuck`；静默 `库名:job任务ID:s本轮时间`，整库事件 `库名:jobs:s本轮时间`（64 位以内，超长截断） |
| `service_name` | 执行器 app 名（`xxl_job_group.app_name`），为空时用监测对象 |
| `title` | `job#任务ID 任务描述` |
| `message` | 执行失败：`handle_msg`；调度失败：`调度失败：` 加 `trigger_msg`；两者都为空时写 `执行失败（代码）` |
| `stack_trace` | 执行失败时与 `message` 相同；调度失败为空 |
| `error_type` | 执行失败与调度失败都留空，由指纹解析从堆栈取异常类；卡死写 `STUCK`；静默写 `SILENT` |
| `log_level` / `event_category` | `ERROR` / `XXL_JOB_FAILURE` |
| `occurred_at` | 执行失败取 `handle_time`，为空取 `trigger_time`；调度失败取 `trigger_time`；卡死取 `trigger_time` 加卡死阈值；静默取下一次触发时间加 10 分钟宽限，没有下一次触发时间取当前时间。都是库端本地时间 |
| `trace_id`、`request_id` | 空 |

- 首行拆分：执行失败的 `handle_msg` 首行若是“中文前缀 + 冒号 + 异常类”写在同一行，采集时在异常类前断行，让指纹解析取到异常类与根因。
- 卡死与静默的消息不写具体时间，只写“超过 N 分钟”：模板里的时间会被换成占位符，写在消息开头反而读不清，时间在 `occurred_at` 里。
- 消息正文只放失败信息本身，不加执行器、负责人等前缀。没有堆栈的失败靠整段消息算模板，加前缀会让同一任务的不同失败被并成一个事件。

### 3.3 指纹的任务成分

- `SignalSupport` 增加按任务归并的来源集合，目前只有 `XXL_JOB_TASK`；归并时这些来源的信号行以标题作为“任务”，其他来源的任务成分为空。
- `SignalFingerprint.Input`、`Parts` 增加任务成分。`Input` 保留现在的六参构造，任务成分为空。
- `hash`：任务成分为空时拼接串与现在完全相同；不为空时在末尾追加一个分隔符和任务。`degraded`（基数超限的降级指纹）同样带上任务。
- `SignalMergeService.newFingerprint`：有任务成分时，字典条目的 `logger_name` 写任务，事件随之带任务；没有时照旧写 logger。带堆栈的 ELK 信号这项仍为空，与现状一致。
- `SignalTurnPrompt`：有任务成分的事件把“logger”一行改成“任务”。
- 回归：改动前先用现有代码算出几组 ELK 样例的指纹并写进测试，改动后逐位相同。

### 3.4 SQL 模板（种子，四条）

| 编码 | 用途 | 参数 |
| --- | --- | --- |
| `OPS_XXL_TASK_SIGNAL_MAX_ID` | 当前最大日志 ID | `databaseName` |
| `OPS_XXL_TASK_SIGNAL_PAGE` | 水位之后的异常日志，关联任务与执行器 | `databaseName`、`afterId`、`maxId`、`executorFilter`、`limit` |
| `OPS_XXL_TASK_STUCK_PAGE` | 卡死的日志 | `databaseName`、`staleCutoff`、`fromCutoff`、`executorFilter`、`limit` |
| `OPS_XXL_TASK_SILENT_PAGE` | 静默的任务（实施补充） | `databaseName`、`silentGraceCutoff`、`executorFilter`、`limit` |

异常日志的条件沿用现有五态口径：调度码为空或不等于 200，或执行结果码不在 0、200 之内。执行中的日志（调度成功、结果码为 0）不在这里取，留给卡死查询。监测配置填了执行器条件时，两条模板都只取该执行器的任务。

### 3.5 水位

`ops_signal_cursor`，`name` 为 `XXL_JOB_TASK_LOG:M<监测配置ID>`，不新增表。按监测配置而不是按库设水位（实施补充）：两条配置指向同一个库时各读各的，一条配置推进水位不会越过另一条要读的任务。卡死与静默不设水位，靠唯一键去重。

### 3.6 定时任务

| 字段 | 值 |
| --- | --- |
| `job_code` / `job_name` | `OPS_XXL_JOB_SIGNAL_COLLECT` / XXL-JOB任务失败采集 |
| 调度 | `FIXED_DELAY`，默认 60000 毫秒 |
| 默认 | 启用；页面可停用、可手动触发 |

任务内部先看信号源是否启用：没启用直接返回，不动水位。

### 3.7 事件分类

`SystemAlertEventCategory` 增加 `XXL_JOB_FAILURE`。系统预警页不加页签，这些行只从信号事件的详情（原始信号）里看。

### 3.8 幂等、并发、重试和重复执行行为

- 重复执行：同一行日志的 `source_event_id` 固定，唯一键拒绝重复，重复不报错。
- 并发：水位推进带期望值，多个执行器同时跑时只有一个能推进，另一个本轮放弃。任务框架的互斥与现有归并任务相同。
- 失败：某个库查询失败只影响这个库，本轮跳过、水位不动、记日志与审计，下一轮重读。已写入的信号行不回滚，重读时由唯一键挡住。
- 任务停用再启用、信号源停用再启用：水位都停在原处，启用后从原水位继续。

### 3.9 数据归属、关键约束、迁移及历史兼容

迁移 `V20261226_180000__patrol_xxl_job_task_signal_source.sql`，不改表结构，可重复执行：

1. `ops_signal_source` 里没有 `XXL_JOB_TASK` 时插入 3.1 的那一行。
2. `UPDATE ops_signal_source SET enabled = 0, updated_at = NOW() WHERE source_code = 'XXL_JOB' AND enabled = 1`。

历史整库状态事件、批次、巡检任务记录不删。停用后它们不再有新的翻转流水，活跃的事件由归并任务按既有规则转为已停止。

各业务线的信号配置里如果写着 `XXL_JOB` 属于硬信号类型，停用后不再起作用，不需要改。

### 3.10 回滚

不需要回滚代码：在信号源页停用 `XXL_JOB_TASK`、启用 `XXL_JOB`，下一轮归并起恢复整库状态信号。迁移新增的来源行可以留着。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：采集任务由系统账号执行，SQL 走 `FunctionCallService` 的系统通道并留审计，沿用现有「XXL-JOB失败巡检」的访问路径，不新增数据库目标或权限。测试用 H2 与伪造的查询客户端，不连真实 xxl-job 库。
- 性能、容量和时效：增量查询按主键范围扫描，每库每轮两条语句加若干单行插入。新失败的时延是采集间隔加归并间隔，默认约 90 秒。卡死查询按触发时间窗口取 6 小时，每库每 30 分钟一次。单轮单库最多 5000 行。
- 失败处理、降级与补偿：见 3.8。采集任务整体失败由任务框架记为失败，下一轮重试。
- 日志、监控、告警与审计：每个库首次建立水位写审计 `SIGNAL_XXL_TASK_CURSOR_INIT`；每轮有新增时记一条信息日志（库、读取行数、写入数、重复数）；查询失败记告警日志。SQL 执行审计每库每轮两条，按 5 个库估算每天约 1.4 万条，由现有的函数调用审计清理任务处理。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：先发后端（迁移、模板种子、指纹成分、采集任务、卡死采集），再发前端。前端先发时任务失败事件按通用日志类事件的样式显示，功能不受影响。
- 灰度或开关：信号源 `XXL_JOB_TASK` 的启用开关。可以先只给个别业务线启用信号配置观察。
- 数据备份与前后校验：迁移前后各查一次 `ops_signal_source`，确认 `XXL_JOB_TASK` 存在且启用、`XXL_JOB` 停用、其他来源不变。
- 回滚条件、步骤与不可逆部分：任务失败事件量异常或采集拖慢业务库时，停用信号源。没有不可逆的数据变更。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：在归档说明的需求清单里登记本需求；工作台的系统现状与迭代日志以数据库为准，由需求发起人或有权限的一方更新；数字员工的平台数据指引（系统配置，管理员维护）建议补一句任务失败事件的核实方法。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：

  | 目标 | 承接 |
  | --- | --- |
  | 任务级事件 | 3.2 标题带任务 ID、3.3 指纹的任务成分 |
  | 按异常归类 | 2.1、3.2、3.3；分流逻辑不改 |
  | 下游照旧 | 2.2 分流表 |
  | 去掉重复 | 3.9 迁移第 2 步 |

- 明确非范围是否被保持：不直通（日志类路径没有硬信号判定）；不回填（2.2 第 2 步）；系统预警页不改；历史事件不删；服务监测页不改；分流、攒批、核实不改；既有来源的指纹不变（3.3）。
- 待确认问题的结论（需求发起人，2026-12-26）：静默任务纳入本期；两个仓库都在 `main` 上修改；列表里任务名不带 `job#ID`，详情里显示 `job#ID` 和中文名。
- 实施补充（不改变已确认的验收标准，逐条记在 Tasks 的任务结果里）：
  1. **静默任务用日志类信号，不另建状态类来源。** 草案里拟的是“另登记一个状态类来源、写翻转、处理恢复”；实施时改为每轮巡检按任务写一行信号，恢复靠“没有新行”自然停止，少一套来源和恢复逻辑（2.2、3.2、3.4）。
  2. **一次停摆超过 20 个任务时合成一条整库事件**，避免调度器重启这类情况一次产生几十上百个核实任务（2.1 第 7 条）。
  3. **水位按监测配置而不是按库**（3.5）。
  4. **单行校验不通过时跳过这一行并计数**，不让一行坏数据挡住后面的水位；来源在采到一半被停用时立即停手、不推进水位（3.8）。
  5. **全部监测配置都采集失败时任务记为失败**，由任务框架留痕；个别库失败只记告警与审计。
  6. **SQL 模板是四条**（多一条静默任务）。
  7. **仍未核实**：第 1 节的假设 1（`handle_msg` 的真实格式）只在代码里按 xxl-job 2.x 的常见写法处理，联调时要用真实样本看一眼首行拆分是否生效。
- 契约、ADR 及 Tasks 的关联链接：[Tasks](tasks.md)；沿用的契约见 REQ-8537152e 的 [信号接入契约](../REQ-8537152e-f758-4e65-bdd9-d625715f4bd1-数字员工巡检团队问题发现与通报闭环/contracts.md)。本需求不改对外契约，不单独出 ADR。
