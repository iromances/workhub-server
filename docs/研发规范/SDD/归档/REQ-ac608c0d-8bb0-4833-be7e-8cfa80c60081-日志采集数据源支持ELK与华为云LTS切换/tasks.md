# Tasks：日志采集数据源支持 ELK 与华为云 LTS 切换（REQ-ac608c0d-8bb0-4833-be7e-8cfa80c60081）

> SDD 流程的 Tasks 草案。任务来自本 Design 和契约，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：日志采集数据源支持 ELK 与华为云 LTS 切换（REQ-ac608c0d-8bb0-4833-be7e-8cfa80c60081）
- 涉及仓库与功能域：见 Proposal 表头；`workhub-server` 的 service、dao、model、bootstrap 四个模块，`workhub-web` 的系统预警页、类型定义、系统配置页
- 所属项目或业务线：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（含 adr.md 的三条提议中的决策）
- 研发分支：`feature/REQ-ac608c0d-lts-log-source`（前后端同名，实施时从各自的 `main` 新建，在独立 worktree 目录里开发）
- 任务计划状态：v1.0 已确认。T-02 到 T-09 的代码、单测、前端已在功能分支完成并本地提交（后端 `a98ef8d`、前端 `ffe5c6b`，2026-12-25）；2026-12-30 与 2027-01-01 两次同步最新 main（后端 `4002b5d8` + `a47602ab` + `3ae9f12a`，前端 `0857bf2` + `4183298`）；2027-01-01 按用户指示合入两仓 main 并推送，**未发布**；T-01、T-10 未开始，T-11 的合并推送已做、平台文档回填未做
- 负责人：待确认
- 评审人：待确认

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 阶段 0：LTS 只读实测记录与结论回填 | 用户提供 AK/SK、区域、项目 ID、一个日志流 | 可与 T-02 至 T-08 同时进行 | Design 1.4；AC-11 的前提 | 待开始 |
| T-02 | 迁移脚本；范围的来源类型与日志流模型、接口、校验 | 无 | 与 T-03、T-08 并行 | Design 3.2、3.4；AC-02 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-03 | `lts.alert` 配置读取；AK/SK 请求签名 | 无 | 与 T-02 并行 | Design 3.3、3.12；AC-08 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-04 | 来源路由；日志来源接口泛化；采集入口、存储、核实、归并按来源工作 | T-02 | T-03 完成后可与 T-05 的解析器部分并行 | Design 3.1；AC-01、AC-09 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-05 | LTS 采集客户端（分页、条数核对、服务活动、内容解析） | T-03、T-04 | T-01 的结论决定 L-4、L-5、L-6 对应的实现分支 | Design 3.5 至 3.9；AC-03、AC-04 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-06 | `search_business_logs` 支持 LTS 范围；排查上下文带来源 | T-04、T-05 | T-07 之后或同时 | Design 3.10、3.11；AC-06、AC-07 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-07 | 前端：范围弹窗与列表选来源、编辑日志流；系统配置页说明 | T-02 的接口定稿 | 与 T-05、T-06 并行 | Design 3.4；AC-02、AC-05 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-08 | 文案与仓库文档：MCP 说明、能力分组、报告模板说明、两份研发规范 | 无 | 与其余任务并行 | Design 3.11、5；AC-10 | 代码与单测已完成，未合并未推送；详见各任务「状态及真实结果」 |
| T-09 | 整体回归：后端编译与单测、前端构建与用例、基线对比 | T-02 至 T-08 | 无 | 全部 | 已完成（2026-12-30 同步最新 main 后复验；Spring 容器启动未验证）；详见下方 |
| T-10 | 真实联调与试点观察 | T-01、T-09；用户确认后写配置、切试点范围 | 无 | AC-03、AC-04、AC-05、AC-06、AC-07、AC-08、AC-11 | 待开始 |
| T-11 | 交付：合并推送（听用户指令）、平台《现状》《迭代日志》回填 | T-10 | 无 | Design 5 | 合并推送已按用户指示执行（2027-01-01）；未发布；平台文档回填未做 |

执行顺序：T-01 与 T-02、T-03 同时起步；T-04 等 T-02；T-05 等 T-03、T-04；T-06 等 T-04、T-05；T-07 等 T-02 的接口定稿；T-08 随时；T-09 收口；T-10 等 T-01 和 T-09；T-11 收尾。

对共享环境的写入都要单独协调，并且都等用户点头：

- 开发库的迁移：实例启动时由 Flyway 执行。从独立 worktree 起实例前先比对迁移目录与 `flyway_schema_history`。
- 开发库的 `lts.alert` 配置：属于配置变更，由用户在系统配置页录入，或明确授权后代为录入。
- 把试点范围的来源改成 `LTS`：属于配置变更，同样等用户确认。
- 同一工作区可能有别的会话在发布：合并、推送、重启之前先确认没有别的会话在做发布。

## 3. 任务明细

### T-01：阶段 0，LTS 只读实测

- 描述与目标：不改平台代码，用一次性只读程序直接调用 LTS 的「查询日志」接口，把 Design 1.4 的 L-1 到 L-9 逐条测出结论，回填 Design。
- 输入：用户提供的 AK/SK、区域 ID、项目 ID、日志组和日志流 ID；Design 1.3 的接口事实；Design 3.12 的签名算法。
- 输出：本需求目录 `验证证据/<日期>-LTS只读实测.md`，内容包括每条假设的结论、实测用的请求形态（去掉密钥和日志正文）、单请求耗时、翻页一致性结果、`is_count` 与逐页累计条数的对比表；Design 1.4 和 3.3 默认值的回填。
- 前置依赖：用户给出凭据和网络路径。凭据放在本机不入库的私密配置里，不贴进对话，不写进需求目录。
- 允许修改范围：临时目录下的一次性探测程序；本需求目录下的验证证据和 Design 回填。
- 明确不修改范围：仓库代码、开发库、系统配置。
- 执行约束：
  - 只调用查询接口，不调用任何写接口。
  - 探测程序从本机（也就是 WorkHub 服务器）发出，这样 L-1 的结论才是服务器本身的结论。
  - 输出里不打印 SK、AK、`Authorization` 头；日志正文只记录字段结构，不落原文。

验收条件：

- [ ] L-1 到 L-9 每条都有「成立」或「不成立」的结论和不成立时的处理办法，并回填到 Design 1.4。
- [ ] 至少完成一次跨 3 页以上的翻页：逐页序列号没有重复，累计条数与 `is_count` 的总数并列给出。
- [ ] 签名被 LTS 接受（返回 2xx），或者记录下被拒的错误码和排查结论。
- [ ] 至少覆盖一个失败情形：例如 400（非法时间范围）或 403（权限不足），记录 LTS 的错误码和响应形态。

计划验证方式（尚未执行）：

- 用 JDK 25 的单文件程序或一次性脚本发请求，结果写文件后人工核对；每条结论附上可复现的请求形态。

状态及真实结果：待开始。实际执行后再填写证据、失败原因和剩余风险。凭据和网络路径未就位之前，本任务不能开始。

### T-02：迁移与范围模型

- 描述与目标：范围带上来源类型和 LTS 日志流配置，存量范围默认是 ELK。
- 输入：Design 3.2、3.4；现有的 `V20260821_113000__add_system_alert_business_line_scope.sql`、`SystemAlertScopeService`、`SystemAlertScopeMapper`、`SystemAlertScopeSaveRequest`、`SystemAlertScopeResponse`。
- 输出：
  - Flyway 脚本 `V20261225_000500__system_alert_log_source.sql`，内容是 Design 3.2 的四项（原列的五项里「改工具目录」已取消）。
  - 实体、保存请求、响应增加 `sourceType`、`logStreams`；新增 `SystemAlertScopeStreamEntity`。
  - `SystemAlertScopeMapper` 和 `SystemAlertScopeIngestionMapper` 读写来源类型与日志流；所有查询范围的 SQL 带上 `source_type`。
  - `SystemAlertScopeService` 按 Design 3.4 校验；更新、删除时同步处理日志流。
  - 单测：`SystemAlertScopeServiceTest` 补来源与日志流的校验；`SystemAlertControllerTest` 补请求与响应；迁移脚本按仓库里已有的迁移测试写法补一条解析或一致性测试（如果该写法适用）。
- 前置依赖：无。
- 允许修改范围：`workhub-bootstrap` 的迁移目录与对应测试；`workhub-model` 的范围相关类；`workhub-dao` 的范围相关 Mapper；`workhub-service` 的 `SystemAlertScopeService`；`workhub-controller` 的相关测试。
- 明确不修改范围：采集、核实、检索、归并逻辑（T-04、T-05、T-06 负责）。

验收条件：

- [ ] 不传 `sourceType` 保存时，响应里是 `ELK`，行为与改动前一致。
- [ ] `sourceType=LTS` 且没有日志流时保存报错；日志流 ID 格式非法时保存报错；日志流超过 20 个时保存报错。
- [ ] 「指定服务」模式下序列数超过 200 时保存报错，并写明数量。
- [ ] 存量范围的 `source_type` 全是 `ELK`，新表为空，被改名的那一行只在仍是种子值时才变（迁移由 Flyway 执行一次；库内核对放在 T-10）。
- [ ] 边界：`sourceType` 传非法值时保存报错，不落库。

计划验证方式（尚未执行）：

- `SystemAlertScopeServiceTest`、`SystemAlertControllerTest`、新增的迁移测试；在导出的干净副本里从库升级一次，核对三条数据结论。

状态及真实结果：代码与单测已完成（2026-12-25；后端提交 `a98ef8d`，2026-12-30 同步最新 main 后为 `4002b5d8` + `a47602ab`；未合并到 main、未推送）。

- 迁移脚本：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261225_000500__system_alert_log_source.sql`，四条语句（加列、加检查约束、建表、条件更新 `ops_signal_source` 的种子行）。原计划的第五项「改 `pm_agent_tool` 工具描述」取消：该表已随数字员工任务模式删除，工具说明改在代码里（T-08）。**尚未应用到开发库**，实例启动时才执行。
- 与原设计的一处差异：更新范围时，请求里没带的索引模式或日志流保留库里的原样（带了才整体替换），不再一律覆盖。这样即使前端不回传隐藏的那一项，另一套也不会丢。Design 3.4 已同步。
- 单测结果：`SystemAlertScopeServiceTest` 9/9（新增 6 条：ELK 仍必须有索引模式、LTS 必须有日志流且可不带索引模式、日志流 ID 格式与去重与上限、读取序列 200 上限、来回切换两套配置都保留、切回 ELK 而没有任何索引模式时报错、删除时清日志流）；`SystemAlertControllerTest` 6/6（新增 1 条：LTS 请求与响应、不合法的日志流 ID 返回 400、不认识的来源值返回 400）；`SystemAlertLogSourceMigrationTest` 1/1（Flyway 的 MySQL 解析器能拆成 4 条语句，结构与约定一致，不含 DROP、DELETE、TRUNCATE）。迁移脚本在 H2 上被真实执行过（`SystemAlertCollectionStoreTest`、`SystemAlertVerificationQueryServiceTest` 的夹具直接跑这个文件，只跳过信号来源表那条 UPDATE，因为夹具里没有这张表）。
- 没做、没验证的：没有连真实 MySQL 执行过这条迁移（T-10 从临时实例启动时才执行）；「存量范围的 `source_type` 全是 `ELK`、新表为空、被改名的行只在仍是种子值时才变」这三条只在小样数据上成立，库内核对等 T-10；页面上的实际效果没有走查（需要新后端跑起来）。

### T-03：LTS 配置读取与 AK/SK 签名

- 描述与目标：把 `lts.alert` 读成运行时配置并校验；实现华为云请求签名。
- 输入：Design 3.3、3.12；`ElkAlertRuntimeConfigService` 的现有写法；`SysConfigService.requireSecretValue`。
- 输出：
  - `LtsAlertRuntimeConfig`（记录类型）和 `LtsAlertRuntimeConfigService`（配置组 `lts.alert`），含 Design 3.3 的全部键、默认值、取值范围和校验。
  - `HuaweiRequestSigner`：输入方法、地址、头、正文、AK、SK 和时间，输出 `Authorization` 与 `X-Sdk-Date`。
  - 单测：`LtsAlertRuntimeConfigServiceTest`（缺项、非法值、密钥必须是加密类型、默认值）；`HuaweiRequestSignerTest`（固定向量、头部顺序与大小写、日期格式、正文哈希、地址必须 https、地址不能带用户信息）。
- 前置依赖：无。
- 允许修改范围：`workhub-service` 的 `service/ops/lts` 新包及其测试。
- 明确不修改范围：系统配置页面、ELK 配置类。

验收条件：

- [ ] `enabled=true` 但缺少区域、项目、AK 或 SK 时，报错信息指明缺的是哪一项，且不含任何密钥内容。
- [ ] AK、SK 是明文类型时读取被拒绝。
- [ ] 签名的固定向量与独立脚本算出的结果逐字节一致。
- [ ] 边界：地址是 `http`、带用户信息或带查询串时校验失败；超时、分页、并发等数值越界时校验失败并指明键名。

计划验证方式（尚未执行）：

- 两个新测试类。固定向量由按官方算法独立写的脚本算出，脚本和算法出处写在测试注释里。真实签名是否被接受由 T-01 验证。

状态及真实结果：代码与单测已完成（2026-12-25）。

- `LtsAlertRuntimeConfigServiceTest` 6/6：未启用时什么都不读；默认值与区域默认地址；可选项取值范围；逐项非法值都指明键名；AK、SK 缺失或不是加密类型时拒绝且报错不带密钥内容；来源绑定不含密钥、换了 SK 不变、改了分页大小会变。
- `HuaweiRequestSignerTest` 4/4。拼法用华为云官方文档的样例核对：对样例的规范请求算摘要，结果与文档给出的 `b25362e6…bcd7a` 逐位一致。签名值用 `openssl dgst -sha256 -hmac` 按公式独立算出期望值（样例的 SK 在文档里是打码的，所以 HMAC 那一步没有官方期望值）。
- **测试抓到并已修掉一个真缺陷**：拼规范 URI 时丢了开头的 `/`（拼成 `v2/...`），这样每个请求的签名都会不对。没有官方样例的话单测发现不了，真实接入时会全部 401/403。
- 没做、没验证的：**LTS 服务端是否接受这套签名没有验证**，要等 T-01 拿到密钥后实测。

### T-04：来源路由与日志来源接口泛化

- 描述与目标：采集、存储、核实、归并按范围的来源工作；ES 路径的行为逐项不变。
- 输入：Design 3.1；Design 1.2 的 F-01 到 F-07、F-11。
- 输出：
  - `SystemAlertLogSource` 按 Design 3.1 泛化；新增顶层 `LogQueryReceipt`；新增 `LogSourceRouter`。
  - `ElasticsearchSystemAlertClient` 适配：实现 `sourceType`、`runtime`，游标从 `cursorJson` 解析；`targetBinding` 的静态调用点改走 `runtime`。
  - `SystemAlertCollectionStore`：旧格式的续读位置能读；事件来源类型随范围传入入库。
  - `SystemAlertScopeIngestionMapper`：入库与回查的来源类型改成参数（方法名去掉 `Elk`，调用点同步）。
  - `SystemAlertEventProof.matches`：期望的来源类型取范围自己的。
  - `SystemAlertVerificationQueryService`：来源绑定和启用状态按范围自己的来源取；看板事件的来源与范围的来源比较。
  - `ElkSystemAlertCollector`：入口不再因为 ELK 未启用而整体返回；回看分钟数和超时取自范围自己来源的运行参数。
  - `SignalMergeService.sourceOf`：`LTS` 行与 `ELK` 行同样映射（F-06）。
  - 单测：`SystemAlertCollectionStoreTest`、`SystemAlertVerificationQueryServiceTest`、`ElkSystemAlertCollectorTest`、`SignalMergeServiceTest`、`ElasticsearchSystemAlertClientTest`、`SystemAlertEventClassifierTest` 按改动补充；新增 `LogSourceRouterTest`。
- 前置依赖：T-02。
- 允许修改范围：`workhub-service` 的 `service/ops` 及 `signal` 子包、`workhub-dao` 的入库 Mapper 及对应测试。
- 明确不修改范围：LTS 客户端（T-05）、检索服务（T-06）。

验收条件：

- [ ] 现有的采集、存储、核实、归并、ES 客户端测试在只做必要的构造参数调整后全部通过，断言内容不变。
- [ ] 含 `pitId`、`searchAfterJson` 的旧续读位置 JSON 能读出等价的游标，ES 客户端能用它续读。
- [ ] ELK 未启用时：ELK 范围被静默跳过，LTS 范围照常处理。
- [ ] `source_type='LTS'` 的慢 SQL 行归到 `ELK_SLOW_SQL`，其余 LTS 行归到 `ELK` 信号来源；两者都在已启用的日志类来源里。
- [ ] 边界：范围改了来源后，旧窗口的回执按旧的来源绑定核实，结论是「来源已变化」一类的证据缺项，而不是抛异常或误判为通过。

计划验证方式（尚未执行）：

- `mvn -o -B -pl workhub-service -am test -Dtest='SystemAlert*Test,Elk*Test,ElasticsearchSystemAlertClientTest,SignalMergeServiceTest,LogSourceRouterTest' -Dsurefire.failIfNoSpecifiedTests=false`，在导出的干净副本或独立 worktree 里跑；读 surefire 报告前核对报告文件的修改时间，防止把上一轮的结果当成这一轮的。

状态及真实结果：代码与单测已完成（2026-12-25）。

- 接口变化：`SystemAlertLogSource` 增加 `sourceType()`、`runtime(scope)`，续读位置统一成 `Position(cursorJson, targetHash)`（对存储层不透明）；查询回执从 ES 客户端的内部类提出来成 `LogQueryReceipt`（JSON 形状不变）；新增 `LogSourceRouter`（按范围的来源类型给实现，装重了启动即失败，没装明确报错、不回退到 ELK）。入库与回查的来源类型改成参数（`insertElkEvent` 改名 `insertLogEvent`，`findStoredEvent` 多一个来源参数）。
- 单测结果（都是 2026-12-25 在独立 worktree 里跑的）：`SystemAlertCollectionStoreTest` 22/22、`SystemAlertVerificationQueryServiceTest` 18/18、`ElasticsearchSystemAlertClientTest` 22/22、`ElkSystemAlertCollectorTest` 9/9、`LogSourceRouterTest` 3/3、`SignalMergeSourceMappingTest` 2/2。既有用例只改了构造参数和被改名的类型，断言内容没有改；新增用例覆盖：升级前落库的续读位置能被原样包成游标并由 ES 客户端接着读、事件按范围的来源入库且不会以另一个来源的身份重复写入、改来源后窗口重开、来源未安装时记成范围的失败状态而不回退、失败信息里的密钥打码、LTS 的行归到已登记的 `ELK`、`ELK_SLOW_SQL` 信号来源。
- `SignalMergeServiceTest` 本身没有改（它不直接测来源映射），新写了 `SignalMergeSourceMappingTest`。
- 没做、没验证的：「范围改了来源后旧窗口回执按旧来源绑定核实」只用替身验证（`ltsScopeIsVerifiedAgainstItsOwnSourceAndStoresEventsAsLts`），没有在真实数据上看过。

### T-05：LTS 采集客户端

- 描述与目标：实现 `LtsLogSourceClient`，让 LTS 范围按 Design 3.5 到 3.9 采集。
- 输入：Design 3.5 到 3.9；T-01 对 L-3 到 L-7 的结论；T-03 的配置与签名；T-04 的接口。
- 输出：
  - `LtsLogSourceClient implements SystemAlertLogSource`：`readErrorPage` 的读取序列、分页、防死循环、页内校验、服务范围过滤、条数核对、服务活动回执；`runtime`。
  - `LtsLogContentParser`：JSON 与 TEXT 两种格式的解析、字段截断标记。
  - HTTP 调用与错误映射（400、401、403、429、5xx、超时、连接失败）。
  - 单测 `LtsLogSourceClientTest`、`LtsLogContentParserTest`：用注入的假 `HttpClient` 构造响应，覆盖请求正文、分页、完成判定、重复序列号、越界、条数一致与不一致、服务活动回执、JSON 与 TEXT 解析、长字段截断标记、各类错误映射、异常消息不含密钥。
- 前置依赖：T-03、T-04。
- 允许修改范围：`workhub-service` 的 `service/ops/lts` 及其测试。
- 明确不修改范围：检索服务、存储层、核实服务。

验收条件：

- [ ] 请求正文与 Design 3.5 的示例一致：时间范围、`labels`、`is_desc`、`search_type`、`line_num`、`limit`、`is_count`、`highlight` 都按设计出现，首次请求不带 `line_num`。
- [ ] 多序列场景：一次调用只推进一个序列的一页；游标里的已读条数正确累加；全部序列完成后 `complete=true`、`next=null`。
- [ ] 某一页全是已读序列号时，该序列被判定完成，不会无限翻页。
- [ ] 条数核对：一致时不写问题标记；LTS 总数大于已读时回执写 `COUNT_MISMATCH` 并带应读、实读条数。
- [ ] 事件时间取自序列号并截到毫秒；指纹等于 `sha256(日志流ID:序列号)`，同一日志两次解析结果相同。
- [ ] 边界：缺少 `line_num`、页内序列号重复、事件越出区间时抛异常，整页不返回；400 不重试并带 LTS 错误码；429 与 5xx 归为瞬时失败。

计划验证方式（尚未执行）：

- 两个新测试类，连同 T-04 的测试一起跑。真实接口上的行为由 T-10 验证，单测通过不等于真实可用。

状态及真实结果：代码与单测已完成（2026-12-25）。

- 与计划的一处不同：没有注入假的 `HttpClient`，而是在本机起一个假的 LTS（`com.sun.net.httpserver.HttpServer`，127.0.0.1 随机端口），按 labels、游标、条数过滤并给条数。这样连真实的 JDK `HttpClient`、请求头里的签名和请求正文都一起测到了。
- `LtsLogSourceClientTest` 16/16、`LtsLogContentParserTest` 7/7。覆盖：请求路径、正文、签名头、日期头；全部服务模式一页读完并核对条数；翻页带着序列号往回翻、换一个客户端实例能接着读、游标形状；指定服务模式每个服务一个读取序列、读完后逐服务查活动（不带级别，口径同 ES）；条数不一致、`labels` 过滤没生效、翻不动了三种证据缺项；来源绑定或读取序列变了要重开；越界、重复、缺序列号的行整页拒绝；检索按「日志流 × 服务 × 级别」拆开合并、按时间倒序、截断；精确计数的两种不给（全部服务模式、超过 64 格）；请求数超过 200 报错；过滤条件需要的字段没配时报错；401、400、500、非 JSON、缺条数的报错形态，以及报错里不回显 AK、SK。
- 实施中改掉的两处（都已写回 Design）：
  - 「全部服务」模式的服务活动，原来打算记成「查询不到」，那样每一轮窗口都会是 `PARTIAL`。改成直接从读到的行里攒（Design 3.8），不多发请求，窗口能正常 `COMPLETE`。
  - **测试抓到并已修掉一个真缺陷**：只有一个读取序列（一条日志流、全部服务模式，最常见的情况）且条数对得上时，核对这一步会抛空指针，被记成「核对没做成」，窗口永远是部分完成。
  - **2026-12-30 同步最新 main 后的复验又抓到一处，已修掉（提交 `a47602ab`）**：全部服务模式攒出来的服务活动用 `Map.copyOf` 存进游标，而它返回的 Map 遍历顺序每次 JVM 启动都不一样，回执里服务活动的先后会跟着变（证据核对按集合比较，结论不受影响）。2026-12-25 的几轮运行恰好顺序符合断言。改为保持读到的先后顺序，换新 JVM 连跑 4 轮均 16/16。
- 没做、没验证的：Design 1.4 的 L-1 到 L-9 全部没有在真实接口上验证——网络是否可达、日志是不是一行 JSON、`labels` 过滤是否生效、序列号里的时间含义是否如预期、翻页是否稳定、`count` 是否精确。其中「序列号当事件时间」如果不成立，采集会报「LTS返回日志超出采集区间」而失败（是显式失败，不会悄悄采错），届时要改解析器。429 没有单独处理，按普通请求失败走重试。

### T-06：`search_business_logs` 支持 LTS 范围

- 描述与目标：LTS 范围的原始视图和聚类视图可用，入参不变。
- 输入：Design 3.10、3.11；T-05 的客户端与解析器。
- 输出：
  - `BusinessLogSearchService` 按范围的来源选查询实现：抽出检索、计数、样本、服务活动四个动作的小接口，ES 客户端和 LTS 客户端各自实现。
  - LTS 侧的合并、截断、64 格预算、样本模式与 `note`。
  - `BusinessLogSearchResponse` 新增 `sourceType`；LTS 范围下 `indexPatterns` 返回日志流标识。
  - `TroubleshootingContextService.logScopes` 每项新增 `sourceType`、`logStreams`，文案去掉「ELK」。
  - 单测：`BusinessLogSearchServiceTest` 补 LTS 路由、合并顺序、截断、64 格以内与以外两种计数结果；`McpRuntimeServiceTest` 里与日志工具相关的断言按新文案调整。
- 前置依赖：T-04、T-05。
- 允许修改范围：`workhub-service` 的 `BusinessLogSearchService`、`service/ops/lts`、`service/mcp/TroubleshootingContextService`；`workhub-model` 的检索响应。
- 明确不修改范围：MCP 工具的入参定义和权限。

验收条件：

- [ ] 两个日志流各有日志时，原始视图按时间倒序合并；`limit=50` 而命中 80 条时返回 50 条且 `truncated=true`。
- [ ] 聚类视图在不超过 64 格时给出总数和各服务各级别条数；超过 64 格时 `countKind=SAMPLE`，`note` 说明原因，样本归并照常。
- [ ] 请求里带 `phrase`、`traceId`、`requestId` 时，请求正文按 Design 3.5 转换；调用方仍然不能传日志流或查询语句。
- [ ] 边界：请求数超过 200 时报错并提示缩小范围；某个请求失败时整次调用失败并写审计，不返回残缺结果。

计划验证方式（尚未执行）：

- `BusinessLogSearchServiceTest`、`McpRuntimeServiceTest`；真实实例上的调用放在 T-10。

状态及真实结果：代码与单测已完成（2026-12-25）。Q1 定为同批交付，本任务按原计划做完。

- `BusinessLogSearchServiceTest` 15/15（新增 3 条：LTS 范围走 LTS 的实现、按日志流读、响应带 `sourceType`，`indexPatterns` 字段返回的是读取目标；没有日志流或没装实现时在任何查询之前拒绝；聚类视图用 LTS 的条数与样本）；`TroubleshootingContextServiceTest` 12/12（每项多了 `sourceType`、`logStreams`，文案不再写 ELK）；`McpRuntimeServiceTest` 78/78（改 `TroubleshootingContextService` 之后跑过一轮）。
- 响应新增 `sourceType`；`indexPatterns` 字段名没变，LTS 范围下内容是「日志组ID/日志流ID」。
- 没做、没验证的：真实实例上的调用（T-10）。

### T-07：前端

- 描述与目标：范围弹窗和列表支持选来源、编辑日志流；系统配置页补 `lts.alert` 的约定说明。
- 输入：Design 3.4；T-02 定稿的接口。
- 输出：
  - `src/types/ops.ts`：`SystemAlertScope` 和保存请求增加 `sourceType`、`logStreams`。
  - `SystemAlertView.vue`：弹窗里增加「日志来源」下拉；选 LTS 时显示日志流编辑区（日志组 ID、日志流 ID，最多 20 组），索引模式编辑区隐藏但原值保留在表单里；选 ELK 时相反。列表增加「日志来源」列。校验提示按来源切换。
  - `SystemConfigView.vue`：配置约定说明补一段 `lts.alert`。
- 前置依赖：T-02 的接口定稿。
- 允许修改范围：上述三个文件。
- 明确不修改范围：其余页面。

验收条件：

- [ ] 新建范围默认是 ELK，界面与改动前一致。
- [ ] 切到 LTS 后，不填日志流时保存被拦住并提示；填了以后保存成功，列表显示 LTS。
- [ ] 把一个 ELK 范围改成 LTS 再改回，索引模式始终保留。
- [ ] 边界：日志流超过 20 组时拦住并提示；「指定服务」模式下序列数超过 200 时，后端报错的信息能在页面上看到。

计划验证方式（尚未执行）：

- `node --test tests/*.test.mjs`；`vite build --outDir <临时目录>`；在内置浏览器里对一个带「可删」字样的临时范围走新建、编辑、来回切换、删除。

状态及真实结果：代码已完成，单测、类型检查、构建通过（2026-12-25；提交 `ffe5c6b`，2026-12-30 同步最新 main 后为 `0857bf2`，合并后单测 457 条里 454 过、不过的 3 条与本分支无关，类型检查与构建通过；未合并到 main、未推送）。

- 改动：`src/types/ops.ts`（`SystemAlertLogSourceType`、`SystemAlertScopeStream`，范围与保存请求增加 `sourceType`、`logStreams`）；新增 `src/views/ops/systemAlertScopeForm.ts`（来源相关的纯逻辑，供单测）；`SystemAlertView.vue`（弹窗加「日志来源」单选，LTS 下显示日志流编辑区、隐藏索引模式，两套都留在表单里；列表加「日志来源」列，「日志索引模式」列改成「读取目标」）；`SystemConfigView.vue` 补 `lts.alert` 的配置约定说明。
- 结果：`node --test tests/*.test.mjs` 318/318（新增 `tests/system-alert-log-source.test.mjs` 6 条）；`vue-tsc --noEmit -p tsconfig.app.json`、`tsc --noEmit -p tsconfig.node.json` 通过；`vite build` 通过（输出到临时目录，没动仓库里的 `dist`）。
- 没做、没验证的：**页面没有走查**。弹窗、列表、来回切换的实际效果要等新后端跑起来后在浏览器里看（T-10）。「指定服务模式下序列数超过 200 时后端的报错能在页面上看到」也没有在页面上验证，只验证了后端会报这条错。

### T-08：文案与仓库文档

- 描述与目标：面向用户和 AI 的说明不再把日志来源固定说成 ELK。
- 输入：Design 3.11、第 5 节。
- 输出：
  - `McpRuntimeService` 里 `search_business_logs` 和 `get_troubleshooting_context` 的说明；`McpCapabilityCatalog` 的工具名称；`McpCapabilityGroup.BUSINESS_LOGS_READ` 的显示名和描述。
  - `report-v2.schema.json`、`report-v3.schema.json` 里的「受控 ELK 检索」。
  - `docs/研发规范/mcp-server.md`、`docs/研发规范/业务运维分析方法.md` 第 4 节。
  - `ToolAnnotations` 等处注释里的来源列举。
- 前置依赖：无。
- 允许修改范围：上述文件。
- 明确不修改范围：历史归档目录（`docs/研发规范/SDD/归档/`）不动。

验收条件：

- [ ] 两仓主代码和文档里检索「ELK」，剩余的都是有意保留的：编码常量、类名、历史归档、注释里对 ELK 来源本身的说明。
- [ ] 文档里对 LTS 的两处退化（短语搜索、精确计数）有明确说明。

计划验证方式（尚未执行）：

- 检索并列出保留项清单，写进本任务的「状态及真实结果」。

状态及真实结果：已完成（2026-12-25）。

- 改了：`McpRuntimeService` 里 `search_business_logs`、`get_troubleshooting_context` 的说明和 MCP 系统提示词里的那一句；`McpCapabilityCatalog` 的工具名称；`McpCapabilityGroup.BUSINESS_LOGS_READ` 的显示名和描述（显示名「业务日志(ELK)」改成「业务日志」，只用于展示，库里和前端都没有按这个字符串匹配的地方）；`report-v2.schema.json`、`report-v3.schema.json` 里的「受控 ELK 检索」；`ToolAnnotations` 的注释；`docs/研发规范/mcp-server.md`（工具说明和聚类视图那段补了 LTS 的做法）、`docs/研发规范/业务运维分析方法.md`（第 4 节两处）。
- 两处退化在 `search_business_logs` 的工具说明和两份文档里都写了：LTS 下全部服务模式或超过 64 格时没有精确总数；按 `traceId`、`requestId`、`errorType` 过滤依赖 LTS 配置里的字段名。短语的退化（`keywords` 按分词匹配，不要求挨着）写在 Design 3.5，工具说明里没提。
- 改完检索「ELK」，剩下的都是有意的：来源编码 `ELK`、`ELK_SLOW_SQL`；类名 `Elk*`、`Elasticsearch*`、配置组 `elk.alert`；采集任务的日志语句「ELK采集调度失败」等；系统配置页关于 ELK 自身那一段配置约定；只对 ELK 来源成立的校验文案（「未配置ELK索引范围」）；注释里对 ELK 来源本身的说明；历史归档目录没动。

### T-09：整体回归

- 描述与目标：后端编译和单测、前端构建和用例全部跑一遍，与基线对比。
- 输入：T-02 到 T-08 的改动。
- 输出：测试结果记录（通过数、失败数、与基线的差异），写进本任务的「状态及真实结果」。
- 前置依赖：T-02 到 T-08。
- 允许修改范围：只读验证，不改代码；发现问题时回到对应任务修。
- 明确不修改范围：开发库、运行中的实例。

验收条件：

- [x] 后端全工程编译通过；本需求涉及的测试类全部通过。
- [x] 全量单测的失败清单与 `main` 基线逐项一致（本机在 Windows 上有一组已知的基线失败），没有新增的失败类或方法。例外已在下方如实说明：`AgentGitLabClientTest.boundsResponseAndSubmissionTimeout` 只在全量跑时失败、单独复跑通过，归为计时抖动。
- [x] 前端构建通过，用例全部通过。
- [ ] Spring 容器能启动一次：工程里没有 `@SpringBootTest`，新增的 Bean 要靠真实启动来验证装配。（本批次没有做：按协调会话的要求不对共享开发库起实例。）

计划验证方式（尚未执行）：

- 在独立 worktree 或导出的干净副本里跑：`mvn -o -B test -Dmaven.test.failure.ignore=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest='!AgentChangeServiceTest,**/*Test,**/*Tests,**/Test*,**/*TestCase'`，跑之前设 `JAVA_HOME` 指向 JDK 25、`MAVEN_OPTS="-Xmx2048m"`、`-DargLine=-Xmx1024m`，并先确认可提交内存余量。失败清单与基线比对的做法见仓库既往记录。前端在 `workhub-web` 里跑用例和构建。

状态及真实结果：已完成（2026-12-25，独立 worktree；构建与测试按协调会话的要求走共享构建锁串行）。测试结果如实记录如下。

- 编译：全工程 9 个模块 `test-compile` 通过（本地提交 `a98ef8d` 之后又跑了一遍）。
- 全量单测（排除最慢的 `AgentChangeServiceTest`）：409 个测试类、3056 条，失败 32 条、错误 25 条（合计 57 条不过），跳过 84 条，耗时 27 分 36 秒。按模块：`workhub-mcp-server` 125 条里 19 条不过；`workhub-service` 2615 条里 37 条不过；`workhub-controller` 197 条全过；`workhub-bootstrap` 119 条里 1 条不过。
- 基线对比：把上面不过的 21 个类在 `5f4dd82` 的干净导出上复跑（223 条，56 条不过），逐个方法比对——20 个类的方法完全相同，属本机既有基线（原因见仓库既往记录：Windows 上没有符号链接权限、盘符路径、CLI 程序路径等）。唯一差别是 `AgentGitLabClientTest.boundsResponseAndSubmissionTimeout`：一个按 100 毫秒超时计数的计时测试，所在包本分支没有改动；它在基线复跑和在本分支单独复跑（12/12）都通过，只在全量跑、机器负载高时失败。归为负载下的计时抖动，不是本分支引入，但也不是「基线同样失败」这一类，如实区别记录。
- 本需求相关的测试类（`SystemAlert*`、`Elk*`、`Elasticsearch*`、`BusinessLogSearch*`、`TroubleshootingContext*`、`McpRuntimeServiceTest`、`Lts*`、`HuaweiRequestSignerTest`、`LogSourceRouterTest`、`SignalMerge*`）在全量跑里全部通过。改完 MCP 系统提示词之后复跑：`McpRuntimeServiceTest` 78/78、`TroubleshootingContextServiceTest` 12/12、`BusinessLogSearchServiceTest` 15/15。
- 前端：类型检查、构建、用例 318/318 通过（见 T-07）。
- 没做、没验证的：**Spring 容器没有真实启动过**——工程里没有 `@SpringBootTest`，新增 Bean（来源路由、LTS 客户端与配置读取、检索适配器）的装配只能靠真实启动验证，而按协调会话的要求本批次不对共享开发库起实例。`AgentChangeServiceTest` 按惯例没有跑。
- **2026-12-30 同步最新 main 后的复验**。main 在 2026-12-25 之后又前进（后端 100 个提交到 `d8645f86`，前端 73 个提交到 `36bc94a`），合并预演出现冲突：后端 4 个文件（两份研发规范文档、`McpRuntimeService`、`SystemAlertVerificationQueryService`）、前端 1 个文件（`SystemConfigView.vue`），都是两边改了同一段话；解决后逐个核对，相对 main 只剩本需求的改动。本地提交：后端合并提交 `4002b5d8`、修复提交 `a47602ab`，前端合并提交 `0857bf2`；仍未合并到 main、未推送。
  - 后端首轮（内容即合并提交 `4002b5d8`，在顺序修复之前）：全工程 9 个模块编译通过；选跑与本需求及合并涉及文件相关的 15 类测试模式，770 条，9 条不过。逐条分类：
    - 2 条 `LtsLogSourceClientTest` 是本需求自己代码的隐患（`Map.copyOf` 遍历顺序不确定），已修，见 T-05；修复后换新 JVM 连跑 4 轮均 16/16。
    - 6 条在纯 main `d8645f86` 的导出副本上同样失败、方法名一字不差：`McpBastionConnectionTesterTest` 4 条、`AgentMemoryMigrationTest.symlinkHardLinkAndDamagedActiveFileAreRejected`、`IntakeClarificationRollbackMigrationTest.persistentWritesOnlyChangeOneIntakeAndAppendItsAudit`。属本机既有基线。
    - 1 条 `SignalHardSignalTest.twoFlipsBetweenScansAreBothKept` 是间歇性的：首轮失败，之后在合并分支和纯 main 上各换新 JVM 连跑 4 轮均 11/11。该用例往状态翻转流水里写的是真实墙上时钟（`MonitorStatusService.recordResult`），归并用的是测试里的固定时钟，结果受运行时刻影响；用例里没有日志行，本分支在信号链路上只改了日志行的来源映射。归为主上既有的时间敏感用例，未能在纯 main 上复现失败。
  - 前端（与合并提交 `0857bf2` 内容相同）：类型检查与构建通过；单测 457 条，454 过，3 条不过。3 条分别在 `agent-a2a`、`agent-employee-type`、`personal-config` 三个测试文件里，都是 main 上别的需求的测试，断言用裸 `\n` 匹配源码，而这台机器的检出是 CRLF；在纯 main `36bc94a` 转成 CRLF 的导出副本上，同样这 3 条失败（40 条里 37 过）。本需求自己的 `system-alert-log-source.test.mjs` 全过。
  - 最终提交上的复验（后端 `a47602ab`）：本需求相关 34 个测试类 332 条全过（含 `BeanConstructorWiringTest`、`SecurityConfigTest`、`McpRuntimeServiceTest`、`SystemAlertControllerTest` 和迁移测试）。
  - 这次没做：同步后没有再跑全量回归，只跑了上面的选集；Spring 容器仍没有启动过（已确认 main 上有 `Jackson2CompatConfig` 提供 Jackson 2 的 `ObjectMapper` Bean，与本需求新 Bean 要的类型一致，但装配没有真实启动验证）。
- **2027-01-01 合并前再次同步 main 后的复验**（后端 `f7d68a62`、前端 `37c5de5`；无冲突）：
  - 后端（`3ae9f12a`）：全工程编译通过；同样的 15 类测试模式共 139 个测试类，只有 6 条已知基线失败（`McpBastionConnectionTesterTest` 4、`AgentMemoryMigrationTest.symlinkHardLinkAndDamagedActiveFileAreRejected`、`IntakeClarificationRollbackMigrationTest.persistentWritesOnlyChangeOneIntakeAndAppendItsAudit`），本需求相关全部通过，`SignalHardSignalTest` 这一轮也通过。
  - 前端（`4183298`）：单测 479 条，476 过，不过的仍是那 3 条 CRLF 断言。**`npm run build` 没通过，原因在 main 而不在本分支**：main 在 2026-12-31 23:12 合入的 REQ-ce377ad4 新增了 5 个前端依赖（`@vue-office/docx`、`@vue-office/excel`、`@vue-office/pptx`、`marked`、`dompurify`），这台机器的 `node_modules` 里没有装，类型检查在 `src/views/intake/attachmentPreviewRender.ts` 报 8 处错误；本需求的 5 个文件没有任何报错。装依赖要用户授权，所以这次前端只验证到「类型检查除 main 那个新文件外无报错」，`tsc` 与 `vite build` 两步没有跑到。

### T-10：真实联调与试点观察

- 描述与目标：在真实 LTS 和真实实例上验证，并把一个试点范围切到 LTS 观察 3 天。
- 输入：T-01 的结论；T-09 通过的版本；用户在系统配置页录入的 `lts.alert`；用户指定的试点范围。
- 输出：验证证据目录下的联调记录和 3 天的观察记录。
- 前置依赖：T-01、T-09；用户对三项共享环境写入的确认（迁移、配置、切换试点范围）。
- 允许修改范围：开发库的迁移和配置（经用户确认）；试点范围的来源设置（经用户确认）；本需求目录的验证证据。
- 明确不修改范围：其余范围的来源；生产业务库。

执行步骤：

1. 从独立 worktree 起一个临时实例，连开发库，让迁移执行；核对迁移后的三条数据结论。
2. 用户在系统配置页录入 `lts.alert`（先 `enabled=false`，其余项配好后再改成 `true`）。
3. 用试点业务线调用 `search_business_logs`，原始视图和聚类视图各一次，核对 AC-06、AC-07。
4. 经用户确认后，把试点范围的来源改成 `LTS`，填入日志流，保存。
5. 观察 3 天，每天 3 个时点记录同步状态、窗口时间、是否落后。
6. 抽查 5 条 `source_type='LTS'` 的事件，与 LTS 控制台原文逐字段比对。
7. 做一次来回切换（LTS 改回 ELK，再改成 LTS），确认索引模式保留、下一分钟按新来源采集。这一步会多产生一个回看窗口的重复事件，安排在第 5 步的观察结束之后做，或者换一个非试样的临时范围做。

验收条件：

- [ ] AC-03、AC-04、AC-05、AC-06、AC-07、AC-08 在真实环境逐条有证据。
- [ ] AC-11：试点范围连续 3 个自然天同步状态没有 ERROR，条数核对没有未解释的不一致，采集没有落后超过 10 分钟。
- [ ] 升级后每个范围只重开了一次窗口（AC-09 的库内核对）。
- [ ] 边界：把 `lts.alert` 的 `enabled` 临时改成 `false`，LTS 范围的同步状态停住不再前进（采集静默跳过，与 ELK 未启用时一致），预警核实把这批证据标成 `COLLECTOR_DISABLED`，检索报「LTS日志来源未启用」，ELK 范围不受影响；改回后恢复。

计划验证方式（尚未执行）：

- 页面走查与接口核对；同步状态用只读查询看 `ops_system_alert_scope_sync_state`（北京时间）和 `ops_system_alert_collection_state`（UTC）。在应用日志里按密钥片段检索，结果应为 0 条。

状态及真实结果：待开始。凭据、网络、试点范围三者缺一不可。

### T-11：交付与回填

- 描述与目标：按用户指令合并、推送；回填平台文档。
- 输入：T-10 的结论。
- 输出：两仓的合并提交与推送；平台《现状》《迭代日志》的新增内容。
- 前置依赖：T-10。
- 允许修改范围：两仓的 `main`（经用户指令）；平台文档（先备份再改）。
- 明确不修改范围：其余业务线的文档。

验收条件：

- [ ] 合并、推送覆盖前后端两个仓库，且是在用户指令之后做的。
- [ ] 《现状》里系统预警采集和日志检索的描述包含来源可选、LTS 的两处退化；《迭代日志》新增一条，写明已验证和未验证的部分。

计划验证方式（尚未执行）：

- 推送后核对两仓 `main` 与远端一致；回填后读回两份文档确认。

状态及真实结果：合并推送已按用户指示执行（2027-01-01 用户说「那就合并推送到main」）；未发布；平台文档回填未做。

- 合并前先同步最新 main：后端 `f7d68a62`、前端 `37c5de5`（比 2026-12-30 各多 12、7 个提交），无冲突，同步后的提交是后端 `3ae9f12a`、前端 `4183298`；复验结果见 T-09 的 2027-01-01 一段。
- 合入方式：两个仓库各以 `--no-ff` 合并提交进入 `main` 并推送，提交号在仓库 `main` 的历史里（合并说明带 REQ-ac608c0d）。主目录的文件和运行中的 8080、9091 没有动，发布是另一步。
- 规格三件已按仓库的归档约定复制到 `docs/研发规范/SDD/归档/REQ-ac608c0d-…/`，并在 `docs/研发规范/mcp-server.md` 的「相关需求」里登记。
- 未做：平台《现状》《迭代日志》回填（要用户另行授权）；发布与迁移执行（T-10 的前提）。

## 4. 覆盖与评审
- Proposal 成功标准是否均映射至任务：

  | 验收 | 任务 |
  | --- | --- |
  | AC-01 | T-04、T-09 |
  | AC-02 | T-02、T-07 |
  | AC-03 | T-05、T-10 |
  | AC-04 | T-05、T-10 |
  | AC-05 | T-02、T-07、T-10 |
  | AC-06、AC-07 | T-06、T-10 |
  | AC-08 | T-03、T-05、T-10 |
  | AC-09 | T-04、T-10 |
  | AC-10 | T-08、T-07 |
  | AC-11 | T-01、T-10 |

- Design 接口、数据、非功能约束是否均有承接：3.1（T-04）、3.2 与 3.4（T-02、T-07）、3.3 与 3.12（T-03）、3.5 至 3.9（T-05）、3.10 与 3.11（T-06、T-08）、第 4 节的非功能约束分散在 T-03、T-05、T-10 的验收条件里、第 5 节（T-10、T-11）。
- 未覆盖项及原因：
  - 自动影子比对工具：Proposal 明确不做。切换的把握来自 T-01 的实测和 T-10 的试点观察。
  - 「全部服务」模式下的服务活动发现：受「不依赖 SQL 分析」约束，按 Design 3.8 降级。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-11。
- 关联 Proposal、Design 与契约的版本链接：[proposal.md](proposal.md) v1.0、[design.md](design.md) v1.0、[adr.md](adr.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：
  - 2026-12-24 22:30 前后：向用户汇报规格要点与 Design 6 的 Q1 到 Q6。用户随后追问了三处概念（`search_business_logs` 聚类视图、为什么 ELK 能精确计数、日志流是什么），均已答复。
  - 2026-12-25：用户在会话中说「先接上吧」。按以下口径记为 v1.0 已确认、开始实施：Q1（检索同批）、Q2（保留编码只改显示名）、Q6（回看 10 分钟、每页 500 条）按建议值定；Q3（试点范围）、Q4（LTS 侧现状）、Q5（凭据与网络）用户没有回答，留到真实联调（T-10）之前定。「先接上」理解为先把代码接上，所以 T-02 到 T-09 先做；T-01 要等凭据，T-10、T-11 不在这一次的范围里。
  - 实施位置：前后端各自的独立 worktree，分支同名 `feature/REQ-ac608c0d-lts-log-source`，起点分别是 `workhub-server` `main` 的 `5f4dd82` 和 `workhub-web` `main` 的 `8c12a62`。2026-12-25 本地提交：`workhub-server` `a98ef8d`（53 个文件，+3711/−157）、`workhub-web` `ffe5c6b`（5 个文件）。未合并、未推送。提交时两仓的 `origin/main` 已各自领先 2 个提交（REQ-3fc5ff68），其中后端那两个提交也改了 `docs/研发规范/mcp-server.md`，合并时要留意。
  - 2026-12-25 02:30 前后，用户指定了协调会话统一负责合并、推送和发布；本批次范围是 T-02 起的代码、单测和前端，T-01、T-10 依赖尚未提供的 AK/SK、网络路径和试点范围，如实记为未验证。迁移版本号按协调会话的分配用 `V20261225_00xxxx` 段。
  - 确认人：用户（shihao）。
