# Proposal：数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303）

> SDD 流程的 Proposal 模板，作为 Design 的需求边界；可与 Design、Tasks 连续起草，随完整规格在实施前统一确认。AI 不得自行填写“已批准”。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303） |
| 涉及仓库与功能域 | `workhub-server`：`workhub-service`（`service/ai/AiCliType`、`service/agent/AgentCliIsolation`、`service/agent/AgentConfigurationModelService`）及对应单测。`workhub-web`、数据库结构与数据不改 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 版本 | v1.1（v1.0 草案让「本机没有该供应商」一律按模型名解析并在不唯一时抛错；全量回归发现这违反既有约定「写全的供应商标识原样使用，不重新限定」，v1.1 收窄为只在结果确定时改用本机供应商） |
| 状态 | v1.1 草案。2026-12-26 12:55 向需求发起人提出方案选择（按模型名在本机解析 / 只把失败原因说清楚），需求发起人未作答；按其「你自己去测下」的指示与最小影响原则（除「本机没有该供应商且恰好一个供应商提供该模型」这一当前必然失败的情形外，行为全部不变）先在 `fix/` 分支实施并验证；2026-12-26 需求发起人看过根因、修复内容和 Linux 的说明后回复「合入」，范围与方案按 v1.1 确认（原话「合入」）。未填写“已批准” |
| 目标系统 | WorkHub 后端（本机 Mac 开发后端、Windows 服务器后端共用同一个开发库） |
| 原始需求来源及版本 | 2026-12-26 需求发起人在会话中反馈：「ISOLATION_UNAVAILABLE 无法验证本轮 CLI 执行环境隔离，已阻止启动」；听完首轮排查结论后指示「你自己去测下」，v1 |
| 研发分支 | `workhub-server` 的 `fix/zcode-model-provider-f92878e9`，2026-12-26 12:50 在独立工作树 `/Users/aslight/IDEAWorkspace/workhub-cache/worktrees/f92878e9/workhub-server` 里自 `main`（123c2af5）创建 |
| 负责人 | ZCode（实施） |
| 评审人 | 需求发起人 |

## 1. Why：背景与问题

- 当前问题及证据（2026-12-26 12:40–12:50 核对；`workhub-server` `main`=`origin/main`=123c2af5；运行数据经开发库 `10.10.116.32/workhub` 只读查询，本机后端日志 `logs/workhub-server.log`）：
  1. 现象：12:34 在本机开发后端（pid 83430，12:33 启动）上给数字员工「质量工程师」发「hi」，运行 `f3a4d2cb-e9e7-40c4-a7d8-e8afea7e798d` 失败，`error_message` 是「ISOLATION_UNAVAILABLE 无法验证本轮 CLI 执行环境隔离，已阻止启动」；日志同秒记「CLI 隔离预检未通过，轮次=f3a4d2cb…，检查项=PROVIDER，原因类型=AgentMemoryException」。当天 08:00 的定时巡检「账单管理巡检助手」（`f24694e7…`）、「物流平台巡检助手」（`298a8b7c…`）在当时的后端进程（pid 77186）上同样失败，并触发了「巡检负责人」的复核。
  2. 对照：同一个 pid 77186 在 06:48–11:00 共启动 24 次 CLI 轮次、中继都有模型调用。这些员工的模型是 `glm-5.4`（只写模型名）或留空（用接入配置的默认模型 `glm-5.4`）。失败的三个员工模型都是 `new-provider/glm-5.4`（`pm_agent_definition.configuration_json`）。
  3. 根因：`new-provider` 是 Windows 服务器上 ZCode 个人配置里的供应商标识（同一张表里接入配置 4 的默认模型是 `new-provider/glm-5.3`、命令是 `D:/zcode/resources/glm/zcode.cjs`）。本机 Mac 的 ZCode 供应商标识是 `ec0bca54-e0c9-4ac1-aece-9d65c0da203b`。预检按供应商标识在运行机器的 `provider_config.json` 里找规则，匹配数不是 1 就拒绝（`AgentCliIsolation.java:104-147`）；对客户端的拒绝文案固定，看不出原因。
  4. 复现：用本机真实 ZCode 配置跑同一段预检（临时用例，不提交）：`new-provider/glm-5.4`（max、high 两档）都是 `ISOLATION_UNAVAILABLE`、供应商标识匹配数 0；`glm-5.4`、`GLM-5.4`、`ec0bca54-…/glm-5.4` 全部通过。
  5. 为什么会存成另一台机器的标识：配置表单按显示名选模型，保存时存本机模型目录里的完整标识（`AgentConfigurationModelService.resolve` → `candidate.key()`，标识是 `供应商标识/模型名`，`ZCodeModelCatalogParser.java:62`）。哪台机器的后端处理保存，就存哪台机器的标识。开发库被 Mac 开发后端与 Windows 服务器共用，所以在 Windows 上保存的 ZCode 员工到 Mac 上必失败，反过来也一样；两端的定时调度都开着，定时任务落到哪台由执行租约决定，08:00 的两次失败就是落到了 Mac。
- 受影响用户/角色：所有在非保存机器上运行的 ZCode 通道数字员工（对话、定时巡检、任务执行、AI 密钥验证都走同一处模型解析），以及被失败巡检触发复核的巡检负责人。
- 不解决的后果：ZCode 员工只能在保存它的那台机器上运行；页面只有一句隔离预检不通过，服务端日志也只记异常类名，使用者与运维都无法自行判断；定时巡检随机失败并连带产生复核、建单等下游动作。

## 2. What：目标与范围

### 本期目标

1. 员工配置写全了供应商标识、但运行机器的 ZCode 没有登记这个供应商，且运行机器恰好一个供应商提供该模型时，改用这个本机供应商。其余情况保持现状：运行机器登记了这个供应商，或本机没有、不止一个供应商提供该模型时，写全的标识仍原样使用。
2. 配置表单在另一台机器上打开这类员工时，本机恰好一个供应商提供该模型就按可用显示，不再提示「原模型设置暂不可用」。
3. 供应商标识在运行机器上没有可用规则时，服务端日志写明是哪个模型、哪个供应商以及本机的提供情况（客户端文案不变）。

### 本期交付范围

1. `AiCliType.selection(model, reasoning, personalConfig)` 的回退规则。
2. `AgentCliIsolation.prepareZCode` 在供应商标识没有可用规则时给出具体原因（只进日志）。
3. `AgentConfigurationModelService` 判断当前模型是否可用时，写全的标识在本机目录里不存在则按模型名匹配。
4. 单测：新增 `AiCliTypeTest`；`AgentCliIsolationTest`、`AgentConfigurationModelServiceTest` 各补用例。

### 明确不做

1. 不改隔离预检对客户端的固定文案，具体原因仍只记在服务端日志（123c2af5 起记录异常消息）。
2. 不改「写全的供应商标识原样使用，不重新限定」的既有约定（`ZCodeCliClientTest.explicitProviderModelIsNotRequalified`），本机没有或不唯一提供该模型时不抛新的错误。
3. 不改表单保存时存本机完整标识的做法，不统一两台机器的供应商标识，不改任何机器的 ZCode 配置。
4. 不改账号类供应商（登录态）的拒绝规则。
5. 不改 `workhub-web`，不改数据库结构和数据；这三个员工的模型配置不需要改。

### 约束与依赖

- 依赖的代码和文档：123c2af5（预检日志记录具体原因，已在 `main`）；REQ-d3447596 的密钥规则（本需求不碰）。
- 业务/合规约束：隔离边界不变——上游地址、路由、密钥、模型仍由中继固定为所选的本机供应商规则；不输出任何密钥。
- 既有系统/接口/数据约束：`pm_agent_definition.configuration_json.model` 的两种历史写法（只写模型名、写全标识）继续兼容。
- 外部依赖与前置条件：本机开发后端需重启后生效；Windows 服务器在下次更新 `main` 并重启后生效。

## 3. Done：成功标准

| 编号 | 可观察的验收条件 | 核对方式 | 来源/确认人 |
| --- | --- | --- | --- |
| AC-01 | 员工模型是 `new-provider/glm-5.4`，运行机器只登记了 `ec0bca54-…` 且它提供 `glm-5.4`：预检通过，投影配置、中继上游与本机写 `ec0bca54-…/glm-5.4` 时相同 | `AiCliTypeTest`、`AgentCliIsolationTest` 新用例；本机真实配置的复现用例由失败变为通过 | 待确认 |
| AC-02 | 运行机器登记了配置里的供应商标识：按原样使用，即使别的供应商也提供同名模型 | `AiCliTypeTest` | 待确认 |
| AC-03 | 运行机器没有该供应商，且本机没有或有两个以上供应商提供该模型：写全的标识原样使用，对话轮次仍被预检拒绝、对客户端仍是固定文案；服务端日志写明「模型 X 指向的供应商 Y 不在本机 ZCode 配置的供应商规则里」及本机提供情况 | `AiCliTypeTest`、`AgentCliIsolationTest` 新用例；本机真实配置的 `new-provider/glm-9` 复现 | 待确认 |
| AC-04 | 只写模型名的员工解析结果不变；写全的标识原样使用的既有约定保持 | `AiCliTypeTest`、`ZCodeCliClientTest`（含 `explicitProviderModelIsNotRequalified`） | 待确认 |
| AC-05 | 另一台机器保存的 ZCode 员工在本机打开配置表单：本机恰好一个供应商提供该模型时 `currentAvailable=true`；两个以上时仍为 `false`；本机有完全相同的完整标识时只认它 | `AgentConfigurationModelServiceTest` 新用例及既有用例 | 待确认 |
| AC-06 | 相关回归通过：`AiCliType*`、`AgentCliIsolation*`、`AgentConfigurationModelService*`、`ZCodeCliClient*`、对话执行用例；服务层全量用例无新增失败 | 测试输出 | 待确认 |
| AC-07 | 重启本机开发后端后给「质量工程师」发一条消息，CLI 轮次正常启动 | 本机后端日志出现 `Agent chat turn started`，运行不再报 `ISOLATION_UNAVAILABLE` | 待确认 |
