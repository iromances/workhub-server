# WorkHub A2A 双向协作方案

**WorkHub 负责派工、验收和追责，A2A 负责与独立部署的 Agent 交换任务和成果。** 例如巡检负责人让外部团队检查一份报告的材料是否齐全，远端可以返回检查结果。是否接受这个版本、是否补查、风险工单能否关闭，仍由 WorkHub 的授权人分别决定。

适用范围为工作台 #319、SDD v1.0 第三阶段（C12～C15）。本文记录代码已实现的隔离互通范围，连接治理也涉及第四阶段。参见[平台演进路线图](../业务线/BL000000-工作台/WorkHub企业级Agent协作平台演进路线图.md)和[协作工具与恢复](协作工具与恢复.md)。

> **接入状态**　已用独立进程和合成数据验证双向收发。只支持受信回环地址和 `check-evidence` 技能。默认不开启连接，不自动监听协议端口。生产接入需要另行授权、实现和验收。
>
> **数字员工直连（REQ-79894896）**　外部系统可以把任务直接交给数字员工，数字员工也可以把任务委派给对端。入口开在门户主端口的 `/a2a/**`，按内网通讯设计，开关默认关闭。见第 7 节。对外约定见 [WorkHub A2A 对接规范](WorkHub-A2A对外对接规范.md)。

## 1. 什么时候走 A2A

| 场景 | 选择 | 谁持有工作记录 |
| --- | --- | --- |
| 负责人安排各业务线巡检员、复查报告、转交研发和测试 | WorkHub 内部协作服务、调度和待办 | 平台记录事项、每轮执行、交付版本与验收决定 |
| 数字员工在本轮授权范围内查看收件箱或复查成果 | 受控 MCP 工具 | 工具复用平台服务，校验本轮身份、权限和范围 |
| 由另一套服务独立接单、维护执行上下文、返回成果 | A2A 出站委派 | 对端维护远程任务，WorkHub 保留本地事项及映射 |
| 其他平台请求 WorkHub 核对材料 | A2A 入站受理 | 按预设身份和范围处理，配置了本地映射才创建子事项 |
| 其他平台把任务直接交给某个数字员工 | A2A 数字员工服务（入站） | `pm_a2a_task` 记任务，对应员工的一个会话和一轮执行，不建协作事项 |
| 数字员工把任务委派给对端，取回结果 | A2A 数字员工服务（出站） | `pm_a2a_delegation` 记委派，结果回报到员工的会话 |

### 一份交付从 V1 到 V2

```mermaid
sequenceDiagram
    participant L as 巡检负责人
    participant W as WorkHub 协作服务
    participant P as 独立测试对端
    L->>W: 创建远程材料核对事项
    W->>W: 检查范围和审批，记录发送意图
    W->>P: 提交消息 M1
    P-->>W: 任务 T1 需要补充输入
    W->>P: 补交 M2，沿用 T1 和上下文
    P-->>W: T1 完成，交付检查结果
    W-->>L: 生成 V1，等待复查
    L->>W: 退回 V1，说明缺项
    W->>P: 新消息 M3，引用已结束的 T1
    P-->>W: 新任务 T2 完成
    W-->>L: 生成 V2，保留 V1 和退回依据
    L->>W: 接受 V2，另行跟进遗留风险
```

**区分补充输入与退回重做。** 等待输入时，补充消息使用新的 `messageId`，携带原 `taskId` 和 `contextId`。任务已结束时，下一轮沿用 `contextId`，用 `referenceTaskIds` 指向原任务，省略 `taskId`，对端分配新任务号。WorkHub 以 `previous_id` 串联成果版本。两次执行都保留，关联工单有自己的状态。

## 2. 连接如何建立

门户从「数字员工 → 协作工作台」进入。浏览器只调用 `/api/agent-collaboration` 下的管理与事项接口。协议请求由服务端发起，入站协议和回调使用独立监听器。两层接口不共享登录令牌。

1. **宿主提供受信配置。** `workhub.collaboration.enabled` 和 `workhub.collaboration.a2a` 均默认关闭。隔离环境由宿主显式提供 `PeerRegistry.Binding`，固定团队、别名、身份、方向、地址、租户、凭据来源和有效期。连接方向以 WorkHub 为准，`IN` 仅接收，`OUT` 仅发起，`BOTH` 双向。门户不能输入任意 URL 或令牌。
2. **管理员登记暂停的连接。** `POST /peers` 提交团队、别名、`requestKey` 和 `enabled=false`。管理员须有 `agent:view`、`agent:task:operate` 和 `agent:manage`。维护连接不会授予读取事项正文的权限。
3. **先核验，再启用。** 暂停时 `POST /peers/{id}/verify`，读取受信地址的 `/.well-known/agent-card.json`。检查唯一接口的地址、协议版本、绑定、租户，以及唯一技能和 Bearer 认证声明。核验成功后保存卡片摘要，`PUT /peers/{id}` 才可启用。更新带 `expectedVersion`，首次派发与补交材料前都会重查卡片。
4. **变更须复核。** 卡片摘要、地址或方向变化，或连接因连续失败暂停时，重新核验，另一名管理员复核后恢复。旧连接有未决任务或未确认发送时，禁止切换地址或方向。租户与主体不能沿用原连接直接替换。
5. **入站由宿主授权。** `EvidenceEndpoint.Identity` 将有效凭据映射为身份与本地事项。`bindIntake` 另行绑定模板、经办人和权限服务。映射生效后，每个新任务生成一个 `REMOTE_CHECK` 子事项，沿用模板的团队、业务范围、时间窗口和负责人，检查项只能收窄。调用方不能指定本地员工或数据库。

### 出站操作

以下路径均相对于门户接口前缀。每次写入使用 `requestKey`，远程操作的 `expectedVersion` 对应本地事项版本。当前使用具备权限的人员身份发起，数字员工轮次不能直接代理这些操作。

| 页面动作 | 请求 | 使用条件 |
| --- | --- | --- |
| 提交核对材料 | `POST /items/{id}/remote-attempts` | 当前事项为 `REMOTE_CHECK`，执行已排队，需 `VIEW`、`REMOTE` 和 `ASSIGN`。传入 `peerId`、`input`，后续轮次还要关联上一任务号 |
| 补充输入 | `POST /attempts/{id}/input` | 仅限 `INPUT_REQUIRED`，沿用原连接、任务号和材料引用 |
| 查询回执 | `POST /attempts/{id}/reconcile` | 已有绑定任务号，按原身份主动查询 |
| 核对未知发送 | `POST /attempts/{id}/recover` | 首次发送结果未知且尚未绑定任务号，人工提供候选任务号 |
| 请求对端取消 | `POST /attempts/{id}/cancel` | 已知任务号且尚未终结，等待对端确认 |

治理启用时，派发和补交都要通过远程操作审批，策略要求两级审批。等待审批时不发送业务正文。批准后由原申请人保持内容不变再次提交，复核当前事项、输入、策略、连接版本和卡片摘要。团队额度已删除（REQ-09dc7a9d v1.1）：派发不再预留或结算额度，`pm_collab_quota`、`pm_collab_ledger` 两表及历史数据保留，代码不再读写。治理关闭时，仅允许从未受管的独立试点沿用原授权。

## 3. 双向协议和报文

本版选用 [A2A v1.0.0 规范](https://a2a-protocol.org/v1.0.0/specification/)中的 HTTP+JSON 绑定。消息与任务标识的关系见第 3.3、3.4 节，HTTP 路径见第 11 节。下文的单技能、地址、材料格式、状态处理和限额均为 WorkHub 隔离版本的约束。

| 操作 | WorkHub 调用独立对端 | WorkHub 作为受理方 |
| --- | --- | --- |
| `GET /.well-known/agent-card.json` | 核验受信地址及卡片摘要 | 经认证返回一个接口和一个技能，声明流式、主动推送和扩展卡片均关闭 |
| `POST /message:send` | 发送结构化材料，设置 `returnImmediately=true`，要求对端返回 `task` | 只接受新请求，不接受调用者指定 `taskId` 或 `contextId`。立即返回模式先返回 `SUBMITTED`，默认模式直接生成结果 |
| `GET /tasks/{id}` | 依据原连接、身份及任务号主动核对 | 合成核对器对尚未终结的任务在单项查询时完成计算并返回成果 |
| `GET /tasks` | 当前出站跟踪按任务号查询 | 仅显示本身份与绑定事项下的任务。默认最多 20 条。翻页验证使用 `?pageSize=1` 和后续的 `&pageToken=…` |
| `POST /tasks/{id}:cancel` | 发出取消请求，核对实际终态 | 允许取消进行中的任务，终态再次取消返回 409 |
| `POST /tasks/{id}/pushNotificationConfigs` | 对端声明支持且宿主提供回调端口时尝试订阅，失败后继续轮询 | 当前入站服务不提供推送订阅 |

协议入口独立于门户。卡片及任务请求都携带 `A2A-Version: 1.0` 和独立的 Bearer 身份。POST 请求使用 `Content-Type: application/a2a+json`，协议响应直接返回 JSON。指定租户时使用 HTTPS，`A2A-Tenant` 与卡片 `supportedInterfaces[0].tenant` 和连接绑定一致。无租户时不发送该头。

### 报告材料核对示例

以下报文只含合成标识。例中应有两个检查项，已提供 `SOURCE`，仍缺 `FINAL_STATE`。

```json
{
  "message": {
    "messageId": "42584417-02c5-458c-87e6-7ef86149b4ba",
    "role": "ROLE_USER",
    "parts": [
      {
        "data": {
          "skill": "check-evidence",
          "inputRef": "demo-009",
          "checkKeys": ["SOURCE", "FINAL_STATE"],
          "observedKeys": ["SOURCE"]
        }
      }
    ]
  },
  "configuration": { "returnImmediately": true }
}
```

对 WorkHub 入站服务，首次受理从响应的 `task.id` 取任务号。随后查询该任务，返回的 Task 如下。示例标识仅用于说明字段关系。

```json
{
  "id": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
  "contextId": "0ab19d11-9d41-4984-9c62-31c276ba1822",
  "status": { "state": "TASK_STATE_COMPLETED" },
  "artifacts": [
    {
      "artifactId": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
      "parts": [{ "data": { "inputRef": "demo-009", "missing": ["FINAL_STATE"] } }]
    }
  ]
}
```

- `messageId` 在调用方身份内使用，最长 100 字符。入站只处理一段 `data`，不接收自由文本、文件或下载指令。`inputRef` 限定为 `demo-` 后接 1～12 位数字。
- `checkKeys` 包含 1～100 个不同的检查项，每项限 1～32 个大写字母或下划线。`observedKeys` 是无重复的子集。出站核对项须与事项约定一致。
- 返回结果的 `inputRef` 必须对应原材料，`missing` 只能列出约定检查项。本例中 `SOURCE` 记为 `PRESENT`，`FINAL_STATE` 记为 `NOT_VERIFIED`。该技能只做集合差异检查，无法判定证据内容是否真实。
- 通用 A2A 对端还可能直接返回消息。当前出站实现依赖可追踪的任务回执，仅返回 `message` 的对端不在本版本的互通范围内。

## 4. 如何防止重复派工和错误验收

`requestKey` 标识一次门户操作，`messageId` 标识一次协议发送，`taskId` 标识对端任务，`contextId` 关联同一上下文。它们不能互换。远端标识要与连接、方向及身份一起查。单凭任务号或上下文号不授予访问权。

| 记录 | 持久化职责 |
| --- | --- |
| `pm_collab_peer`、`pm_collab_peer_inspection` | 记录受信连接、卡片摘要、版本、核验差异及复核状态 |
| `pm_collab_remote_link` | 关联本地事项、执行序号、执行 ID、对端、材料引用和确认后的任务号 |
| `pm_collab_remote_message` | 按连接、方向、身份及消息 ID 去重，保存内容摘要和发送状态 |
| `pm_collab_remote_task`、`pm_collab_inbound` | 保存按身份隔离的任务快照，以及入站任务和本地子事项的关系 |
| `pm_collab_watch`、`pm_collab_receipt` | 保存订阅、下次核对时间和事件去重记录 |
| `pm_collab_attempt`、`pm_collab_artifact` | 保存本轮执行结果、不可混用的成果版本与前序关联，复查针对当前版本 |

出站先提交操作意图和执行关联，再登记 `SENDING` 消息，事务外发起 HTTP 请求。重复提交同一操作时只有一次可认领网络发送。对端已收件但响应中断时，WorkHub 无法单方面保证精确一次投递，因此保留 `UNKNOWN` 并阻止重复外发。入站同一身份重放同一消息和内容时返回已有任务，复用消息号更改内容会收到 409。

| 对端状态（省略 `TASK_STATE_`） | WorkHub 的处理 |
| --- | --- |
| `SUBMITTED`、`WORKING` | 保留执行和任务绑定，等待回查 |
| `INPUT_REQUIRED`、`AUTH_REQUIRED` | 前者允许补交，后者由管理员核实身份授权，禁止把凭据塞入材料 |
| `COMPLETED` | 核对任务、上下文及成果，执行记为 `SUCCEEDED`，生成 `READY` 成果并将复查置为 `PENDING` |
| `FAILED`、`REJECTED`、`CANCELED` | 出站执行记录相应终态，停止跟踪，本地事项进入 `ESCALATED` 供人工处理。入站接受取消时同步取消对应子事项 |
| 发送未确认或回执不符合契约 | 按本地记录核对，`UNKNOWN` 是本地状态。禁止直接当作失败重发或当作成功结案 |

确认过的终态不会被迟到消息覆盖。轮询得到相冲突的终态或成果时，保留原数据、记录冲突并交人工。已升级事项收到正常回执后仍保留接管状态，最终裁决由当前接管人完成。

## 5. 断线恢复与接管

| 现象 | 经办人应做什么 | 完成核对的依据 |
| --- | --- | --- |
| 首次响应丢失，页面没有任务号 | 保持原事项，向原对端取得候选任务号，选择「核对未知发送」 | 查候选任务历史，原 `messageId` 和完整消息摘要均匹配。若回执已落库而关联中断，只能找回同一事项、原身份下未被占用的任务 |
| 已有任务号但页面未更新 | 选择「查询回执」，检查连接、权限和下次核对时间 | 主动查询与已绑定的任务号、上下文及当前执行一致 |
| 收到重复、乱序或相互矛盾的回调 | 保留当前状态，等待主动查询 | 回调只能提前轮询。冲突不能覆盖已确认的终态 |
| 对端取消，本地仍在等待处置 | 确认对端终态和订阅已结束，再由接管人填写裁决理由 | 未收到对端确认前不得强行结案 |
| 连续失败后连接被暂停 | 停止新增派发，复核旧任务和连接差异，重新核验并由另一名管理员恢复 | 原身份、范围、卡片和未结任务逐项核对。不得换连接重发 |

已升级的未知发送只允许同时具有 `VIEW`、`TAKEOVER`、`REMOTE` 的当前接管人核对。候选任务查询使用 `historyLength=100`。缺失原消息、摘要不符或对端无法提供历史时，继续保留人工核对状态。

**回调与轮询。** 非终态任务先建立跟踪记录，约 15 秒后首次核对。调度器每 5 秒扫描一次到期记录，每批最多 100 条，正常核对后约 30 秒再次查询。若订阅成功，回环入口 `POST /callbacks/{订阅ID}` 校验短期 Bearer 凭据、连接版本和任务号。有效期 15 分钟，回调去重后只提前查询时间，令牌失效不影响轮询继续。终态将订阅置为 `DONE`。连续 5 次跟踪失败或收到业务拒绝时转为 `MANUAL`。

**请求限制。** 仅支持精确的 `127.0.0.1` 回环地址和大于 1024 的端口，不跟随重定向、不使用代理。单个协议请求或响应上限 1 MiB，出站建连超时 3 秒、请求超时 15 秒。每个连接共享最多 5 个并发请求、每秒最多启动 10 个请求。连续 5 次出站通信失败会暂停连接。连接暂停与某个任务转人工是两个独立判断。

## 6. 验证与上线边界

| 验收点 | 隔离测试验证的行为 |
| --- | --- |
| C12 连接 | 校验协议、地址、租户、身份、技能、方向、凭据轮换及暂停复核。卡片不匹配时不发送材料 |
| C13 出站 | 原任务补交，交付 V1 后退回，关联新任务并接受 V2。两个任务号不同，成果版本前后相连 |
| C14 入站 | 独立进程反向调用，创建两个子事项、取消其中一个，分页不重复。同键异文返回 409，跨身份读任务与不存在均返回 404 |
| C15 故障恢复 | 对端持久化后断线、重启、重复回调、丢回调和终态冲突。人工接管核对场景只产生一次初始发送 |

在[隔离重测说明](协作工具与恢复.md#隔离重测)的合成环境中运行下列用例。默认 Maven 回归会按环境条件跳过这些实库测试。独立 Python 对端和 WorkHub 由不同进程运行，通过回环 HTTP 交换消息。此范围未验证生产网络、真实业务材料和任意第三方 Agent 的兼容性。

- [CollaborationMysqlTest](../../workhub-bootstrap/src/test/java/cn/aslight/workhub/service/collaboration/CollaborationMysqlTest.java) 的 `c12c13c14c15` 和 `tenantTls` 覆盖双向通信、TLS、租户隔离、连接变更和故障处理。
- [R6ReviewRegressionTest](../../workhub-bootstrap/src/test/java/cn/aslight/workhub/service/collaboration/R6ReviewRegressionTest.java) 的 `takeoverOwnerCanReconcileAnUnknownTaskWithoutResending` 覆盖接管后按原任务核对。
- [peer319.py](../../workhub-bootstrap/src/test/peer319.py) 是独立测试对端。普通回环场景可发送模拟回调，租户场景拒绝订阅以验证轮询补偿。

**生产接入另行评审。** 需明确获准的对端、技能和可传字段，设计生产监听与网络隔离、证书信任、密钥托管和轮换，验证真实对端的任务历史、幂等和取消语义，完成存量迁移、容量、恢复与回退演练。当前回环适配器和演示技能不支持直接替换为生产地址。停用时先停止新增派发，核对在途消息、回执与订阅，再按[停用与回退](协作工具与恢复.md#停用与回退)处理。

## 7. 数字员工直连（REQ-79894896）

### 7.1 与试点通道的分工

数字员工服务是正式的对外通道，试点通道保持原样。两者协议相同，记录互不引用：数字员工服务不建协作事项，试点事项也不会变成员工任务。

| 项目 | 试点通道（#319） | 数字员工服务 |
| --- | --- | --- |
| 监听 | 独立监听器，只接受回环地址 | 门户主端口上的 `/a2a/**`，内网可达 |
| 身份 | 宿主注入的连接与身份 | 员工的 A2A 设置页上签发的调用凭据 |
| 处理 | 固定的核对器，不启动数字员工 | 启动数字员工的一轮执行 |
| 记录 | `pm_collab_*`：连接、事项、执行、成果版本 | `pm_a2a_*`：服务、技能、凭据、任务、委派、事件 |
| 发起出站 | 具备权限的人员，治理开启时先审批 | 数字员工在允许的轮次里调用内部工具 |

开关是 `workhub.collaboration.enabled`、`workhub.collaboration.a2a`，以及本需求新增的 `workhub.collaboration.a2aPublic`（对外入口）和 `workhub.collaboration.a2aDelegation`（员工委派），默认全部关闭。部署说明见[对接规范第 15 章](WorkHub-A2A对外对接规范.md#15-数字员工服务的部署与启用)。

员工归属人和持有 `agent:manage` 的管理员可查看与管理本员工的 A2A 服务。委派按员工归集，可能包含其他会话的结果。平台数字员工的普通使用者不能查询或操作这些委派，平台任务轮次也不能使用这五个内部工具。

### 7.2 入口与鉴权

`A2aCredentialAuthenticationFilter` 挂在门户的 JWT 过滤器和 MCP 令牌过滤器之后，只处理 `/a2a/**`，这些路径不走门户登录，`/a2a/**` 也不参与跨域。

1. 对外入口开关关闭时一律 404，不区分服务是否存在。
2. 来源地址不在白名单时 403。白名单留空时不限制，回环地址始终放行。
3. 入口并发按单个实例计，默认 20，占满时立即 429。
4. Agent Card 公开。其余接口要求 `Authorization: Bearer wh_a2a_…`，凭据只保存 SHA-256，缺失、错误、过期或已吊销都是 401。
5. 按凭据限流：5 个并发，超出立即 429；每秒 10 个请求，超出最多等 1.2 秒。名额记在 `pm_a2a_slot`，多实例共享。
6. 鉴权通过后把调用方写进安全上下文，角色 `ROLE_A2A`。路由在 `A2aProtocolController` 里按原始路径解析，版本、内容类型、报文大小和阻塞等待都在这里校验。

每个入口请求写一行审计日志（`logs/a2a-audit.jsonl`），只有凭据名、服务码、方法、操作名、状态码、耗时、来源地址和原因代码，不含凭据明文和报文正文。同一分钟被拒绝或限流超过 30 次时打告警日志。

### 7.3 入站任务怎么执行

入站任务不建协作事项。`A2aTasks.accept` 在一个事务里复核凭据和服务、校验报文、按「服务、凭据、消息号」幂等、检查每日配额和员工是否可用，然后以服务的经办人和范围调用 `startPatrolTurn`，为员工新开一个来源为 `A2A_TASK` 的会话并排入一轮。之后走普通的轮次管线，只在下面几处加了边界：

| 环节 | 做法 |
| --- | --- |
| 入队准入 | `AgentWorkbenchService.enqueueScoped` 对 `A2A_TASK` 会话调用 `validateDispatch`：按会话的来源标识找到任务，核对任务未结束、服务启用中、员工、范围和发起人与轮次一致，并且是首轮或待重试状态。准入按任务校验，不要求经办人是员工的归属人 |
| 执行中复核 | `AgentAccessService.requireRunAuthorization` 调用 `delegated`，与受控协作轮次、组织任务轮次的例外并列：A2A 任务轮次不要求发起人是员工的归属人，改为按任务与服务准入。任务已结束、服务已停用或范围被改时拒绝，本轮按失败收尾 |
| 工具 | `McpRuntimeService` 在列出和调用工具时，都取当前轮次权限与服务放行清单的交集。清单在保存和开启时校验，只能选存在且只读的非内部工具，默认为空。任务结束或服务停用后不再放行工具 |
| 记忆 | `AgentMemoryPolicy` 对 `A2A_TASK` 和 `A2A_REPORT` 两种来源一律返回 `NONE`，不读也不写员工的长期记忆 |
| 结果 | `AgentTurnHooks` 在轮次结束后调用 `afterTurn` 收尾。文本回复脱敏后保存，超过 256 KiB 截断。结构化任务从回复里取出 JSON 对象，按输出约定校验，不通过时另开会话自动重试一轮，最多一次 |
| 收尾兜底 | `AgentExecutionCoordinator.tick` 每个周期调用 `reconcile`：超过时限的任务请求取消并记 `TIMEOUT`；运行已到终态而任务没收尾的补收尾；服务停用后在途的任务记 `SERVICE_DISABLED`。行锁加状态条件保证重复触发只生效一次 |
| 取消 | 与 `AgentMapper.requestCancel` 同一口径：未领取的轮次直接取消，执行中的置为取消中。运行先一步完成时任务照常交付成果，另记一条 `CANCEL_LOST` 事件 |
| 员工停用 | `AgentWorkbenchService.setEnabled(false)` 调用 `agentDisabled`，服务自动停用并留事件和审计。读和更新在同一个新事务里完成，避免和调用方的外层事务互相等锁 |

状态只有 `SUBMITTED`、`WORKING`、`COMPLETED`、`FAILED`、`CANCELED` 五种，后三种是终态。收尾之前任务停在 `SUBMITTED`，对外按运行的实际状态显示为 `WORKING`。失败原因只有 `RUN_FAILED`、`EMPTY_RESULT`、`INVALID_RESULT`、`TIMEOUT`、`SERVICE_DISABLED`，错误详情不对外返回。每次状态变化写一条只追加的 `pm_a2a_event`。

### 7.4 验证范围

入站侧的协议、受理、执行边界、结果、取消和故障收尾由单元测试覆盖：`A2aEntryTest`（入口与协议）、`A2aTasksTest`（H2 上跑真实的轮次管线）、`A2aServicesTest`（服务、技能、凭据、卡片）、`A2aMigrationTest`、`A2aPropertiesTest`、`JsonSchemaValidatorTest`、`SecurityConfigTest`（安全链）。真实 MySQL 上的迁移执行、跨机器联调和真实模型的输出稳定性尚未验证。

## 8. 代码导航

| 关注点 | 阅读入口 |
| --- | --- |
| 门户与权限 | [连接管理](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/agent/PeerController.java)、[远程执行](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/agent/RemoteAttemptController.java)、[团队授权](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/CollaborationAccess.java) |
| 连接、审批与执行 | [PeerRegistry](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/PeerRegistry.java)、[Governance](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/Governance.java)、[QuotaLedger](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/QuotaLedger.java) |
| 协议与双向映射 | [EvidenceProtocol](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/EvidenceProtocol.java)、[EvidenceEndpoint](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/EvidenceEndpoint.java) |
| 回调、轮询与流量 | [PeerCallbacks](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/PeerCallbacks.java)、[PeerTraffic](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/PeerTraffic.java) |
| 数字员工服务的入口 | [A2aCredentialAuthenticationFilter](../../workhub-controller/src/main/java/cn/aslight/workhub/security/A2aCredentialAuthenticationFilter.java)、[A2aProtocolController](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/agent/A2aProtocolController.java)、[A2aServiceController](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/agent/A2aServiceController.java)、[A2aTraffic](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/A2aTraffic.java) |
| 数字员工服务的受理与执行 | [A2aTasks](../../workhub-service/src/main/java/cn/aslight/workhub/service/agent/A2aTasks.java)、[A2aServices](../../workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/A2aServices.java)、[A2aStore](../../workhub-dao/src/main/java/cn/aslight/workhub/dao/collaboration/A2aStore.java)、[A2a](../../workhub-model/src/main/java/cn/aslight/workhub/model/collaboration/A2a.java) |
| 前端工作台 | `workhub-web/src/views/agent/` 下的 `CollaborationControls.vue`、`CollaborationSetup.vue`、`CollaborationView.vue` |
