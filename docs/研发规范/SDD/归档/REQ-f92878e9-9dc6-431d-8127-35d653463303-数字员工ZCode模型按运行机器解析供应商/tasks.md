# Tasks：数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：数字员工ZCode模型按运行机器解析供应商（REQ-f92878e9-9dc6-431d-8127-35d653463303）
- 涉及仓库与功能域：`workhub-server`（`workhub-service` 的 `AiCliType`、`AgentCliIsolation`、`AgentConfigurationModelService` 及单测；`docs/业务线/BL000000-工作台/WorkHub数字员工技术方案说明.md`；`docs/研发规范/SDD/归档` 本目录与 `README.md`）
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.1
- Design/契约版本：v1.1（无接口与数据库变更）
- 研发分支：`fix/zcode-model-provider-f92878e9`，独立工作树 `/Users/aslight/IDEAWorkspace/workhub-cache/worktrees/f92878e9/workhub-server`，自 `main`（123c2af5）创建
- 任务计划状态：v1.0 草案于 2026-12-26 12:55 向需求发起人提出方案选择，未作答，按其「你自己去测下」的指示先实施；全量回归发现 v1.0 违反既有约定后改为 v1.1 并重新验证（T-01～T-03 已执行）；2026-12-26 需求发起人回复「合入」，T-04 执行
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | `AiCliType.selection` 回退规则；`AgentCliIsolation.prepareZCode` 无可用规则时的原因；新增 `AiCliTypeTest`；`AgentCliIsolationTest` 补用例 | 统一确认 | — | Design §2、§3，AC-01～AC-04 | 已实施，单测与全量回归通过，待复核 |
| T-02 | `AgentConfigurationModelService` 当前模型可用性按模型名匹配；补用例 | 统一确认 | 可与 T-01 并行 | Design §3，AC-05 | 已实施，单测与全量回归通过，待复核 |
| T-03 | 本机真实 ZCode 配置复现验证、服务层全量回归、技术方案说明补一段 | T-01、T-02 | — | AC-01、AC-03、AC-06 | 已执行，证据见各任务，待复核 |
| T-04 | 提交、合入 `main`、推送、归档登记 | T-03 | — | AC-07 的部署安排 | 已合入 `main` 并推送；未部署，AC-07 待重启后核对 |

执行顺序：T-01 与 T-02 可并行 → T-03 → T-04。没有数据库对象或外部环境的写入。

## 3. 任务明细

### T-01：运行时在结果确定时改用本机供应商

- 描述与目标：员工配置写全的供应商标识不在运行机器的 ZCode 个人配置里、而运行机器恰好一个供应商提供该模型时，改用这个本机供应商；其余情况保持「写全即显式指定」。
- 输入：Design §2、§3；`AiCliType.java:55-73`；`AgentCliIsolation.java:101-148`；既有约定 `ZCodeCliClientTest.explicitProviderModelIsNotRequalified`。
- 输出：
  1. `AiCliType.java`：新增包内方法 `registered`（本机 `providerRules` 是否登记了该供应商标识）、`localEquivalent`（本机未登记且恰好一个供应商提供该模型时返回本机「供应商标识/模型名」，否则 null）、公开方法 `unregisteredReason`（日志原因）；私有 `localProviders` 供 `qualifiedModel` 与前两者共用。`qualifiedModel(String, JsonNode)` 的签名与两条提示原文不变。
  2. `AgentCliIsolation.prepareZCode`：循环后的 `matches != 1` 改抛 `IllegalArgumentException(AiCliType.unregisteredReason(model, personal))`；循环内其余检查不变。
  3. 新增 `workhub-service/src/test/java/cn/aslight/workhub/service/ai/AiCliTypeTest.java`，4 个用例：本机唯一供应商时改用它（含模型名大小写与本机写法）；本机已登记，或本机没有、不止一个供应商时原样使用；`unregisteredReason` 的两种文案；只写模型名的规则不变。
  4. `AgentCliIsolationTest.modelQualifiedOnAnotherMachineUsesTheOnlyLocalProvider`：暂存配置只有 `local-a`（在 `personalModelIds` 登记 `mock`），员工模型 `remote-provider/Mock` 带本轮公共密钥 → 通过，投影里供应商标识是 `local-a`、密钥是中继密钥、不含上游密钥与地址；暂存配置有 `vendor-a`、`vendor-b` 都提供 `mock` 时 → `IllegalArgumentException`，原因写明供应商标识与两个本机供应商，不含密钥。
- 前置依赖：统一确认。
- 允许修改范围：`AiCliType.java`、`AgentCliIsolation.java` 及上述测试类。
- 明确不修改范围：`AgentCliRelay`、`ZCodeCliClient`、`AiKeyVerifier`、`AgentChatExecutionService`；`prepareZCode` 循环内的各项隔离检查。

验收条件：

- [ ] 条件 1：`new-provider/glm-5.4` + 本机只有 `ec0bca54-…/glm-5.4` 的个人配置 → `providerId=ec0bca54-…`、`modelId=glm-5.4`。
- [ ] 条件 2：本机已登记配置里的供应商标识，或本机没有、不止一个供应商提供该模型 → 返回值与改动前一致（原样使用）。
- [ ] 条件 3：本机没有可用的供应商规则 → `prepareZCode` 抛 `IllegalArgumentException`，文案见 Design §3，不含密钥与路径。

实施记录：

- 2026-12-26 13:04 按 v1.0 草案完成第一版：本机未登记该供应商时一律按模型名解析，不唯一时抛错；`qualifiedModel` 改成带配置原值的三参重载并新增第三条提示。定向用例通过。
- 2026-12-26 14:57 第一次服务层全量回归：`Tests run: 2780, Failures: 1, Errors: 6`。6 个错误全在 `ZCodeCliClientTest`：`explicitProviderModelIsNotRequalified`（本机有 `legacy`、`current` 两个同名模型供应商时，显式的 `custom/glm-4.6` 被 v1.0 判成歧义）和另外 5 个个人配置没有供应商规则、要求写全的模型原样通过的用例。这是 v1.0 违反了「写全即显式指定」的既有约定（cf87631f），不是用例过时。
- 2026-12-26 15:00 改为 v1.1：`selection` 只在 `localEquivalent` 非空时改用它，否则原样使用；`qualifiedModel` 恢复原签名与原文案；新增 `unregisteredReason`，`prepareZCode` 无可用规则时改抛带原因的 `IllegalArgumentException`。定向用例：`AiCliTypeTest` 4、`AgentCliIsolationTest` 5、`AgentConfigurationModelServiceTest` 7、`ZCodeCliClientTest` 22（6 个错误消除），`Tests run: 38, Failures: 0, Errors: 0`。

### T-02：配置表单按模型名判断可用性

- 描述与目标：另一台机器保存的 ZCode 员工在本机打开配置表单时，本机目录里没有相同完整标识就按模型名判断当前模型是否可用。
- 输入：Design §3；`AgentConfigurationModelService.java:119-128、197-200`。
- 输出：
  1. `catalog()`：先判断本机目录里是否有与存储标识完全相同的候选（`registeredHere`）；`Candidate.matches(current, registeredHere)`：完全相同即匹配，否则本机未登记时 ZCode 候选按 `/` 之后的模型名比较，不分大小写。
  2. `AgentConfigurationModelServiceTest.treatsAModelSavedOnAnotherMachineAsAvailableWhenOnlyOneLocalProviderOffersIt`：存储 `other-machine/glm`，本机目录只有 `private-a/glm` → `currentAvailable=true`、`currentModel=glm`、档位保留；本机目录有 `private-a/glm`、`private-b/glm` → `currentAvailable=false`。
- 前置依赖：统一确认。
- 允许修改范围：`AgentConfigurationModelService.java` 及其测试类。
- 明确不修改范围：`resolve` 的选择与排序规则、`AgentOptionsService`、`AgentWorkbenchService` 保存流程、`workhub-web`。

验收条件：

- [ ] 条件 1：本机恰好一个供应商提供该模型 → `currentAvailable=true`，保存其他字段不需要重选模型。
- [ ] 条件 2：本机两个供应商提供 → `currentAvailable=false`；只写模型名且两个供应商提供的既有用例结论不变；本机有完全相同的完整标识时只认它。

实施记录：2026-12-26 13:04 完成第一版，直接按模型名比较，既有用例 `keepsTheCurrentBindingAndSharesTheCatalogAndDefaultEffortWithChat` 失败——本机有完全相同的 `private-b/glm` 时，被同名的 `private-a/glm` 多算一次，可用性变成 false。改为完全相同的标识优先（`registeredHere`）后 `AgentConfigurationModelServiceTest` 7 个用例全部通过；新用例的第二个场景要 `refresh=true` 绕过目录缓存。14:57 与 15:02 两次全量回归里该类均无失败。

### T-03：真实环境验证与回归

- 描述与目标：证明修复对本次失败的配置生效，且没有带坏相邻行为。
- 输入：T-01、T-02。
- 输出：
  1. 本机真实 ZCode 配置的复现用例 `ZzLocalIsolationReproTest`（临时文件，未入库，验证后已从主检出和工作树删除）：按 `AgentCliIsolation.prepare` 的 PROVIDER 步骤，用接入配置 3 的等价实体（`cliCommand=zcode`、不指定配置路径）、`~/.zcode/v2/provider_config.json`、合成的公共密钥、指向 `127.0.0.1:8080` 的 MCP 地址，直接调用 `ZCodeAgentCliProtocol.prepareChat` 与 `AgentCliIsolation.prepareZCode`。
  2. 服务层全量回归（`mvn -o test -Dmaven.test.failure.ignore=true`，工作树根目录）。
  3. `WorkHub数字员工技术方案说明.md`「这名员工谁可以用，这一轮用谁的密钥」一节补「模型由运行机器解析」一段。
- 允许修改范围：上述文档。
- 明确不修改范围：任何运行数据、ZCode 配置。

验收条件：

- [ ] 条件 1：复现用例里 `new-provider/glm-5.4`（max、high）由 `ISOLATION_UNAVAILABLE` 变为通过。
- [ ] 条件 2：相关用例全部通过；服务层全量无新增失败。

实施记录：

| 时间 | 代码 | `new-provider/glm-5.4`（max、high） | `new-provider/glm-9` | `glm-5.4`、`GLM-5.4`、`ec0bca54-…/glm-5.4` |
| --- | --- | --- | --- | --- |
| 12:5x | 123c2af5 | `ISOLATION_UNAVAILABLE`，供应商标识匹配数 0 | 未测 | 通过 |
| 13:04 | v1.0 | 通过 | 未测 | 通过 |
| 15:00 | v1.1 | 通过；投影的供应商标识是 `ec0bca54-e0c9-4ac1-aece-9d65c0da203b`，投影文件与写 `glm-5.4`、`ec0bca54-…/glm-5.4` 时同为 641/642 字节，`apiKey` 是 72 位的中继临时凭据 | `IllegalArgumentException`：「模型 new-provider/glm-9 指向的供应商 new-provider 不在本机 ZCode 配置的供应商规则里，本机没有供应商提供 glm-9」 | 通过 |

全量回归两次（工作树，含主代码与测试的完整编译）：

| 时间 | 版本 | MCP 模块 | 服务层 | 控制层 | 启动模块 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 14:57 | v1.0 | 125，0 失败 | 2780，1 失败，6 错误 | 214，0 失败 | 124，0 失败 | 6 个错误是 `ZCodeCliClientTest`，见 T-01 |
| 15:02 | v1.1 | 125，0 失败 | 2780，1 失败，0 错误 | 214，0 失败 | 124，0 失败 | 唯一失败是基线已知的 `ImAgentClientTest.unreachableGatewayIsOneCategoryWhetherRefusedOrTimingOut`（本机系统代理返回 HTTP 502） |

服务层 2780 = 基线 2774 + 本次新增 6 个用例（`AiCliTypeTest` 4、`AgentCliIsolationTest` 1、`AgentConfigurationModelServiceTest` 1）。

### T-04：合入与推送

- 描述与目标：按需求发起人指示合入 `main` 并推送，在本目录 `README.md` 登记。
- 输出：合并提交、推送范围、归档登记。
- 验收条件：
  - [ ] 条件 1：`origin/main` 包含本次提交；本机开发后端重启后给「质量工程师」发消息，日志出现 `Agent chat turn started`（AC-07，由需求发起人重启后核对）。

实施记录：

- 2026-12-26 需求发起人回复「合入」。`git fetch origin` 后本地 `main`、`origin/main` 都是 123c2af5，与分支基线相同，`main` 在分支建立后没有前进；T-03 的全量回归跑的就是这份代码，没有另跑。
- 功能分支 `fix/zcode-model-provider-f92878e9`（基线 `main` 123c2af5）：`c8e65557`（主代码 3 个类与 3 个测试类）、`90ec77dd`（规格归档、`README.md` 登记行、技术方案说明一段）、`278875a3`（记录需求发起人确认）。
- 在主工作区用 `--no-ff` 合入 `main`，合并提交 `8f378696`，合并信息「merge: ZCode 员工写全的供应商标识不在本机、且本机唯一供应商提供该模型时改用它（REQ-f92878e9）」。推送 `123c2af5..8f378696`，推送后本地 `main` 与 `origin/main` 一致。功能分支没有推送到远端，与这个仓库以往的做法一致。
- 这段补记本身所在的提交随后的推送（`main`）不再另记。

没有做的：

- 部署：本机开发后端（IDEA 启动）需要重启才加载新代码；Windows 服务器待其更新 `main` 并重启。AC-07 留给重启后核对。
- 规格、证据与迭代日志入工作台文档库（数据库）：本会话没有写入入口。
- Linux 上运行 CLI 数字员工（定位规则与隔离沙箱）：需求发起人明确「先不考虑 linux」，没有立项。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01～AC-04 → T-01、T-03；AC-05 → T-02；AC-06 → T-03；AC-07 → T-04（部署后核对）。
- Design 接口/数据/非功能约束是否均有承接：解析规则与日志文案 → T-01；表单可用性 → T-02；隔离边界与既有优先级不变 → T-01 条件 2、T-02 条件 2 与两个测试类的既有用例。
- 未覆盖项及原因：无。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：技术方案说明已在 T-03 更新；工作台文档库（数据库）本会话无写入入口，未入库。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.1](proposal.md)、[Design v1.1](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：待确认。2026-12-26 12:55 向需求发起人提出方案选择（按模型名在本机解析 / 只把失败原因说清楚），未作答；实施是在 `fix/` 分支上按「你自己去测下」的指示先行验证，v1.0 → v1.1 的收窄来自全量回归暴露的既有约定。2026-12-26 需求发起人看过根因、修复内容和 Linux 的说明后回复「合入」：范围与方案按 v1.1 确认，同时明确 Linux 暂不考虑、不立项。
