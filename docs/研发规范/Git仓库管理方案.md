# WorkHub Git 仓库管理方案

员工通过 MCP 排查问题时，AI 先确认业务线、环境和目标仓库。只有调用列目录、搜索或读取文件工具，WorkHub 才为这次读取准备代码。**每次读取都向 GitLab 核对目标分支的完整提交 SHA。** 已有相同且完好的版本可以直接共享，缺少目标对象时才拉取。远端无法核验时停止读取。

本文对应 REQ-d15c76c3-2296-4afa-981c-c2cf6c7065f3，覆盖后端 `workhub-server` 与管理端 `workhub-web`。下文的“最新”指远端核验完成时分支所指的提交。判断某段逻辑是否已在环境中运行，另需部署证据。

## 1. 先选对操作

| 场景 | 入口 | 版本和影响范围 |
| --- | --- | --- |
| 员工通过 OAuth 或 PAT 排查业务代码 | `list_repository_files`、`search_repository_text`、`read_repository_text_file` | 逐次核验单个项目的目标分支，读取指定提交的只读快照。无需整组同步权限 |
| 查询业务线有哪些仓库 | `get_business_line_context` 传 `includeRepositories=true` | 查询当前可见的完整项目路径，包括子组。只查清单，不下载代码 |
| 内部需求评估 | `GitlabRepositoryService` 的分析快照 | 一次分析固定各仓库的提交组合，使用仓库根下的 `.workhub-analysis`。内部工具沿用授权目录 |
| 显式补齐或更新本地组仓库 | `sync_gitlab_group_repositories` | 单独授权的高风险写操作，可能克隆仓库或快进已有检出的当前分支。员工查代码无需调用 |
| 研发、提测或交付 | 独立任务工作区、原有提测及交付流程 | 使用各自授权和审批。员工只读工具不会提交、推送、合并或触发 Jenkins 构建 |

内部评估未指定分支时解析远端默认分支。指定分支在个别仓库不存在时，内部评估可以按已有规则回退到 `origin/master` 或远端默认分支，并记录回退仓库。**员工排查缺少目标分支时必须报错**，不能沿用评估回退逻辑。

## 2. 管理连接与授权

管理员从「系统管理 → 系统集成 → GitLab → 详情」维护全局连接。页面显示实例仓库根、项目组来源、业务线覆盖、交付授权来源和生效规则。测试分支优先级、逐次核验、读写隔离和失败停止由服务端执行，页面不提供按时间跳过核验的开关。

| 配置 | 来源和用途 |
| --- | --- |
| `gitlab.global.webApiUrl` | GitLab 实例基址，例如 `https://git.example.com`。不填写账号密码、查询参数、项目地址或 API 路径。服务端据此构造 API 和 Git HTTP(S) 地址 |
| `gitlab.global.sshHost` | 可选的 SSH 主机信息。员工读取流程使用已配置的 HTTP(S) 连接 |
| `gitlab.global.accessToken` | 服务端 GitLab 令牌，以 `SECRET` 类型加密保存。首次配置或更换基址时须填写，同一基址留空保留原令牌。接口只回传 `accessTokenConfigured` |
| `gitlab.global.productionBranch` | 全局生产默认分支，未配置时为 `master`。填写分支短名，例如 `release/stable`。不填 `HEAD` 或 `refs/heads/…` |
| `gitlabGroupName` | 项目管理中的业务线归属。用完整组路径匹配，不能用相似组名、项目简称或本地目录名推断 |
| `gitlab.{业务线}`、`agent.gitlab` | 分别保留原有业务线仓库覆盖和数字员工交付授权。员工 MCP 的快照读取使用全局连接和授权项目。配置了独立仓库的内部流程仅能在同一实例范围内继承全局令牌 |
| `intake.testDeploy` 下的 `bindings` | 测试发布绑定。部署目标、Jenkins 实例和任务由提测链路维护，GitLab 页面不重复录入 |

查看配置通过 `GET /api/system/integrations/{id}/config`，需要 `system:integration:view`。保存配置通过同路径 `PUT` 的 `gitlab` 对象。保存与 `POST /api/system/integrations/{id}/probe` 测试连接都需要 `system:integration:update`。通用系统配置禁止直接新增、改名或修改这四个受管全局键。保存使用事务，审计仅记录变更字段名。地址和令牌从同一次查询取得，生产读取还会核对选定分支与该连接对应的策略。

“测试连接”用已保存的配置调用 GitLab `GET /api/v4/user`，只能证明当时可以访问并通过身份验证。上线前还需用授权的测试项目验证项目可见性、目标分支和 Git 对象下载权限。

## 3. 从问题确定仓库与分支

先确认业务线、环境、涉及系统及是否指定需求。指定需求时，用 `get_requirement_test_context` 唯一定位需求，取其 `intakeId`。目标项目从 `projectPaths` 选择，格式为 `组/子组/项目`，例如 `demo/payments/api`。对每个相关仓库分别执行以下判断。

| 环境与依据 | `revision.branchSource` | 读取分支 | 依据不足时 |
| --- | --- | --- | --- |
| 生产，含 `PROD`、`PRODUCTION` 或目录标记为生产的环境 | `PRODUCTION_DEFAULT` | GitLab 配置的生产分支，默认 `master`。即使提供需求也按生产策略读取 | 确认配置和远端分支。不得改用需求分支 |
| 非生产，明确指定需求 | `REQUIREMENT` | 需求的 `developmentBranchName`。校验需求未删除、归属业务线及涉及系统与仓库的关联 | 补齐需求或项目关联。缺研发分支时停止，不回退到测试发布分支 |
| 非生产，未指定需求 | `TEST_DEPLOYMENT` | 已核验的最近测试发布计划中的 `branch`。合测时可能为 `test/workhub-*` | 多个目标传 `bindingId`。证据不足时补充需求或核实部署信息 |

**测试发布的核验顺序**

1. 按业务线、环境和项目完整路径查找已启用的绑定。传入 `bindingId` 时还必须匹配该绑定。部署目标无法唯一确定时，不能随意挑选一个成功记录。
2. 根据目标查询 `pm_intake_test_deployment`，检查仍在进行的发布和最近记录。最新记录必须成功、已结束且有构建号，绑定与计划一致，`actualSha` 等于计划内的 `expectedSha`。存在较新未核实记录、时间重叠或冲突时停止。
3. 向绑定的同一已启用 Jenkins 实例只读查询任务。任务全名、最近构建号、完成状态和成功结果都要匹配。业务代码使用 `plan_json` 中的 `branch`，`publicBranch` 仅用于公共依赖。容器任务（绑定声明 `platform: "K8S"`）一个 Job 管多个命名空间，只看环境参数等于本目标命名空间的最近一次构建，别的命名空间的构建不改变结论；最近 100 次里没有本命名空间的构建时不认定证据。
4. 指定需求时，发布证据仅用于补充版本对照。没有可核实的发布记录，仍可读取已确认的需求研发分支。平台外部署、手工替换文件等情形需要另查运行证据。

### 多系统提测和版本复核

一次确认可以登记多个系统。需求主环境用于初始化清单，各行按自己的绑定选择主机或命名空间。研发任务中的系统标签用于推荐目标。绑定未授权的系统不能通过手填 Job、路径或参数加入。合测只从同业务线、涉及该系统的其他需求读取研发分支，不为这些需求推进阶段。

绑定沿用 `intake.testDeploy` 下的 `bindings`。以下为单条中台绑定的**虚构示例**，不随迁移写入。接入前逐项核实 GitLab 项目组、测试 Job、环境选项、public 实际仓库和健康阶段。连接与凭据继续使用系统集成。

```json
{
  "id": "pay-sit",
  "businessLineCode": "MID",
  "systemName": "pay",
  "projectPath": "payments/pay",
  "instanceId": "ci-demo",
  "baseUrl": "https://ci.example.invalid/",
  "jobName": "test-pay",
  "environmentCode": "SIT",
  "deployTarget": "sit-pay",
  "enabled": true,
  "platform": "K8S",
  "jobParameters": {
    "branch": "BRANCH",
    "environment": "NAMESPACE",
    "publicBranches": { "PAY_PUBLIC": "master" }
  },
  "policy": {
    "sharedWith": ["APP"],
    "allowAdditional": false,
    "publicRepositories": { "PAY_PUBLIC": "payments/pay-public" },
    "publicGroup": "pay-shared",
    "cooldownSeconds": 10,
    "healthStage": "应用健康检查"
  }
}
```

| 字段 | 使用条件 |
| --- | --- |
| `sharedWith` | 仅列出允许借用此目标的来源业务线编码。示例允许 APP 的需求发布 MID 下的 pay，仓库仍按 MID 的项目组核对。 |
| `allowAdditional` | 为 true 才允许本业务线在研发标签之外追加该系统。默认 false。 |
| `jobParameters.publicBranches` | 以 Jenkins 参数名声明各自的默认分支。显式空对象表示无 public。未声明时沿用旧参数 `thctay_public_branch` 和 `publicBranch`。 |
| `publicRepositories` | 参数名对应完整的 GitLab 项目路径。映射后核对分支和实际提交，需 Jenkins Git 插件提供相应仓库回执。未映射项只传分支名，无法锁定全部 public 时禁用原版重试。 |
| `publicGroup`、`cooldownSeconds` | 使用相同依赖的所有绑定应配置同一组名，包括不同实例、不同参数名或不同主机。未声明组名时，有 public 的任务按 Jenkins 实例串行，没有 public 的任务独立推进。前序任务结束后等待配置秒数，默认 10 秒，按巡检周期取下一次执行机会。结果待核实会继续占用。 |
| `healthStage` | 使用真正执行应用健康检查的阶段名。仅采信同一成功构建中唯一同名且成功的阶段。未配置、跳过或没有可用回执时，需有阶段操作权限的人员核实并填写依据。 |

**发布和补发**

1. 默认直接构建需求研发分支。显式合入时只允许已有的非保护、非默认 `test/` 分支。未指定合并目标且有合测需求时，从 `master` 创建专用 `test/workhub-*` 分支。保留各来源分支，禁止将保留分支作为手填目标。
2. 工作台首次确认后，只有 TEST、SIT 的匹配构建可以自动通过单个无参数“是否发布？”节点。SQL、强制覆盖、有参数或身份不符的确认继续人工处理。平台外手动启动的任务不参与自动确认和资源排队。
3. 在需求详情的“研发任务 → 测试发布”选择单个系统。原版重试从锁定的业务和已映射 public 提交创建快照，补发最新修复重新读取原来源并按原方式合并。先检查上次脚本和 SQL 执行结果，避免重复副作用。两种补发都不写提测工时、禅道单或其他系统版本。
4. 需要重提时保留历史禅道单。建单结果不明时按禅道实际结果登记单号或确认未创建，填写核实依据。完整重提开启新轮次。“测试中”是需求阶段，当前轮次每个系统的最新记录均核实版本与健康状态后才标记“可测试”。
5. 上线前先升级数据库、核实在途任务及绑定。旧调度器不识别共享组，升级和回退时不可让它接管待执行批次。历史任务不补开自动确认。回退保留新表及回执，外部已执行的合并、建单和发布需要单独核实。

## 4. 员工 MCP 调用示例

以下 JSON 为 `tools/call` 的 `params`，业务线、项目、文件、时间和提交均为示例。工具发现和协议细节见 [MCP 能力总览](mcp-server.md#员工按远端分支读取代码)。

**第一步，查项目清单。** 普通上下文查询可省略 `includeRepositories`。

```json
{
  "name": "get_business_line_context",
  "arguments": {"businessLine": "BL000001", "includeRepositories": true}
}
```

**第二步，按需求搜索代码。** 员工读取业务代码必传 `businessLineCode`、`environmentCode`、`projectPath` 和仓库内相对 `path`。列目录或搜索时，`.` 表示仓库根。生产排查将环境设为实际生产编码并省略 `intakeId`。测试未指定需求时省略 `intakeId`，按需提供 `bindingId`。

```json
{
  "name": "search_repository_text",
  "arguments": {
    "businessLineCode": "BL000001",
    "environmentCode": "TEST",
    "projectPath": "demo/payments/api",
    "intakeId": 123,
    "path": "src",
    "keyword": "OrderService",
    "maxMatches": 20
  }
}
```

成功结果在原有目录、匹配行或文本之外返回 `revision`。示例中测试发布停留在 A，需求分支已经到 B。

```json
{
  "revision": {
    "projectPath": "demo/payments/api",
    "branch": "feature/order-check",
    "branchSource": "REQUIREMENT",
    "commitSha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "checkedAt": "2026-12-18T05:00:00Z",
    "syncedAt": "2026-12-18T05:00:02Z",
    "syncAction": "FETCHED",
    "deploymentSha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "matchesDeployment": false
  }
}
```

**第三步，按同一版本取证。** 将上次的 `revision.commitSha` 原样传入 `expectedSha`。服务器仍会核对远端。该参数不能用于点读历史提交。

```json
{
  "name": "read_repository_text_file",
  "arguments": {
    "businessLineCode": "BL000001",
    "environmentCode": "TEST",
    "projectPath": "demo/payments/api",
    "intakeId": 123,
    "path": "src/OrderService.java",
    "expectedSha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
  }
}
```

遇到 `REVISION_CHANGED` 时，丢弃本仓库本轮已取的旧证据，按新提交重新搜索和读取。不同仓库分别维护自己的 `expectedSha`。汇报时写清业务线、环境、项目、分支及来源、读取提交、核验时间和关键文件位置。上述例子只能说明 B 包含相应逻辑，不能推断 A 已经运行这段逻辑。

| 工具 | 参数与限制 |
| --- | --- |
| `list_repository_files` | `maxDepth` 默认 6、上限 12。`maxEntries` 默认 200、上限 2,000 |
| `search_repository_text` | `keyword` 为必填固定字符串。`maxMatches` 默认 30、上限 100。最多下探 12 层，跳过超过 2 MiB 的文件。匹配结果含路径和行号 |
| `read_repository_text_file` | `maxBytes` 默认 256 KiB、上限 1 MiB。超限拒绝整文件读取。只接受不含空字节的有效 UTF-8 文本 |

目录和搜索出现 `truncated=true` 时，应缩小路径或关键词范围。没有匹配结果时说明实际搜索范围和文件限制。

## 5. 每次如何判断最新版本

1. 服务端复核授权和项目归属，向 GitLab 核验项目 ID、完整命名空间、仓库地址、网页地址及归档状态。客户端不能选择远端地址、提交凭据或指定任意分支。
2. 取得该实例与项目的写锁后，查询选定远端分支的 `commit.id`，记为 `commitSha`。按完整 40 或 64 位小写十六进制 SHA 判断相等性。分支回退、强制推送都按当前远端值处理。本地 HEAD、标签、版本号和更新时间均不参与判断。
3. 根据下表准备本次内容。需要下载时仅按 `refs/heads/<分支>` 浅拉取一层，不取标签，不递归子模块。核对 `FETCH_HEAD` 的实际提交。拉取与核验之间发生推送时重新检查，最多重试一次，持续变化则失败。
4. 新版本使用独立索引和临时工作树，校验文件差异和额外文件后原子发布。复用已发布版本前也进行完整性核验。损坏、缺失或同步失败时禁止返回旧内容。
5. 持有版本读取租约后释放项目写锁，核对调用方的 `expectedSha` 并执行文件操作。结束后释放租约。多文件之间依靠每次传入的 `expectedSha` 检测版本变化。

| `syncAction` | 触发条件 |
| --- | --- |
| `CLONED` | 首次初始化受管裸仓库，并取回目标分支的对象 |
| `FETCHED` | 已有裸仓库，缺少目标提交对象，需从远端补取 |
| `BUILT` | 本地已有目标对象，需生成该提交的可读快照 |
| `REUSED` | 目标快照通过校验，复用其内容，无需再次下载 |

`checkedAt` 是本次远端分支核验时间，`syncedAt` 是该快照在本地就绪的时间。两者均为带时区的 ISO 8601 时间。复用时 `syncedAt` 可以早于 `checkedAt`。资源目录的缓存不影响逐次提交核验。

`deploymentSha` 记录能核实的测试发布提交。`matchesDeployment` 只比较发布和读取提交是否相等，不能证明分支名或运行环境状态。没有可靠证据时这两个字段均为 `null`，包括当前按生产默认分支读取的场景。发布计划的 `expectedSha` 用于核验发布记录，调用参数的同名字段用于连续读取，两者用途不同。

## 6. 共享读取、写入隔离与回收

受管存储位于 `InstanceDirectories.repositories` 的同级目录。下图为服务端布局，员工请求只传项目路径和仓库内相对路径。

```text
.workhub-gitlab-read/<实例基址摘要>/<GitLab 项目 ID>/
├── objects.git/                    裸仓库，存放 Git 对象
├── write.lock                      项目写锁
├── heads/<分支名摘要>              各分支最近成功准备的提交
└── versions/<完整 SHA>/
    ├── tree/                       文件读取范围
    ├── index                       独立索引
    ├── ready                       就绪时间
    └── lease                       版本读取租约
```

- 共享单位为 **GitLab 实例、项目 ID、提交 SHA**。两个分支指向同一提交时可以共享内容。每次调用仍独立鉴权、解析分支并记录来源。
- 同项目的同步和构建串行执行，不同项目可以并行。进程内互斥配合跨进程文件锁，项目写锁等待上限为 30 秒。共享存储需支持有效文件锁和同一文件系统内的原子改名。
- 甲已在读取 A 时，乙查到 B 并发布新目录。甲读完 A，乙读取 B。甲下一次带 A 请求会收到版本变化提示。不得在已发布目录上切换分支、重置或清理。可编辑任务使用独立工作区，不得把只读快照作为写入目标。
- 保留各已访问分支最近成功准备的提交。后续请求回收无分支引用且无活跃读者的版本，先原子移出再删除，失败延后重试。远端删除分支不会立即清空本地记录，也不会使旧版本重新可读。容量规划需考虑分支数量、裸仓库、在途版本和暂存空间。

## 7. 权限、安全与审计

- 员工工具受外部 MCP 开关、工具授权、业务线与生产环境权限、风控和审批约束。仓库读取属于 `GIT_REPO_READ`。仓库发现还需有权使用业务线上下文工具。父组授权不覆盖另行登记到其他业务线的子组。跨组依赖须独立授权。
- `workhub.mcp.repository-read-roots` 控制代码目录范围。`@repositories` 表示实例仓库根，按逻辑仓库路径匹配。没有有效仓库白名单时关闭仓库工具。`@workhub-docs` 单独控制已登记的工作台文档，不能扩大代码访问权限。
- 拒绝越界、链接、特殊文件、Git 元数据及快照管理路径。已授权的规范、业务线归档文档和内部绑定目录保留各自的路径规则。内部系统令牌不应分发给员工。
- 触发二次授权时冻结参数，执行和回查均重新验证。仓库审批结果只存摘要，回查时核对发起人、客户端、等级、有效期和参数完整性，并重读校验结果。核验时间和准备动作可以改变，版本或内容变化须重新申请。
- 外部响应按既有规则脱敏，保留服务端核验的完整提交 SHA。成功读取的审计包含调用主体、工具、业务线、环境、版本信息、状态和耗时。不得把访问令牌、带凭据的地址或源码正文写入审计、配置说明和故障报告。

## 8. 故障处理与交付检查

| 返回结果 | 处理方法 |
| --- | --- |
| `CONTEXT_REQUIRED` | 刷新 `tools/list`，补齐业务线、环境、项目和相对路径。旧版只传服务器代码绝对路径的调用需要升级 |
| 权限拒绝或工具不可见 | 核对调用者、工具组、生产访问权、项目归属和目录白名单。不得自行扩大授权 |
| `BRANCH_UNRESOLVED` | 核对需求归属、涉及系统、研发分支、部署目标和 Jenkins 最近构建。生产策略在读取过程中改变时重新发起请求 |
| `BRANCH_NOT_FOUND` | 确认选定远端分支是否存在，记录缺失仓库。禁止换到其他分支继续推断 |
| `REMOTE_UNAVAILABLE` | 检查已保存连接、项目身份、令牌权限和网络。探针成功后仍需验证具体项目 |
| `SYNC_FAILED` | 检查受管目录权限、磁盘、文件锁、Git 可用性、拉取权限和并发推送情况。禁止直接改写在用快照 |
| `REVISION_CHANGED` | 普通读取按新提交重新收集证据。审批结果变化时重新申请。不得拼接不同版本的证据 |

定位超时时区分阶段。GitLab 项目与分支查询使用 `AgentGitLabClient`，默认超时 30 秒。单条 Git 命令上限 3 分钟。Jenkins 最近构建的等待上限为 5 秒，指定需求时补充发布信息最多等待 1 秒。这些限制分别生效。

**发布与验收**

1. 核对连接、业务线项目组、环境权限、目录白名单和测试发布绑定。服务端先发布，随后发布前端并刷新 MCP 工具清单。该方案复用现有配置与发布表，无新增 DDL。
2. 用授权测试项目验证生产默认分支、指定需求、无需求及合测分支。连续访问同一提交应每次查远端且避免重复下载。推送和回退后核对新 SHA，再验证旧 SHA 被拒。
3. 验证跨组越权、撤权后审批回查、远端不可达和并发读写隔离。共享盘、多进程和 Windows 文件占用需在实际部署形态下验证。探针、单元测试或文档已合并都不能代替这些联调。
4. 如发现越权、凭据泄漏、版本错误或破坏开发目录，先停用受影响的外部仓库读取能力，再回退应用及本次变更的配置。保留仓库、发布记录和在用快照。复核后再开放，禁止降级为直接读取未经核验的本地路径。

## 9. 维护入口

| 关注点 | 实现与测试 |
| --- | --- |
| 全局配置与连接 | [GitlabSettingsService](../../workhub-service/src/main/java/cn/aslight/workhub/service/system/GitlabSettingsService.java)、[IntegrationConfigService](../../workhub-service/src/main/java/cn/aslight/workhub/service/system/IntegrationConfigService.java)、前端 `src/views/system/GitlabIntegrationPanel.vue` |
| 工具、权限与审批 | [McpRuntimeService](../../workhub-service/src/main/java/cn/aslight/workhub/service/mcp/McpRuntimeService.java)、[McpRepositoryReader](../../workhub-service/src/main/java/cn/aslight/workhub/service/mcp/McpRepositoryReader.java)、[McpApprovalService](../../workhub-service/src/main/java/cn/aslight/workhub/service/mcp/McpApprovalService.java) |
| 分支与发布 | [RepositoryBranchResolver](../../workhub-service/src/main/java/cn/aslight/workhub/service/mcp/RepositoryBranchResolver.java)、[IntakeTestDeploymentMapper](../../workhub-dao/src/main/java/cn/aslight/workhub/dao/intake/IntakeTestDeploymentMapper.java) |
| 版本、文件和同步 | [GitlabSnapshotService](../../workhub-service/src/main/java/cn/aslight/workhub/service/intake/GitlabSnapshotService.java)、[GitlabSnapshotStore](../../workhub-service/src/main/java/cn/aslight/workhub/service/intake/GitlabSnapshotStore.java)、[RepositoryFileService](../../workhub-service/src/main/java/cn/aslight/workhub/service/mcp/RepositoryFileService.java)、[GitlabRepositoryService](../../workhub-service/src/main/java/cn/aslight/workhub/service/intake/GitlabRepositoryService.java) |
| 回归用例 | [临时 Git 仓库与员工读取](../../workhub-service/src/test/java/cn/aslight/workhub/service/intake/GitlabSnapshotServiceTest.java)、[分支解析](../../workhub-service/src/test/java/cn/aslight/workhub/service/mcp/RepositoryBranchResolverTest.java)、[MCP 读取权限](../../workhub-service/src/test/java/cn/aslight/workhub/service/mcp/McpRepositoryReaderTest.java)、[配置保护](../../workhub-service/src/test/java/cn/aslight/workhub/service/system/GitlabSettingsServiceTest.java) |

独立 JAR 会在构建时收录本规范。使用 `read_workhub_guide` 时传入 `path=docs/研发规范/Git仓库管理方案.md`。仓库更新后需重新构建并发布服务，运行中的旧版本不会自动替换内置文档。
