# 接口契约 · 数字员工记忆隔离、迁移与召回

[Proposal](proposal.md) · [Design](design.md) · [接口契约](contracts.md) · [Tasks 与统一确认](tasks.md) · [验收用例](tasks.md#验收用例)

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工记忆隔离、迁移与召回（REQ-be3805a9-8e0e-4d93-8749-fb024ab1c835） |
| 所属项目 | 工作台（BL000000） |
| 涉及仓库与功能域 | `workhub-server`，数字员工、CLI 工位、普通 API、MCP、组织任务、记忆管理和审计 |
| 版本与状态 | v1.0 已由需求发起人统一确认，2026-12-23 00:34（北京时间） |
| 代码基线 | 本地 `main@24cba7ae104a6ffb35cd06d202d7ba3a46bc75a6`，不代表部署版本 |
| 研发分支 | `fix/agent-memory-scope-migration-recall` |
| 负责人及评审 | Codex 实施，需求发起人已确认 v1.0 后端范围及隔离验证 |
| 提供方与调用方 | WorkHub 后端提供 REST 与内部 MCP。现有管理页按原接口调用，新操作供获授权的后端客户端使用 |
| 适用情况 | 本地后端 v1.0 已实现，验证边界见[隔离验证](tasks.md#隔离验证记录)。示例均为合成值 |

## 1. 通用约定

- 下文 REST 路径相对于 `/api/agents/{agentId}`。以登录身份为准，Agent、会话、消息、委派和对象归属逐级核对。成功沿用 `ApiResponse<T>` 的 `code=0, message="OK", data=T`，失败 `code=1, message=安全的错误码及说明, data=null`。以 HTTP 状态区分失败。MCP 沿用协议工具结果，不套 REST 外壳。
- `scope` 为 `{"businessLineCode":"LINE_A","environmentCode":"TEST"}`。两者必须同时存在，区分环境，逐项核实真实授权。省略时仅在本人普通会话或旧页面接口表示通用私有范围。新接口不接受残缺对象、通配符或调用者自行指定的发起人和令牌。
- `generation` 为 Agent 正式库单调递增代次。`versionId` 指向完整正式版本，`entryId` 是条目稳定标识，`entryRevision` 是内容修订，`grantVersion` 是授权记录版本。新增的记忆管理写接口必传 1–64 字符 `requestKey`，以及对应对象的 `expectedGeneration` 或 `expectedGrantVersion`。原对话创建和内部 MCP 仍使用各自既有请求形式。有效期使用带时区的 ISO 8601 时间，内部按 UTC 存储。原条目返回的本地时间字段沿用既有格式。
- 先核当前身份及对象访问权，再检查同一操作者、Agent、操作与请求键。相同规范化负载返回第一次非敏感回执，已失权不回显。不同负载复用同键返回 409。新请求在提交时核对期望版本。未知额外的安全字段拒绝，不接受客户端提交文件系统路径或版本指针。
- 名称按 [设计 §3.1](design.md) 校验。`type` 默认 `reference`，沿用英文字母、数字、下划线、冒号和短横线。`description` 缺省为空，正文必填。名称和类型是内容属性，不能据此扩大可见范围。

## 2. 页面、会话与本人显式保存

| 方法与路径 | 请求与结果 | 权限和兼容 |
| --- | --- | --- |
| `GET /memory` | 仍返回按名称排序的条目数组，保留 `name, description, type, content, sizeBytes, updatedAt`。可选两个成对查询参数 `businessLineCode, environmentCode` | 原始无参调用仅列本员工通用私有项。指定范围时只列该范围自有项，不能借此查询别人分享的源库 |
| `POST /memory` | 沿用 `name, description?, type?, content`。新增可选范围查询参数。指定范围时必传 `If-Match` 和 `Idempotency-Key`。返回原条目格式 | 同范围同名拒绝。原有不带版本或请求键的客户端仍可用 |
| `PUT /memory/{name}`、`DELETE /memory/{name}` | 同一对范围参数。更新提交 `description?, type?, content`，删除无正文。更新返回条目，删除返回空 | 只操作指定范围，不能在未命中时跨目录搜索。指定范围时必传 `If-Match` 代次和 `Idempotency-Key`，原私有调用保留旧格式 |
| `GET /memory-state` | 同一对范围参数。返回 `generation, versionId, state, entries[]`，每项含 `name, entryId, entryRevision, updatedAt` | 只返回调用者能管理的元数据。空库代次为 0，不返回真实路径 |
| `POST /conversations` | 保留 `title?, model?, reasoningLevel?`，新增可选 `memoryScope`。返回原会话结构，可增加绑定范围 | 既有 `agent:task:operate` 与员工准入。仅归属人可显式绑定本人可用的单一范围。绑定后发送、重试和重建均不得扩大。变更范围需另建会话 |
| `POST /conversations/{conversationId}/memory-saves` | `messageId, name, description?, type?, content, expectedGeneration, requestKey`。返回 `operationId, entryId, entryRevision, generation, versionId, status=COMMITTED` | 已登录归属人具有查看及操作权限。要求本人普通会话、已完成的允许消息、原轮次和当前授权均匹配。以用户明确提交并核对的正文保存，范围来自会话。只新增，同名修改走既有更新 |

`If-Match` 接受十进制非负整数或带英文双引号的同一数值。`Idempotency-Key` 长度为 1–64，同时提供预期代次。重复的范围参数、重复 JSON 键、未知字段和多余 JSON 文档返回 400。私有页不带版本的旧调用仍受活动轮次和提交时版本检查保护。

旧记忆接口及 `memory-state` 均要求 `agent:task:view` 和归属人或 `agent:manage`。管理页写入仍拦截排队、运行、取消中的员工。恢复、显式保存同样遵守。所有响应与审计均不得回传其他范围的标题、位置或计数。

**普通 API 显式保存示例。** 请求发往本人已完成对话的 `memory-saves`，无需给模型开放工具。未发起该请求或页面保存时，不把模型回复解析成写入命令。

```json
{
  "messageId": "sample-finished-message",
  "name": "report-order",
  "type": "preference",
  "description": "巡检报告排序",
  "content": "先列 P0，再列其他问题。",
  "expectedGeneration": 8,
  "requestKey": "save-order-001"
}
```

## 3. 授权、审核与恢复

下表的 `{agentId}` 为来源员工。授权管理操作要求 `agent:task:view`，分享、撤销、恢复另需 `agent:task:operate` 并符合下表角色。授权列表按当前可见对象过滤，跨归属人仅返回获准的审核材料。

| 方法与路径 | 契约 | 生效规则 |
| --- | --- | --- |
| `POST /memory-grants` | `kind, entryId, entryRevision, targetAgentId, scope?, expiresAt?, reason, requestKey, expectedGeneration`。返回 `grantId, grantVersion, status` | `PERSONAL` 由本人选择归属自己的目标和通用偏好，立即 `ACTIVE`。`KNOWLEDGE` 只能由归属人提报已脱敏的同范围修订，要求明确范围和未来有效期，置 `PENDING` |
| `GET /memory-grants`、`GET /memory-grants/{grantId}` | 列表按 `status?, page=1, pageSize=20` 分页，上限 100。详情含状态、来源修订、目标、范围、有效期和审核理由 | 本人或企业审核角色按职责查。待审材料只提供待审修订，绝不附带源工位其他内容。无权读取者不得获知详情 |
| `POST /memory-grants/{grantId}/review` | `decision=APPROVE/REJECT, reason, expectedGrantVersion, requestKey` | 仅 `KNOWLEDGE` 且处于待审。审核人须持 `agent:manage`、有该范围的管理权限并与提报人不同。批准复核源、目标和有效期，转 `ACTIVE` 或 `REJECTED` |
| `POST /memory-grants/{grantId}/revoke` | `reason, expectedGrantVersion, requestKey`。返回状态和新的授权版本 | 本人撤回个人授权，来源归属人或有权审核人可撤销企业授权。待审或生效项转 `REVOKED`。立即触发失效处理，不等待会话结束 |
| `GET /memory-entries/{entryId}/versions` | 返回可管理范围内的修订 ID、时间、来源类别和状态。按上面规则分页 | 来源归属人或有权管理员查看。审计和普通召回均不提供已删除正文 |
| `POST /memory-entries/{entryId}/restore` | `entryRevision, reason, expectedGeneration, requestKey`。返回新修订和代次 | 只允许来源归属人在当前可写范围内恢复仍有权访问且留存的版本。重新检查敏感内容和名称冲突，不恢复旧授权 |

存在有效期时，`now ≥ expiresAt` 立即视为 `EXPIRED`，不能依赖定时清理。来源改版、删除、目标归属或授权失效时，旧共享引用失效且不能自行恢复。修改与版本恢复只产生新的自有修订，如需共享必须重新创建授权。拒绝来源、提报、目标任一范围与本次任务不一致的请求。

## 4. 迁移与回退

预检、执行、回退和整份计划查询仅开放给持 `agent:manage` 且有目标管理权限的登录用户。归属人可凭查看及操作权限读取本人的待归类项并提交归类，不要求其持管理权限。迁移能力不作为模型工具，不接受客户端目录、命令或指向远端的 URL。

| 方法与路径 | 输入与输出 | 约束 |
| --- | --- | --- |
| `POST /memory-migrations/preview` | `sourceIds, expectedGeneration, requestKey` → `planId, planHash, counts, conflicts, pendingItems, state` | 来源为后端预先登记、已获准的存储标识。只读扫描源文件，登记计划，不切换目录或写入正文 |
| `GET /memory-migrations/{planId}/pending` | 返回 `planHash, items[]`，分别提供 `itemId`、可见的条目名、已有范围依据和冲突类别 | 仅目标归属人。不得显示未经核实来源的正文、其他 Agent 条目和真实路径 |
| `POST /memory-migrations/{planId}/classify` | `planHash, decisions[], requestKey, expectedGeneration`。每项含 `itemId, action, scope?, newName?` | 归属人需要查看和操作权限。可选 `PRIVATE / SCOPED / RENAME / KEEP_ISOLATED`，校验范围并返回新摘要。不能以分类掩盖缺失正文或错误来源 |
| `POST /memory-migrations/{planId}/apply` | `planHash, expectedGeneration, requestKey` → `operationId, state, counts, versionId, generation` | 未解决冲突、仍有活动轮次、清单改变或目标不可写时不切换。待归类材料只能保持隔离，不计入生效条目 |
| `GET /memory-migrations/{planId}` | 返回当前处理状态、摘要、拒绝原因和差异项目标识 | 核对进度与故障恢复，不能下载未授权内容 |
| `POST /memory-migrations/{planId}/rollback` | `expectedGeneration, requestKey, reason` → `operationId, state, generation, conflicts` | 仅可基于该计划留存的上个一致版本处理。保留后续写入、删除和撤权记录，冲突转 `BLOCKED` |

**来源登记。** `LOCAL` 指当前工位根。可通过服务端 `workhub.agent.memory-import-roots.<标识>` 登记独立的只读旧根，客户端按大写标识选择。只接受互不嵌套的绝对路径。登记不触发扫描或写入。管理员确认旧库确实为空时可单独传 `CONFIRMED_EMPTY`，只要有登记根不可核实或存在旧项目，禁止按空库切换。本次只在隔离夹具中提供旧根，未修改部署配置。

迁移计划状态为 `PREVIEWED → READY → APPLYING → APPLIED`。差异进入 `CONFLICT`，处理后重新预检，原计划不可覆盖新摘要。不可安全重试的异常进入 `BLOCKED`，回退经 `ROLLING_BACK` 到 `ROLLED_BACK`。处理进程中断后，同一计划锁定满 10 分钟才可重试接管。状态响应含 `reasonCode` 和 `receipt`，进行中用操作 ID 核对执行者，失败后记录固定原因码，已完成时提供回执。已提交操作通过原请求键重取回执。预检和归类仅改变计划，正式版本直到提交成功才可见。

## 5. CLI、MCP 和错误语义

- `memory_save(name, content, description?, type?)`、`memory_delete(name)` 保留参数，无新增 `agentId` 或范围覆盖参数。只接受本轮内部工具令牌。校验 `RUNNING`、未取消、租约、执行实例、当前授权、读写模式和轮次绑定。禁止在兼容路径推断唯一活动员工。本要求也适用于本轮报告和交付物文件定位，不全局改变其他 MCP 工具的兼容逻辑。
- 成功接收返回 `{agentId, name, status:"STAGED", operationId}`。现有 `saved/deleted` 若保留，只有正式提交后才可为真。工具说明、消费提示与测试同步更新。相同轮次内同名同内容的重复暂存返回同一操作，冲突写入拒绝。原生写回和工具写入按 [Design §3.2](design.md) 合并。
- 在运行事件记录 `MEMORY_COMMITTED / MEMORY_REJECTED / MEMORY_DISCARDED`，包含 `operationId, runId, generation, changedCount, reasonCode`。成功接收的工具 `operationId` 列入最终事件的 `operations` 数组，事件自身的 `operationId` 标识本次执行。最终状态以指针事务结果为准。失败事件不外泄令牌、正文和真实文件位置。既有回执不兼容处以此契约为准，不能继续向模型返回虚假的“已持久化”。
- REST 禁止以其他对象的存在性或范围差异泄露其标题。下表错误由记忆专用异常处理器映射，保持其他模块原状。已经进入运行的错误写运行终态或拒绝事件，不能通过 REST 伪装为成功。

| HTTP | 示例原因码 | 行为 |
| --- | --- | --- |
| 400 | `INVALID_SCOPE / INVALID_ENTRY / SENSITIVE_CONTENT` | 参数、条目、敏感样本校验失败。只返回修正指引 |
| 401 / 403 | `UNAUTHENTICATED / SCOPE_DENIED / GRANT_DENIED` | 未登录、无权、发起人或业务范围不匹配。无文件修改 |
| 404 | `MEMORY_NOT_FOUND` | 当前可管理范围内找不到对象，不尝试其他目录 |
| 409 | `ACTIVE_RUN / STALE_VERSION / REQUEST_CONFLICT / MIGRATION_CONFLICT / INVALID_STATE` | 重新读取状态或处理冲突。禁止覆盖或盲重试 |
| 503 | `MEMORY_STORE_UNAVAILABLE / ISOLATION_UNAVAILABLE` | 存储无法核实或隔离不可用，阻止相关执行。已入队的 CLI 以相应运行失败原因收尾 |

MCP 拒绝通过 `isError=true` 和可识别的安全原因返回，遵守原访问策略与审计。上表中的 HTTP 状态仅适用于 HTTP 管理接口。回归同时核对旧记忆页的列表、请求格式、返回值、权限拒绝和活动轮次冲突。
