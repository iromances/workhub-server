# Design：数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303） |
| 涉及仓库与功能域 | 沿用 Proposal：`workhub-server` 的 `workhub-service`（模型解析 `AiCliType`、预检投影 `AgentCliIsolation`、配置表单可用性 `AgentConfigurationModelService`）及单测 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.1 |
| 状态 | v1.1；2026-12-26 需求发起人回复「合入」，按 v1.1 合入 `main`（事实见 Tasks T-04）。未填写“已批准” |
| 当前事实核对环境、分支、时间 | 本机 Mac 开发后端（IDEA 启动，pid 83430，代码为 123c2af5 之前的本地 `main`）；`workhub-server` `main`=`origin/main`=123c2af5；2026-12-26 12:40–12:52 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 对话轮次：`AgentChatExecutionService.cliTurn` → `launchCliTurn`（`:311-331`）→ `AgentCliIsolation.prepare`（`:22-90`）。PROVIDER 步骤里 `ZCodeCliClient.prepareChat`（`:56-73`）和 `AgentCliIsolation.prepareZCode`（`:101-148`）都调用 `AiCliType.selection(model, reasoning, personalConfig)`。任务执行（`ZCodeCliClient.prepare`、`prepareStructuredWithoutCliSchema`）和 AI 密钥验证（`AiKeyVerifier.java:140`）走同一个方法。
  - `AiCliType.selection`（`:55-58`）：模型里带 `/` 就直接拆成 `providerId`、`modelId`，不核对本机配置；不带 `/` 才用 `qualifiedModel`（`:61-73`）在本机个人配置里按模型名找「恰好一个供应商」。
  - `prepareZCode` 再按 `providerId` 在本机 `providerRules` 里数规则，`matches != 1` 抛 `isolation()`（`:147`）。`prepare` 的 catch（`:80-86`）把任何异常换成固定的 `ISOLATION_UNAVAILABLE`，日志记下检查项和异常消息——但 `isolation()` 自身的消息就是固定文案，所以看不出是哪项检查。
- 当前接口、数据及配置：`pm_agent_definition.configuration_json.model` 两种历史写法并存——只写模型名（旧版）和写全标识（现行表单保存结果）。开发库里 `先行通-GLM CLI通道`（id 3）不指定个人配置路径，各机器用各自 `~/.zcode/v2/provider_config.json`。
- 事实来源：Proposal §1 的运行记录、库查询、日志时间线与真实配置复现结果。
- 目标系统当前实现证据及本次重新核对结果：
  - `AgentConfigurationModelService.Candidate.matches`（`:197-200`）只接受完整标识相等，或存储值不带 `/` 时按模型名比较；`catalog()`（`:119-128`）用匹配数是否恰为 1 决定 `currentAvailable`。所以另一台机器保存的员工在本机打开表单会显示「原模型设置暂不可用，未重新选择时将保留原配置。」（`workhub-web/src/views/agent/AgentConfigForm.vue:151`）。
  - 既有约定（v1.0 草案起草时没有看到，全量回归暴露）：写全供应商标识的模型原样使用、不重新限定——`ZCodeCliClientTest.explicitProviderModelIsNotRequalified` 断言 `custom/glm-4.6` 在本机有 `legacy`、`current` 两个同名模型供应商时仍是 `custom`；同文件另外 5 个用例的个人配置没有任何供应商规则，也要求写全的模型能通过 `prepare`。来源是 cf87631f（2026-12-10，「模型可只写模型名……恰好一个供应商提供该模型才通过」）：跨平台靠只写模型名，写全即显式指定。
  - 这条约定与后来表单「保存时存完整标识」（避免同名模型歧义）叠加，在共用运行库的多机环境下就成了：在哪台机器保存，只能在那台机器运行。
- 尚未核实的假设：Windows 服务器上 ZCode 个人配置的供应商标识是 `new-provider`，依据是接入配置 4 的默认模型和那三个员工能在 Windows 上正常运行；没有直接读 Windows 上的配置文件。这不影响本需求：修复后两种标识都能在两台机器上运行。

## 2. 系统架构

- 总体方案和设计目标：供应商标识是各机器 ZCode 自己登记的，员工配置和运行库却跨机器共用。保留「写全即显式指定」的既有约定，只在结果确定、且现状必然失败的一种情形下改用本机供应商：运行机器没有登记这个供应商，而运行机器恰好一个供应商提供该模型。配置表单的可用性判断用同一口径。
- 主要流程：`AiCliType.selection(model, reasoning, personalConfig)`：

  ```
  requireSelection(model, reasoning)
  不带 '/' → selection(qualifiedModel(模型名, 本机配置), reasoning)                         # 不变
  带 '/'   → local = localEquivalent(model, 本机配置)
             local == null → selection(model, reasoning)                                   # 原样使用，不变
             否则         → selection(local, reasoning)                                    # 新增的唯一变化
  localEquivalent：本机 providerRules 登记了该供应商标识 → null
                   否则本机恰好一个供应商提供该模型 → 「本机供应商标识/本机登记的模型名写法」
                   否则（没有、不止一个）→ null
  ```

- 对话预检：`prepareZCode` 在供应商标识没有可用规则（`matches != 1`，循环里只会是 0）时，抛带原因的 `IllegalArgumentException`（`AiCliType.unregisteredReason`），由 `prepare` 统一换成固定的 `ISOLATION_UNAVAILABLE`，原因进日志。
- 前端页面、交互与后端规则边界：前端不改。表单显示的仍是显示名；保存时仍存本机目录里的完整标识。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `AiCliType` | 判断供应商标识是否在本机登记；本机唯一供应商时给出等价的本机标识；没有可用规则时的原因文案 | 上游地址、密钥、中继 | 模型字符串、推理档位、本机个人配置 → `providerId`、`modelId`、`options` | 本机 `provider_config.json` |
| `AgentCliIsolation.prepareZCode` | 按解析出的供应商标识投影单一供应商并绑定中继；无可用规则时给出原因 | 模型名解析 | 同上 | `AiCliType` |
| `AgentConfigurationModelService` | 表单可用性：本机目录没有相同完整标识时，ZCode 员工的存储标识按模型名与本机候选比较 | 运行时解析 | 存储的模型标识、本机目录 → `currentAvailable` | 模型目录 |

## 3. 契约与数据模型

- API/事件提供方与消费者：无接口、事件、数据库变更。
- 新增、修改或废弃的契约：只有内部行为。
  1. `AiCliType.selection` 三参方法：带 `/` 且本机未登记该供应商时，由「一律原样返回」改为「本机恰好一个供应商提供该模型则改用它，否则仍原样返回」。本机已登记、或不带 `/` 时不变。
  2. `AgentConfigurationModelService`：`catalog()` 先看本机目录里有没有与存储标识完全相同的候选（`registeredHere`）。有就只认完全相同的；没有才对 ZCode 候选按模型名比较——取 `/` 之后的部分，不分大小写，存储值带不带前缀都一样。`currentAvailable` 仍要求匹配数恰为 1 且档位可用。
  3. `AgentCliIsolation.prepareZCode`：供应商标识没有可用规则时，抛 `IllegalArgumentException` 而不是 `isolation()`。对客户端没有可见变化（`prepare` 统一换成固定文案、轮次仍按 `ISOLATION_UNAVAILABLE` 收尾）。
- 日志文案（「CLI 隔离预检未通过 … 原因=」里出现，只有供应商标识与模型名，不含密钥和路径）：
  - 本机没有供应商提供该模型：「模型 {配置原值} 指向的供应商 {供应商标识} 不在本机 ZCode 配置的供应商规则里，本机没有供应商提供 {模型名}」。
  - 本机不止一个供应商提供：「……不在本机 ZCode 配置的供应商规则里，本机提供 {模型名} 的供应商有（{供应商标识…}），无法确定用哪个」。
- 只写模型名的失败提示不变（`qualifiedModel` 的两条原文）。
- 幂等、并发、重试：纯函数，无状态。
- 数据归属与历史兼容：两种历史写法都继续可用；已存的 `new-provider/…`、`ec0bca54-…/…` 不需要迁移。
- 数据库变更：无。

## 4. 非功能约束

- 安全与权限：隔离边界不变。投影配置只含解析到的本机那一条规则，中继仍固定上游地址（须 https 或 127.0.0.1）、路由、密钥和模型（`AgentCliRelay.Upstream`）；账号类供应商仍因 `access.type` 不是 `api-key` 被拒绝。改用到的供应商必须是本机个人配置登记的，密钥仍只用本轮解析出的公共或个人密钥。既有优先级保持：本机登记了配置里的供应商标识时只认它，不会被同名模型的其它供应商替换。
- 性能：解析只遍历本机配置里的规则，无新增 IO。
- 失败处理：解析不到可用的本机供应商时不启动 CLI、不建中继转发，按既有预检失败收尾。
- 日志：沿用 123c2af5 的预检日志；本需求让无可用规则这一类原因在日志里可读。

## 5. 交付与回滚

- 发布顺序：只有后端。本机开发后端重启生效；Windows 服务器更新 `main` 后重启生效。两端都更新后，任一端保存的 ZCode 员工都能在两端运行；只更新一端时，另一端仍是现状。
- 灰度或开关：无。
- 数据备份与前后校验：无数据变更。
- 回滚：回退本次提交即可，没有不可逆部分。
- 生效后需要更新的文档：`WorkHub数字员工技术方案说明.md`「这名员工谁可以用，这一轮用谁的密钥」一节补一段模型解析；本目录 Tasks 回填证据。

## 6. 一致性与待确认

- Proposal 目标 1 由 `AiCliType.selection` 承接；目标 2 由 `AgentConfigurationModelService` 承接；目标 3 由 `AgentCliIsolation.prepareZCode` 承接。
- 明确非范围保持：不改预检对客户端的文案、不改「写全即显式指定」的约定、不改表单保存逻辑、不改账号类供应商规则、不改前端和数据库。
- 待确认问题：无阻塞项。改用「本机唯一的同名模型供应商」意味着运行机器上的供应商可以与保存机器上配置的不同（本例都是 AIServer），这是「只写模型名」的既有语义。
- 关联：[Proposal](proposal.md)、[Tasks](tasks.md)。
