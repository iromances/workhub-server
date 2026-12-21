# Tasks：业务线排查提速一期（REQ-a365eca5-56b4-40ce-a661-2d64415ac471）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码，格式 `需求名称（需求编码）`）：`业务线排查提速一期（REQ-a365eca5-56b4-40ce-a661-2d64415ac471）`
- 涉及仓库与功能域：沿用 Proposal。只有 `workhub-server`，涉及 `service/mcp`、`service/ops`、`service/agent`、`workhub-model` 的 `model/ops`、`workhub-mcp-server` 的 `db`，以及 `docs/研发规范` 下的两份文档
- 所属项目或业务线（适用时）：沿用 Proposal：`工作台（BL000000）`
- Proposal 版本：v1.0；2026-12-21 追加第 5 节后为 v1.1
- Design/契约版本：v1.0（Design 2026-12-20；没有单独的契约文件和 ADR）
- 研发分支：`feature/troubleshoot-speedup-a365eca5`，自 `main@e22c4c0b` 拉出。这是起草时的建议值，需求发起人 2026-12-20 指示“一起做掉吧”后按建议值起草，随完整规格一并确认
- 任务计划状态：草案，待完整规格统一确认
- 负责人：实施与起草：ZCode；验收：需求发起人
- 评审人：需求发起人；其他评审人待指定

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 轮次令牌摘要入口 `AgentTurnKey` | 无 | 无 | Design 2.1 | 待开始 |
| T-02 | 工具调用日志与外部审计的四段耗时、结果体积、轮次标识 | T-01 | 无 | Design 2.1；AC-01 | 待开始 |
| T-03 | Elasticsearch 总数聚合与样本抓取 | 无 | 与 T-02 并行，不同文件 | Design 2.2；AC-02 | 待开始 |
| T-04 | 日志聚类视图、消息模板归并与降级 | T-03 | 与 T-05 并行，共享注册文件需协调 | Design 2.2；AC-02、AC-03、AC-04 | 待开始 |
| T-05 | 排查上下文工具及其能力目录登记 | 无 | 与 T-04、T-06 并行，共享注册文件需协调 | Design 2.3；AC-05、AC-06、AC-07 | 待开始 |
| T-06 | 数据字典两段式查询、两层缓存、审计及其能力目录登记 | 无 | 与 T-05 并行，共享注册文件需协调 | Design 2.4；AC-08 | 待开始 |
| T-07 | 服务端指引与工具描述更新 | T-04、T-05、T-06 | 无 | Design 3 | 待开始 |
| T-08 | 《业务运维分析方法》《MCP 能力总览》同步 | T-07 | 无 | Design 3、5 | 待开始 |
| T-09 | 全量回归与 `tools/list` 前后比对 | T-02 至 T-07 | 无 | AC-03、AC-09 | 待开始 |
| T-10 | 测试环境联调与两项外部依赖核对 | T-09 | 无 | AC-01、AC-02、AC-05 至 AC-08 | 待开始 |
| T-11 | 基准题基线采集与复测 | T-10 | 无 | AC-10 | 待开始 |
| T-12 | 工作台现状与迭代日志更新 | T-11 | 无 | Design 5 | 待开始 |
| T-13 | 联调中发现的两处现有问题（2026-12-21 追加） | T-10 | 无 | Proposal 5；Design 3、8.6 | 已改并复验，待验收 |

执行顺序：T-01、T-02 先做，T-02 发布到测试环境后才采基线。T-03 到 T-06 是四个工作项的主体，T-03 完成后才能做 T-04。之后依次是 T-07、T-08、T-09、T-10、T-11、T-12。

共享文件的协调：T-04、T-05、T-06 都要改 `McpRuntimeService.java`（注册工具）和 `McpCapabilityCatalog.java`（登记）。并行时每个任务只改自己那几行，按 T-04、T-05、T-06 的顺序合入同一分支，不各自开分支。

外部环境的写入：没有数据库写入，没有配置写入。唯一的环境操作是 T-10 里管理员在角色管理里给两个新工具授权。

## 3. 任务明细

### T-01：轮次令牌摘要入口

- 描述与目标：提供一个公开的摘要计算入口，让 MCP 运行时和数字员工执行服务对同一个 `turn` 令牌算出相同的短标识，不暴露令牌明文。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.1；现有令牌的生成与拼接在 `AgentChatExecutionService.java:386` 附近。
- 输出（代码、测试、文档或其他可核实产物）：`service/agent` 下新增公开的 `AgentTurnKey`，一个静态方法，输入令牌，输出 SHA-256 前 16 位十六进制；空令牌返回空。配套测试 `AgentTurnKeyTest`。
- 前置依赖：无。
- 允许修改范围：新增 `AgentTurnKey.java` 和 `AgentTurnKeyTest.java`。
- 明确不修改范围：`AgentChatRunLocator` 的可见性和方法；令牌的生成方式。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 同一令牌两次计算结果相同；不同令牌结果不同；输出是 16 位小写十六进制。
  - 核对结果：通过。`AgentTurnKeyTest.sameTokenYieldsSameSixteenHexKey`、`differentTokensYieldDifferentKeysWithoutLeakingTheToken`。
- [ ] 空令牌返回空，不抛异常。
  - 核对结果：通过。`AgentTurnKeyTest.blankTokenGivesNullInsteadOfFailing`。

计划验证方式（尚未执行）：

- 运行 `AgentTurnKeyTest`。

状态及真实结果：代码已写，单元测试通过；待验收。

### T-02：工具调用日志与外部审计埋点

- 描述与目标：在现有调用链路上取四个时间点和结果体积，写进调用日志和外部审计；数字员工的调用带上轮次标识。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.1；`McpRuntimeService.toolsCallResult`（`McpRuntimeService.java:610`）；`recordExternalAudit`（`:895`）；T-01 的 `AgentTurnKey`。
- 输出（代码、测试、文档或其他可核实产物）：日志行追加 `callerType`、`userId`、`turnKey`、`resultBytes`、`authorizeMs`、`riskMs`、`executeMs`、`maskMs`；外部审计追加 `resultBytes` 和四段耗时；`AgentChatExecutionService` 的轮次结束日志追加 `turnKey` 和轮次编号。`McpRuntimeServiceTest` 增加对应用例。
- 前置依赖：T-01。
- 允许修改范围：`McpRuntimeService.java` 的 `toolsCallResult` 和 `recordExternalAudit`；`AgentChatExecutionService.java` 里写轮次结束日志的位置；`McpRuntimeServiceTest.java`；`AgentChatExecutionServiceTest.java` 中与该日志相关的断言。
- 明确不修改范围：授权、风控、审批、执行、脱敏的判定和顺序；日志行原有的消息前缀和前四个占位符；任何工具的返回内容。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 成功调用：四段耗时之和与总耗时之差小于授权前和脱敏后的固定开销，结果体积等于响应文本的 UTF-8 字节数。
  - 核对结果：通过。`callTiming_externalCallerSplitsEveryStage`、`externalAuditRecordsResultBytesAndStageTimingsForAllowedDeniedAndFailedCalls`：允许调用的四段之和不大于总耗时，`resultBytes` 等于响应文本的 UTF-8 字节数。
  - H2 端到端 `McpOpenPlatformIntegrationTest.troubleshootingTools_personalTokensSeeOnlyWhatTheirRoleAllows`：两个新工具共 10 次外部调用（允许的和被拒的）都有审计行，带 `resultBytes` 和四段耗时，`callerType` 都是 `EXTERNAL_PAT`。审计文件是测试里的临时文件，不是真实实例的审计。
- [ ] 边界一，内部调用者：授权、风控、脱敏三段为 0。
  - 文字有出入，行为已核对：内部调用者不经过授权和风控，这两段为 0；渲染仍然计时，`executeMs`、`renderMs` 有值。`callTiming_internalCallerOnlyMeasuresExecution`。
  - 真实实例（内部令牌）：173 行 `MCP tool call` 日志逐行解析，每一行都带 `callerType`、`userId`、`turnKey`、`resultBytes` 和四段耗时；内部调用方的 `authorizeMs`、`riskMs` 为 0，四段之和不大于总耗时，成功调用的 `resultBytes` 大于 0。节选存 `验证证据/联调/mcp-tool-call-lines.log`。
  - 尚未核对：`Agent chat turn started` 这行日志要跑一轮数字员工对话才会出现，会写共享库并调用模型，没有触发。
- [ ] 边界二，执行失败：结果体积为 0，已走到阶段的耗时照常记录。
  - 核对结果：通过。`toolsCall_logsFailedCallWithZeroResultSize`、`callTiming_rejectedBeforeExecutionAndUnmeasuredApprovalExecution`。
- [ ] 边界三，二次授权分支：审批等待不计入四段，`riskMs` 有值，`executeMs` 取不到时为 -1。
  - 核对结果：通过。`callTiming_rejectedBeforeExecutionAndUnmeasuredApprovalExecution`：审批等待落在四段之外，`riskMs` 有值，`executeMs` 为 -1。
- [ ] 边界四，带 `turn` 的调用：日志里 `turnKey` 等于 `AgentTurnKey` 对该令牌的计算结果，且整行日志不含令牌明文。
  - 核对结果：通过。`toolsCall_logsStageTimingResultSizeAndTurnDigestWithoutTheToken`。

计划验证方式（尚未执行）：

- 运行 `McpRuntimeServiceTest`、`AgentChatExecutionServiceTest`。
- 本地启动后各调一次只读 SQL 和日志查询，检查日志行与 `logs/mcp-audit.jsonl` 的新字段。

状态及真实结果：代码已写，单元测试通过；内部调用方在真实实例上的日志行已核对（T-10），外部调用方在 H2 端到端里核对。实现与本任务原验收文字有两处不同：第四段记为 `renderMs`，量的是渲染加外部脱敏；轮次对应关系记在每轮的开始日志 `Agent chat turn started`，不是结束日志。

### T-03：Elasticsearch 总数聚合与样本抓取

- 描述与目标：给日志客户端增加两个能力：一次聚合取精确总数和每个“服务加级别”的条数；按需抓取只含归并所需字段的样本。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.2；现有 `searchLogsPage`（`ElasticsearchSystemAlertClient.java:296`）、`page`（`:362`）、`requireCompleteSearch`（`:386`）；`ElasticsearchSystemAlertClientTest` 现有的替身方式。
- 输出（代码、测试、文档或其他可核实产物）：`ElasticsearchSystemAlertClient` 新增两个公开方法和结果记录；`workhub-model` 的 `model/ops` 新增聚类结果模型；`ElasticsearchSystemAlertClientTest` 增加聚合响应与样本响应的解析用例。
- 前置依赖：无。
- 允许修改范围：`ElasticsearchSystemAlertClient.java`；`workhub-model` 的 `model/ops` 新增文件；`ElasticsearchSystemAlertClientTest.java`。
- 明确不修改范围：现有的 `searchLogs`、PIT 流程、活动回执、告警采集用到的查询。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 聚合请求体带 `track_total_hits=true` 和两级 `terms`，桶大小上限依次是 50 和 4；解析出的总数和各组合条数与构造的响应一致。
  - 核对结果：通过。`clusterCount_returnsExactTotalAndPerServiceLevelCounts`。
  - 联调中改正（一）：过滤条件原来直接放在 `query` 下，少了 `bool` 这一层，真实日志库以“[filter] query malformed”拒绝（HTTP 400）。单元测试里模拟的日志库只校验返回值，请求体的断言也按错误的形状写了；现已改正，断言改为 `query` 下只有 `bool`。
  - 联调中改正（二）：两个请求都发到了全库的 `/_search`，没有像原始视图那样把业务线的索引模式放进请求路径，“全部服务”模式的业务线会数到别的业务线的日志（物流平台、智能柜、消费分期在同一个时间窗都返回 9,470 条）。现已改成 `/<索引模式>/_search`，模拟的日志库只登记带索引模式的路径；改后三条业务线各自是 391、94、4,044 条，服务都是各自的。
  - 真实日志库：计数聚合被接受，`byServiceLevel` 有值。热身后聚类视图 0.3 到 1.1 秒；每条业务线首次调用 4 到 10 秒，是日志库连接的冷启动。
- [ ] 样本请求的 `_source` 只含归并所需字段，时间倒序，一次取“条数上限与总数中较小者”，最多 1,000 条，不开 PIT，不翻页。
  - 核对结果：通过。`clusterSamples_fetchNewestFirstWithoutPitAndCapTheSize`。
- [ ] 边界一，聚合被拒绝（HTTP 400）：抛出可识别的异常，供 T-04 判断降级。
  - 核对结果：通过。`clusterCount_rejectedAggregationIsReportedAsUnavailable`。
  - 真实日志库上没有聚合被拒绝的情况，这一条只有单元测试覆盖。
- [ ] 边界二，分片未全部成功或超时：响应被拒绝，口径与现有查询相同。
  - 核对结果：通过。`clusterCount_incompleteOrInexactResponsesStayOrdinaryFailures`。
- [ ] 边界三，样本落在请求的时间窗之外：响应被拒绝。
  - 核对结果：通过。`clusterSamples_rejectSampleOutsideTheRequestedWindow`。

计划验证方式（尚未执行）：

- 运行 `ElasticsearchSystemAlertClientTest`。

状态及真实结果：代码已写，单元测试通过（`ElasticsearchSystemAlertClientTest` 的聚类用例 6 个，联调后补了请求体和请求路径的断言）。真实 Elasticsearch 上已核对（T-10）。联调中发现并改正两处缺陷，见 Design 8.5。

### T-04：日志聚类视图、消息模板归并与降级

- 描述与目标：`search_business_logs` 支持 `view=clustered` 和 `errorType`；聚类视图按消息模板归并，默认视图保持原样。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.2 和第 3 节的契约；`BusinessLogSearchService.search`（`BusinessLogSearchService.java:69`）及其校验、脱敏方法；`SignalFingerprint.messageTemplate`；T-03 的两个方法。
- 输出（代码、测试、文档或其他可核实产物）：`BusinessLogSearchRequest` 增加 `view`、`errorType`、`sampleLimit`；`BusinessLogSearchService` 增加聚类分支和降级分支；`McpRuntimeService` 的注册处增加三个可选入参并传下去；`BusinessLogSearchServiceTest`、`McpRuntimeServiceTest` 增加用例。
- 前置依赖：T-03。
- 允许修改范围：`BusinessLogSearchRequest.java`、`BusinessLogSearchService.java`；`McpRuntimeService.java` 里 `search_business_logs` 的注册和取参（`:1284`、`:1293`）；`BusinessLogSearchServiceTest.java`、`McpRuntimeServiceTest.java`。
- 明确不修改范围：默认视图的返回结构和字段；`maskAndBound` 对默认视图的行为；时间窗和级别的校验规则；`SignalFingerprint` 的算法。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 不传 `view` 时，同一组入参的返回与改动前逐项一致；现有用例不改断言全部通过。
  - 核对结果：通过。`handle_withoutViewTheRawSearchIsUsedAndClusterArgumentsStayEmpty`、`handle_clusteredViewIsDispatchedWithItsOwnArgumentsAndStaysOptional`（必填项仍是两个）；`BusinessLogSearchServiceTest` 原有 4 个用例未改断言。
- [ ] 样本数不少于总数：`countKind` 为 `EXACT`，各类条数之和等于 `totalHits`。
  - 核对结果：通过。`clustered_sampleCoveringEveryHitGivesExactCountsPerMessageTemplate`：两类 3 加 2 等于 `totalHits` 5。
  - 真实日志：15 分钟窗口总命中 30、60 分钟窗口 102，样本都覆盖全部命中，各类之和等于总命中，“服务加级别”的精确条数之和也相等。
- [ ] 样本数少于总数：`countKind` 为 `SAMPLE`，`coverage` 等于样本数除以总数，各类条数之和等于 `sampleSize`。
  - 核对结果：通过。`clustered_partialSampleIsLabelledWithItsCoverage`：`coverage` 为 0.04，各类之和 4 等于 `sampleSize`。
  - 真实日志：24 小时窗口总命中 5,568，样本 300，`coverage` 0.054，各类之和等于 300。
- [ ] 归并口径：同类样本的消息归一化后相同；只有数字、金额、编号不同的消息归入一类。测试样本按真实日志的形态构造，不含业务数据。
  - 核对结果：通过。同一用例：只有订单号不同的三条消息归入一类。
- [ ] 边界一，聚合被拒绝：`totalHits` 和 `byServiceLevel` 为空，`countKind` 为 `SAMPLE`，`note` 写明原因。
  - 核对结果：通过。`clustered_rejectedAggregationKeepsOnlySampleCountsAndSaysSo`。
- [ ] 边界二，`view` 为其他值：报参数错误，不执行查询。
  - 核对结果：通过。`clustered_rejectsUnknownViewAndClusterOnlyArgumentsOnTheRawView`；入口层另有 `handle_sampleLimitOutOfRangeIsRejectedBeforeAnyQuery`。
- [ ] 边界三，类数或字符数超过上限：从尾部减少，`truncated` 为 `true`。
  - 核对结果：部分核对。类数上限已核对（`clustered_capsTheClusterListAndMarksItTruncated`，40 类裁到 30 类）；字符数上限 60,000 的分支没有单独的用例。
- [ ] 样例经过与默认视图相同的脱敏，堆栈不超过 30 行。
  - 核对结果：通过。`clustered_samplesAreMaskedAndStacksAreCutToThirtyLines`。

计划验证方式（尚未执行）：

- 运行 `BusinessLogSearchServiceTest`、`McpRuntimeServiceTest`、`SignalFingerprintTest`。

状态及真实结果：代码已写，单元测试通过（`BusinessLogSearchServiceTest` 新增 8 个、`McpRuntimeServiceTest` 新增 3 个）。真实查询的体积对比已做（T-10）：三组时间窗里两组达标，15 分钟那组没达标，见 T-10 里 AC-04 的证据。

### T-05：排查上下文工具

- 描述与目标：新增 `get_troubleshooting_context`，一次返回排查坐标，仓库解析并行且失败隔离。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.3 和第 3 节的契约；`McpRuntimeService.businessLineContext`（`:1633`）、`requirementTestContext`（`:1535`）；`McpRepositoryReader.projectPaths`（`:44`）、`isProduction`（`:136`）；`RepositoryBranchResolver.resolve`（`:63`）；`AgentGitLabClient.resolve`（`:41`）、`branch`（`:54`）；`SystemAlertScopeService.list`（`:33`）；`McpRepositoryReaderTest`、`RepositoryBranchResolverTest` 现有的替身方式。
- 输出（代码、测试、文档或其他可核实产物）：新增 `TroubleshootingContextService`；`McpRuntimeService` 把 `businessLineContext` 的组装抽成共用方法并注册新工具；`McpCapabilityCatalog` 登记到 DISCOVERY 分组；`McpRepositoryReader.isProduction` 改为包内可见；新增 `TroubleshootingContextServiceTest`；`McpRuntimeServiceTest` 增加注册与必填校验用例。
- 前置依赖：无。
- 允许修改范围：新增 `TroubleshootingContextService.java`、`TroubleshootingContextServiceTest.java`；`McpRuntimeService.java` 的注册处和 `businessLineContext` 的抽取；`McpCapabilityCatalog.java` 的登记；`McpRepositoryReader.java` 中 `isProduction` 的可见性；`McpRuntimeServiceTest.java`。
- 明确不修改范围：分支解析、版本核验、仓库读取的规则和返回；`get_business_line_context` 的返回；仓库读取工具。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 一次调用返回契约列出的全部字段；各仓库的分支、分支来源、提交与逐个读取的结果一致。
  - 核对结果：通过。字段与顺序已核对（`troubleshootingContext_sharesTheBusinessLineContextAndAddsCoordinates`、`resolvesEveryRepositoryInPathOrderWithTheRemoteCommitVerifiedAtTheSameMoment`）。提交的取法与仓库读取同源。真实实例上的对照：内部令牌不能按坐标逐个读取仓库（那是外部调用方的路径，IDEA 启动的实例上同样报白名单错误），改用主检出本地仓库缓存里各仓库 `master` 的本地引用做参照（只读、离线的 `git rev-parse`，不连 GitLab），账单管理 24 个仓库全部一致。
- [ ] 边界一，某个仓库分支解析失败或远端不可达：该项 `error` 有原因，其余仓库和目标正常返回。
  - 核对结果：通过。`marksOnlyTheRepositoryThatFailsAndNamesTheReason`。
- [ ] 边界二，某个仓库超过 20 秒等待上限：该项 `error` 标明超时，其余仓库正常返回。
  - 核对结果：通过。`timesOutSlowRepositoriesWithoutWaitingForThemOrLosingFinishedOnes`（用 200 毫秒的等待上限验证，到上限时已完成的仓库照常返回）。
  - 真实实例：生产环境 11 条有仓库的业务线耗时 1.3 到 3.0 秒（最多 54 个仓库），没有超时，也没有远端不可达。
- [ ] 边界三，没有仓库读取授权的外部调用者：不返回仓库清单和分支，`available` 为 `false` 并写明原因。
  - 核对结果：通过。`troubleshootingContext_externalCallerOnlySeesWhatTheRoleAlreadyMaySee`。
  - H2 端到端 `McpOpenPlatformIntegrationTest.troubleshootingTools_personalTokensSeeOnlyWhatTheirRoleAllows`：真实的角色授权表、个人令牌认证、脱敏器和审计。研发角色（只有发现和只读库权限、仅限所属业务线、禁止生产）的两个新工具可见、仓库读取工具不可见，排查上下文的仓库段收起且返回里没有仓库名和提交，登录凭据按 `get_business_line_context` 的原规则返回；运维角色（另有仓库读取、全部业务线、允许生产）的仓库段可见，提交里的数字串原样返回，生产和测试环境各自的分支与提交符合预设。
  - 文字有出入，行为已核对：越权的业务线和生产环境是授权层先拦（文案是“当前角色无权访问业务线”“当前角色未获授生产环境访问权限”），工具自己的报错是第二道；带 `intakeId` 而角色没有 `get_requirement_test_context` 时被拒。
- [ ] 边界四，业务线不存在或环境不受支持：报错与 `get_business_line_context` 相同。
  - 核对结果：通过。`troubleshootingContext_rejectsUnknownCoordinatesBeforeResolvingAnything`；环境不在业务线配置的支持范围里时报错并列出支持的环境（`namesTheSupportedEnvironmentsWhenTheEnvironmentCannotReadCode`、`omitsTheSupportedEnvironmentsWhenTheLineDoesNotConfigureThem`）。联调时改的：原来沿用仓库读取的原文，原因见 Design 8.1。
  - 真实实例：没有登记 GitLab 组的 3 条业务线返回 `available=false` 和原因，其余各段照常；叉车加测试环境返回“环境 TEST 不能读取业务线 BL000008 的代码仓库，支持的环境：SIT,PROD…”。
- [ ] `get_business_line_context` 的返回在抽取后与改动前逐项一致。
  - 核对结果：通过。共用信息抽成同一段代码，两个工具的六段逐项相等；`get_business_line_context` 的现有用例未改断言。
  - 真实实例：账单管理、物流平台（生产和测试）共 3 次调用，共用信息与 `get_business_line_context` 六段逐项相等。日志范围只有一个时不带 `logScopeNote`；测试环境没有启用的日志范围时带上了备注。
  - 联调时看到、没有改的情况：测试环境不指定需求时，所有业务线的仓库都报“无法唯一定位测试发布目标”（现有分支解析器的结论），物流平台 54 个仓库就是 54 条相同的报错，约占 1.2 万字符。同因合并能再省一些，是否要做留待决定。

计划验证方式（尚未执行）：

- 运行 `TroubleshootingContextServiceTest`、`McpRuntimeServiceTest`、`McpRepositoryReaderTest`。

状态及真实结果：代码已写，单元测试通过（`TroubleshootingContextServiceTest` 10 个、`McpRuntimeServiceTest` 新增 6 个）。已在真实实例上核对（T-10）：14 条业务线、两个环境共 28 次调用，账单管理 24 个仓库的提交与本地仓库引用全部一致；真实 20 秒上限没有触发（最长 3.7 秒）。两种角色的个人令牌在 H2 端到端核对，真实实例上按用户决定跳过。联调中把环境不受支持时的报错改成列出支持的环境，见 Design 8.1。

### T-06：数据字典两段式查询、两层缓存与审计

- 描述与目标：新增 `describe_business_schema`，分两段取元数据：先取表清单，指定了表才取列和外键；两层各自缓存。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 2.4 和第 3 节的契约；`DatabaseDiagnosticService` 的 `runStatements`（`:107`）、`connection`（`:143`）、`audit`；`McpAuthorizationService.resolveScope`（`:292`）的完整判定（已核对：显式传入优先，目标只在缺省时补位）；`DatabaseDiagnosticServiceTest` 现有的替身方式。
- 输出（代码、测试、文档或其他可核实产物）：`DatabaseDiagnosticService` 新增 `describeBusinessSchema`、标识符校验、目标归属校验和两层进程内缓存；`McpRuntimeService` 注册新工具；`McpCapabilityCatalog` 登记到 DATABASE_READ 分组；`DatabaseDiagnosticServiceTest`、`McpRuntimeServiceTest` 增加用例。
- 前置依赖：无。只读账号读 `information_schema` 已在本机实例实测成立（Design 第 7 节）。
- 允许修改范围：`DatabaseDiagnosticService.java`；`McpRuntimeService.java` 的注册处；`McpCapabilityCatalog.java` 的登记；`DatabaseDiagnosticServiceTest.java`、`McpRuntimeServiceTest.java`。
- 明确不修改范围：`describeDatabase`、`runReadonlyQuery`、`runReadonlyQueries`、`explainQuery` 及其守卫；连接方式；`JdbcConnectionLeaseCache` 的回收时间。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 表清单与构造的 `information_schema` 响应一致，每项带库名、注释、估算行数和列数；关键词过滤和分页正确。
  - 核对结果：通过。`describeBusinessSchema_listsTablesWithoutColumnsAndPagesInMemory`。
  - 真实生产库目标（经堡垒机）：冷启动取全库清单 3.2 秒，共 3,629 张、75 个库，与同口径直接数 `information_schema.TABLES` 的结果一致；同一条再调 6 毫秒，换关键词 10 到 12 毫秒，翻页 5 毫秒，`cached` 都为 `true`。
- [ ] 传了 `tables` 时，列和外键与构造的响应一致；响应里没有列默认值。
  - 核对结果：通过。`describeBusinessSchema_returnsColumnsAndDeclaredForeignKeysForRequestedTablesWithoutDefaults`。
  - 真实：一次取 3 张表的列 336 毫秒（46、103、24 列），再调 4 毫秒命中缓存；6 张表都没有声明外键。
- [ ] 边界一，`tables` 里有不在表清单中的表名：报错，不拼接进语句。
  - 核对结果：通过。`describeBusinessSchema_refusesTablesOutsideTheListAndAmbiguousNamesBeforeQueryingColumns`：清单只取一次，被拒绝的表名不进入任何语句。
- [ ] 边界二，不带库名的表名出现在多个库：报错并列出候选。
  - 核对结果：通过。同一用例：报错并列出 `crm.config`、`pay.config`。
- [ ] 边界三，24 小时内重复调用：`cached` 为 `true`，不再执行语句。
  - 核对结果：通过。`describeBusinessSchema_servesRepeatCallsFromCacheUntilADayHasPassed`：23 小时内命中且不开连接，25 小时后重取。
- [ ] 边界四，目标不属于所传的业务线或环境：报错。
  - 核对结果：通过。`describeBusinessSchema_checksTargetOwnershipProfileAndArguments`；入口层 `businessSchema_refusesTargetsOutsideTheLineAndEnvironmentBeforeQuerying`、`businessSchema_externalCallerOnlyReachesTargetsTheirRoleMayUse`。
  - H2 端到端 `McpOpenPlatformIntegrationTest.troubleshootingTools_personalTokensSeeOnlyWhatTheirRoleAllows`：研发角色只到达测试库（报错点名 `bl6-test-db`），生产环境和显式指定的生产库目标被拒；运维角色到达生产库。这个用例用不存在的 profile 让它在建连接之前报错，没有连任何数据库。
- [ ] 边界五，表清单超过 5,000 张：没传关键词时报错并提示用库名限定或传关键词；传了关键词时在库里按关键词过滤，按关键词单独缓存。
  - 核对结果：通过。`describeBusinessSchema_refusesAnOversizedListUnlessAKeywordNarrowsItInTheDatabase`：5,001 行时没传关键词报错，传了关键词在库里过滤并单独缓存。
- [ ] 每次调用写一条审计，记录里有是否命中缓存，没有元数据内容。
  - 核对结果：通过。`describeBusinessSchema_auditsEveryCallWithTheCacheFlagAndNoMetadata`。
  - 真实实例的审计文件里每次调用一行，带目标、profile、状态、耗时和 `cached`。节选存 `验证证据/联调/schema-audit-rows.jsonl`。
  - 联调时发现的现有行为：`SHOW FULL COLUMNS` 走 `run_readonly_query` 时受只读 profile 返回行数上限的限制（生产库目标是 100 行），`lease_finance.loan_apply` 有 103 列，只返回 100 列，返回里没有截断标记。《业务运维分析方法》里“用 SHOW FULL COLUMNS 复核”的建议已改成按库名、表名查 `information_schema.COLUMNS`。

计划验证方式（尚未执行）：

- 运行 `DatabaseDiagnosticServiceTest`、`McpRuntimeServiceTest`。

状态及真实结果：代码已写，单元测试通过（`DatabaseDiagnosticServiceTest` 新增 9 个、`McpRuntimeServiceTest` 新增 4 个）。元数据语句已在生产库目标上实测（Design 8.3）；堡垒机隧道下的真实会话、缓存命中、与 `SHOW FULL COLUMNS` 的一致性已在真实实例上核对（T-10）。

### T-07：服务端指引与工具描述更新

- 描述与目标：让 AI 一进来就知道有新的最短路径。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 第 3 节；`McpRuntimeService.SERVER_INSTRUCTIONS`（`:101`）；`AgentPlatformGuide` 的兜底文案（`AgentPlatformGuide.java:22`）。
- 输出（代码、测试、文档或其他可核实产物）：服务端指引补充三句：先调排查上下文工具；日志加 `view=clustered` 一次拿到类数和条数，调用方核对响应里的 `view`；查库前先调数据字典。平台数据指南的兜底文案补上两个新工具。三个新入参和新工具的描述写清用途与边界。
- 前置依赖：T-04、T-05、T-06。
- 允许修改范围：`McpRuntimeService.java` 的 `SERVER_INSTRUCTIONS` 和三个工具的描述文本；`AgentPlatformGuide.java` 的兜底常量；相关断言文案的测试。
- 明确不修改范围：管理员在系统配置里维护的平台数据指南正文；数字员工的工位指引模板。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 指引文本提到三个新入口，并要求核对 `view` 字段。
  - 核对结果：通过。`McpRuntimeServiceTest.serverInstructionsAndToolDescriptionsPointToTheShortestPath`。
- [ ] 边界：`AgentPlatformGuide` 在未配置数据指南时的输出仍以“必须说明数据来源限制，不得虚构查询”的要求收尾。
  - 核对结果：通过。`AgentPlatformGuideTest` 4 个用例；`AgentWorkspaceServiceTest` 的 7 个现有用例未改断言。

计划验证方式（尚未执行）：

- 运行 `McpRuntimeServiceTest` 及 `AgentPlatformGuide` 相关测试。

状态及真实结果：代码已写，单元测试通过；待验收。

### T-08：规范文档同步

- 描述与目标：两份规范与新行为一致。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 第 3 节；本会话已改但未提交的《业务运维分析方法》；`docs/研发规范/mcp-server.md`。
- 输出（代码、测试、文档或其他可核实产物）：《业务运维分析方法》的最短路径第 1 条改为先调排查上下文工具，第 5 条改为查库前先调数据字典，4.2 补充 `view`、`errorType` 和数据字典工具；《MCP 能力总览》的工具清单表增加两个新工具，并补一段聚类视图的口径说明。
- 前置依赖：T-07。
- 允许修改范围：`docs/研发规范/业务运维分析方法.md`、`docs/研发规范/mcp-server.md`。
- 明确不修改范围：其他研发规范；本文档之外的需求归档。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 两份文档里的工具名、参数名、取值与代码一致。
  - 已改：`docs/研发规范/mcp-server.md` 的工具表新增三行并加一节“业务线排查的一次调用入口”；`docs/研发规范/业务运维分析方法.md` 的最短路径和 4.2 节按代码里的参数名、取值和边界改写。尚未核对：逐字对照靠人读一遍。
  - 基线采集时发现《业务运维分析方法》对监测信号没有任何核实方法（T-11 的 5 道题里有 3 道是这一类），补了 4.3 节：监测怎么数、什么时候发信号、两条 SQL。两条 SQL 在三个调度库和三条监测上实测跑通，数出来的结果与信号一致（36、90、10）。最短路径加了第 7 条指向它。
- [ ] 文档写明聚类条数的两种口径，以及回滚后 `view` 被忽略的情况。
  - 两份文档都写了 `EXACT`、`SAMPLE` 两种口径，以及回滚后 `view` 被忽略、要核对响应里 `view` 的情况。
  - 2026-12-21 随 T-13 又同步了三处：《MCP 能力总览》的“工具与读取边界”补 `run_readonly_query` 一行和一段行数上限的说明，`get_troubleshooting_context` 一段补“全部仓库同一个原因失败时整段不可用”；《业务运维分析方法》4.2 写明 `truncatedByRows`、`truncatedByBytes` 的含义，最短路径第 1 条补“`items` 只列仓库路径时传 `intakeId` 重调”，4.3 补“状态类事件会被停止时间切段”的判读规则。

计划验证方式（尚未执行）：

- 对照 `tools/list` 逐项核对文档。

状态及真实结果：Design 和两份规范文档已改；待验收。合入 main 时按归档指引把规格文档复制到 `docs/研发规范/SDD/归档/`。

### T-09：全量回归与工具清单比对

- 描述与目标：证明现有行为没有变化。
- 输入（设计章节、契约、已有代码/前置任务产物）：T-02 至 T-07 的改动。
- 输出（代码、测试、文档或其他可核实产物）：回归日志；改动前后各一份 `tools/list`，现有工具部分的比对结果。
- 前置依赖：T-02 至 T-07。
- 允许修改范围：只读验证，不改代码。
- 明确不修改范围：全部。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 涉及模块的单元测试全部通过，现有用例没有修改断言。
  - 全量回归通过（`mvn -o test`，9 个模块，联调改正之后又完整跑过）：MCP 模块 109、服务模块 1,928（跳过 19）、控制器 113、启动模块 99（跳过 50），没有失败。跳过的是依赖真实模型、本机 MySQL 和外部 CLI 的既有用例。现有断言有两处随新增工具各加一（工具注解数 27 改 28、工具数 15 改 16）；联调后改了两处聚类用例里请求体和请求路径的断言（原文按错误的形状写的），其余没有改动。联调后改掉两处（T-13）并把 main 合进分支（`c99b7883`）之后又完整跑了一遍：MCP 111、DAO 111、服务 1,940（跳过 19）、控制器 113、启动 100（跳过 50），没有失败。比上一遍多出来的用例来自 main 上 REQ-8537152e 的改动和 T-13 新增的 3 个。最终合入 main 之前（分支 `bb0b5143`，已含 main `dfa7d164` 上 v1.15 的改动）又完整跑了一遍：MCP 111、DAO 111、服务 1,939（跳过 19）、控制器 113、启动 101（跳过 50），没有失败。
- [ ] `tools/list` 中现有工具的名称、描述和 schema 与改动前一致，只多出两个新工具。
  - 实况比对已做：改动前 47 个工具，改动后 49 个，只多出两个新工具，没有移除；原有工具里只有 `search_business_logs` 变了（描述加长，多 `view`、`errorType`、`sampleLimit` 三个可选参数，必填项不变），其余 46 个逐项相同。旧协议 `initialize` 和新协议 `server/discover` 返回的指引从 521 字变成 757 字，多出的正是三句新话；新协议的 `tools/list` 同样是 47 比 49。2026-12-21 含 T-13 的改动复验：仍是 47 比 49，`run_readonly_query` 只有描述变了（写明两个截断标记），入参 schema 没变；原有工具里变的只有 `search_business_logs` 和 `run_readonly_query` 两个，其余 45 个逐项相同。

计划验证方式（尚未执行）：

- 运行 `workhub-model`、`workhub-mcp-server`、`workhub-service` 的单元测试，以实施时仓库约定的命令为准。
- 在改动前的基线和改动后分别导出 `tools/list` 并比对。

状态及真实结果：全量回归通过；改动前后 `tools/list` 的实况比对已做（T-10）。

### T-10：测试环境联调与两项外部依赖核对

- 描述与目标：在真实环境核对两个未核实的外部依赖，并逐条核对验收条件。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design 第 1 节的假设 1、2、3、5、6；T-09 的结果。
- 输出（代码、测试、文档或其他可核实产物）：联调记录，写在本文档的验证证据里：字段的聚合情况、只读账号读 `information_schema` 的情况、审计页面的展示情况、排查上下文工具的实际耗时。
- 前置依赖：T-09；WorkHub 测试环境可访问；管理员完成两个新工具的角色授权。
- 允许修改范围：无代码改动。联调中发现的问题回到对应任务处理。
- 明确不修改范围：全部。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] AC-01：日志和审计的新字段在真实调用后齐全。
  - 核对结果：部分核对。内部调用方在真实实例上已核对（见 T-02 的证据）；外部调用方只有 H2 端到端，真实实例上的个人令牌按用户决定跳过；`Agent chat turn started` 这行日志没有触发。
- [ ] AC-02：3 组时间窗下，样本覆盖全部命中时各类条数之和等于总命中数；未覆盖时 `countKind` 为 `SAMPLE` 且覆盖率如实给出；聚合被拒绝时没有总数并写明原因。
  - 核对结果：部分核对。15 分钟和 60 分钟两组 EXACT、24 小时一组 SAMPLE 都在真实日志库上核对通过；聚合被拒绝的情况在真实日志库上造不出来，只有单元测试。
- [ ] 在没有配置库名的生产库目标上取表清单，并指定表取列和外键，核对耗时在 20 秒内。
  - 核对结果：通过。没有配置库名的生产库目标：冷启动取清单 3.2 秒，指定 3 张表取列 336 毫秒，都在 20 秒内。
- [ ] AC-04：3 组含重复堆栈的真实查询，聚类视图字符数不超过原始视图的 30%；没有重复的如实记录。
  - 核对结果：部分核对。账单管理生产环境、ERROR 和 WARN：15 分钟、60 分钟、24 小时三组时间窗，聚类视图是 6,801、12,978、19,221 个字符，原始视图是 21,339（30 条）、70,029（100 条）、70,033（100 条）个字符，比值是 31.9%、18.5%、27.4%。后两组达标；15 分钟那组没达标，那个窗口原始视图本身只有 30 条、重复少，聚类视图有约 6,800 字符的固定开销（每类带样例和堆栈）。
- [ ] AC-05、AC-06：2 条业务线的上下文与逐个读取一致；一个不存在的仓库路径只影响该项。
  - 核对结果：部分核对。账单管理（24 个仓库）和物流平台（54 个仓库）的上下文都在真实实例上解析；账单管理 24 个提交与本地仓库引用全部一致，内部令牌不能按坐标逐个读取，逐个读取的对照只在 H2 端到端（模拟的 GitLab）里做过。单项失败只影响该项：物流平台有 3 个没有 `master` 分支的仓库带 `error`，其余 51 个照常；“不存在的仓库路径”在真实配置里没有造出来。
- [ ] AC-07：两种角色的个人令牌各调一次，可见性和仓库段符合预期。
  - 核对结果：部分核对。H2 端到端已按两种角色的个人令牌各调过一遍，结果见 T-05 的证据。用户决定真实实例上跳过这一项，本条不打勾。
- [ ] AC-08：抽查 5 张表与 `SHOW FULL COLUMNS` 一致，第二次调用命中缓存。
  - 核对结果：通过。`lease_finance` 的 `payment_order`、`loan_apply`、`loan_payment` 和 `ol_order` 的 `asset_order`、`payment_order` 共 5 张表，类型、可空、键、注释逐列零差异；第二次调用 4 到 6 毫秒，`cached=true`。

联调前的准备（2026-12-20 23:10 核对，都还没有运行）：

- 工作树已打成可执行 JAR（`workhub-bootstrap/target/workhub-bootstrap-0.1.0-SNAPSHOT.jar`，离线构建，没有跑测试），里面确认带 `TroubleshootingContextService`、`AgentTurnKey` 等新类。本机 8080 实例由 IDEA 从主检出启动，仍是旧代码。
- 另起一个实例的开关已核对：`WORKHUB_JOBS_SCHEDULING_ENABLED=false`（配置注释写明就是给同一个库上的第二个实例用的）；ELK 告警、企微机器人、提醒、巡检各链路在已提交的配置里默认关闭；没有消息监听器。不走调度开关的后台动作有四个：两个启动器（找不到旧目录就返回）、任务执行记录的定期清理（与主实例做的相同）、协作回调轮询（受协作开关控制）、Flyway 校验。
- 共享库的迁移历史已只读核对：库里最新一条是 `20261220.210000`，JAR 里有，启动时不会应用任何迁移。主检出里另一个会话未提交的 `V20261220_220000` 还没有应用到库里；它如果先被别的实例应用，这个 JAR 启动时 Flyway 校验会失败，不会写库。
- AC-07 要两种角色的个人令牌，AI 手里没有，需要用户提供或由用户执行。H2 端到端已经按两种角色各调过一遍（见 T-05 的证据）。用户决定（2026-12-20）：真实实例上跳过这一项，按 H2 的结果记录。
- 计划验证方式原文写的是“在新会话里用 WorkHub 工具逐项执行”；按用户指示改为本会话直接调本机实例的 MCP 端点。

计划验证方式（尚未执行）：

- 连上内网后在新会话里用 WorkHub 工具逐项执行，结果记入验证证据。

状态及真实结果：联调已做（2026-12-20 23:31 到 23:55）。用户先在 IDEA 里重启了一次 8080 实例，但进程仍从主检出启动，是旧代码；随后授权从工作树的 JAR 在 18080 端口另起验证实例（关闭计划任务，Flyway 只校验不写库），验证完已停掉。结果：取清单和取列的耗时、AC-08 通过；AC-01、AC-02、AC-04、AC-05/06、AC-07 部分核对，原因记在各条下面。联调中发现并改正三处，见 Design 8.5。

### T-11：基准题基线采集与复测

- 描述与目标：用同一组题证明往返次数下降且结论方向不变。
- 输入（设计章节、契约、已有代码/前置任务产物）：下面 5 道题；AC-01 的日志。
- 输出（代码、测试、文档或其他可核实产物）：基线记录和复测记录，各含每题的工具调用次数、结论要点、模型与推理强度。
- 前置依赖：基线在 T-02 发布后、T-05 和 T-06 发布前采集；复测在 T-10 之后。两次都由同一客户端经本机 MCP 端点调用。
- 允许修改范围：无。
- 明确不修改范围：全部。
- 项目补充任务字段（适用时）：无。

基准题（来自本机数字员工的信号核实批次和一份归档核查记录，2026-12-20 整理；参考结论取自当时的核实结果，数字会随时间变化，验收看结论方向和关键证据）：

| 题 | 业务线 / 环境 | 问题 | 参考结论要点 |
| --- | --- | --- | --- |
| 1 | 保费分期 / PROD | XXL-JOB 信号「执行失败 36」是不是当前的定时任务失败 | 不是。是监测检查失败后恢复时的状态翻转；36 次全是任务 101 在 12-14 的旧失败；调度库近 72 小时失败为 0 |
| 2 | BL000006 / PROD | XXL-JOB「执行失败 90」是否属实 | 属实但不是新故障。18:00 检查失败，18:31 恢复后被记成新信号；近 7 天正好 90 次 |
| 3 | BL000002 / PROD | XXL-JOB「执行失败 10」是否对应新的作业失败 | 不对应。是监测连接失败后恢复时的状态翻转 |
| 4 | BL000004 / PROD | amp-saps 报「账户当日累计交易金额超过接收方机构限制」，发生了几次 | 还款支付申请被通道拒绝；同一消息 12-19 有 3 条、12-20 有 2 条 |
| 5 | 叉车、智能柜 / PROD | 两业务线付款单有没有漏生成 | 缺失均为 0，应生成等于已生成；误报原因是叉车库里的智能柜同步资产 |

验收条件：

- [ ] 基线记录了 5 道题各自的工具调用次数和结论要点。
  - 核对结果：通过。5 题依次是 10、8、7、3、11 次，结论要点见下面的基线记录；39 行原始记录存在 `验证证据/基准/baseline-calls.jsonl`。
- [ ] 复测后工具调用次数的中位数比基线减少 30% 以上。
  - 核对结果：通过。复测 5 题依次是 2、2、2、2、8 次，中位数 2 次，比基线的 8 次少 75%；合计 16 次（基线 39 次），没有出错。
- [ ] 边界：任何一道题的结论方向与参考结论不一致时，该题不计入达标，并如实记录原因。
  - 核对结果：通过。基线和复测 5 题的结论方向都与参考一致。第 2 题两次都带出一处参考没有覆盖的发现（任务 203 自 12-19 起每天失败 24 次），已记入两份记录。
- [ ] 两次运行的模型、推理强度和客户端相同。
  - 核对结果：通过。基线和复测在同一会话、同一模型（glm-5.4，推理强度为会话默认设置）、同一客户端（本会话经 `bc.py` 调本机 MCP 端点，内部令牌）下完成。

基线记录（2026-12-20 21:30 至 23:00，本机旧代码实例，`tools/list` 共 47 个工具）：

| 题 | 调用次数 | 出错 | 结论要点 | 与参考结论比 |
| --- | --- | --- | --- | --- |
| 1 保费分期 / PROD | 10 | 2 | 不是当前的定时任务失败。`scf_self_xxl` 里近 14 天只有任务 101「资方进件申请补推」在失败：12-06 23:00 到 12-14 17:30 持续失败（每天 48 次，12-14 当天 36 次），之后到 12-20 22:30 全部成功，近 72 小时失败 0 次 | 方向一致 |
| 2 BL000006 / PROD | 8 | 1 | 属实，不是新故障。`thctay_xxl_job_250` 按监测口径近 7 个自然日正好 90 次（77 次执行失败、13 次调度失败），主体是任务 114、132、258、259 四个每天固定失败一次的老任务。任务 203「会话内容同步」12-07 到 12-18 全部成功，12-19、12-20 每天 24 次全部失败，是近两天新出现的失败 | 方向一致；203 是参考没覆盖的新发现 |
| 3 BL000002 / PROD | 7 | 0 | 不对应新的作业失败。监测 12-20 18:00 因堡垒机连接失败记为 `CHECK_FAILED`，18:30 恢复后翻回 `ERROR`，生成事件 865；调度库 `loan_xxl` 近 7 个自然日正好 10 次（任务 51「数据统计固化」每天 01:20 调度失败 1 次，从 11-20 起；任务 142「先行通-批量扣款」12-14 执行失败 3 次），信号前后没有新失败 | 方向一致 |
| 4 BL000004 / PROD | 3 | 1 | 还款支付申请被通道拒绝，同一消息共 5 条：12-19 三条、12-20 两条，都是 amp-saps 的 `PartnerPayApplyApiController.payApply` 到 `PayApplyBizImpl.processPayApplyOrder` 抛 `SapsException [200]` | 方向一致 |
| 5 叉车、智能柜 / PROD | 11 | 1 | 没有漏生成，应生成等于已生成。叉车 `lease_finance.loan_apply` 已起租 104 笔，等于 `payment_order` 66 笔加 `loan_payment` 38 笔；智能柜 `ol_order.asset_order` 10 月以来 2103 笔全部有 `payment_order`；叉车库里 4654 笔资产订单有 4642 笔与智能柜资产订单是同一个放款申请单号，误报来自同步过来的智能柜资产 | 方向一致 |

合计 39 次，中位数 8 次，出错 5 次。

- 模型与推理强度：glm-5.4（ZCode 本会话），推理强度是会话的默认设置，全程没有调整。
- 客户端：ZCode 本会话经 `/tmp/wh-verify/bc.py` 调本机 MCP 端点（内部令牌，运行时读取，不落盘）。`bc.py` 每次调用记一行：序号、题号、工具、参数、服务端耗时、是否出错、返回字符数。39 行原始记录存在 `验证证据/基准/baseline-calls.jsonl`，各次返回留在 `/tmp/wh-verify/bench/`，没有入库。
- 出错和多出来的往返：第 1 题 2 次出错都是调度库 `xxl_job_info` 的列名（`schedule_conf` 与 `job_cron`，两个版本不一样），另有 1 次把 `handle_time` 当成日期时间（这个库里是毫秒数，另一个库里是日期时间）、1 次 `DESC`；第 2 题 1 次列名出错、1 次 `DESC`；第 3 题前 2 次按库名猜调度库，猜错了，读到监测配置才知道是 `loan_xxl`；第 5 题有 5 次是在查 `information_schema` 找表和列，1 次出错是 SQL 文本里的字面量被只读守卫拒绝；第 4 题 1 次出错是结束时间晚于当前时间。
- 第 2 题前 7 次只按 `handle_code` 数出 77 次，和信号的 90 差 13 次没有解释，第 8 次按监测口径补核后才对上。监测口径是 `trigger_code` 为空或不等于 200，或 `handle_code` 不在 0、200 之内；窗口按自然日算 7 天。
- 沿用规则：同一会话里后面的题可以沿用前面题目的发现（例如第 2 题沿用了第 1 题对调度库表的认识）。复测也在同一会话里做，会沿用基线阶段的全部发现，复测的次数因此偏低；复测记录按题注明哪些调用是因为沿用才省掉的。
- 内部令牌不经过授权裁剪和外部脱敏，基线只反映内部调用路径。
- 基线采集顺带确认的事实，已写进《业务运维分析方法》4.3 节：保费分期、BL000006、账单管理三条监测在 12-20 18:00 同一次堡垒机故障后失联，18:30 恢复后各自把 7 天的旧失败数重新报了一遍；保费分期那条监测 12-20 一天里失联后恢复了四次（事件 19、26、61、86）。

复测记录（2026-12-20 23:52 到 23:55，新代码的验证实例，49 个工具，按改后的《业务运维分析方法》走）：

| 题 | 调用次数 | 基线 | 结论要点 | 与参考结论比 |
| --- | --- | --- | --- | --- |
| 4 BL000004 / PROD | 2 | 3 | 同一消息共 5 条，北京时间 12-19 三条、12-20 两条，都是 `PayApplyBizImpl.processPayApplyOrder` 抛 `SapsException [200]`。聚类视图一次给出总命中 5、口径 EXACT | 方向一致 |
| 5 叉车、智能柜 / PROD | 8 | 11 | 叉车已起租 104 笔等于 `payment_order` 66 加 `loan_payment` 38；智能柜 10 月以来 2103 笔资产订单全部关联到付款单；叉车库里 4654 笔资产订单有 4642 笔和智能柜同一笔放款 | 方向一致 |
| 1 保费分期 / PROD | 2 | 10 | 监测 18:00 堡垒机认证失败、18:30 翻回 `ERROR`（事件 864）；窗口内正好 36 次，全是任务 101 在 12-14 的旧失败，最后一次 12-14 17:30 | 方向一致 |
| 2 BL000006 / PROD | 2 | 8 | 监测 18:00 堡垒机连接失败、18:31 翻回 `ERROR`（事件 873）；窗口内正好 90 次、7 个任务，其中任务 203 自 12-19 起每天 24 次是新出现的失败 | 方向一致；203 是参考没覆盖的新发现 |
| 3 BL000002 / PROD | 2 | 7 | 监测 18:00 连接失败、18:30 翻回 `ERROR`（事件 865）；窗口内正好 10 次（任务 51 每天 1 次，任务 142 在 12-14 有 3 次） | 方向一致 |

合计 16 次，中位数 2 次，没有出错。模型、推理强度和客户端与基线相同。

- 省下来的往返在哪里：三道 XXL-JOB 题从 7 到 10 次降到 2 次，靠的是 4.3 节的两条 SQL（不用再猜调度库、不用 `DESC`、不用试列名）；第 5 题找表和取列从 6 次（含 1 次出错）降到 4 次，靠的是 `describe_business_schema`；第 4 题靠聚类视图。
- 沿用情况（会让复测次数偏低）：第 1 到 3 题没有再调 `list_mcp_targets`，工作台运行库的目标键沿用第 5 题的结果，第一次做的人要多 1 次（第 1 题是 3 次，中位数不受影响）；第 5 题的关键词（pay、资产、放款）是带着基线的认识选的，第一次做的人可能多试 1 到 2 次。
- 16 行原始记录存在 `验证证据/基准/retest-calls.jsonl`，各次返回留在 `/tmp/wh-verify/bench/`，没有入库。

计划验证方式（尚未执行）：

- 由 AC-01 的日志按轮次聚合统计。

状态及真实结果：基线（旧代码实例）和复测（新代码的验证实例）都已采集：5 题的调用次数中位数从 8 次降到 2 次（少 75%），合计从 39 次降到 16 次，结论方向全部一致。同一会话带来的沿用问题记在复测记录里。

### T-12：工作台现状与迭代日志更新

- 描述与目标：交付后更新平台资料。
- 输入（设计章节、契约、已有代码/前置任务产物）：T-10、T-11 的结果。
- 输出（代码、测试、文档或其他可核实产物）：《工作台现状》里 MCP 能力一节的补充；《迭代日志》的条目；本需求目录下的验证证据。
- 前置依赖：T-11。
- 允许修改范围：工作台现状、迭代日志、本需求的验证证据目录。
- 明确不修改范围：其他业务线的资料。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] 现状写明两个新工具和聚类视图的口径；迭代日志记录发布状态和基准题结果。
- [ ] 边界：若 AC-10 未达标，日志里如实写明，不写“已提速”。

计划验证方式（尚未执行）：

- 回读两份文档。

状态及真实结果：未开始。

### T-13：联调中发现的两处现有问题（2026-12-21 追加）

- 描述与目标：需求发起人看过联调与复测的汇报后指示“发现的几个问题改掉，然后一起合并到main吧”。改掉两处：只读查询的行数到了上限时静默截断；排查上下文在全部仓库同一个原因失败时逐个重复报错。第三处（监测的状态类事件被停止时间切成几段）核实后属于 REQ-8537152e，不在本需求里改，原因见 Design 8.6。
- 输入（设计章节、契约、已有代码/前置任务产物）：Proposal 第 5 节；Design 第 3 节、8.5.4、8.6；T-10 的联调记录。
- 输出（代码、测试、文档或其他可核实产物）：`DatabaseDiagnosticService`、`McpToolRegistry`（只读查询工具的描述）、`TroubleshootingContextService`、`McpRuntimeService`（排查上下文工具的描述）的改动；`DatabaseDiagnosticServiceTest` 新增 2 个用例，`TroubleshootingContextServiceTest` 新增 1 个、改 2 个；《业务运维分析方法》《MCP 能力总览》的同步。
- 前置依赖：T-10。
- 允许修改范围：上述文件。
- 明确不修改范围：`McpXxlJobDatabaseQueryClient` 和信号归并相关代码（REQ-8537152e）。
- 项目补充任务字段（适用时）：无。

验收条件：

- [ ] `run_readonly_query` 的行数到达 profile 上限、后面还有数据时结果带 `truncatedByRows=true`；没到上限或正好等于上限时为 `false`；原有字段不变。
  - 核对结果：通过。单测新增 2 个用例（`rowsReachingTheRowLimitAreMarkedSoTheCallerKnowsTheResultIsIncomplete`、`fetchRowsTakesOneExtraRowSoTruncationIsVisible`）。真实实例上用工作台运行库复验（只读 profile 上限 100 行）：379 行的表不带 `LIMIT` 查出 100 行并标记，回显的 SQL 是 `LIMIT 101`；调用方给 `LIMIT 5000`、`SHOW TABLES`（表超过 100 张）都是 100 行并标记；正好 100 行、99 行、`LIMIT 5`、24 列的 `SHOW FULL COLUMNS` 都不标记；按字节截断时只有 `truncatedByBytes`。审计的行数是 100，不含探测的那一行。原例（经堡垒机查 `lease_finance.loan_apply` 的 `SHOW FULL COLUMNS`）复验时堡垒机认证失败，没有重跑，改用同样走 `SHOW` 路径的 `SHOW TABLES`。
- [ ] 工具清单里原有工具的 schema 不变。
  - 核对结果：通过。47 个变 49 个；`run_readonly_query` 只有描述变了；其余见 T-09。
- [ ] 全部仓库因同一个原因失败时，仓库段 `available=false`，`reason` 把原因写一次，`items` 每项只有 `projectPath`；有仓库解析成功或原因不全相同时不合并，仍逐个写。
  - 核对结果：通过。真实实例上 14 条业务线都调了一遍：测试环境 9 条合并（物流平台 54 个仓库，仓库段 2,759 个字符；保费分期 13 个，616 个字符；账单管理 24 个，1,293 个字符），叉车 SIT 22 个仓库合并；新消费分期测试环境 11 个仓库里有 1 个是另一种错误（有测试绑定但没有发布记录），没有合并，仍逐个写；生产环境 3 条有仓库失败的业务线仍是 `available=true`、逐个写，其余 11 条与联调时相同。
- [ ] 全量回归 0 失败。
  - 核对结果：通过。见 T-09。

计划验证方式（尚未执行）：无。

状态及真实结果：两处已改，并在合并了 main 的工作树 JAR 上复验两次（2026-12-21 07:04 到 07:15，以及最终合并结果 `bb0b5143` 打出的 JAR 在 07:19 启动、09:19 到 09:22 复验；都在 18080 端口，关闭计划任务，验证完已停掉）。第二次关闭了 Flyway：main 上 v1.15 的迁移 `20261221.010000` 还没有应用到共享库，验证实例不能代为应用；复验后只读确认库里的迁移历史没有变化。两次结果相同。内部批量查询的调用方不拒绝按行数截断的回执，这一点没有改，记在 Design 8.6。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：是。AC-01 对应 T-02、T-10；AC-02 对应 T-03、T-04、T-10；AC-03 对应 T-04、T-09；AC-04 对应 T-10；AC-05、AC-06 对应 T-05、T-10；AC-07 对应 T-05、T-10；AC-08 对应 T-06、T-10；AC-09 对应 T-09；AC-10 对应 T-11。
- Design 接口/数据/非功能约束是否均有承接：接口由 T-02、T-04、T-05、T-06 承接；没有数据变更；性能与降级约束写在各任务的验收条件里；审计由 T-02、T-06 承接。
- 未覆盖项及原因：没有。联调后追加的 T-13 对应 Proposal 第 5 节，是 AC-09 的例外（`run_readonly_query` 的结果多一个字段）和新工具契约的补充。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-12。
- 关联 Proposal、Design 与契约的版本链接：[proposal.md](proposal.md) v1.1；[design.md](design.md) v1.0（含 8.6 的联调后改动）；没有单独的契约文件。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：待确认。需求发起人 2026-12-20 指示“一起做掉吧”，据此按建议值处理了 Proposal 的三项待确认事项并连续起草 Design 与 Tasks；这不构成实施前的规格确认。

## 5. 提交与合入事实（2026-12-21）

需求发起人看过联调与复测的汇报后指示“发现的几个问题改掉，然后一起合并到main吧”，据此提交并合入。合入后 `main` 领先 `origin/main` 35 个提交，其中本需求 7 个。随后需求发起人指示“推送到main的远端”，连同其余 28 个提交（REQ-8537152e v1.7 到 v1.15）一起推送到 `origin/main`；下面“推送的记录”一行所在的提交与它们同一批推送。

| 事实 | 提交 |
| --- | --- |
| 实施（工作项 A 到 D，以及联调后改掉的两处） | `cfc2d798`，分支 `feature/troubleshoot-speedup-a365eca5` |
| 文档措辞补充 | `2dc0f145` |
| 分支合进 main，为了在最终合并结果上验证 | `6a0f6004`（合进 `c99b7883`）、`bb0b5143`（合进 `dfa7d164`） |
| 合入 `main` | `91999651` |
| 规格归档到 `docs/研发规范/SDD/归档/` | `df38506a` |
| 提交与合入事实的补记 | `382ec1f0` |
| 推送的记录 | 紧随其后的「docs(sdd): 补记」提交，与推送同一批 |

- 合入后在 `main` 上核对：`main` 的树与分支的树相同；主检出里 `application.yml` 的本地改动和未跟踪的 `w`、`原型/` 没有动。
- 主检出里本需求早期留在《业务运维分析方法》上的一份未提交旧稿（内容已被分支里的版本取代），合并前已还原为 `HEAD` 的版本。还原前的副本和补丁留在 `/tmp/wh-verify/main-checkout-method-doc.stale.md` 与 `.patch`，没有入库。
- 还没有做的：T-12（工作台现状与迭代日志）；合入后的实例重启与页面核对。本机 8080 实例仍是旧代码，要从 `main` 重新构建并启动才有两个新工具；启动时会应用 `main` 上 REQ-8537152e v1.15 的迁移 `20261221.010000`（2026-12-21 09:22 只读核对时共享库还没有应用它）。
