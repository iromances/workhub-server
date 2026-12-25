# WorkHub A2A 对接规范

**本文面向需要通过 A2A 协议与 WorkHub 对接的外部团队。** WorkHub 按 [A2A v1.0.0 规范](https://a2a-protocol.org/v1.0.0/specification/)的 HTTP+JSON 绑定提供服务，并在报文格式、技能范围和访问地址上附加了限制。调用 WorkHub 的客户端按第 4～8 章实现，接收 WorkHub 委派的对端服务按第 9 章实现。

整理基线为 `workhub-server` `main@676290b1`（2026-12-24）。内容依据源码和仓库内既有测试的断言，整理时没有重新运行联调。

> **当前是隔离验证版，不是可直接对外的生产接口。** 访问地址只限本机回环，技能只有合成的材料完整性核对，入站任务不会启动数字员工执行。本文可用于开发客户端和对端服务，并在隔离环境联调。正式对接前 WorkHub 侧还要完成第 10 章所列事项。

## 1. 现状与适用范围

| 限制 | 当前行为 | 对对接方的影响 |
| --- | --- | --- |
| 地址 | 只接受 `127.0.0.1` 回环地址，端口须大于 1024。监听入口不随服务启动自动开启 | 跨机器无法访问，联调须与 WorkHub 同机部署 |
| 技能 | 只有 `check-evidence`，`inputRef` 只能是 `demo-` 加 1～12 位数字 | 只能提交合成材料的完整性核对，不能传真实业务数据 |
| 处理 | 结果由固定的集合差计算得出，入站任务不会启动数字员工执行 | 返回值不代表数字员工已处理 |
| 能力 | 不支持流式、主动推送、扩展卡片、多轮对话、文本和文件 | 只能使用第 2.2 节列出的操作 |
| 开关 | 协作与 A2A 开关默认关闭 | 需 WorkHub 侧开启后才能访问 |
| 验证 | 仅在隔离环境用独立测试对端和合成数据验证过双向收发 | 生产网络、第三方 Agent 和 SDK 的兼容性未验证 |

**与其他方式的关系。** WorkHub 内部的派工和复查由平台自身完成，数字员工调用 WorkHub 能力走 MCP。A2A 只用于与独立部署的对端交换任务和成果。

下文把对接方的系统称为**对端**，把 WorkHub 登记的一条连接称为**连接**，把 WorkHub 签发给调用方的一组凭据称为**身份**。

## 2. 协议概览

### 2.1 基本约定

- 传输：HTTP/1.1 + JSON，编码 UTF-8。配置了租户的连接必须使用 HTTPS。
- 媒体类型：请求和响应均为 `application/a2a+json`，响应头固定返回该类型。
- 版本：每个请求都带 `A2A-Version: 1.0`。
- 字段名使用 camelCase，枚举值使用大写形式。

### 2.2 操作支持情况

| 操作 | 路径 | 调用 WorkHub | WorkHub 调用对端 |
| --- | --- | --- | --- |
| 获取 Agent Card | `GET /.well-known/agent-card.json` | 支持，需认证 | 支持，核验和派发前读取 |
| 发送消息 | `POST /message:send` | 支持，只受理新任务 | 支持 |
| 流式发送 | `POST /message:stream` | 不支持 | 不使用 |
| 查询任务 | `GET /tasks/{id}` | 支持 | 支持 |
| 任务历史 | `GET /tasks/{id}?historyLength=100` | 不支持 | 用于找回未确认的发送 |
| 任务列表 | `GET /tasks` | 支持，翻页方式受限 | 不使用 |
| 取消任务 | `POST /tasks/{id}:cancel` | 支持 | 支持 |
| 订阅更新 | `POST /tasks/{id}:subscribe` | 不支持 | 不使用 |
| 推送配置 | `POST /tasks/{id}/pushNotificationConfigs` | 不支持 | 仅对端声明支持时尝试 |
| 扩展卡片 | `GET /extendedAgentCard` | 不支持 | 不使用 |

调用 WorkHub 时，标为“不支持”的路径统一返回 `501 UNSUPPORTED_OPERATION`。

### 2.3 与 A2A v1.0.0 规范的差异

使用官方 SDK 前请逐项确认，必要时自行拼装请求。

- `Content-Type` 必须精确等于 `application/a2a+json`。带 `charset` 参数或使用 `application/json` 都会被拒绝。
- 版本只认请求头 `A2A-Version: 1.0`。不支持用查询参数传版本，`1.0.0`、`0.3` 和空值都按不支持处理。
- Agent Card 接口需要认证，不是公开地址。卡片用 `securityRequirements` 表达安全要求，规范示例中该字段名为 `security`。
- Part 只能含 `data` 一个键。按规范示例附带 `mediaType`，或使用文本、文件 Part，都会被拒绝。
- `message` 不能带 `taskId` 和 `contextId`，因此不能续接已有任务或上下文。
- 发送消息只返回 `task`，不返回直接回复的 `message`。Task 不含 `history`、`status.timestamp` 和 `metadata`。
- 任务列表只接受 `pageSize=1` 和 `pageToken` 两个查询参数。
- 对已结束的任务再次取消返回 409，而不是幂等成功。
- 租户标识通过 `A2A-Tenant` 请求头传递。这是 WorkHub 的连接约定，规范的 HTTP+JSON 绑定只登记了 `A2A-Version` 和 `A2A-Extensions` 两个请求头。

## 3. 接入准备

### 3.1 对接方提供

| 项目 | 说明 |
| --- | --- |
| 对端地址 | 形如 `http://127.0.0.1:<端口>`，不带路径、查询串和末尾斜杠，端口大于 1024 |
| Agent Card | 对端地址下提供第 9.1 节要求的卡片。只调用 WorkHub、不接单的对端也要提供，核验连接时必须读取 |
| 访问令牌 | WorkHub 访问对端时使用的 Bearer 令牌，不超过 512 字符 |
| 主体名 | 对端在连接中的身份名称，不超过 100 字符 |
| 方向 | `IN` 只调用 WorkHub，`OUT` 只接收 WorkHub 委派，`BOTH` 双向 |
| 租户标识 | 可选。填写后必须使用 HTTPS，格式为 1～64 位字母、数字、下划线或连字符 |
| 有效期 | 连接的有效截止时间 |

### 3.2 WorkHub 提供

| 项目 | 说明 |
| --- | --- |
| 入站地址 | `http://127.0.0.1:<端口>`，端口大于 1024 |
| 调用令牌 | 调用 WorkHub 时使用的 Bearer 令牌，带有效期。每个令牌对应一个身份，任务按身份隔离 |
| 租户要求 | 需要时提供租户标识，请求须改走 HTTPS |
| 约定检查项 | 该身份可以提交的 `checkKeys` 范围 |

### 3.3 WorkHub 侧的启用步骤

以下步骤由 WorkHub 侧完成。第 2～4 步由管理员在「数字员工 → 协作工作台」操作，其余步骤由宿主配置。

1. 开启协作与 A2A 开关。
2. 登记连接。新连接默认暂停。
3. 核验。读取对端 Agent Card，逐项比对协议、地址、租户、技能和认证方式。
4. 启用连接。
5. 为对接身份指定令牌、有效期和绑定的本地事项。绑定决定任务在 WorkHub 内的归属和结果的去向。

### 3.4 变更规则

- **凭据轮换**不改变身份。新令牌生效后旧令牌立即返回 401，已创建的任务仍可查询。
- **卡片、地址或方向变化**，以及连接因连续失败被暂停后，都要重新核验，并由另一名管理员复核后才恢复。对端应保持卡片内容和字段顺序稳定。
- **有未决任务**时不能切换地址或方向。
- **更换主体或租户**需要新建连接，不能在原连接上替换。

## 4. 调用 WorkHub：公共约定

### 4.1 请求头

| 请求头 | 必填 | 说明 |
| --- | --- | --- |
| `Authorization` | 是 | `Bearer <令牌>` |
| `A2A-Version` | 是 | 固定 `1.0` |
| `A2A-Tenant` | 条件 | 连接配置了租户时必须发送且只能有一个，值须与租户标识一致。未配置租户时不能发送 |
| `Content-Type` | POST 必填 | 精确的 `application/a2a+json` |
| `Accept` | 否 | WorkHub 不校验，建议 `application/a2a+json` |
| `A2A-Extensions` | 否 | 不处理，卡片未声明任何扩展 |

WorkHub 依次检查并发名额、令牌、版本和租户，再处理路径和报文。排在前面的检查不通过时，直接返回对应的错误。

### 4.2 限额

| 项目 | 限制 |
| --- | --- |
| 请求体 | 不超过 1 MiB（1,048,576 字节） |
| 响应体 | 不超过 1 MiB |
| 入口并发 | 一个监听入口同时最多处理 5 个请求，多出的请求立即返回 429 |
| 连接流量 | 每个连接最多 5 个并发请求，并发已满时立即返回 429。每秒最多 10 个新请求，达到速率上限时请求最多等待约 1.2 秒，仍无名额则返回 429 |
| 来源地址 | 必须是回环地址 |

### 4.3 错误响应

错误响应的 HTTP 状态码与 `error.code` 相同。`error.message` 与 `details[].reason` 是同一个错误原因代码。

```json
{
  "error": {
    "code": 404,
    "status": "NOT_FOUND",
    "message": "TASK_NOT_FOUND",
    "details": [
      {
        "@type": "type.googleapis.com/google.rpc.ErrorInfo",
        "domain": "a2a-protocol.org",
        "reason": "TASK_NOT_FOUND"
      }
    ]
  }
}
```

| HTTP | `status` | `message` | 含义 |
| --- | --- | --- | --- |
| 400 | `INVALID_ARGUMENT` | `VERSION_NOT_SUPPORTED` | `A2A-Version` 不是 `1.0` |
| 400 | `INVALID_ARGUMENT` | `CONTENT_TYPE_NOT_SUPPORTED` | POST 的 `Content-Type` 不是 `application/a2a+json` |
| 400 | `INVALID_ARGUMENT` | `REQUEST_REJECTED` | 报文不符合第 6 节的约束，HTTP 方法不匹配，或翻页游标无效 |
| 400 | `INVALID_ARGUMENT` | `INVALID_REQUEST` | JSON 无法解析，或字段类型无法映射 |
| 401 | `UNAUTHENTICATED` | `REQUEST_REJECTED` | 令牌缺失、错误或已过期 |
| 403 | `PERMISSION_DENIED` | `REQUEST_REJECTED` | 来源地址或租户头不符，连接未启用，绑定的本地事项已关闭，检查项超出约定范围 |
| 404 | `NOT_FOUND` | `TASK_NOT_FOUND` | 任务不存在，或不属于当前身份 |
| 409 | `FAILED_PRECONDITION` | `MESSAGE_CONFLICT` | 同一 `messageId` 的内容与首次不同，或 WorkHub 侧已无法承接该任务 |
| 409 | `FAILED_PRECONDITION` | `TASK_NOT_CANCELABLE` | 对已结束的任务再次取消 |
| 413 | `RESOURCE_EXHAUSTED` | `REQUEST_REJECTED` | 请求体超过 1 MiB |
| 413 | `RESOURCE_EXHAUSTED` | `RESPONSE_TOO_LARGE` | 响应体超过 1 MiB |
| 429 | `RESOURCE_EXHAUSTED` | `RATE_LIMITED` | 入口并发已满 |
| 429 | `RESOURCE_EXHAUSTED` | `REQUEST_REJECTED` | 连接的并发或速率达到上限 |
| 501 | `UNIMPLEMENTED` | `UNSUPPORTED_OPERATION` | 路径或查询参数不受支持，任务号格式不符 |
| 503 | `UNAVAILABLE` | `REQUEST_REJECTED` | WorkHub 的协作能力未开启 |
| 503 | `UNAVAILABLE` | `SERVICE_UNAVAILABLE` | 处理被中断或存储暂不可用，可稍后重试 |

## 5. 获取 Agent Card

```http
GET /.well-known/agent-card.json HTTP/1.1
Host: 127.0.0.1:<端口>
Authorization: Bearer <令牌>
A2A-Version: 1.0
```

响应为 200，示例如下。配置了租户时，`supportedInterfaces[0]` 增加 `tenant` 字段，`url` 以 `https://` 开头。

```json
{
  "name": "WorkHub Evidence",
  "version": "1.0",
  "description": "合成材料完整性核对",
  "supportedInterfaces": [
    {
      "url": "http://127.0.0.1:<端口>",
      "protocolVersion": "1.0",
      "protocolBinding": "HTTP+JSON"
    }
  ],
  "securitySchemes": {
    "auth": { "httpAuthSecurityScheme": { "scheme": "bearer" } }
  },
  "securityRequirements": [{ "schemes": { "auth": [] } }],
  "capabilities": {
    "streaming": false,
    "pushNotifications": false,
    "extendedAgentCard": false
  },
  "defaultInputModes": ["application/json"],
  "defaultOutputModes": ["application/json"],
  "skills": [
    {
      "id": "check-evidence",
      "name": "材料核对",
      "description": "仅比较合成检查项",
      "tags": ["demo"]
    }
  ]
}
```

卡片没有设置 `Cache-Control`、`ETag` 等缓存头，嵌套对象的字段顺序不固定。客户端不要依赖字段顺序，每次使用前重新获取。

## 6. 提交核对任务

```http
POST /message:send HTTP/1.1
Host: 127.0.0.1:<端口>
Authorization: Bearer <令牌>
A2A-Version: 1.0
Content-Type: application/a2a+json

{
  "message": {
    "messageId": "42584417-02c5-458c-87e6-7ef86149b4ba",
    "role": "ROLE_USER",
    "parts": [
      {
        "data": {
          "skill": "check-evidence",
          "inputRef": "demo-7",
          "checkKeys": ["SOURCE", "FINAL_STATE"],
          "observedKeys": ["SOURCE"]
        }
      }
    ]
  },
  "configuration": { "returnImmediately": true }
}
```

### 6.1 字段约束

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `message.messageId` | 是 | 非空，不超过 100 字符。同一身份内的去重键，建议使用 UUID |
| `message.role` | 是 | 固定 `ROLE_USER` |
| `message.parts` | 是 | 恰好 1 个元素 |
| `message.parts[0]` | 是 | 只含 `data` 一个键，不能带 `text`、`mediaType`、`metadata`、`kind` |
| `message.taskId`、`message.contextId` | 禁止 | 出现即拒绝，值为 `null` 也算出现 |
| `data.skill` | 是 | 固定 `check-evidence` |
| `data.inputRef` | 是 | 匹配 `demo-[0-9]{1,12}` |
| `data.checkKeys` | 是 | 1～100 个，互不重复，每项匹配 `[A-Z_]{1,32}`，且在约定检查项范围内 |
| `data.observedKeys` | 是 | 无重复，每一项都在 `checkKeys` 中，可以是空数组 |
| `configuration.returnImmediately` | 否 | 默认 `false` |
| `configuration` 的其他字段 | 否 | 忽略。携带推送配置不会生效 |

只发送上表列出的字段。`checkKeys` 表示应具备的检查项，`observedKeys` 表示已具备的检查项，返回的 `missing` 是二者的差集。

### 6.2 响应

响应为 200，只包含 `task`。

```json
{
  "task": {
    "id": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
    "contextId": "0ab19d11-9d41-4984-9c62-31c276ba1822",
    "status": { "state": "TASK_STATE_COMPLETED" },
    "artifacts": [
      {
        "artifactId": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
        "parts": [{ "data": { "inputRef": "demo-7", "missing": ["FINAL_STATE"] } }]
      }
    ]
  }
}
```

- `task.id` 是小写 UUID，后续查询和取消必须原样使用。
- `contextId` 由 WorkHub 为每个任务新生成。
- `artifactId` 与 `task.id` 相同。`missing` 按 `checkKeys` 的顺序列出。

**`returnImmediately` 决定返回时机。** 默认或为 `false` 时，WorkHub 计算完毕后直接返回 `TASK_STATE_COMPLETED` 和成果。为 `true` 时立即返回 `TASK_STATE_SUBMITTED`，此时没有 `artifacts`，需要再查询任务。

**受理后 WorkHub 做什么。** WorkHub 记录任务及结果。如果为该身份启用了入站承接，还会在绑定的本地事项下生成一条 `REMOTE_CHECK` 子事项，镜像任务的状态和结果，供 WorkHub 侧人员复查。这一过程不启动数字员工。

### 6.3 幂等与重放

去重范围是连接、方向、身份和 `messageId`。同一身份重发同一 `messageId` 时：

- 内容与首次相同，返回已有任务的当前状态，可能是 `TASK_STATE_COMPLETED` 或 `TASK_STATE_CANCELED`，不会新建任务。
- 内容与首次不同，返回 `409 MESSAGE_CONFLICT`。

内容比较针对解析后的整个请求体，字段的顺序也参与比较。请求超时或结果未知时，请保存并原样重发首次的请求体，不要重新生成报文。

## 7. 任务操作

### 7.1 任务状态

WorkHub 的入站服务只会产生三种状态。

| 状态 | 含义 |
| --- | --- |
| `TASK_STATE_SUBMITTED` | 已受理，尚未计算。仅在 `returnImmediately=true` 时出现 |
| `TASK_STATE_COMPLETED` | 已完成，`artifacts` 中带成果 |
| `TASK_STATE_CANCELED` | 已取消 |

### 7.2 查询任务

```http
GET /tasks/{id} HTTP/1.1
Authorization: Bearer <令牌>
A2A-Version: 1.0
```

响应为 200，响应体是 Task 对象本身，不包在 `task` 字段里。

- **查询即完成。** 对 `TASK_STATE_SUBMITTED` 的任务，查询会触发计算并直接返回 `TASK_STATE_COMPLETED`。需要取消时应在查询之前发起。
- 任务不属于当前身份时返回 404，不区分“不存在”和“无权访问”。
- 不支持 `historyLength` 等查询参数，带上会返回 501。
- 任务号含大写字母或长度不符时返回 501，而不是 404。

### 7.3 任务列表

```http
GET /tasks HTTP/1.1
GET /tasks?pageSize=1 HTTP/1.1
GET /tasks?pageSize=1&pageToken=<nextPageToken> HTTP/1.1
```

- 只返回当前身份的任务，按最近更新时间倒序。
- 不带查询参数时每页最多 20 条。要翻页，须改用 `pageSize=1`，此后每页 1 条。
- 除上述两个参数外都不支持，包括 `contextId`、`status` 和其他 `pageSize` 取值。
- 已完成的任务在列表中同样带 `artifacts`。
- 翻页期间如果有任务状态变化，顺序可能变化。

```json
{
  "tasks": [
    {
      "id": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
      "contextId": "0ab19d11-9d41-4984-9c62-31c276ba1822",
      "status": { "state": "TASK_STATE_COMPLETED" },
      "artifacts": [
        {
          "artifactId": "a8700fbf-9db1-49ac-9a7a-09effa113c90",
          "parts": [{ "data": { "inputRef": "demo-7", "missing": ["FINAL_STATE"] } }]
        }
      ]
    }
  ],
  "totalSize": 2,
  "pageSize": 1,
  "nextPageToken": "a8700fbf-9db1-49ac-9a7a-09effa113c90"
}
```

`nextPageToken` 是本页最后一条任务的任务号，没有下一页时为空字符串 `""`。

### 7.4 取消任务

```http
POST /tasks/{id}:cancel HTTP/1.1
Authorization: Bearer <令牌>
A2A-Version: 1.0
Content-Type: application/a2a+json

{}
```

- 请求体可以为空对象，内容不参与处理。`Content-Type` 仍然必填。
- 任务处于 `TASK_STATE_SUBMITTED` 时返回 `TASK_STATE_CANCELED`。
- 任务已是 `TASK_STATE_COMPLETED` 或 `TASK_STATE_CANCELED` 时返回 `409 TASK_NOT_CANCELABLE`。

## 8. 客户端实现要点

### 8.1 实现清单

1. 每个请求带 `Authorization` 和 `A2A-Version`，POST 另带精确的 `Content-Type`。
2. 为每个新任务生成 `messageId`，连同原始请求体一起保存。超时或结果未知时原样重发。
3. 使用 `returnImmediately=true` 时轮询 `GET /tasks/{id}`。当前实现查询一次即得终态。
4. 不对 4xx 自动重试。收到 429 时退避后再试，收到 `503 SERVICE_UNAVAILABLE` 时稍后重试。
5. 收到 401 时联系 WorkHub 轮换令牌，不要反复重试。
6. 只发送本文列出的字段，不依赖响应中的字段顺序。

### 8.2 常见问题

| 现象 | 原因 |
| --- | --- |
| 400 `CONTENT_TYPE_NOT_SUPPORTED` | `Content-Type` 带了 `charset`，或使用了 `application/json` |
| 400 `VERSION_NOT_SUPPORTED` | 缺少 `A2A-Version`，或值不是 `1.0` |
| 400 `REQUEST_REJECTED` | Part 带了 `data` 以外的键，`message` 带了 `taskId` 或 `contextId`，`observedKeys` 越出 `checkKeys` |
| 401 | 令牌错误或已过期，令牌已轮换 |
| 403 | 发送了不该发的 `A2A-Tenant`，或缺少应发的 `A2A-Tenant`；连接未启用；检查项超出约定范围 |
| 404 | 用别的身份的令牌查询任务，或任务号写错 |
| 409 `MESSAGE_CONFLICT` | 复用了 `messageId` 但报文内容有变化 |
| 501 | 路径拼写不符，带了不支持的查询参数，或任务号含大写字母 |
| 429 | 并发超过 5，或每秒请求数超过 10 |

### 8.3 最小示例

以下示例只依赖 Python 标准库，流程改编自 WorkHub 仓库内测试对端的客户端。

```python
import json, urllib.request, urllib.error, uuid

BASE = "http://127.0.0.1:18080"   # WorkHub 提供的入站地址
TOKEN = "<WorkHub 签发的令牌>"

def call(path, body=None):
    headers = {"Authorization": "Bearer " + TOKEN, "A2A-Version": "1.0"}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/a2a+json"
    req = urllib.request.Request(BASE + path, headers=headers, data=data)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=5) as resp:
            return resp.status, json.load(resp)
    except urllib.error.HTTPError as err:
        return err.code, json.load(err)

# 1) 读取 Agent Card
call("/.well-known/agent-card.json")

# 2) 提交任务，默认阻塞模式，直接拿到结果
request = {"message": {
    "messageId": str(uuid.uuid4()),
    "role": "ROLE_USER",
    "parts": [{"data": {"skill": "check-evidence", "inputRef": "demo-7",
                        "checkKeys": ["SOURCE", "FINAL_STATE"], "observedKeys": ["SOURCE"]}}],
}}
status, reply = call("/message:send", request)
task = reply["task"]   # TASK_STATE_COMPLETED
missing = task["artifacts"][0]["parts"][0]["data"]["missing"]   # ["FINAL_STATE"]

# 3) 超时后用同一报文原样重发，取回同一个任务
status, again = call("/message:send", request)
assert again["task"]["id"] == task["id"]

# 4) 立即返回模式：先得到 SUBMITTED，再查询；需要取消时在查询之前调用
request["message"]["messageId"] = str(uuid.uuid4())
request["configuration"] = {"returnImmediately": True}
status, reply = call("/message:send", request)
path = "/tasks/" + reply["task"]["id"]   # TASK_STATE_SUBMITTED
status, done = call(path)                # TASK_STATE_COMPLETED
```

取消未结束的任务时调用 `call(path + ":cancel", {})`。

## 9. 接收 WorkHub 委派

WorkHub 的人员在协作工作台把一条 `REMOTE_CHECK` 事项委派给对端，对端独立处理后返回成果。当前只允许具备权限的人员发起，数字员工不能自行发起 A2A 委派。

```mermaid
sequenceDiagram
    participant W as WorkHub
    participant P as 对端
    W->>P: GET /.well-known/agent-card.json（核验）
    W->>P: POST /message:send（M1，returnImmediately=true）
    P-->>W: Task T1：TASK_STATE_INPUT_REQUIRED
    W->>P: POST /message:send（M2，带 taskId=T1 和 contextId）
    P-->>W: T1：TASK_STATE_COMPLETED，带成果
    Note over W: 人员复查后退回 V1
    W->>P: POST /message:send（M3，带 contextId 和 referenceTaskIds=[T1]）
    P-->>W: 新任务 T2：TASK_STATE_COMPLETED
```

**区分补充输入和退回重做。** 任务等待输入时，补交的消息带原 `taskId` 和 `contextId`，对端在原任务上继续。任务已结束时，新一轮消息沿用 `contextId`，用 `referenceTaskIds` 指向原任务，不带 `taskId`，由对端分配新任务号。

### 9.1 对端 Agent Card

连接启用前，WorkHub 会读取 `GET <对端地址>/.well-known/agent-card.json` 并逐项检查。任一项不符，连接不能启用。只调用 WorkHub、不接单的对端同样要提供。

| 检查项 | 要求 |
| --- | --- |
| 响应 | 200 + JSON，接受 `Authorization: Bearer <访问令牌>` |
| `supportedInterfaces` | 恰好 1 项 |
| `supportedInterfaces[0].protocolBinding` | `HTTP+JSON` |
| `supportedInterfaces[0].protocolVersion` | `1.0` |
| `supportedInterfaces[0].url` | 与登记的对端地址完全相同 |
| `supportedInterfaces[0].tenant` | 等于连接的租户标识。未配置租户时该字段须为空或不出现 |
| 卡片顶层 `tenant` | 不能出现 |
| `skills` | 恰好 1 项，`id` 为 `check-evidence` |
| `securitySchemes.auth.httpAuthSecurityScheme.scheme` | `bearer`，不区分大小写 |
| `version` | 建议使用 `1.0` 这类数字版本号，否则记为未标明 |

WorkHub 保存卡片的摘要。摘要按解析后的 JSON 计算，字段顺序不同也会导致摘要不同。派发和补交材料前 WorkHub 都会重新读取卡片，摘要与保存值不一致时不发送。因此对端卡片的内容和字段顺序都必须稳定，变更前先与 WorkHub 侧约定重新核验。

### 9.2 WorkHub 发出的请求

| 项目 | 行为 |
| --- | --- |
| 请求头 | `A2A-Version: 1.0`、`Accept: application/a2a+json`、`Authorization: Bearer <访问令牌>`。配置了租户时另带 `A2A-Tenant`，POST 另带 `Content-Type: application/a2a+json` |
| 超时 | 建连 3 秒，单次请求 15 秒 |
| 重定向与代理 | 不跟随重定向，不使用代理 |
| 响应 | 必须是 200，请求和响应都不超过 1 MiB。其他状态码、超时和无法解析的响应都按通信失败处理 |
| 流量 | WorkHub 对每个连接最多同时发起 5 个请求，每秒最多发起 10 个 |

### 9.3 接收消息

WorkHub 固定使用 `POST /message:send`，并设置 `returnImmediately=true`，要求对端返回 `task`。`parts[0].data` 的字段约束与第 6.1 节相同。

```json
{
  "message": {
    "messageId": "42584417-02c5-458c-87e6-7ef86149b4ba",
    "role": "ROLE_USER",
    "parts": [
      {
        "data": {
          "skill": "check-evidence",
          "inputRef": "demo-7",
          "checkKeys": ["SOURCE", "FINAL_STATE"],
          "observedKeys": []
        }
      }
    ]
  },
  "configuration": { "returnImmediately": true }
}
```

首次发送时 `message` 没有 `taskId` 和 `contextId`。后续轮次按下表增加字段，对端按 `taskId` 或 `referenceTaskIds` 找到已有任务。

| 上一任务的状态 | WorkHub 增加的字段 | 对端的响应 |
| --- | --- | --- |
| `TASK_STATE_INPUT_REQUIRED` | `taskId`、`contextId` | 返回原任务，`id` 等于传入的 `taskId`，`contextId` 不变 |
| 已结束 | `contextId`、`referenceTaskIds: [原任务号]`，不带 `taskId` | 分配新任务号，`contextId` 沿用传入值 |

上一任务处于 `SUBMITTED`、`WORKING`、`AUTH_REQUIRED` 等其他未结束状态时，WorkHub 不发起下一轮，对端不会收到消息。

对端返回的 Task 须满足以下要求，否则 WorkHub 记为无效回执。

- `id` 和 `contextId` 匹配 `[A-Za-z0-9_-]{1,128}`。
- `status.state` 取 `TASK_STATE_` 前缀的 `SUBMITTED`、`WORKING`、`INPUT_REQUIRED`、`AUTH_REQUIRED`、`COMPLETED`、`CANCELED`、`REJECTED`、`FAILED` 之一。
- 退回重做时返回的任务号必须是新的。复用已用过的任务号会被拒绝。
- 状态为 `TASK_STATE_COMPLETED` 时，`artifacts` 恰好 1 个，其 `parts` 恰好 1 个，该 part 只含 `data` 一个键。`data` 只含 `inputRef` 和 `missing` 两个键，`inputRef` 等于请求中的值，`missing` 的每一项匹配 `[A-Z_]{1,32}` 且在请求的 `checkKeys` 之内。
- 只返回 `message` 而不返回 `task` 的对端不在支持范围内。

### 9.4 查询和取消

| 请求 | 对端的响应 |
| --- | --- |
| `GET /tasks/{id}` | 200 + Task 对象本身。`id` 等于请求的任务号，`contextId` 与首次回执一致，结构要求同第 9.3 节 |
| `POST /tasks/{id}:cancel`，请求体 `{}` | 200 + Task，状态为终态。无法取消时返回 409，WorkHub 转人工处理 |

### 9.5 保留任务历史

首次发送的响应可能丢失。此时 WorkHub 不会重发，而是由人工提供候选任务号，再调用 `GET /tasks/{id}?historyLength=100` 找回。

- 响应中的 `id` 须等于请求的任务号，`history` 是该任务收到的消息数组。
- 每条消息须包含 `messageId`、`role`、`parts[0].data`，以及原消息带有的 `taskId`、`contextId`。
- WorkHub 取第一条 `messageId` 和完整内容都与自己的记录一致的消息。内容比较针对解析后的整个消息对象，因此对端须把收到的 `message` 原样保存并返回，不增删字段。
- 对端重启后历史也要保留。历史缺失或内容不符时，该次发送只能保持人工核对状态。

### 9.6 回调订阅

回调是可选项。对端卡片声明 `capabilities.pushNotifications` 为 `true`，且 WorkHub 侧提供了回调端口时，WorkHub 才会订阅，否则只轮询。订阅前 WorkHub 会再次读取对端卡片并比对摘要。

WorkHub 发送 `POST /tasks/{taskId}/pushNotificationConfigs`：

```json
{
  "id": "0c1f7b2e-5b1e-4f1b-9a1f-6b6f4c2f4a10",
  "taskId": "<任务号>",
  "url": "http://127.0.0.1:<端口>/callbacks/0c1f7b2e-5b1e-4f1b-9a1f-6b6f4c2f4a10",
  "authentication": { "schemes": ["Bearer"], "credentials": "<一次性密钥>" }
}
```

对端返回 200，且响应的 `id` 和 `taskId` 与请求一致，订阅才算成功。否则 WorkHub 改为只轮询，任务不受影响。

订阅成功后，对端在任务状态变化时向 `url` 发送 POST，带 `Authorization: Bearer <一次性密钥>`，请求体如下。

```json
{
  "statusUpdate": {
    "taskId": "<任务号>",
    "status": { "state": "TASK_STATE_COMPLETED" }
  }
}
```

| WorkHub 的响应 | 含义 |
| --- | --- |
| 204 | 接受，提前回查 |
| 401 | 密钥错误，任务号不符，或订阅已失效 |
| 400 | 报文无法解析 |
| 413 | 请求体超过 1 MiB |

密钥 15 分钟内有效，失效不影响轮询。WorkHub 不保存回调内容，回调只用于提示提前回查，任务状态和成果以 WorkHub 主动查询的结果为准。重复的回调会合并处理。

### 9.7 WorkHub 对回执的处理

| 对端返回的状态 | WorkHub 的处理 |
| --- | --- |
| `TASK_STATE_SUBMITTED`、`TASK_STATE_WORKING` | 保持跟踪，按下面的节奏回查 |
| `TASK_STATE_INPUT_REQUIRED` | 允许人员在原任务上补交材料 |
| `TASK_STATE_AUTH_REQUIRED` | 停止自动处理，由 WorkHub 管理员核实授权。凭据不会写入材料 |
| `TASK_STATE_COMPLETED` | 校验成果后记为成功，生成待复查的成果版本 |
| `TASK_STATE_FAILED`、`TASK_STATE_REJECTED`、`TASK_STATE_CANCELED` | 记为终态，转人工处理 |
| 响应丢失，或回执不符合第 9.3 节 | 记为未知，不自动重发，按第 9.5 节找回 |

**回查节奏。** 未结束的任务在发送约 15 秒后首次回查，之后每次成功回查约 30 秒一次。连续 5 次回查失败，或收到业务拒绝，会停止自动回查并转人工。

**连接暂停。** 连续 5 次通信失败后连接被暂停，恢复需要重新核验并由另一名管理员复核。

**审批。** WorkHub 开启治理时，派发和补交材料要先通过两级审批。等待审批期间不发送业务报文，对端只会感到延迟。

## 10. 正式对接前的待确认事项

以下事项由 WorkHub 侧推进，确认后本文相应章节会更新。在此之前请勿按生产接口设计对接方案。

| 事项 | 当前状况 |
| --- | --- |
| 监听与网络 | 入口只接受回环地址，且不随服务启动自动开启。生产监听方式、网络隔离和 TLS 尚未确定 |
| 身份与凭据 | 令牌由 WorkHub 宿主注入，只保存摘要和有效期。正式的签发、托管和轮换流程尚未确定 |
| 技能与数据 | 只有合成技能 `check-evidence` 和 `demo-` 引用。真实的技能、可传字段和材料格式尚未确定 |
| 与数字员工的衔接 | 入站任务不启动数字员工，结果由合成核对器计算。入站任务如何进入数字员工的执行和复查流程尚未确定 |
| 流式与推送 | WorkHub 入站服务不提供，是否开放尚未确定 |
| 验证范围 | 只验证过隔离环境的双向收发。生产网络、真实业务材料和第三方 Agent 的兼容性尚未验证 |

---

## 附：维护说明

本节供 WorkHub 团队维护本文使用，对外发送时可以删除。

- 行为依据：`EvidenceEndpoint`（入站监听、认证、错误映射）、`EvidenceProtocol`（报文校验、入站任务、出站请求）、`PeerTraffic`（并发与速率）、`PeerCallbacks`（回调与回查）、`PeerRegistry`（连接登记、核验、变更）。路径为 `workhub-service/src/main/java/cn/aslight/workhub/service/collaboration/`。
- 示例依据：`workhub-bootstrap/src/test/peer319.py` 和 `CollaborationMysqlTest` 的 `c12c13c14c15`。
- 设计背景和平台内部流程见 [WorkHub A2A 双向协作方案](WorkHub-A2A双向协作方案.md)。本文只描述对端需要遵守的约定，协议代码变更时两份文档同步更新。
