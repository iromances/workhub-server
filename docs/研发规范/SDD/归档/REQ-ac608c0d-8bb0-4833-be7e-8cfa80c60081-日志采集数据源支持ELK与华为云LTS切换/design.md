# Design：日志采集数据源支持 ELK 与华为云 LTS 切换（REQ-ac608c0d-8bb0-4833-be7e-8cfa80c60081）

> SDD 流程的 Design 草案。以本 Proposal 和已核实的环境、分支事实为输入，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 日志采集数据源支持 ELK 与华为云 LTS 切换（REQ-ac608c0d-8bb0-4833-be7e-8cfa80c60081） |
| 涉及仓库与功能域 | `workhub-server`：`workhub-service`（`service/ops` 新增 `lts` 子包和来源路由，采集存储、核实、检索、信号归并做适配；`service/mcp` 改文案）、`workhub-dao`（范围与日志流的读写、入库 SQL）、`workhub-model`（范围的请求、响应、实体，检索响应，能力分组）、`workhub-bootstrap`（Flyway 迁移）。`workhub-web`：`views/ops/SystemAlertView.vue`、`types/ops.ts`、`views/system/SystemConfigView.vue` |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | 草案，待完整规格统一确认 |
| 当前事实核对环境、分支、时间 | 2026-12-24 22:00 前后，本机 `D:\IDEAWorkspace`：`workhub-server` 在 `main`（`5f4dd82`），`workhub-web` 在 `main`（`8c12a62`），两仓工作区干净。LTS 的接口事实来自当天抓取的华为云官方文档，没有做过真实调用 |

## 1. 现状与证据

### 1.1 当前流程与代码位置

- **采集**：`ElkAlertCollectJob`（`OPS_ELK_ALERT_COLLECT`，每 60 秒）和 `ElkAlertResumeJob`（`OPS_ELK_ALERT_RESUME`，每 10 秒续读未完成的窗口）调用 `ElkSystemAlertCollector.collect`。它先用 `SystemAlertCollectionStore.claim` 领取窗口和租约，再调 `SystemAlertLogSource.readErrorPage` 读一页，最后 `SystemAlertCollectionStore.commit` 在同一个事务里写事件、不可变回执和续读位置。外部读取在事务之外。
- **检索**：`BusinessLogSearchService.search`（原始视图）和 `searchClustered`（聚类视图）调用 `ElasticsearchSystemAlertClient` 的 `searchLogs`、`countLogs`、`fetchLogSamples`。唯一的调用方是 MCP 工具 `search_business_logs`（`McpRuntimeService`）。
- **核实**：`SystemAlertVerificationQueryService` 逐页校验回执链，用当前的 ELK 配置重算来源绑定，并要求看板上的事件来源是 `ELK`。
- **巡检归并**：`SignalMergeService.sourceOf` 把 `source_type=ELK` 且类别为慢 SQL 的行归到 `ELK_SLOW_SQL`，其余行沿用行上的来源编码；只处理「已启用的日志类来源编码」，对不上的行直接跳过。
- **配置**：系统配置组 `elk.alert`（地址、认证、字段名、分页）加上「关注业务线」范围里的索引模式（`ops_system_alert_scope_index`，每个范围最多 20 个）。
- 代码位置：`workhub-service/src/main/java/cn/aslight/workhub/service/ops/` 下的 `ElasticsearchSystemAlertClient.java`（887 行）、`ElkSystemAlertCollector.java`、`SystemAlertCollectionStore.java`、`SystemAlertLogSource.java`、`SystemAlertVerificationQueryService.java`、`SystemAlertEventProof.java`、`BusinessLogSearchService.java`、`signal/SignalMergeService.java`、`signal/SignalSourceService.java`；`workhub-dao/src/main/java/cn/aslight/workhub/dao/ops/` 下的 `SystemAlertScopeMapper.java`、`SystemAlertScopeIngestionMapper.java`；前端 `workhub-web/src/views/ops/SystemAlertView.vue`、`src/types/ops.ts`。

### 1.2 本仓库已核实的约束

| 编号 | 事实 | 位置 | 对设计的影响 |
| --- | --- | --- | --- |
| F-01 | 预警事件唯一键是 `(source_event_id, business_line_code, environment_code, service_name)`，不含 `source_type`。ES 的事件指纹是 `sha256(索引名:文档ID)` | `V1__init.sql` 258–279 行；`ElasticsearchSystemAlertClient.toEvent` | 同一条日志换成 LTS 后指纹不同，唯一键挡不住重复，所以同一范围不能双写 |
| F-02 | 入库和回查写死 `'ELK'` | `SystemAlertScopeIngestionMapper.insertElkEvent`、`findStoredEvent`；`SystemAlertEventProof.matches` 期望来源是 `"ELK"` | 来源类型要作为参数一路传下去 |
| F-03 | 核实服务用当前 ELK 配置算来源绑定，并要求看板事件来源是 `ELK` | `SystemAlertVerificationQueryService` 67–70、139 行 | 改成按范围自己的来源 |
| F-04 | 采集任务入口先读 ELK 配置，未启用就直接返回；窗口的回看分钟数和超时秒数也取自 ELK 配置 | `ElkSystemAlertCollector.collect` 31–32、45 行 | 要按每个范围自己的来源取配置 |
| F-05 | 续读位置和回执的类型是 ES 专属形状，并且被写进了 `position_json` 和回执 JSON | `SystemAlertLogSource.Position(pitId, searchAfterJson, targetHash)`；`ErrorPage.execution` 的类型是 `ElasticsearchSystemAlertClient.QueryReceipt` | 接口要泛化，同时旧 JSON 必须还能读 |
| F-06 | 归并只处理「已启用的日志类来源编码」，对不上的行直接跳过 | `SignalMergeService` 199–204、210、220 行 | LTS 行必须映射到已登记的信号来源编码，否则巡检永远收不到 |
| F-07 | 范围的定义摘要等于「范围实体加过滤规则」的 JSON，范围任何字段变化都会重开窗口 | `SystemAlertCollectionStore.claim` 40、53–56 行 | 给实体加字段，等于让所有范围重开一次窗口 |
| F-08 | 提交一页时要求事件时间落在固定区间内（上下各 1 毫秒容差），服务不得超出指定服务范围，否则整页失败 | `SystemAlertCollectionStore.commit` 82–93 行 | 客户端必须先保证事件在区间内、在服务范围内，再交给存储层 |
| F-09 | 核实上限：每个窗口不超过 256 页、回执不超过 8 MB、事件引用不超过 20000 条 | `SystemAlertVerificationQueryService` 16、86、112 行 | LTS 的每页条数不能定得太大 |
| F-10 | 范围的索引模式只允许 `[A-Za-z0-9*._-]+`，最多 20 个；服务最多 100 个 | `SystemAlertScopeService` 26、115–131 行；`SystemAlertScopeSaveRequest` | 日志流 ID 不适合塞进索引模式这一列 |
| F-11 | 不分页的旧读法 `readErrors` 在主代码里已经没有调用，只有测试在用 | 全仓检索 | LTS 客户端不实现它 |
| F-12 | `get_troubleshooting_context` 的日志范围段会把 `indexPatterns` 原样返回给调用方 | `TroubleshootingContextService.logScopes` 121–145 行 | LTS 范围要返回日志流标识和来源类型 |

### 1.3 华为云 LTS 接口事实（2026-12-24 查官方文档，未实测）

- **接口**：查询日志 `POST /v2/{project_id}/groups/{log_group_id}/streams/{log_stream_id}/content/query`。一次请求只能查一个日志流。
- **请求参数**：
  - `start_time`、`end_time`：毫秒时间戳，区间含首尾，接口页写的最大跨度是 180 天。
  - `labels`：`Map<String,String>`，按「字段名:值」过滤；自定义字段要先建字段索引。
  - `keywords`：关键词搜索，关键词指相邻两个分词符之间的单词，不是短语匹配。
  - `is_desc`（默认 `false`）、`search_type`（`init`、`forwards`、`backwards`，默认 `init`）、`line_num`（纳秒级序列号，分页游标，首次不传）、`__time__`（云端结构化的自定义时间字段，分页时与 `line_num` 配合）、`scroll_id`（上次返回含 `scrollId` 时带回）。
  - `limit`：1 到 5000，默认 50，官方建议 100。
  - `is_count`：是否统计条数，默认 `false`。
  - `query` 加 `is_analysis_query`：分析查询；开启后除 `start_time`、`end_time` 外的参数全部失效。
- **响应**：`logs[]`（`content` 原文、`line_num`、`labels`）、`count`、`isQueryComplete`、`scrollId`、`analysisLogs`。
- **错误码**：400 `LTS.0009`（请求或查询语句非法，不应重试）、401 `LTS.0003`、403 `LTS.0001`、500 `LTS.0202`。
- **搜索限制**（产品限制页）：单账号查询并发 200 个；每次最多 30 个关键词；从采集到可搜索的时延在非阻塞情况下小于 2 分钟；默认按秒级时间从最新开始展示；单次搜索的时间跨度默认不超过 30 天。
- **SQL 分析**：要单独开启，默认不开；只对配置之后新写入的数据生效；只能分析 30 天内的数据；超时上限 30 秒。官方文档目录把这一章标成「即将下线SQL分析方式」。
- **认证与授权**：接口页只列了 `X-Auth-Token`；官方 SDK 用 AK/SK 签名；授权项是 `lts:logStream:searchLog`。
- **来源**：
  - 查询日志：https://support.huaweicloud.com/api-lts/ListLogs.html
  - 搜索与分析限制：https://support.huaweicloud.com/productdesc-lts/lts-0719.html
  - SQL 查询语法概述（含「即将下线」的章节归属）：https://support.huaweicloud.com/usermanual-lts/lts_sql_0004.html
  - CLI 使用说明（用户发来的页面）：https://support.huaweicloud.com/clir-lts/lts_11_0001.html

### 1.4 尚未核实的假设（阶段 0 实测，结论回填本节和 Tasks 的 T-01）

| 编号 | 假设 | 不成立时怎么办 |
| --- | --- | --- |
| L-1 | WorkHub 服务器能访问 `https://lts.{region}.myhuaweicloud.com` | 走代理或内网域名；`endpoint` 配置项预留了覆盖入口，代理支持要另行设计，联调顺延 |
| L-2 | 目标日志流的日志行是 JSON，字段名与现在 ES 的口径一致（`appName`、`level`、`message`、`stack_trace`、`TID` 等） | 非 JSON 行整行当作消息，服务名和级别取 `labels`；取不到服务名时按现有的「缺少服务名」计入证据缺项 |
| L-3 | `labels` 能按服务名和级别过滤 | 过滤不了就只能整流读取再在 WorkHub 侧筛，读取量变大，要重新评估是否可行 |
| L-4 | `line_num` 的时间部分就是 LTS 用来判定时间范围的那个时间 | 事件时间改取 JSON 里的时间戳，并重新核对 F-08 的边界容差 |
| L-5 | 用 `line_num` 加 `search_type=backwards` 加 `is_desc=true` 翻页不重不漏；是否必须同时回传 `__time__` 或 `scroll_id` | 游标里带上 `__time__` 和 `scroll_id`；翻页不稳定时只能缩小窗口、放弃续读 |
| L-6 | `is_count=true` 返回的是窗口内的命中总数，并且精确 | 关闭条数核对（配置项），聚类视图始终是样本计数，并如实写进文档 |
| L-7 | `content` 返回整行原文，长堆栈不被截断 | 堆栈在 LTS 侧已经缺损，如实标注，WorkHub 无法弥补 |
| L-8 | 多个 `keywords` 之间是「与」的关系 | 短语检索退化更明显，必要时只传第一个关键词 |
| L-9 | `labels` 是否支持一个字段多个值，或 `keywords` 是否支持布尔逻辑 | 不支持时按「日志流 × 服务 × 级别」拆请求，受 3.6、3.10 的上限约束 |

## 2. 系统架构

- **总体方案**：只在「读日志」这一层引入来源。采集、存储、核实、归并、检索整形的流程都不变，它们通过来源路由拿到对应来源的读取实现和运行参数。ES 客户端保留并照常工作，新增一个 LTS 客户端，两者实现同一个泛化后的接口。
- **设计目标**：
  1. 存量 ELK 范围的行为逐项不变。
  2. 切换粒度是「一个范围」，切换和回滚都只是改一个字段。
  3. LTS 没有的能力（快照、分组统计）用诚实的方式降级，不伪装成有。
- **采集数据流**：调度 → `ElkSystemAlertCollector`（按范围取来源和运行参数）→ `SystemAlertCollectionStore.claim` → 来源路由 → ES 客户端或 LTS 客户端的 `readErrorPage` → `SystemAlertCollectionStore.commit`。
- **检索数据流**：`search_business_logs` → `BusinessLogSearchService.prepare`（范围解析、服务授权、时间跨度校验，不变）→ 按范围的来源选查询实现 → 合并结果 → 脱敏、审计、响应（不变）。
- **状态流**：采集窗口的状态机（`ACTIVE`、`COMPLETE`、`ERROR`，连续 5 次失败升级重开）不变。LTS 不产生「必须重开」的异常，失败时位置保留，由续读任务重试。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `LogSourceRouter`（新） | 按来源类型返回读取实现，以及该来源对某个范围的运行参数（是否启用、回看分钟数、超时秒数、来源绑定） | 发请求 | 范围 → 读取实现与运行参数 | Spring 注入的全部 `SystemAlertLogSource` 实现 |
| `ElasticsearchSystemAlertClient`（改） | ES 读取；实现泛化后的接口，补上 ES 的运行参数和来源绑定 | 其他来源 | 与现在相同 | `ElkAlertRuntimeConfigService` |
| `LtsLogSourceClient`（新，`service/ops/lts`） | LTS 读取：采集分页、条数核对、服务活动回执、检索 | 签名细节、日志行解析 | 范围、窗口、游标 → 日志页与回执 | `LtsAlertRuntimeConfigService`、`HuaweiRequestSigner`、`LtsLogContentParser` |
| `HuaweiRequestSigner`（新） | 生成华为云 AK/SK 请求签名头 | 发请求 | 方法、地址、头、正文 → `Authorization` 与 `X-Sdk-Date` | JDK 的 `Mac` 和 `MessageDigest` |
| `LtsLogContentParser`（新） | 把一条 LTS 日志（`content` 加 `labels`）解析成日志事件 | 翻页、请求 | 日志原文 → `ElkSystemAlertLog` | Jackson |
| `SystemAlertCollectionStore`、`SystemAlertVerificationQueryService`、`BusinessLogSearchService`、`SignalMergeService`（改） | 适配泛化后的接口和来源类型 | 具体读取 | 不变 | `LogSourceRouter` |
| 范围服务、Mapper、迁移（改） | 保存和读取来源类型与日志流配置 | 采集 | 范围请求 → 范围响应 | 无 |
| 前端范围弹窗（改） | 选择来源；按来源编辑索引模式或日志流 | 采集 | 范围接口 | 无 |

## 3. 契约与数据模型

### 3.1 来源类型与路由

- 来源编码只有两个：`ELK`、`LTS`，存在 `ops_system_alert_scope.source_type`，默认 `ELK`。
- 路由规则：采集、核实、检索都按范围自己的 `source_type` 选实现，不设全局一刀切的开关。
- `SystemAlertLogSource` 接口泛化：

  ```java
  public interface SystemAlertLogSource {
      long BOUNDARY_TOLERANCE_MS = 1L;
      String sourceType();                                        // 新增：ELK 或 LTS
      Runtime runtime(SystemAlertScopeEntity scope);              // 新增：是否启用、回看分钟数、超时秒数、来源绑定
      record Runtime(boolean enabled, int lookbackMinutes, int requestTimeoutSeconds, String targetBindingHash) { }
      record Position(String cursorJson, String targetHash) { }   // 改：游标内容对存储层不透明
      record ErrorPage(List<ElkSystemAlertLog> events, Position next, boolean complete, boolean contentTruncated,
                       LogQueryReceipt execution) { }             // 改：回执类型换成中立类型
  }
  ```

- `LogQueryReceipt` 是从 `ElasticsearchSystemAlertClient.QueryReceipt` 提出来的顶层记录类型，字段顺序和 JSON 形状完全不变，旧回执照常可读。
- 旧续读位置的兼容：`SystemAlertCollectionStore.position` 读到含 `pitId`、`searchAfterJson` 的旧 JSON 时，原样包进 `cursorJson`；ES 客户端按原来的字段名解析。
- 采集任务入口不再先看 ELK 总开关：ELK 未启用时，ELK 范围照旧静默跳过（与现在一致），LTS 范围照常处理。
- 来源绑定的算法：ES 沿用现在的「整个运行时配置的 JSON 摘要」；LTS 用「去掉 AK、SK 之后的运行时配置的 JSON 摘要」，密钥不参与摘要。

### 3.2 数据库变更

一个 Flyway 脚本 `V20261225_000500__system_alert_log_source.sql`（版本号大于开发库已应用的 `20261224.093500`）。脚本由 Flyway 执行一次；其中建表带 `IF NOT EXISTS`、文案更新带条件，即使不小心重跑也没有副作用。

1. `ops_system_alert_scope` 增加列 `source_type VARCHAR(16) NOT NULL DEFAULT 'ELK'`，加检查约束 `source_type IN ('ELK','LTS')`。
2. 新表 `ops_system_alert_scope_stream`，结构照 `ops_system_alert_scope_index` 的风格：

   | 列 | 类型 | 说明 |
   | --- | --- | --- |
   | `id` | BIGINT 自增主键 | |
   | `scope_id` | BIGINT NOT NULL | 所属范围 |
   | `log_group_id` | VARCHAR(64) NOT NULL | LTS 日志组 ID |
   | `log_stream_id` | VARCHAR(64) NOT NULL | LTS 日志流 ID |
   | `sort_order` | INT NOT NULL DEFAULT 0 | |
   | `created_at`、`updated_at` | DATETIME | |

   唯一键 `(scope_id, log_group_id, log_stream_id)`，索引 `(scope_id, sort_order, id)`。只存 ID，不存密钥。
3. 巡检信号来源的显示名：`ops_signal_source` 里 `source_code='ELK'` 且 `source_name` 仍是种子值「ELK 错误日志」时，改成「错误日志（系统预警采集）」，描述里的「由 ElkAlertCollectJob 写入」改成「由系统预警采集任务写入，来源可为 ELK 或华为云 LTS」。编码不动；用户改过名字的行不覆盖。
4. `ops_system_alert_event` 结构不变：`source_type` 列已经存在（`VARCHAR(32)`），只是多了一个取值 `LTS`。

起草时曾列过第五项「改 `pm_agent_tool` 里的工具描述」，实施时核对该表已随数字员工任务模式删除（`V20261110_130000__remove_agent_tool_layer.sql`），不再列入；工具说明在代码里（T-08）。

执行方式沿用现有的 Flyway 启动迁移。回滚见第 5 节。

### 3.3 系统配置 `lts.alert`

| 键 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `enabled` | 文本 `true`/`false` | 是 | 无 | LTS 读取总开关。关闭时 LTS 范围的采集静默跳过、同步状态不再前进（与 ELK 未启用时一致），预警核实的证据标 `COLLECTOR_DISABLED`，检索报「LTS日志来源未启用」 |
| `region` | 文本 | 是 | 无 | 区域 ID，例如 `cn-north-4`。接口地址默认是 `https://lts.{region}.myhuaweicloud.com` |
| `endpoint` | 文本 | 否 | 按区域推导 | 接口地址的覆盖项，必须是大写或小写字母的 `https`，不能带用户信息、查询串、片段 |
| `projectId` | 文本 | 是 | 无 | 项目 ID |
| `ak` | 加密 | 是 | 无 | 访问密钥 ID |
| `sk` | 加密 | 是 | 无 | 私密密钥 |
| `connectTimeoutSeconds` | 整数 | 否 | 5 | 1 到 120 |
| `requestTimeoutSeconds` | 整数 | 否 | 30 | 1 到 120。采集租约按「4 倍超时加 30 秒」计算，沿用现有规则 |
| `pageSize` | 整数 | 否 | 500 | 每页条数，1 到 2000。接口上限是 5000，但一页是一个事务，受 F-09 约束，不取满 |
| `maxEventsPerRun` | 整数 | 否 | 2000 | 单页条数上限，语义与 ES 配置相同 |
| `lookbackMinutes` | 整数 | 否 | 10 | 回看分钟数，1 到 1440。要大于 LTS「采集到可搜索」的时延 |
| `reconcileCount` | 文本 `true`/`false` | 否 | `true` | 窗口读完是否做条数核对。阶段 0 证实条数不精确时改成默认 `false` |
| `maxConcurrency` | 整数 | 否 | 4 | 检索、条数核对、服务活动核对时的并发请求数，1 到 16 |
| `contentFormat` | `JSON` 或 `TEXT` | 否 | `JSON` | `TEXT` 时整行当作消息，服务名和级别取 `labels` |
| `serviceField` | 文本 | 否 | `appName` | 服务名字段。既是从 `content` 里取字段的名称，也是 `labels` 过滤的键 |
| `levelField` | 文本 | 否 | `level` | 级别字段 |
| `errorLevel` | 文本 | 否 | `ERROR` | 采集的级别 |
| `loggerField` | 文本 | 否 | `logger_name` | logger 字段 |
| `messageField` | 文本 | 否 | `message` | 消息字段 |
| `errorTypeField` | 文本 | 否 | 空 | 异常类型字段，可空 |
| `stackTraceField` | 文本 | 否 | `stack_trace` | 堆栈字段 |
| `traceIdField` | 文本 | 否 | `TID` | traceId 字段，可空 |
| `requestIdField` | 文本 | 否 | 空 | 请求 ID 字段，可空 |

- 启用时 `region`、`projectId`、`ak`、`sk` 必填。`ak`、`sk` 必须是加密类型的配置项，按密钥方式读取（`SysConfigService.requireSecretValue`），不接受明文类型。
- 配置约定沿用 ELK 的做法：先配区域、项目、密钥，最后把 `enabled` 设为 `true`。前端的系统配置页补一段 `lts.alert` 的约定说明。
- 往开发库写这组配置属于配置变更，要用户确认后才做。

### 3.4 范围接口契约（`/api/ops/system-alerts/scopes`）

- **保存请求新增**：`sourceType`（可空，默认 `ELK`，只接受 `ELK`、`LTS`）；`logStreams`（数组，元素是 `{logGroupId, logStreamId}`，最多 20 个）。
- **校验**：
  - `sourceType=ELK`：`indexPatterns` 至少一个（现有校验不变），`logStreams` 可为空。
  - `sourceType=LTS`：`logStreams` 至少一个；`indexPatterns` 可以为空。`logGroupId`、`logStreamId` 各 1 到 64 位字母、数字、连字符，同一范围内不重复。
  - LTS 范围在「指定服务」模式下的读取序列数（日志流数 × 启用的服务数）不超过 200，超出时保存报错并说明数量。
- **响应新增**：`sourceType`、`logStreams`。其余字段不变。
- **更新**：请求里带了的子配置整体替换，没带的保留库里的原样。新建时必须带齐当前来源需要的那一套；更新时当前来源那一套「请求里没有、库里也没有」才报错。这样即使前端不回传隐藏的那一项，另一套也不会被误删，改回另一种来源就能用。
- **删除**：同时删掉日志流配置。
- 权限码沿用范围接口现有的，不新增。审计沿用现有的系统审计。

### 3.5 请求映射（ES 写法换成 LTS 写法）

| 条件 | ES 现在 | LTS |
| --- | --- | --- |
| 时间范围 | `range` 的 `gte`、`lte` | `start_time`、`end_time`（毫秒） |
| 服务 | `terms` 一个条件多个值 | `labels` 里一个字段一个值；多个服务拆成多个请求 |
| 级别 | `terms` | `labels` 里一个字段一个值 |
| 环境 | `term` | 不传，日志流本身属于一个环境 |
| 短语 | `match_phrase`，要求挨着 | `keywords`，按分词后的单词匹配，语义退化为都出现 |
| traceId、requestId | `term` | 对应字段建了索引就用 `labels`，否则用 `keywords` |
| 倒序 | `sort` 倒序 | `is_desc=true` |
| 翻页 | 点时间快照加 `search_after` | `line_num` 加 `search_type=backwards` |
| 条数 | `track_total_hits`、`doc_count` | `is_count=true` |
| 分组统计 | `terms` 聚合 | 逐格 `is_count`，有预算上限（3.10） |

一次采集请求的正文示例（指定服务模式下，一个读取序列的一页）：

```json
{
  "start_time": "1766592000000",
  "end_time": "1766592600000",
  "labels": { "appName": "amp-saps", "level": "ERROR" },
  "is_desc": true,
  "search_type": "backwards",
  "line_num": "1595659490239433654",
  "limit": 500,
  "is_count": false,
  "highlight": false
}
```

### 3.6 采集的翻页协议

- **读取序列**：一个序列对应一次独立的翻页。「全部服务」模式下每个日志流一个序列；「指定服务」模式下每个「日志流 × 启用的服务」一个序列。每个范围最多 200 个序列。
- **游标**：`Position.cursorJson` 里是 `{"version":1,"sequences":[…]}`，每个序列一项：目标（`日志组ID/日志流ID`）、服务名（全部服务模式为空）、上一页最后一条的 `line_num`、已读条数、是否完成，以及全部服务模式下从读到的行里攒出的各服务活动（3.8）。L-5 要求带上 `__time__` 或 `scrollId` 时，在序列项里追加字段，不改结构。
- **一次调用只读一个序列的一页**：条数取 `pageSize` 和 `maxEventsPerRun` 的较小值。该序列返回的条数小于请求条数，就标记完成。所有序列完成后 `complete=true`、`next=null`。
- **防死循环**：带着游标往回翻时，这一页去掉游标那条后没有更早的行（游标没有前进），视为该序列完成，并在回执里记 `PAGING_STALLED`。每个窗口最多 256 页（F-09）。
- **页内校验**（不满足就抛异常，整页不入库，与 ES 一致）：序列号重复；缺少 `line_num`；事件时间越出区间（上下各 1 毫秒）。
- **服务范围**（F-08）：解析出的服务名或级别与序列不一致的事件不交给存储层，并在回执里记 `FILTER_MISMATCH`，由存储层按现有逻辑计入证据缺项。
- **失败处理**：请求失败时位置保留，续读任务 10 秒后重试；连续 5 次失败由存储层升级重开窗口。来源绑定或读取序列变了（改了 LTS 配置、改了范围的服务清单）时抛「必须重开」，由存储层用原区间重开，与 ES 的点时间快照过期同一处理。

### 3.7 完整性核对（替代点时间快照）

- ES 靠点时间快照保证翻页期间数据不变。LTS 没有快照，改为窗口读完时核对条数。
- `reconcileCount` 开启时，所有序列读完后，对每个序列再发一次 `is_count=true`、`limit=1` 的请求（并发不超过 `maxConcurrency`），把 LTS 报的总数与游标里累计的已读条数比较。
  - 一致：回执里不写问题标记。
  - 不一致：回执的 `activityIssue` 写 `COUNT_MISMATCH`，消息里带序列、应读条数、实读条数。存储层按现有逻辑计入证据缺项，同步状态是 `PARTIAL`。
- `snapshotHash` 字段名沿用，但含义变了：它是「窗口、范围、区间、来源绑定」拼起来的摘要，表示这个窗口绑定的读取目标，不再表示数据快照。这一点写进代码注释和本文档，不冒充快照。
- 少读的最常见原因是日志晚到（LTS 的采集时延），回看窗口已经覆盖了官方给的 2 分钟；仍有不一致时按证据缺例如实呈现。

### 3.8 服务活动回执

- 「指定服务」模式：每个启用的服务发一次请求（`labels` 带服务名，`is_count=true`，`limit=1`，`is_desc=true`），得到窗口内的条数和最新一条，生成现有的 `Activity`。并发不超过 `maxConcurrency`。
- 「全部服务」模式：LTS 没有分组统计，列不出窗口里出现过哪些服务。采集本来就把窗口里的错误日志逐条读完了，所以直接从读到的行里攒：每个服务读到了多少条错误日志、最新一条是哪条，随游标跨页累计，窗口读完即得，不多发请求。两点与 ES 不同：条数是错误日志的条数，不是全部级别的条数；只打了普通日志、没出错的服务不会出现。核实方面没有退化——全部服务模式下核实本来就因为没有服务清单而标 `SERVICE_ACTIVITY_COVERAGE_UNPROVEN`（ES 也一样），同步状态则不再像起草时设想的那样每轮都是 `PARTIAL`。
- 服务数超过 100 时写 `SERVICE_ACTIVITY_LIMIT_EXCEEDED`（现有逻辑）。

### 3.9 事件时间、指纹与内容解析

- **事件时间**：L-4 成立时取 `line_num` 的纳秒时间并截到毫秒；不成立时按 1.4 的办法调整。
- **指纹**：`source_event_id = sha256(日志流ID + ":" + line_num)`，重读不变。
- **字段**：`contentFormat=JSON` 时把 `content` 当 JSON 对象解析，按 3.3 的字段名取值，口径与 ES 相同；截断阈值也相同（消息 8000 字符、堆栈 100000、logger 和异常类型 255、traceId 和 requestId 128）。解析不了时退回 `TEXT` 的处理方式。
- **服务名缺失**：走现有的「缺少服务名」，计入证据缺项。
- **入库**：`source_type='LTS'`。入库与回查的 SQL 把来源类型作为参数传入（F-02）。

### 3.10 检索映射

- **原始视图**：对每个「日志流 × 服务 × 级别」发一次请求。服务来自调用方或「指定服务」范围的启用服务，级别来自入参。`limit` 取入参加 1，`is_desc=true`，短语转 `keywords`，traceId、requestId 按 3.5 处理。并发不超过 `maxConcurrency`，按时间倒序合并后取前 `limit` 加 1 条，多出一条即 `truncated=true`。请求数超过 200 时报错，提示缩小服务或级别范围。
- **聚类视图**：
  - 样本：请求方式同上，条数取 `sampleLimit`，合并后走现有的归并逻辑。
  - 精确计数：只在「日志流 × 服务 × 级别」不超过 64 格时，逐格发 `is_count=true` 的请求求总数和各服务各级别条数。超过 64 格，或者计数请求失败时，不给总数，`countKind=SAMPLE`，`note` 写「LTS 范围的服务或级别较多，未做精确计数」。
- **不变的部分**：MCP 审计、脱敏、响应大小上限、时间跨度限制（含 INFO 或 DEBUG 时 24 小时，其余 7 天）、`limit` 上限 100、样本上限 1000、最多 30 类。
- **响应**：新增 `sourceType`。LTS 范围下 `indexPatterns` 字段返回日志流标识（`日志组ID/日志流ID`），字段名沿用是为了不破坏调用方。
- **排查上下文**（F-12）：`get_troubleshooting_context` 的日志范围段，每项新增 `sourceType` 和 `logStreams`；提示文案去掉「ELK」字样，改成「日志范围」。

### 3.11 MCP 契约

- `search_business_logs` 的入参、权限校验、审计都不变。调用方仍然不能提交日志流、索引或查询语句。
- 能力分组 `BUSINESS_LOGS_READ` 的编码不变，显示名从「业务日志(ELK)」改成「业务日志」，描述改成「受控业务日志实时检索（ELK 或华为云 LTS，按业务线配置）」。
- 工具说明里「controlled live ELK scope」改成「controlled live log scope (ELK or Huawei Cloud LTS, as configured per business line)」。

### 3.12 AK/SK 请求签名

- 算法是华为云统一的请求签名（`SDK-HMAC-SHA256`）：
  1. 规范请求依次是：方法、路径、查询串（这里为空）、规范化头部（`content-type`、`host`、`x-sdk-date`，名称小写、值去首尾空白并小写）、已签名头部列表、正文的 SHA-256。
  2. 待签字符串依次是：算法名、`X-Sdk-Date`（格式 `yyyyMMdd'T'HHmmss'Z'`）、规范请求的 SHA-256。
  3. 签名是用 SK 对待签字符串做 HMAC-SHA256，输出十六进制。
  4. 请求头：`Authorization: SDK-HMAC-SHA256 Access={AK}, SignedHeaders=content-type;host;x-sdk-date, Signature={签名}`。
- 路径段按 RFC 3986 逐段编码。本项目里路径段只有字母、数字和连字符。
- 拼法核对（2026-12-25）：规范请求的布局用华为云官方文档的样例核对过——每个头部行自带换行、头部段与已签名头部列表之间空一行、结尾不带换行、路径开头的 `/` 不能丢（实施时单测就是靠这个样例查出丢了开头斜杠的缺陷）。对样例的规范请求算摘要，结果与文档给出的 `b25362e6…bcd7a` 一致。签名那一步（HMAC）没有公开的完整样例，单测的期望值是用 openssl 按公式独立算出来的。**LTS 服务端是否真的接受这套签名仍未验证，等阶段 0（T-01）实测。**
- SK 只参与计算，不写日志。异常消息只带 HTTP 状态和 LTS 错误码；服务端的报错说明里万一回显了 AK、SK，客户端在拼装报错前先抹掉再截断。采集器的错误脱敏正则补充 `ak`、`sk`、`signature`。

## 4. 非功能约束

- **安全与权限**：
  - AK/SK 用只有日志读权限的 IAM 子用户，在 WorkHub 里以加密类型保存；接口地址必须是 `https`。单元测试注入的是假的不发网络的 `HttpClient`，不受这条限制。
  - 范围接口和系统配置接口沿用现有权限码和审计，不新增权限。
  - 读回来的日志沿用现有的脱敏（密钥、账号、IP）和 MCP 审计，不因为换了来源而放松。
- **性能、容量和时效**：
  - 采集：每个范围每分钟至少「序列数」个请求，加读完时的条数核对和服务活动核对。单请求超时默认 30 秒。
  - 检索：一次调用不超过 200 个请求，并发默认 4。
  - LTS 的查询并发上限是单账号 200 个；阶段 0 要测出单请求的耗时，用来确认上面的预算。
- **失败处理、降级与补偿**：
  - 400：确定性的失败，写明 LTS 错误码，不原样重试；连续 5 次后升级重开窗口（现有逻辑）。
  - 401、403：报「LTS 认证或授权失败」。
  - 429、5xx、超时、连接失败：按瞬时失败处理，保留位置，10 秒后重试。
  - 条数不一致、`FILTER_MISMATCH`、服务活动查不到：计入证据缺项，同步状态 `PARTIAL`，不显示成功。
- **日志、监控、告警与审计**：采集的告警日志里只有范围 ID、失败原因类别和 HTTP 状态，不带密钥和日志正文。同步状态消息里写明本页条数、过滤条数、缺少服务名的条数和条数核对结果。

## 5. 交付与回滚

- **发布顺序**：先后端（含迁移），再前端。前端先发时新字段会被旧后端忽略；后端先发时旧前端不显示来源。两种顺序都无害。
- **开关与灰度**：
  1. 发布后所有范围仍然是 ELK，`lts.alert` 默认没有配置。
  2. 阶段 0 的只读实测通过。
  3. 在系统配置里录入 `lts.alert` 并启用。
  4. 选一个试点范围切到 LTS，观察 3 天（AC-11）。
  5. 再逐个切换其余范围。
- **升级影响**（F-07）：升级后范围实体多了来源类型，所有范围的定义摘要都会变，每个范围会重开一次窗口，往回看 N 分钟，靠唯一键去重。升级那一刻还没读完的旧窗口不再续读，效果与手工编辑过一次范围相同。上线前先看有没有范围正卡在大量未读窗口里（此前物流平台的范围出现过落后），有的话先处理或选空档发布。
- **切换影响**：范围改来源同样会重开窗口。回看窗口里的错误日志会以 `LTS` 来源再入库一次（F-01，指纹不同），切换当刻的事件数会多出最多一个回看窗口的量。建议在错误少的时段切换，并在切换记录里注明。
- **数据备份与前后校验**：迁移只加列、加约束、建表、条件更新一行文案。执行前备份 `ops_signal_source` 里 `source_code='ELK'` 的那一行；执行后核对存量范围的 `source_type` 全是 `ELK`、新表为空。
- **回滚条件、步骤与不可逆部分**：
  - 范围级回滚：把来源改回 `ELK` 并保存，下一分钟生效，索引模式还在。
  - 代码级回滚：回退到上一版。回退前先把 LTS 范围改回 `ELK`——旧代码不认识 LTS，会把它当成没有读取目标的范围反复失败。升级期间没读完的窗口，旧代码读不懂新格式的续读位置，结果是续读失败或从窗口开头重读，靠唯一键去重，不会丢事件。新增的列带默认值，新表没有旧代码读取，保留即可，不需要删。
  - 不可逆部分：没有删数据。已经以 `LTS` 入库的事件保留，回滚后仍可在看板里查到。
- **生效后要更新的文档**：平台《现状》里系统预警采集和日志检索的描述；《迭代日志》新增一条；`docs/研发规范/mcp-server.md` 的 `search_business_logs` 和能力分组表述；`docs/研发规范/业务运维分析方法.md` 第 4 节「受控 ES 范围」改为「受控日志范围」。

## 6. 一致性与待确认

- **Proposal 每项目标的设计承接位置**：

  | 目标 | 承接位置 | 对应任务 |
  | --- | --- | --- |
  | 1 按范围选来源，可切换可回滚 | 2、3.1、3.2、3.4、5 | T-02、T-04、T-07 |
  | 2 LTS 范围照常采集 | 3.5、3.6、3.9 | T-05 |
  | 3 证据链成立 | 3.1、3.7、3.8 | T-05 |
  | 4 `search_business_logs` 可用 | 3.10、3.11 | T-06 |
  | 5 密钥安全 | 3.3、3.12、4 | T-03、T-08 |

- **明确非范围是否被保持**：不引入 SDK、不调 CLI、不改日志写入方式、不做推送模式和双写、不改编码和类名、不加依赖、不依赖 SQL 分析。3.8 和 3.10 的降级是对「不依赖 SQL 分析」的直接承接。
- **待确认问题及影响**：

  | 编号 | 问题 | 建议 | 影响 |
  | --- | --- | --- | --- |
  | Q1 | `search_business_logs` 的 LTS 支持是否和采集同批交付 | 同批。不同批的话，切到 LTS 的业务线在生产排查时第一步的日志工具就会报错 | 决定 T-06 是否本期做 |
  | Q2 | 命名：保留 `ELK`、`ELK_SLOW_SQL` 等编码和 `Elk*` 类名，只改显示名；新事件的来源类型用 `LTS` | 按此执行 | 彻底改名要多一次数据迁移，事件、事件单里引用的来源编码都要跟着动 |
  | Q3 | 试点选哪条业务线、哪个环境 | 选日志量大、错误相对少、当前 ELK 采集正常的一个生产范围 | 决定 AC-11 在哪里验证 |
  | Q4 | 日志在 LTS 里的现状：是否已经在写、按服务拆日志流还是一个环境一个流、日志行是不是 JSON | 一个环境一个流，日志行是 JSON | 决定每个范围的序列数和请求次数，影响 1.4 的 L-2、L-3 |
  | Q5 | AK/SK 由谁创建、放在哪里；服务器出公网还是走代理 | 建一个只有日志读权限的 IAM 子用户，密钥由用户在系统配置页以加密类型录入；放在 `lts.alert` | 阶段 0 和联调的开始时间 |
  | Q6 | 回看默认 10 分钟、每页默认 500 条是否接受 | 接受 | 影响切换时的重复量和每个窗口的页数 |

- **契约、ADR 及 Tasks 的关联链接**：[proposal.md](proposal.md)、[tasks.md](tasks.md)、[adr.md](adr.md)（同一目录）。
