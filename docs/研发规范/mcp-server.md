# WorkHub MCP 能力总览

WorkHub 通过 `workhub-mcp-server` 模块向 AI 客户端提供受控的运维与诊断能力：目标发现、业务线上下文、只读 SQL、服务状态与日志、服务器目录与文件读取，以及需求、GitLab 同步与系统集成（禅道/Jenkins 只读查询），另有数字员工企微群机器人 markdown 通知（`send_wecom_robot_markdown`，唯一外部消息出口）。所有工具调用经令牌鉴权、策略守卫与审计；本文描述源码已实现的能力，运行环境是否加载以发布后的 `list_mcp_targets` 为准。

模块入口：

- `workhub-mcp-server`：[McpToolRegistry](../../workhub-mcp-server/src/main/java/cn/aslight/workhub/mcp/tool/McpToolRegistry.java)（工具注册）、`security/`（SQL、命令与文件策略及脱敏）、`db/`（数据库诊断与连接复用）、`ssh/`（连接与 SSH 隧道）、`audit/`（审计）
- `workhub-controller`：[McpRuntimeController](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/mcp/McpRuntimeController.java)（运行时端点）、[McpResourceController](../../workhub-controller/src/main/java/cn/aslight/workhub/controller/mcp/McpResourceController.java)（资源维护）、[McpAccessTokenAuthenticationFilter](../../workhub-controller/src/main/java/cn/aslight/workhub/security/McpAccessTokenAuthenticationFilter.java)
- `workhub-service`：`McpRuntimeService`（协议处理）、`McpResourceService`（资源与审计查询）、`McpAccessService`（接入信息）；开放治理相关类见下文[开放认证、授权与风控](#开放认证授权与风控)
- `plugins/workhub-mcp-marketplace`：[私有插件市场壳](../../plugins/workhub-mcp-marketplace/README.md)（不含密钥，只指向统一远程 MCP 地址）

## 接入方式

- 端点：`POST /api/mcp/runtime`，JSON 请求与响应，无状态、不建会话。只接受 `POST`：`GET` 返回 405，其余非 POST 方法没有单独处理（返回 500）；携带 `Origin` 头的请求直接 403，禁止浏览器内直连。
- 协议：同一个端点并存两代 MCP 协议，按请求自动识别，行为见下文[两代协议](#两代协议)。已配置的旧版客户端不需要改配置。
- MCP 鉴权支持四类调用者（REQ-12f7aadf、REQ-dce4da93）。
  1. **内部共享 Token** 由 `workhub.mcp.access-token` 提供，环境变量 `WORKHUB_MCP_ACCESS_TOKEN` 优先。内部系统保留 `workhub-mcp` 身份。服务端也用该密钥签发数字员工轮次凭据。
  2. **数字员工轮次凭据** 使用 `wh_agent_v1_` 前缀，须匹配唯一 `turn`、员工、运行中的 CLI 轮次及有效租约。未配置内部密钥时不接入平台 MCP。
  3. **OAuth 2.1 Access Token**（`wh_at_` 前缀）：员工经浏览器登录授权后由客户端持有，识别到具体员工与角色，按角色授权裁剪工具与数据范围。默认关闭，需管理员在「开放治理」打开总开关。
  4. **个人访问令牌 PAT**（`wh_pat_` 前缀）默认关闭。员工可在「我的 → MCP 令牌」创建和吊销自己的令牌，详见[个人访问令牌](#个人访问令牌)。
  后两类统称「外部调用」。未带或带了无效凭据访问 `/api/mcp/runtime` 返回 `401`，客户端从响应头 `WWW-Authenticate` 的 `Bearer` 质询中读取 `resource_metadata`，据此发现 OAuth 入口。资源维护等其余 `/api/mcp/**` 接口走常规登录认证与相应权限。
- 配置：`workhub.mcp.public-base-url` 为页面展示与 OAuth 对外地址的默认值；页面上配置的「对外访问地址」优先，其次本配置，留空时按请求的协议、主机与端口拼接（兼容内网 `http://IP:端口`，将来换公网 HTTPS 域名只改配置）。`workhub.mcp.oauth.authorize-page-url` 可选，配置后 `/oauth2/authorize` 转到该前端页面，否则由后端直出同源登录授权页。
- 接入信息接口：`GET /api/mcp/access` 需要 `ops:mcp-resource:view` 或 `ops:mcp-resource:manage`，返回 `path`、`publicBaseUrl`、`tokenConfigured`、`token`。内部共享 Token 明文只对持 `ops:mcp-resource:manage` 的操作人返回，其他人得到 `null`。每次返回明文记操作人和 IP。没有生成、写入或轮换该 Token 的接口。`GET /api/mcp/access/plugin-bundle`（登录即可）返回按当前对外地址生成的插件市场文件、各客户端一键链接与命令、开放状态及能力分组清单。这两个接口自 REQ-f9aea9cb 起没有页面调用：「AI 插件与一键接入」页签已于 2026-12-25 下线，连同 REQ-3fc5ff68 的「ZCode 接入」卡片，以及页签里展示内部共享 Token 和各客户端配置片段的折叠区。接口暂未删除，要不要删另行决定；员工接入改用「我的」页面里「MCP 令牌」的「复制 MCP 安装指令」，见[个人访问令牌](#个人访问令牌)。
- 数字员工 CLI 的工具地址默认为 `http://127.0.0.1:{server.port}/api/mcp/runtime`，可用 `workhub.agent.cli-mcp-endpoint` 覆盖。CLI 只接收本轮签名凭据和带 `turn` 的地址。ZCode 通过 `McpRuntimeService.toolNames()` 取得工具名清单。数据库调用另经轮次、业务线、环境及结果脱敏校验。

在「我的 → MCP 令牌」点「复制 MCP 安装指令」，可以把接入地址交给本机 AI 客户端代为写配置（REQ-f9aea9cb）；指令里不带令牌，认证处留占位符，由员工自己填（2026-12-31 起，见[个人访问令牌](#个人访问令牌)）。下表是需要手工配置时的写法，`<地址>` 指 MCP 接入地址。员工应使用个人凭据（MCP 令牌或登录授权），不要使用内部共享 Token。Claude Code 示例中的 `WORKHUB_AUTH_HEADER` 环境变量保存完整的 `Authorization` 请求头，头部值由 `Bearer`、一个空格和访问令牌组成。

| 客户端 | 写法 | 资料来源 | 核对状态 |
| --- | --- | --- | --- |
| ZCode | `~/.zcode/cli/config.json` 的 `mcp.servers.workhub`：`type: http`、`url`、`headers.Authorization` | ZCode 配置指引 | 已核对 |
| Codex | 将访问令牌存入环境变量 `WORKHUB_MCP_TOKEN`。在 `codex mcp add workhub --url <地址>` 命令后追加选项 `--bearer-token-env-var` 及其参数 `WORKHUB_MCP_TOKEN`。也可在 `~/.codex/config.toml` 的 `[mcp_servers.workhub]` 下直接写 `url` 和 `http_headers` 的 `Authorization`，此时令牌明文保存在该文件里 | 本机 `codex-cli 0.80.0` 的 `codex mcp add --help`、官方文档 `developers.openai.com/codex/mcp` | 已核对 |
| Claude Code | `claude mcp add --transport http workhub <地址> --header "$WORKHUB_AUTH_HEADER"` | 官方文档 `code.claude.com/docs/en/mcp` | 已核对 |
| VS Code | `~/.copilot/mcp-config.json` 的 `mcpServers.workhub`：`type: http`、`url`、`headers` | VS Code 官方 MCP 配置参考 | 已核对 |
| Cursor | `~/.cursor/mcp.json` 的 `mcpServers.workhub`：`url`、`headers` | 非官方资料，官方文档访问超时 | 未核对 |
| 其他支持 Streamable HTTP 的客户端 | `mcpServers.workhub`：`type: http`、`url`、`headers` | 与 Claude Code、VS Code 同形 | 不适用 |

「核对」指对照资料核对了配置写法，不等于做过真实连接。真实连接的验证结果记录在 REQ-44953d44 的验证证据目录。

### 个人访问令牌

页面上叫「MCP 令牌」，即个人访问令牌（PAT）。页签原名「个人访问令牌」，2026-12-25 改名（REQ-f9aea9cb）。2026-12-26 起入口从 MCP 管理页移到「我的」，与个人 AI 密钥放在一处（REQ-d3447596）；MCP 管理页不再有任何令牌入口。

管理员在「系统管理 → MCP → 开放治理与风控」打开外部 MCP 总开关和 MCP 令牌开关，在「角色管理 → MCP 授权」勾选所需工具及客户端等级。员工无需工作台查看或 MCP 资源查看权限。「我的」是与「系统管理」平级的顶级菜单，所有登录用户都有（权限 `system:personal-config:view` 由迁移授予全部启用角色）；「系统配置」在系统管理目录下，只有管理员有；没有资源查看权限的员工打开「系统管理 → MCP」时，由前端带到「我的」，没有资格的员工在那里看到空状态。

员工选择用途、客户端等级和期限（默认 30 天，范围 1 至 365 天），创建成功后页面同时给出接入地址和令牌明文，并提供「复制令牌」。点「复制 MCP 安装指令」得到一段给本机 AI 客户端的话，只有接入地址和认证请求头的写法，不含令牌：AI 把配置写好，认证处留占位符 `<YOUR_MCP_KEY>`，并告诉员工改了哪个文件、令牌填在哪一处；员工用「复制令牌」自己填进去，再新开会话验证。不要把令牌贴进对话，对话内容会发给模型服务商并留在会话记录里。2026-12-31 之前指令里带本次创建的令牌明文，已改掉；那之前创建的令牌建议吊销重建。也可以按「接入方式」的客户端配置表手工配置。请使用 HTTPS，不要将令牌写入项目仓库。关闭明文区或离开页面后只能看到前缀。遗失时吊销并重新创建。

安装指令由前端 `buildMcpInstallInstruction` 生成，全文如下。`<接入地址>` 是接口返回的 `mcpEndpoint`。占位符只用 ASCII，原样留在配置里也是合法的请求头值，没填时客户端收到 401。占位符不要用带 password、token 等字样的尖括号写法：外部脱敏会把它当成没闭合的 XML 密钥标签，把文档后面的内容整段抹掉。

```text
请帮我把下面这个 MCP 服务配置到我正在用的 AI 客户端里。

- 服务名：workhub
- 连接方式：Streamable HTTP
- 地址：<接入地址>
- 认证：请求头 Authorization: Bearer <YOUR_MCP_KEY>

要求：
1. 按你所在客户端的 MCP 配置方式写入，例如 ZCode 写在 ~/.zcode/cli/config.json 的 mcp.servers。
2. 令牌我不发给你，也不要向我索要：认证请求头照上面的写，占位符 <YOUR_MCP_KEY> 原样保留，由我自己填。
3. 只写进我这台电脑的客户端配置，不要写进任何项目仓库。
4. 写完告诉我改了哪个文件、令牌填在哪一处。我填好后会新开一个会话，列出 workhub 的工具确认连接。
```

下列接口使用 WorkHub 登录态，用户身份取自认证上下文。

| 请求 | 用途 |
| --- | --- |
| `GET /api/mcp/personal-tokens/context` | 获取有效客户端等级 `clientTiers`、本人历史记录标志 `hasTokens`、开关 `externalMcpEnabled` 和 `patEnabled`、接入地址 `mcpEndpoint`。有有效客户端授权或历史记录即可使用自助面板；都没有时 `clientTiers` 为空数组，「我的」页面里显示空状态。登录即可调用。 |
| `GET /api/mcp/personal-tokens` | 列出本人记录及最近使用时间。开关关闭或失去创建授权后仍可查看并吊销。 |
| `POST /api/mcp/personal-tokens` | 提交 `label`、`clientTier`、`expireDays`，服务端复核开关和角色授权。仅此次返回明文。 |
| `POST /api/mcp/personal-tokens/{id}/revoke` | 普通用户按用户 ID 校验本人归属。保留原有管理员应急吊销能力。 |

仅需自助服务的角色应移除资源查看、资源管理和开放治理权限，核对其他角色的叠加授权。升级不会自动更改已有权限。自助入口在「我的」页面里，与 MCP 管理页分开：保留资源查看权限的账号进入管理界面，其余账号打开 MCP 页时被带到「我的」。

### 接入平台数字分身的运行方式与关联（REQ-f28567e3）

经接口建立的数字分身一律由 WorkHub 服务器运行，已不再提供本地运行：WorkHub 常驻，发心跳、接单、用数字员工跑、把结果交回群里，员工电脑开不开机都不影响。`POST /api/agent/integration/agents` 不再接受 `runMode = LOCAL`（传了返回 400），存量 `LOCAL` 绑定已由迁移 `V20261225_030000` 改成 `SERVER`。

本地 Agent（以及平台内、平台外的其他 Agent）不再单独绑定，而是与云端分身建立**关联**：通过「创建并关联」或「创建之后补关联」拿到一张关联凭据，之后用 `/api/agent/peer` 与云端分身直连，可以把活交给云端分身，也可以双向传消息。对方 Agent 背后是谁，就以谁的身份行事：权限跟这个人走，受云端分身归属人的权限封顶；背后的人没有 WorkHub 账号时建立关联会被拒，要先开通。关联不是必须的，云端分身单独就能用。

已实现并合入 `main`（截至 2026-12-25 还没有发布，运行实例上看不到）：

| 接口 | 用途 |
| --- | --- |
| `POST /api/agent/integration/agents`，带 `mode` | `CREATE`（默认）单纯创建；`CREATE_AND_LINK` 创建并关联请求里 `link` 描述的对方 Agent，响应多一个 `link{linkId, credential}` |
| `POST /api/agent/integration/agents/{agentId}/links` | 创建之后补关联，响应 `{linkId, credential}`；同一个对方 Agent 重复关联是幂等的，返回已有那条、不重发凭据 |
| `GET /api/agent/integration/agents/{agentId}/links` | 关联清单，含已解除的（带 `status`），不带任何凭据 |
| `PUT /api/agent/integration/agents/{agentId}/links/{linkId}` | 更新对方 Agent 的地址或它给的凭据；带 `rotateCredential: true` 时重发关联凭据，旧的立即作废 |
| `DELETE /api/agent/integration/agents/{agentId}/links/{linkId}` | 解除关联；删除云端分身时它的关联一并解除 |
| `GET /api/agents/{agentId}/integration/links`、`GET /api/agents/integration/links`、`DELETE /api/agents/{agentId}/integration/links/{linkId}`（登录态） | 给数字员工设置页的接入区显示「已关联的对方 Agent」用（`agent:view`，归属人或持 `agent:manage`），给「Agent 接入管理」页做关联清单与解除用（`agent:integration:manage`）；这里的 `{agentId}` 是 WorkHub 数字员工编号。页面本身待前端实施 |

平台侧接口（`/api/agent/integration/...`）路径里的 `{agentId}` 是接入平台里的 Agent 编号。`credential` 是 WorkHub 发给对方 Agent 的关联凭据，只在建立和重发的那一次返回，由接入平台转交给对方 Agent，库里只存摘要。

还没做（T-23b，待实施）：对方 Agent 调 WorkHub 的 `/api/agent/peer/**` 五个接口、WorkHub 直连推送给对方 Agent 和待送达重推。所以现在关联可以建立、查询、更新、解除，但对方 Agent 还不能凭它通讯。直连要求对方 Agent 的 `endpoint` 能被 WorkHub 服务器访问到。

## 两代协议

同一个端点并存两代 MCP 协议，按请求自动识别，互不影响：

- 旧版（`2025-03-26`、`2025-06-18`、`2025-11-25`）：以 `initialize` 握手开始；请求的 `params._meta` 不带 `io.modelcontextprotocol/` 开头的键，可以带 `progressToken`。
- 新版（`2026-07-28`）：没有握手；请求的 `params._meta` 带任一以 `io.modelcontextprotocol/` 开头的键，每个请求自带协议版本和客户端能力。

两代共用：

| 场景 | 行为 |
| --- | --- |
| 正文不是合法 JSON，或不是 JSON-RPC 2.0 对象 | 400（`-32700` 或 `-32600`） |
| 通知（没有 `id`） | 202 空 body |
| 响应形态 | `application/json`，不用 SSE；不生成、不回显 `Mcp-Session-Id` |
| `Origin` 请求头 | 403 |

旧版请求：

| 场景 | 行为 |
| --- | --- |
| `initialize` 请求三个受支持版本之一 | 原样返回该版本，附 `capabilities.tools`、`serverInfo`、`instructions` |
| `initialize` 请求其他版本 | 返回 `protocolVersion: "2025-11-25"`，由客户端决定是否继续 |
| `ping` | `result: {}` |
| `tools/list` | `{ tools }` |
| `tools/call` | `{ content, isError? }`；工具不存在或缺 `name` 返回 `-32602` |
| `MCP-Protocol-Version` 头 | 可缺省；存在但不是三个受支持版本之一时 400 加 `-32602` |
| `Mcp-Method`、`Mcp-Name` 头 | 不校验 |
| 未实现的方法（如 `resources/list`、`server/discover`） | HTTP 200 加 `-32601` |

新版请求按以下顺序校验，命中即返回：

| 顺序 | 条件 | 响应 |
| --- | --- | --- |
| 1 | `MCP-Protocol-Version` 头缺失，或与 `_meta` 中的版本不一致 | 400 加 `-32020` |
| 2 | `_meta` 缺 `io.modelcontextprotocol/protocolVersion` 或 `io.modelcontextprotocol/clientCapabilities` | 400 加 `-32602` |
| 3 | 版本不是 `2026-07-28` | 400 加 `-32022`，`data` 含 `supported`（全部受支持版本）与 `requested` |
| 4 | `Mcp-Method` 头缺失或与正文 `method` 不一致；`tools/call` 的 `Mcp-Name` 缺失或与工具名不一致 | 400 加 `-32020` |
| 5 | 方法未实现 | 404 加 `-32601` |

- `Mcp-Name` 可以用 Base64 哨兵格式（`=?base64?…?=`）编码，服务端先解码再比较。
- 旧版的请求头预检对新版请求不生效。
- 新版结果都带 `resultType: "complete"`，`_meta` 中带 `io.modelcontextprotocol/serverInfo`（`name: workhub-http-mcp-runtime`、`version: 0.2.0`，与旧版 `serverInfo` 相同）：
  - `server/discover`：`supportedVersions`、`capabilities.tools`、`instructions`、`ttlMs: 3600000`、`cacheScope: "public"`。
  - `tools/list`：`tools`、`ttlMs: 300000`、`cacheScope: "public"`。清单对所有调用者相同，顺序固定。
  - `tools/call`：`content`，执行失败时 `isError: true`；工具不存在返回 `-32602`。
  - `ping`：新版规范已无此方法，保留用于探活。
- 本期未实现的新版能力：`subscriptions/listen`、多轮交互、`x-mcp-header`、SSE、prompts、resources，调用这些方法按第 5 条返回 404 加 `-32601`。
- 外部调用（OAuth/PAT）时 `server/discover` 与 `tools/list` 的 `cacheScope` 为 `private`，`tools` 只含该调用者角色可用的工具；内部共享 Token 的清单与缓存标识不变。

### 开放认证、授权与风控

- **登录身份源**：接口 `McpIdentityProvider`，首版为 WorkHub 账号密码（`WorkhubPasswordIdentityProvider`，沿用后台登录的停用与连续输错锁定规则）；企业微信自建应用登录为预留实现（`WecomOAuthIdentityProviderPlaceholder`，未启用）。
- **OAuth 2.1 端点**（免登录）：`/.well-known/oauth-protected-resource`（RFC 9728）、`/.well-known/oauth-authorization-server`（RFC 8414）、`/oauth2/register`（动态客户端注册）、`/oauth2/authorize`（登录授权页）、`/oauth2/authorize/decision`、`/oauth2/token`、`/oauth2/revoke`。授权码与令牌在库中只存 SHA-256；授权码一次性、5 分钟有效，强制 PKCE `S256`；访问令牌 60 分钟，刷新令牌 30 天且每次刷新轮换。`/oauth2/token` 同时接受表单与 JSON。已登录前端可用 `GET /api/mcp/oauth/authorize/context` 与 `POST /api/mcp/oauth/authorize/decision` 免输密码同意。
- **角色授权**：`mcp_role_policy` 按角色配置能力分组、业务线范围（`MEMBER_ONLY` 仅本人所属业务线 / `SPECIFIED` 指定 / `ALL` 全部）、是否允许生产环境、是否允许写工具、适用的客户端等级；多角色取并集，未配置的角色没有任何外部能力。客户端等级分 `INTERNAL_CLIENT`（内网/本地客户端）与 `EXTERNAL_CLOUD_AI`（云端 AI），由管理员在「开放治理」调整。
- **放行清单与写开关**：`外部 MCP 总开关`、`外部写操作`、`MCP 令牌` 三个开关默认关闭（「MCP 令牌」开关即个人访问令牌 PAT 的开关）。写操作关闭时，写类工具与数字员工内部工具（记忆、日程、报告、监测、交付）对外部不出现也不可调用。`外部放行清单`为空表示放行角色已授的全部只读工具；非空时取交集。`云端 AI 放行清单`只对 `EXTERNAL_CLOUD_AI` 生效。
- **脱敏**。外部调用的凭据字段由 `McpExternalOutputMasker` 屏蔽；唯一的例外是业务线访问地址的登录凭据，按字段路径原样放行，口径见[安全边界](#安全边界)。开启强制脱敏后，对文本中的手机号、身份证、邮箱、银行卡、密钥片段和自定义正则匹配项脱敏，已放行的登录账号、密码除外。需求附件的正文和文件名始终对外脱敏。独立授权的[原件下载](#需求附件读取与原件下载)保留原始字节，文件内可能含敏感信息。
- **裸 JWT 与 Jenkins 任务路径**（2026-12-28）。构建日志、登录接口回显里单独一行的 JWT（头、载荷两段都以 `eyJ` 开头）没有键名也没有 `Bearer` 前缀，原有凭据规则认不出，现由 `McpExternalOutputMasker` 一律替换为 `[REDACTED JWT]`，不看强制脱敏开关。Jenkins 任务与构建结果里的 `fullName` 是任务完整路径，列名规则会把它当人名掩成 `c**`、与同一对象里的 `name` 对不上；`list_jenkins_jobs`、`get_jenkins_job`、`get_jenkins_build` 的这个字段按路径原样放行，其余字段照旧脱敏。
- **风控**：外部调用先过 `mcp_risk_rule` 硬性规则（按工具或能力分组、环境、客户端等级、参数正则匹配，处置为放行、需二次授权或拒绝），再过可配置的 AI 风险审查（AI 场景 `mcp.risk.review`，需在「AI 配置」绑定模型后启用；超时或失败按降级策略处理，默认转为需二次授权）。
- **人工二次授权**：命中后生成 `mcp_approval_request`，冻结完整参数并记录 SHA-256。调用线程最多等待「短等待秒数」（默认 30 秒）；期间在「二次授权」页或独立确认页 `/mcp/approvals/{approvalNo}` 点同意，服务端用冻结参数执行并把结果返回；超时则返回 `PENDING_APPROVAL` 与审批单号，人确认后 AI 用工具 `get_mcp_approval_result` 回查。拒绝或超时未处理不执行。`SELF_CONFIRM` 模式由发起人本人确认，`ROLE_APPROVER` 模式由指定角色确认，`SUPER_ADMIN` 始终可确认。
- **管理接口**（登录态，按权限码控制）：`/api/mcp/governance/**`（配置、能力目录、角色策略、风控规则、OAuth 客户端与会话）、`/api/mcp/approvals/**`、`/api/mcp/personal-tokens/**`。新增权限码 `ops:mcp-governance:manage`、`ops:mcp-approval:view`、`ops:mcp-approval:approve`，迁移时授予 `SUPER_ADMIN` 与 `SYSTEM_ADMIN`。
- **审计**：外部调用每次在 `logs/mcp-audit.jsonl` 记一条，含调用者类型、员工、客户端、等级、风控决策、风险级别与审批单号。

## 工具清单

实际 `targetKey`、`profileKey` 以 `list_mcp_targets` 返回为准。数值参数为 `integer`，布尔为 `boolean`，枚举为 `enum`，其余为 `string`。数字和整数字符串两种传法都接受（`3` 与 `"3"` 等价）。取值范围以各工具声明为准。

下表不是全量：需求管理、仓库读取、业务日志和数字员工相关的工具没有逐条列出，工具名称、参数和注解一律以 `tools/list` 为准。

| 工具 | 必填参数 | 可选参数 | 说明 |
| --- | --- | --- | --- |
| `list_mcp_targets` | 无 | 无 | 业务线、环境、数据库/服务器目标、知识库与 GitLab 摘要；登记了 K8s 目标时另带 `kubernetesTargets` |
| `get_business_line_context` | businessLine | includeRepositories | 业务线的 GitLab 组、代码工作区根、知识库路径、访问地址（含已配置的登录凭据）与可见数据库/服务器目标。传 true 时按权限查询 GitLab 并返回 `projectPaths` |
| `get_troubleshooting_context` | businessLine、environmentCode | intakeId | 一次返回某业务线在某环境的排查坐标：业务线、访问地址、GitLab 与知识库、数据库和服务器目标、各仓库的读取分支与已核验的远端提交（失败或超时的仓库带 `error`，其余照常）、启用的 ELK 日志范围与服务清单；传 intakeId 时附需求上下文。仓库段需要仓库读取授权，否则 `repositories.available=false`；需求段只对获授 `get_requirement_test_context` 的调用方返回。该环境有 K8s 目标时带 `kubernetesTargets`，`logScopeNote` 写明 K8s 应用改读 Pod 日志、没有历史日志检索；没有启用的 ELK 范围时说明原因，有 K8s 目标则写明排查不依赖 ELK，并给出数据库与 Pod 日志两条路径 |
| `list_repository_files` | path、员工代码上下文 | maxDepth、maxEntries | 逐次核验远端分支，列出该版本的目录 |
| `search_repository_text` | path、keyword、员工代码上下文 | maxMatches | 检索该版本文本，返回相对路径和行号 |
| `read_repository_text_file` | path、员工代码上下文 | maxBytes | 读取该版本的 UTF-8 文件 |
| `get_knowledge_context` | businessLine | 无 | 返回服务端实际路径：代码仓库根、规范根、WorkHub 文档缓存根、协作仓库根、材料根及当前业务线文档位置 |
| `read_workhub_guide` | path | 无 | 读取随包发布的 AGENTS.md、业务线指引或 docs/研发规范/ 下的 Markdown。WorkHub 服务内传 `patrol/severity-standard` 可读取通报策略当前启用的生产复核标准 |
| `get_intake_attachment` | attachmentId | intakeId、entryIndex、offset、limit、expectedFileSha256 | 读取完整可提取正文、ZIP 目录或指定成员正文 |
| `download_intake_attachment` | intakeId、attachmentId | entryIndex、offset、limit、expectedFileSha256 | 独立授权，分块获取原件或 ZIP 成员，返回 Base64 与 SHA-256 |
| `list_workhub_documents` | 无 | prefix、offset、limit | 分页列出数据库登记的工作台资料，相对路径相对于 BL000000-工作台/ |
| `read_workhub_document` | path | offset、maxBytes | 读取指定归档，自动校验和恢复缓存；返回 SHA-256，完整 UTF-8 文件返回文本，二进制和分片返回 Base64 |
| `run_readonly_query` | targetKey、profileKey、sql | 无 | 守卫的只读 SQL，边界见下文 |
| `describe_business_schema` | businessLine、environmentCode | targetKey、profileKey、schema、keyword、tables、offset、limit | 数据字典：表清单（库名、表名、类型、注释、估算行数、列数），传 tables 时返回这些表的列与已声明的外键；只执行服务端固定的元数据语句，不接受调用方 SQL，结果缓存 24 小时 |
| `search_business_logs` | businessLine、environmentCode | serviceNames、levels、from、to、phrase、traceId、requestId、limit、view、errorType、sampleLimit | 按业务线和环境实时检索受控业务日志（日志来源为 ELK 或华为云 LTS，由该业务线环境的预警范围决定，响应里的 `sourceType` 标明是哪一种），默认按时间倒序返回原始日志；`view=clustered` 返回总命中数、“服务加级别”的精确条数和按消息模板归并的类，条数口径见 `countKind`；`errorType`、`sampleLimit` 只在聚类视图下可用 |
| `get_service_status` | targetKey、profileKey、service | 无 | 服务白名单内服务的状态 |
| `read_service_logs` | targetKey、profileKey | service、logPath、lines | 按服务名（服务白名单）或按路径（目录白名单）尾读日志 |
| `search_service_logs` | targetKey、profileKey、logPath、keyword | maxMatches | 固定字符串检索，支持 ZIP 流式读取 |
| `list_server_directory` | targetKey、profileKey、path | maxDepth、maxEntries | 白名单目录内浏览，深度与条数受限 |
| `read_server_file` | targetKey、profileKey、path | lines、maxBytes | 白名单目录内读取 UTF-8 文本或启动脚本，内容脱敏 |
| `get_k8s_workload_status` | targetKey、workload | profileKey | K8s 目标里已登记工作负载的 Deployment 状态与 Pod 概况；Pod 归属经 ReplicaSet 链核对，核对不了的不返回，最多 50 个，超出 `truncated=true`。先调它拿 `podRef` 与容器名 |
| `list_k8s_events` | targetKey、workload | podRef、maxEvents、profileKey | Deployment 及其 Pod（给了 `podRef` 则只看这个 Pod）的事件，按时间倒序；`maxEvents` 只能在 profile 上限内调小，`truncated=true` 表示不完整 |
| `read_k8s_pod_logs` | targetKey、workload、podRef | container、previous、lines、sinceSeconds、profileKey | 尾读 Pod 里一个容器的日志并脱敏；单容器 Pod 可不传 `container`；`previous=true` 读上次终止的实例；行数、时间窗、字节数按 profile 收敛，超限 `truncated=true`；`available=false` 附 `reason` 表示容器还没启动，`previousAvailable=false` 表示没有上一个实例 |
| `search_zentao_bugs` | 无 | productId、executionId、keyword、limit | 只读检索禅道缺陷；指定产品/迭代走作用域端点（缺失时回退全局列表按字段过滤），keyword 对标题/关键词/ID 包含匹配；默认 20 条、上限 50，最多扫描 5 页 |
| `get_zentao_bug` | bugId | 无 | 只读查询单个禅道缺陷详情 |
| `get_zentao_story` | storyId | 无 | 只读查询单个禅道需求详情 |
| `get_zentao_task` | taskId | 无 | 只读查询单个禅道任务详情 |
| `get_zentao_execution` | executionId | 无 | 只读查询单个禅道迭代详情（含所属项目/产品） |
| `list_jenkins_jobs` | 无 | instanceId、folder、limit | 只读列出 Jenkins 实例根目录或 folder 下 Job；instanceId 缺省取首个启用实例；默认 50、上限 200 |
| `get_jenkins_job` | jobPath | instanceId | 只读查询 Job 详情（可构建性、健康度、最近构建、参数清单）；`parameters` 给出每个参数的类型、选项、默认值与说明（密码、凭据、文件类不带默认值），登记提测绑定前用它核对参数名和环境参数的可选值；jobPath 形如 `folder/job` |
| `get_jenkins_build` | jobPath、buildNumber | instanceId | 只读查询构建状态、参数与耗时 |
| `get_jenkins_build_log` | jobPath、buildNumber | instanceId、lines、maxBytes | 只读尾读构建控制台日志；默认 200 行/64 KiB，上限 2000 行/256 KiB |
| `send_wecom_robot_markdown` | content | 无 | 向系统配置的企微群机器人发送一条 markdown 消息；content 为 UTF-8 1–4096 字节；webhook 服务端配置，AI 不提供，边界见下文 |

目录与文件读取的详细边界见下文[文件与目录读取白名单](#文件与目录读取白名单)。

禅道/Jenkins 工具（REQ-0051c0a8）的地址与凭据取自系统集成配置（`zentao.base` 组与 `agent.jenkins/policy` 实例凭据组，加密存储），AI 不能提供地址、凭据或触发参数；全部工具只读，不创建禅道对象、不触发 Jenkins 构建——禅道建测试单仍走提测链路，Jenkins 构建仍走数字员工审批链路。查询结果经字段长度截断（单字段 4000 字符）与深度收敛；每次调用写入 MCP 审计（工具、参数摘要、结果状态、耗时），不记录返回数据与凭据。配置入口：系统集成页凭据表单（`GET/PUT /api/system/integrations/{id}/config`，凭据以"已配置"布尔表达，不回显明文；password/apiToken 留空表示不修改）。

企微机器人工具（REQ-47f4429c）是数字员工唯一的外部消息出口：webhook 地址存于加密系统配置 `wecom.agent.webhook`（SECRET 类型，管理员经系统配置维护，接口只回显掩码），AI 不能提供或修改 webhook；未配置或停用时工具返回明确错误不发送。单次调用发送一条 markdown 消息，content 以 UTF-8 计 1–4096 字节，空或超限拒绝；企微返回的 errcode/errmsg 原样透传，HTTP 失败与中断返回 `sent=false` 不抛异常；工具不重试，超出企微机器人频控（约 20 条/分钟）按企微 errmsg 返回。每次调用写入 MCP 审计（内容字节数、errcode、结果、耗时），不记录内容全文与 webhook。

## 员工按远端分支读取代码

完整的分支判定、接口示例、只读快照、故障处理与回滚步骤见 [WorkHub Git 仓库管理方案](Git仓库管理方案.md)。可通过 `read_workhub_guide` 传 `path=docs/研发规范/Git仓库管理方案.md` 读取构建时收录的版本。

使用 OAuth 或 PAT 时，先确定业务线、环境和目标仓库。可调用 `get_business_line_context`，传 `businessLine` 和 `includeRepositories=true`，从 `projectPaths` 选取含子组的完整项目路径。普通上下文查询无需读取 GitLab。三个读取工具都要求仓库权限和 `workhub.mcp.repository-read-roots` 白名单。白名单为空时关闭。无需给员工开放整组同步权限。

员工代码上下文必填 `businessLineCode`、`environmentCode`、`projectPath`。另传仓库内相对 `path`，根目录用 `.`。以下是 `search_repository_text` 的示例参数，标识均为示例值。

```json
{"businessLineCode":"BL000001","environmentCode":"TEST","projectPath":"group/subgroup/service","intakeId":123,"path":"src","keyword":"OrderService"}
```

- 生产按「系统集成 → GitLab」的生产默认分支读取，初始值为 `master`。该页面集中维护服务地址、SSH 主机、访问令牌和生产默认分支，展示同步和隔离规则。通用配置页只提供入口引导。
- 测试指定需求时传 `intakeId`，按该需求的研发分支读取。未指定需求时须核实当前目标的最新成功发布、提交及 Jenkins 最近构建。多个目标可用 `bindingId` 区分。合测按业务代码的合测分支读取。证据不足时补充需求或部署信息。
- 每次列目录、搜索、读取都核对远端完整提交 SHA。相同实例、项目、提交可共享已核验快照。需要更新时单独准备并验证新版本，读者可继续使用已取得的版本。员工工具不切换开发目录分支，不接受自选远端地址或写操作。
- 结果的 `revision` 包含 `projectPath`、`branch`、`branchSource`、`commitSha`、`checkedAt`、`syncedAt` 和 `syncAction`。动作依次区分首次准备 `CLONED`、拉取 `FETCHED`、本地对象构建 `BUILT` 和复用 `REUSED`。如有已核验发布记录，检查 `deploymentSha` 和 `matchesDeployment`，说明排查版本与部署版本是否一致。
- 连续分析同一仓库时将上次的 `revision.commitSha` 作为 `expectedSha` 回传。遇到 `REVISION_CHANGED` 时按照新提交重读相关文件。首次独立读取省略该参数。不能用它请求历史版本。
- 旧客户端仅传服务器代码绝对路径会收到 `CONTEXT_REQUIRED`，应刷新工具清单并补齐上下文。内部绑定目录、已授权的规范和业务线文档沿用原有路径。禁止路径穿越、符号链接及 Git 元数据访问。
- `BRANCH_UNRESOLVED` 表示分支依据不足或策略有变，`BRANCH_NOT_FOUND` 表示远端缺少该分支。遇到 `REMOTE_UNAVAILABLE` 或 `SYNC_FAILED` 应核查连接、权限或磁盘后重试。任何失败都不返回旧代码。审批回查会复核权限和版本，审批记录仅保存读取结果摘要，不保存源码。

## 业务线排查的一次调用入口

REQ-a365eca5。三个入口都是为了减少往返：一次调用拿到原来要分几步拼出来的信息。都不改变现有工具的入参、返回和默认行为。

- `get_troubleshooting_context`：目录过滤、业务线匹配和共用信息与 `get_business_line_context` 走同一段代码，业务线范围和环境限制一致；环境须是调用方可见目录里已启用的环境；仓库段还要求环境在该业务线配置的支持范围里，否则报错并列出支持的环境。仓库段沿用仓库读取的判定：最多 8 个仓库同时解析，整体最多等待 20 秒，到上限时已完成的仓库照常返回，没完成的标 `TIMEOUT`；只查远端提交，不做本地快照。所有仓库因同一个原因没解析出分支时（测试环境不指定需求时常见），仓库段 `available=false`，`reason` 写这一次原因并注明涉及几个仓库，`items` 只列 `projectPath`；有仓库解析成功或原因不全相同时仍 `available=true`，失败逐个写在各项的 `error` 里。外部调用的结果仍经过外部脱敏，其中两类字段原样放行：各仓库的 `commitSha`、`deploymentSha`；访问地址里的登录凭据，且只在调用方同时获授对应工具时放行（业务线的看 `get_business_line_context`，需求段的看 `get_requirement_test_context`）。新工具不扩大登录凭据的可见范围。存在多个启用的日志范围或一个都没有时，`logScopeNote` 说明 `search_business_logs` 会拒绝查询。
- `describe_business_schema`：目标只从调用方可见的目录里选，参数校验先于目标选择，服务里再核一遍目标属于所传的业务线与环境。数字员工访问 `DATABASE_VIEW` 时只返回批准的视图与列清单，不读取普通元数据缓存。其余目标使用只读 profile 和配置的 SSH 隧道。数字员工的普通字典单独缓存，清除表列注释。三条元数据语句的文本由服务端固定，条件按参数绑定，语句仍经过只读校验并沿用 profile 的查询超时。两层缓存在进程内、跨服务实例共享，24 小时过期，每层最多 20 项，缓存键带连接位置、账号及调用通道。不限定库名时跳过 `information_schema`、`mysql`、`performance_schema`、`sys`。表清单超过 5,000 张且没有关键词时报错；传了关键词时在库里过滤并按关键词单独缓存。响应按估算超过 200,000 字符时报错，不静默截断。MCP 审计记录目标、profile、状态和 `cached`，不记元数据内容。
- `search_business_logs` 的 `view=clustered`：恒为两次请求（计数聚合、样本），不开 PIT，不产生查询回执。样本数不少于总命中数时 `countKind=EXACT`，各类条数是精确值；否则 `SAMPLE`，各类条数只是样本内的条数，`coverage` 给出样本覆盖比例；聚合被拒绝时没有总数，`note` 写明原因。调用方应核对响应里的 `view` 字段：回滚到没有这个功能的版本时，`view` 会被忽略并返回原始视图。来源为华为云 LTS 的范围（REQ-ac608c0d）：一次请求只能查一个日志流、一个服务条件，请求按“日志流 × 服务 × 级别”拆开后合并，一次调用最多 200 个请求，超了报错并提示缩小范围；没有快照，按上一页最后一条的序列号往回翻页；全部服务模式或超过 64 格时不给精确总数，`countKind=SAMPLE`、`note` 说明原因；按 `traceId`、`requestId`、`errorType` 过滤需要 LTS 配置里有对应字段，没有就报错而不是忽略条件。

## 需求读取与企微审批回退

REQ-47e72fa4（v1.3）。`get_intake_detail`、`search_intakes`、`get_requirement_test_context` 先查需求清单；审批编号在需求清单里没有对应需求、且是企微审批编号（纯数字）时，回退查企微审批同步表 `pm_intake_wecom_approval`（由 `WecomApprovalSyncService` 从企微定时同步，概要、正文与附件文件一起保存），调用方不用换工具。只读本地这两张表，不调企微接口，同步表里没有就是没有。需求清单有结果、未传审批编号或编号不是纯数字时，返回与没有本功能时一致。

| 工具 | 回退时机 | 回退结果 |
| --- | --- | --- |
| `search_intakes` | 需求清单零命中且传了 `approvalCode` | `count=1`、`source=WECOM_APPROVAL`，`items` 为同步表里的记录 |
| `get_intake_detail` | 可选参数 `approvalCode`，与 `intakeId` 必须且只能填一个；按编号在需求清单精确匹配（忽略首尾空白与大小写）未命中 | 同一份记录，带 `source=WECOM_APPROVAL`、`inIntakeList=false` 和 `note` |
| `get_requirement_test_context` | 解析后需求清单零命中且传了 `approvalCode`；多条近似命中（`AMBIGUOUS`）不回退 | `resolutionStatus=RESOLVED_WECOM_APPROVAL`，`requirement` 为同一份记录；未传 `businessLine` 时 `testContext` 为 null，传了则按该业务线生成 |

- 概要字段：`approvalCode`、`templateType`、`templateName`、`applyTime`（Unix 秒）、`appliedAt`（北京时间）、`status`、`statusLabel`、`applicant`。`statusLabel` 只覆盖企微已定义的状态（1 审批中、2 已通过、3 已驳回、4 已撤销、6 通过后撤销、7 已删除、10 已支付），其余取值为 null，以 `status` 的数字为准。
- 正文字段（`contentSynced=true` 时才有）：`department`（提单部门）、`fields`（表单字段，`label`、`value` 的数组）、`opinions`（审批意见）、`comments`（流程备注）、`attachments`（附件列表，每项含 `fileName`、`status`，已入库的还有 `attachmentId`、`fileSize`、`fileSha256`，没同步成功的带 `note` 说明原因）。正文是同步任务读企微详情后的解析结果，与需求清单页预览的口径一致；不含素材标识。已入库的附件（`status=SYNCED`）不必先收录，按[需求附件读取与原件下载](#需求附件读取与原件下载)传 `approvalCode` 读正文或下载原件。
- `contentStatus` 说明同步到哪一步：`SYNCED` 正文与附件都已同步；`PENDING` 还没同步完（加正文、附件列之前同步的存量记录在等同步任务补读，或上一轮没做完）；`PARTIAL` 有附件没能同步；`FAILED` 正文解析失败。`contentSynced=false` 时这条记录只有概要，不返回正文字段，`note` 如实说明，可稍后重试或先收录。
- REQ-4f18f847 v1.2 仅在企微素材接口明确返回数字错误码 830002 时允许跳过原件继续收录。表单、审批意见和流程备注的此类附件均记为 `status=OVERSIZED`，只显示文件名和查看企微原单的说明，没有 `attachmentId`、下载地址或可读原件。缺少文件名时使用 HEAD 请求读取响应头，仍不可用时显示原单附件序号。审批单的 `contentStatus` 为 `PARTIAL`，已同步的其他文件照常读取。
- 已收录需求的 `attachments` 仅含实际文件。`attachmentNotices` 中的 `position` 从 1 开始，表示收录时的原附件序号，另有 `fileName` 和 `note`。只有说明的条目请去企微审批原单查看。已确认 830002 的同单同素材不重复下载。旧版通用错误在正常复读时补试一次，以实际结果为准。
- 工作台单件 20 MiB、整单 50 MiB 校验保持不变。触发本地限制仍记为 `FAILED` 并阻止收录。其余下载失败（素材失效、限流、网络）满 1 小时重试，最多 3 次。这些失败都不作为 830002 跳过。
- 同步与补读：定时任务每轮预算 6,000 次调用、30 分钟、2,000 张单（页面手动同步仍是 100 次、20 秒），调用间隔不变，约 400 次/分钟，低于企微详情接口 600 次/分钟的限频；任务使用独立调度线程，不占用其他任务的线程。升级后存量记录从下一轮起立即补读正文与附件，不用再等一天；附件逐个入库并记进度，一轮没做完下一轮接着做，不重复下载。
- 可读范围是已启用的审批模板（系统配置 `wecom.approval` 的 `developmentTemplateId`、`operationsTemplateId`），不看审批状态。需求名称、关键词不参与同步表匹配。
- 不按账号设限，系统配置 `wecom.approval.allowedUsers` 已取消：页面的查询、预览、收录和手动同步只要求 `intake:record:create`；MCP 外部调用（OAuth/PAT）先通过该工具的角色授权与风控，平台内部共享 Token 不另设限。`wecom.approval.enabled` 关闭，或模板、企业标识、应用密钥未配置时不回退。
- 同步表里没有该编号、模板已停用或企微审批未启用时：`search_intakes` 保持 `count=0`，`get_requirement_test_context` 保持 `NOT_FOUND`，另加 `note` 说明原因；`get_intake_detail` 报参数错误。回退只读，不收录、不落库，外部调用照常脱敏。每次回退查询记一条信息日志（工具、审批编号、正文是否已同步、调用者）。

```json
{"name":"get_intake_detail","arguments":{"approvalCode":"2026121800011"}}
```

## 需求附件读取与原件下载

先通过 `get_intake_detail` 获取需求 ID 和附件 ID。仅支持该需求的截图、附件及阶段交付文件。外部调用按附件所属需求的真实业务线校验权限。升级后刷新 `tools/list`，正文和目录沿用 `INTAKE_READ`。原件下载需单独授予 `INTAKE_ATTACHMENT_DOWNLOAD`，并满足外部工具放行清单及风控规则。原有读取权限不会自动获得原件权限。

未录入需求清单的企微审批也能读（REQ-47e72fa4 v1.3）：附件来自[回退结果](#需求读取与企微审批回退)里 `status=SYNCED` 的附件，归属参数把 `intakeId` 换成 `approvalCode`，结果带 `source=WECOM_APPROVAL` 和 `approvalCode`，没有 `intakeId`。原件下载的归属参数必须且只能填 `intakeId`、`approvalCode` 之一。

以下为 `tools/call` 的 `params` 示例。假设需求 ID 为 9，附件 5 为产品方案，附件 6 为 ZIP。

```json
{"name":"get_intake_attachment","arguments":{"attachmentId":5}}
```

企微审批附件（审批编号 `2026121800011` 的附件 501）：

```json
{"name":"get_intake_attachment","arguments":{"approvalCode":"2026121800011","attachmentId":501}}
```

省略分页参数时，`text` 返回完整可提取正文。MCP 不再截取前 8,000 字，也不再限制 Excel 的行列数。自动摘要仍限长，历史摘要保持原样。图片不做 OCR，图片及无法提取的文件通过 `note` 解释原因。客户端有消息长度限制时可主动传 `limit` 分段。

```json
{"name":"get_intake_attachment","arguments":{"intakeId":9,"attachmentId":6}}
```

ZIP 默认返回 `entries`，每项含从 0 开始的 `entryIndex`、`name`、`directory`、`size`。用清单中的序号定位同名文件，跳过目录。例如成员 2 是说明文档，可先读前 4,000 个 Unicode 码点。

```json
{"name":"get_intake_attachment","arguments":{"intakeId":9,"attachmentId":6,"entryIndex":2,"limit":4000}}
```

ZIP 解析最多接受 1,000 项，单个成员解压后最多 32 MiB。按需在内存中读取并校验大小及 CRC，不递归解析 ZIP，不执行脚本。拒绝危险路径、符号链接、加密和损坏的 ZIP。即使解析失败，具备权限的调用者仍可下载原包。

```json
{"name":"download_intake_attachment","arguments":{"intakeId":9,"attachmentId":6,"entryIndex":2,"offset":0,"limit":65536}}
```

企微审批附件的归属参数换成 `approvalCode`：

```json
{"name":"download_intake_attachment","arguments":{"approvalCode":"2026121800011","attachmentId":501,"offset":0,"limit":65536}}
```

- 下载 ZIP 整包或普通附件时省略 `entryIndex`。下载的 `limit` 默认及最大均为 65,536 字节，越界会报错。对每块的 `content` 分别做 Base64 解码，按偏移拼接字节，最终核对长度 `total` 和 `sha256`。选择成员时 `sha256` 对应完整成员，`fileSha256` 始终对应原附件。
- 正文、目录和原件的 `unit` 分别为 `codePoints`、`entries` 和 `bytes`。首段 `offset` 默认为 0。若 `complete=false`，将 `nextOffset` 作为下一次的 `offset`，并用首段的 `fileSha256` 填入 `expectedFileSha256`，直到 `complete=true`。版本不符时从头读取。外部正文先整体脱敏再分段。
- 这两个工具若触发二次授权，审批记录只保存响应指纹。原发起人须使用同一客户端在有效期内取回结果，服务端重新校验权限及结果。审计日志不记录原件内容。

### 数字员工组织关系工具（REQ-2f35ccc2，内部专用）

以下五个工具只供数字员工在自己的对话轮次里使用：按本轮令牌（地址参数 `turn`）定位轮次，不回落到“全平台唯一进行中的轮次”；轮次结束或令牌失效时返回“只能在数字员工的对话轮次中调用”。它们登记为「数字员工内部专用」——外部调用者（个人令牌、OAuth）在 `tools/list` 里看不到也调不到，受控协作轮次同样不列出、调用即被拒。汇报会话（来源「下属汇报」）里两个写工具不出现，调用返回「汇报会话内不能再派发或汇报」。

| 工具 | 必填参数 | 可选参数 | 说明 |
| --- | --- | --- | --- |
| `get_agent_organization` | 无 | 无 | 当前员工的直接上级与直接下属（关系视图：对方员工、有效范围、职责说明），以及与工位指引相同的行为要求 |
| `list_subordinate_reports` | 无 | subordinateAgentId、limit | 直接下属最近已结束轮次的正式报告投影；limit 是每个下属的份数，默认 3、最多 10。关系限定业务线时只返回执行范围完全落在该业务线内的轮次（在该下属最近 100 份报告里筛选）；投影不含证据的原始结果与定位，不含问题引入人，单个文本截断到 2000 字 |
| `list_org_tasks` | 无 | status、limit | 当前员工发出与收到的组织任务；status 取 `OPEN`、`SUCCEEDED`、`FAILED`、`CANCELLED`，默认 10 条、最多 50 条 |
| `assign_subordinate_task` | subordinateAgentId、businessLineCode、environmentCode、task | title、dueMinutes（5–1440）、reportBack | 给直接下属派发任务：在下属的新会话（来源「上级派发」）里排一轮运行，范围限定为所指的一个业务线与环境，须在下属的授权范围内且在关系覆盖的业务线内。reportBack 缺省为真，任务结束后结果作为汇报回到上级会话 |
| `report_to_superior` | superiorAgentId、content | title | 向直接上级汇报：在上级的新会话（来源「下属汇报」）里排一轮运行，不带范围。限定业务线的上级只接受本轮范围全部落在该业务线内的汇报 |

- 组织关系由管理员或员工归属人在员工配置页维护，只说明责任分工，不进入鉴权链路：关系范围之外的数据与工具仍不可用，下属读不到上级的任何产出。
- 用量上限：一轮运行里经工具创建的组织任务不超过 5 个；一条关系同时未结束的任务不超过 3 个（含等待上级消化的结果回报）、每个 UTC 自然日创建的不超过 20 个（含自动回报）；派发最多向下传 2 层；任务、汇报与结果各不超过 4000 字。汇报会话只读，链条到此为止。
- 组织任务的轮次按关系准入，不要求发起人是目标员工的归属人（发起人仍须持 `agent:task:operate`），执行中持续复核任务与关系；关系解除或员工停用后，未结束的任务在下一次复核时按失败收尾。

### 会话轮次（REQ-f28567e3）

数字员工经 Agent 接入协作平台后，群成员在群里 @ 数字分身会发起一轮来源为 `AGENT_TASK` 的对话，发起人是 @ 的人而不是员工归属人。这一轮的工具范围和别的轮次不同：

- **有效工具** = 只读工具（能力目录里不属于「写操作与外部动作」「数字员工内部专用」两个分组）∩ @ 的人所属角色获授的工具 ∩ 归属人所属角色获授的工具，外加转达工具 `notify_agent_owner`；人工二次授权的结果回查 `get_mcp_approval_result` 不可用。`tools/list` 与 `tools/call` 共用同一个集合。
- **角色获授**与外部调用方用同一份配置（「角色管理 → MCP 授权」，客户端等级按 `INTERNAL_CLIENT`），但**不看「外部 MCP 开放」总开关**。没有任何默认授权，超级管理员也一样：角色没有配置策略时，平台任务轮次里只剩 `notify_agent_owner`。@ 的人或归属人不是启用的 WorkHub 账号（停用、删除、锁定）时，这一轮没有任何工具。
- **每次调用**都按 @ 的人的角色获授过与外部调用相同的数据范围校验（需求附件归属、代码读取的业务线与环境、业务线与生产环境、数据库与服务器目标），再过风控规则（`mcp_risk_rule` 硬性规则，以及全局启用时的 AI 风险审查）：拒绝的直接拒绝，需要人工二次授权的也按拒绝，不生成审批单。`notify_agent_owner` 不走角色授权，只过风控规则。
- **目录类工具**（`list_mcp_targets`、`get_business_line_context`、`get_troubleshooting_context`）在平台任务轮次里先按员工自己的范围、再按 @ 的人的角色过滤，与外部调用方同一口径。
- 数字员工轮次原有的数据库校验（员工授权的数据库目标、结果脱敏）照旧叠加生效。被拒绝的调用不会执行，拒绝文案写明原因，供数字员工转述给群里的人。

| 工具 | 必填参数 | 可选参数 | 说明 |
| --- | --- | --- | --- |
| `notify_agent_owner` | question、reason | groupName | 需要归属人本人拿主意时（承诺、排期、拍板、审批），把问题和原因以站内信转达给归属人，同一个平台任务只通知一次。登记为「数字员工内部专用」，只对平台任务轮次开放，其余轮次和外部调用方都看不到也调不到 |

任务流程：连接器（任务码 `AGENT_CONNECTOR`）为每个「服务器运行」的绑定发心跳、拉任务；任务生成后 5 分钟内接单，接单后用数字员工跑一轮，把最终答复脱敏、截到 9000 字交回群里；发起人没有对应 WorkHub 账号的，接单后报失败并提示先开通或请管理员做对应。群消息原文不落库，任务记录只存本次 @ 的那一条原文。

### 平台数字员工的轮次（REQ-d3447596，不新增工具）

数字员工分两类，由 `pm_agent_definition.agent_type` 记录，存量员工全部是平台数字员工：私有员工（`PRIVATE`）只有归属人与管理员能用；平台数字员工（`PLATFORM`）对所有登录用户开放使用，只有管理员能创建。身份在创建时决定，之后不能修改。平台数字员工的记忆与组织关系仍只对归属人自己的会话生效。

非归属人、非管理员在平台数字员工里发起的轮次，工具范围如下：

- **有效工具** = 能力目录里登记为非写操作的工具，去掉数字员工内部专用的三个只读工具（`get_agent_organization`、`list_subordinate_reports`、`list_org_tasks`，它们读的是归属人的组织关系），共 31 个：发现与规范、工作台文档、只读 SQL、服务器与日志只读、代码仓库只读、需求、禅道、Jenkins，以及 `list_issues`、`repository_blame`。受控协作工具沿用协作授权，同样不开放。`tools/list` 与 `tools/call` 共用同一个结果，每次调用重新计算：轮次进行中发起人被收回 `agent:manage`，从下一次调用起生效。
- **调用未开放的工具**返回固定文案「无权操作：平台数字员工对其他使用者只开放只读与查询类工具，没有执行「工具名」。调整定时、记忆读写、提交报告与交付、派工与汇报、运行监测、对外发送与建单等设置类与写操作，请让数字员工的归属人或管理员来做，或到 WorkHub 里操作。」不回显参数，轮次不中断。
- **`update_schedule` 的发起人限制**：只有发起人是该员工的归属人或持 `agent:manage` 的管理员时可用。其他使用者发起的轮次里调用被拒绝（「无权调整该数字员工的定时」），员工的定时不变；页面上的定时启停同理。模型与推理强度不设限，任何使用者都能在自己的会话里切换。
- **数据范围**沿用员工配置的业务线范围与数据访问，对能使用这个员工的人都一样；带权限的外部操作仍要求发起人与归属人都持有对应权限。
- **执行名额**：同一员工最多同时执行 5 个对话轮次，超出的排队，配置项 `workhub.agent.concurrent-runs-per-employee`。有三处仍然串行：同一会话里的消息、带记忆的轮次（归属人自己的会话，以及带业务范围的组织任务、信号核实与工单复查）之间、定时任务之间。其他使用者在平台数字员工上的会话不带记忆，所以大家同时提问可以并行，不必互相等待。

### 巡检信号核实与工单复查（REQ-8537152e，不新增工具）

数字员工巡检团队问题发现与通报闭环没有新增 MCP 工具，也没有新增权限码。平台自己发起两类受范围约束的轮次，员工照常用 `workhub_task` 的现有工具核实，数据用 `run_readonly_query` 查工作台运行库。

| 会话来源 | 谁发起 | 范围 | 任务文本 | 报告要求 |
| --- | --- | --- | --- | --- |
| `SIGNAL` | 平台归并任务，攒成一批事件后派给该业务线的巡检员工（值班会话，来源引用 `SIGNAL:业务线:环境:班次:代次`） | 一个业务线与环境 | 以「【信号核实任务】」开头，列出每个事件的指纹、服务、应用帧、消息模板、时间范围、次数与上一次核实结论，末尾附应检清单 | `reportType=INSPECTION`、`domain=SYSTEM_ALERT`，每个事件恰好一条发现，key 用事件序号，signature 原样照抄事件指纹；应检清单逐项写进 `checks` |
| `TICKET_RECHECK` | 工单进入待上线或已上线时由平台发起（工单没填测试环境时，待上线的复查在业务线支持的另一个环境） | 原工单的业务线与环境 | 以「【工单复查任务】」开头，含工单号、复查签名、原发现与修复进展 | 恰好一条发现，key 用 `r1`，signature 照抄复查签名；已解决为 `disposition=RESOLVED` 且 `verificationStatus=VERIFIED` |

- 子代理：只有 `SIGNAL` 轮次放开，由 `workhub.patrol.signal.subagent-enabled` 控制，默认关闭。子代理与主会话用同一个本轮令牌（地址参数 `turn`）调用工具，受同一套工具策略约束；任务文本要求子代理只读、由主会话统一提交报告。只有 ZCode 通道放开了子代理；Codex 通道没有放开，也没有验证过它有没有同等能力。
- 平台按报告逐条处理：`SIGNAL` 报告里已核实且未解决的 P0–P2 发现通报值班人并自动建单，签名相同的发现并入同一张工单；`TICKET_RECHECK` 报告的结论回写工单的复查记录，未解决的通知责任人。
- 员工能查到的巡检数据都在工作台运行库里，随迁移 `V20261219_100000` 到 `V20261219_140000` 新增：

| 表 | 用途 | 常用查法 |
| --- | --- | --- |
| `ops_system_alert_event` | 原始日志。新增可空列 `fingerprint`、`incident_id`，历史行不回填 | 按业务线、环境、服务与时间范围查 |
| `ops_signal_incident` | 事件：状态（`ACTIVE`、`STOPPED`、`CLOSED`、`DISMISSED`）、原因（`NEW`、`SPIKE`、`RECURRENT`、`HARD_SIGNAL`、`KNOWN`、`STEADY`）、次数、每分钟峰值、代表性日志、上一次核实结论、关联工单与批次 | 核实一个事件时看它的 `window_counts`、`representative_message` 与 `last_batch_id` |
| `ops_signal_fingerprint` | 指纹字典：首次与最近出现、累计次数、每天的出现次数、归类（`UNKNOWN`、`NOISE`、`KNOWN_ISSUE`）、处置说明、关联工单 | 判断是新问题、复发还是慢性错误 |
| `ops_monitor_status_transition` | 监测状态翻转流水（xxljob 任务执行失败等），`processed_at` 为空的是还没归并的 | 查某监测对象最近的翻转 |
| `ops_signal_batch`、`ops_signal_batch_item` | 批次与批次里的事件；`report_id`、`result_summary` 是核实结果 | 查某个事件上一次被派到哪一批 |
| `ops_patrol_task` | 每一次巡检任务（`SCHEDULE`、`SIGNAL`、`MANUAL`）：应检清单快照、缺项、截止时间、关联轮次与报告 | 负责人对账与补查时用 |
| `ops_patrol_required_check` | 应检清单：业务线与环境下的必查项，来源 `MANUAL` 或工单回流提议 `INCIDENT`（提议停用，人确认后生效） | 写报告的 `checks` 前先看要查哪些项 |
| `ops_ticket_recheck` | 工单的每一轮复查：触发点、状态（`QUEUED`、`RUNNING`、`RESOLVED`、`UNRESOLVED`、`FAILED`）、结论、关联轮次 | 复查前看这张工单之前查到哪一步 |
| `pm_iteration_ticket` | 工单表新增闭环字段：确认人与时间、响应与解决到期时间、升级层级、关闭时间 | 复查时读原发现与修复进展 |

- 提示词：`agent.chat.context` 升到 v5，补上信号核实与工单复查的报告规则；平台数据指南（`agent.runtime/dataGuide`）末尾追加「信号事件核实」一段，说明事件表、指纹字典与核实方法。两处都由迁移 `V20261219_120000` 改，只追加不覆盖管理员维护的内容。
- 核实轮次里员工读不到代码仓库是环境问题：代码检索仍受 `workhub.mcp.repository-read-roots` 与实例白名单约束，与本需求无关。

## 工具注解

`tools/list` 的每个工具都带四个注解，供客户端判断调用前是否需要向用户确认。注解只是提示，服务端的策略守卫与审计不依赖它。两代协议拿到的是同一份清单。

| 类别 | 工具 | readOnlyHint | destructiveHint | idempotentHint | openWorldHint |
| --- | --- | --- | --- | --- | --- |
| 只读 | 其余全部工具（含启用时的 `list_workhub_documents`、`read_workhub_document`） | true | false | true | 访问数据库、服务器、ELK、禅道、Jenkins、GitLab 的为 true，其余为 false |
| 新增型 | `sync_gitlab_group_repositories` | false | false | true | true |
| 新增型 | `create_issue` | false | false | true | false |
| 新增型 | `submit_deliverable` | false | false | false | false |
| 有副作用 | `send_wecom_robot_markdown` | false | true | false | true |
| 有副作用 | `update_duty_schedule` | false | true | true | false |
| 有副作用 | `memory_save`、`memory_delete` | false | true | true | false |
| 新增型 | `assign_subordinate_task`、`report_to_superior` | false | false | false | false |
| 新增型 | `notify_agent_owner` | false | false | true（同一个平台任务只通知一次） | false |

`send_wecom_robot_markdown` 对外发消息，按保守口径标为有副作用，让客户端对它保持确认。`assign_subordinate_task`、`report_to_superior` 只新增任务与会话、不改已有内容，所以按新增型标注；同样的参数重复调用会产生第二个任务，不幂等。

## 资源与目标模型

- 资源分 DATABASE 与 SERVER 两类，均可绑定单个或多个业务线；`publicResource` 目标对所有业务线上下文可见。每个资源可配置多个 profile（连接方式），工具按 `targetKey` + `profileKey` 调用。
- 业务线的展示文字：`list_mcp_targets` 的数据库与服务器目标除 `businessLineCode`、`businessLineCodes` 外，另带 `businessLineLabel`、`businessLineLabels`，写法是「业务线名称（编码）」（全角括号、中间没有空格，例如「保费分期（BL000001）」）；目录里查不到名称时只写编码，公共资源是空串与空列表。`get_agent_organization` 的关系与任务条目、`create_issue` 与 `list_issues` 的工单条目也带 `businessLineLabel`（不限业务线的关系为 `null`）。这些键只给人看：入参匹配、鉴权、审计仍按编码，调用方不要拿它当标识用。写法与后端 `BusinessLineLabels.format` 是同一条规则（独立进程里的实现在 `McpResourceCatalog.businessLineLabel`），由 `workhub-service` 的一则单测核对两边一致（REQ-a4dda753）。
- K8s 目标是第三类目标（不属于 `publicResource` 体系）：集群保存 HTTPS 的 API 入口与只读令牌，目标把一个命名空间里允许读取的 Deployment 绑定到业务线和环境；工具按 `targetKey` + `workload` 调用，profile 只有读取限额。详见下文[K8s 只读诊断](#k8s-只读诊断)。
- SERVER 资源的 `allowedServices` 控制按服务名的状态与 journalctl 查询，`allowedLogPaths` 控制按路径的日志尾读、检索、目录浏览与文件读取；两份白名单相互独立。
- 环境编码统一大写；非公共资源的环境必须在所属业务线支持环境内（见[现状 · 环境编码](<../../../workhub-cache/docs/BL000000-工作台/现状.md>)）。
- 连接复用：SSH 连接由 `SshConnectionManager` 管理并支持 SSH 隧道（`SshTunnel`）；数据库连接经 `JdbcConnectionLeaseCache` 复用，超时与上限取 profile 配置。

## 安全边界

- [数字员工数据库脱敏与受限视图](数字员工数据库脱敏/README.md)适用于 `run_readonly_query` 和数据库发现。`APPLICATION` 表示 JDBC 仍可能读取敏感值，返回前强制处理来源列、JSON 和自由文本。`DATABASE_VIEW` 仅允许专用账号查询审核视图，同时执行应用层保护。`dataMasked=true` 不能用来判断是否已在数据库完成脱敏。

- SQL：`SqlPolicyGuard` 只允许 `SELECT`/`WITH`/`SHOW`/`DESC`/`DESCRIBE`/`EXPLAIN` 开头；拒绝注释、多语句和高风险关键字（insert、update、delete、drop、alter、set、use 等）；`SELECT`/`WITH` 未带 `LIMIT` 时自动追加。应用层守卫只是防御纵深，数据库账号权限必须在 MySQL 侧收敛为只读。
- 命令：`CommandPolicyGuard` 仅放行白名单固定程序（状态查询、journalctl、tail、grep 等），SSH 不接受任意 shell；远端不安装脚本、不执行被读取的业务脚本。
- 文件：见下文[文件与目录读取白名单](#文件与目录读取白名单)——白名单目录、逐级 O_NOFOLLOW 打开、拒绝软链接与二进制、敏感内容脱敏。
- 凭据：数据库与服务器凭据以 `workhub.mcp.master-key` 加密存储，由 `SecretResolver` 解密；内容中的常见密码、token 与认证信息输出前脱敏。业务线访问地址可配置登录账号与密码（`pm_business_line_access_config.login_password_encrypted`，同一主密钥加密），管理端接口只返回 `loginPasswordConfigured` 布尔不回显明文；`get_business_line_context`、`get_business_line_test_context`、`get_requirement_test_context` 的 `accessEndpoints` 在已配置时输出解密后的 `loginUsername`/`loginPassword`，不按环境限制，所有调用者一致，也不受角色授权“是否允许生产环境”的影响，仅用于 AI 在浏览器黑盒测试中登录该地址（REQ-12f7aadf v3.1）。外部调用的同步返回、二次授权和 `get_mcp_approval_result` 回查三条路径一致，命中二次授权时审批单结果会保存明文登录凭据。已放行的账号、密码不做文本脱敏，不参与查询、日志、附件等其他结果的脱敏豁免。
- 审计：`McpAuditLogger` 以 JSONL 追加记录每次工具调用的操作、目标、路径、限制与退出结果，不记录文件内容与查询数据；默认 `logs/mcp-audit.jsonl`，可用环境变量 `WORKHUB_MCP_AUDIT_LOG` 调整。页面 `GET /api/mcp/audits` 读取同一文件分页展示。

## 文件与目录读取白名单

对应 REQ-da3c89c7 v2（见文末相关需求）；本节配置与契约源码已实现，迁移和应用发布尚未执行。

### 一份配置

MCP 页面原“日志目录白名单”已改为“允许 AI 读取的白名单目录”，日志文件尾读、日志检索、目录浏览和文本/启动脚本读取共用。接口复用历史 `allowedLogPaths` 字段及 `allowed_log_paths_json` 列，不增加独立文件字段。

- 全部服务器当前统一默认 `/mnt`。服务器新建表单与后端创建默认一致；更新省略字段保留已有配置，显式 `[]` 禁止所有按路径读取。清空不再表示无限制。
- `/mnt` 范围外的其他目录必须先得到用户明确授权；AI 不得自行扩展或把报错路径加入白名单。页面对新增且不被原授权目录或 `/mnt` 覆盖的目录显示“明确授权并保存”，取消不发送保存请求。保存锁定已确认的请求范围并阻止重复提交。
- 修改白名单沿用现有 MCP 资源维护权限；MCP 读取工具不提供配置写入。通过资源保存 API 添加其他目录同样需要明确用户授权。
- 按服务名查询状态和 journalctl 仍由原服务白名单控制；本目录配置控制明确传入文件路径的读取。

```json
{"allowedLogPaths": ["/mnt"]}
```

页面可以直接维护这份配置；使用 `PUT /api/mcp/resources/{id}` 时应保留资源其他现有字段，不能只提交以上片段。

### 存量默认值与发布

迁移脚本：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261103_193242__unify_mcp_ai_read_paths_default_mnt.sql`。

脚本先将所有 SERVER 资源的 id、target_key、旧 allowed_log_paths_json 备份到 `bak_mcp_ai_read_paths_20261103_193242`，不复制凭据；随后把全部 SERVER 的目录统一为 `["/mnt"]`，数据库资源不变。旧的其他目录不会自动保留，后续确需读取时由用户明确授权后重新添加。此前尚未发布的独立列迁移已移除，本版不新增目录字段。

先执行该版本迁移并发布后端、前端，再刷新 MCP 工具列表，通过 `list_mcp_targets` 或业务线测试上下文确认目标环境、资源、profile 及 `allowedLogPaths`。本节不代表已修改运行环境。

### 工具与读取边界

| 工具 | 参数 | 输出及限制 |
| --- | --- | --- |
| `list_server_directory` | targetKey、profileKey、path；可选 maxDepth/maxEntries | 默认深度 1、最大 3；条数受 profile 限制、最大 1000；返回 entries（path/type/restricted/sizeBytes/modifiedAt）与 truncated |
| `read_server_file` | targetKey、profileKey、path；可选 lines/maxBytes | 行数取 profile、最大 2000；字节默认/最大 262144；返回 content、sizeBytes、truncated、dataMasked |
| `read_service_logs`（logPath） | 原有日志参数 | 同一目录白名单；默认行数和超时取 profile；按验证过的描述符尾读 |
| `search_service_logs` | 原有日志参数 | 固定字符串检索；同一目录白名单；ZIP 按描述符流式读取，条目最多 1000、单行最多 262144 字节，不解压写盘 |
| `run_readonly_query` | targetKey、profileKey、sql | 只读语句，`SELECT`、`WITH` 未带 LIMIT 时自动追加；行数、超时、字节上限由 profile 决定；返回 columns、rows、truncatedByBytes、truncatedByRows、dataMasked，两个截断标记为 true 时结果不完整 |

可选数值参数声明为 `integer`，传数字或整数字符串都可以；非法、零或负数拒绝，超出上限收敛。目录截断或文件 truncated=true 时不能认定已读取全部内容。明文检索无匹配保留退出码 1 与空输出。

`run_readonly_query` 的行数上限有两层：没有 LIMIT 的查询自动补 `LIMIT`，驱动的行数上限由 profile 决定。两层都会直接丢掉多出来的行，调用方看不出后面还有没有数据，所以实现上两层都按上限多取一行：取满上限且还有下一行时 `truncatedByRows` 为 `true`，多出的一行不返回，自动追加的 `LIMIT` 因此比上限多 1。按字节截断时 `truncatedByBytes` 为 `true`，此时不会同时报行数截断。

数字员工固定使用 `readonly`。通过目标的 `maskingStage` 和返回的 `masking.stage` 区分两条查询路径。受限视图仅支持单视图显式列或 `COUNT(*)`、已批准的条件与排序及 `LIMIT`，先用 `describe_business_schema` 查列。两条路径都不回显 SQL、参数或底层异常。

所有路径必须在已授权目录内。固定 Python 3 读取程序按目录描述符逐级 O_NOFOLLOW 打开，日志文件也不能通过软链接越界；软链接仅可在目录中展示元数据。拒绝特殊文件、常见敏感凭据目录、私钥和密钥库；文本接口只支持 UTF-8，拒绝二进制和控制字符。内容中的常见密码、token、认证信息及跨行敏感值脱敏，未知自定义格式仍需依赖最小目录授权。

目标服务器须已有 Python 3；尾读与明文检索使用已有 tail/grep，ZIP 使用 Python 标准库。不上传、不安装远端脚本，不执行被读取的业务脚本。SSH 只接收固定程序和经引用的参数，不接受任意 shell。复用 profile 超时，输出持续排空且最多保留 2 MiB。审计记录操作、资源、路径、限制和退出结果，不记录文件内容。

### 调用示例

实际 targetKey 以 `list_mcp_targets` 为准，文件路径以目录查询结果为准。

```json
{
  "name": "list_server_directory",
  "arguments": {
    "targetKey": "bl000006-test-server-10-10-116-19-22",
    "profileKey": "diagnostic",
    "path": "/mnt/etc-server",
    "maxDepth": 3,
    "maxEntries": 500
  }
}
```

```json
{
  "name": "read_server_file",
  "arguments": {
    "targetKey": "bl000006-test-server-10-10-116-19-22",
    "profileKey": "diagnostic",
    "path": "/mnt/etc-server/<应用目录>/start.sh",
    "lines": 300,
    "maxBytes": 65536
  }
}
```

`--spring.profiles.active=sit` 或 `-Dspring.profiles.active=sit` 只证明脚本内容，运行时实际 profile 仍需结合变量来源、脚本调用参数和启动日志确认。

### 关闭与回滚

保存 `allowedLogPaths=[]` 关闭按路径读取。回退应用时可保留 `/mnt` 配置；恢复备份中的其他目录属于扩权，必须逐项取得用户明确授权，不自动整表恢复。只读工具从不重启应用或执行启动脚本。

## K8s 只读诊断

测试环境的容器化应用不进 ELK，日志在 Pod 里。WorkHub 用三个只读工具直接读 K8s API（REQ-78c9b901），边界如下。

- **登记**：MCP 页「K8s 只读诊断」页签。集群保存 HTTPS 的 API 入口（Rancher 代理地址或 kube-apiserver）与只读令牌；令牌以 `workhub.mcp.master-key` 加密，只写不读，管理接口只回 `tokenConfigured`。自签证书时把集群 CA 一并保存，之后只信任该 CA；留空则用运行环境的默认信任库。入口地址必须与证书 SAN 匹配：客户端按 JDK 规则校验，地址是 IP 时只认 SAN 里的 iPAddress。Rancher 自动生成的证书通常不含节点 IP，这时用证书里的域名（例如 `rancher.<IP 去点连中划线>.nip.io`），或让运维签发含该地址的证书；「测试连接」报 TLS 握手失败时先核对这一点，不要为此关掉校验。目标把一个命名空间里允许读取的 Deployment 绑定到业务线和环境：至少一个工作负载，不支持通配；环境编码大写，且须在所选业务线共同支持的环境内。`targetKey` 留空时按「业务线-环境-k8s-命名空间」生成，重名加序号，不能与数据库、服务器目标重名。
- **只读身份**：令牌只需要目标命名空间里 Pod、ReplicaSet、Deployment、Event 与 Pod 日志的 `get`、`list`；不需要也不应该授予 exec、port-forward、patch 或任何写权限。客户端只发 GET、不跟随重定向、只访问登记的入口，响应体上限 2 MiB，连接超时 3 秒，瞬时失败（连接异常、超时、429、部分 5xx）重试一次。
- **授权**：三个工具属于能力组 `K8S_READ`，默认没有角色获授，上线后在「开放治理与风控」里给需要的角色勾选。目标不是公共资源：调用方看得到目标的业务线与环境才能用，生产目标还要「允许生产环境」；外部调用方与平台任务轮次同一口径，目录过滤与调用前校验一致。
- **边界**：只能读目标里登记过的工作负载及其 Pod。Pod 归属经 ReplicaSet → Deployment 的 controller 链逐个核对，核对不了的 Pod 不返回；不属于该工作负载的 Pod 在读日志之前就被拒绝。每个集群最多 8 个并发调用，超出返回「K8s 集群访问繁忙，请稍后重试」，这不是集群或目标异常。
- **限额（profile）**：每个目标有一个 `diagnostic` profile，页面可调：日志行数默认 200、上限 1000；超时默认 10 秒、上限 30 秒；日志字节默认 64 KiB、上限 256 KiB；事件条数默认 50、上限 100。调用方的 `lines`（1–1000）、`sinceSeconds`（1–1800 秒）、`maxEvents`（1–100）只能在 profile 之内再调小。
- **发现**：`list_mcp_targets`、`get_business_line_context`、`get_business_line_test_context`、`get_troubleshooting_context` 在调用方有可见目标时带 `kubernetesTargets`（key、集群、业务线、环境、命名空间、工作负载、profile 名），没有登记时输出与原来一致。排查上下文只列该环境的目标。目录不带令牌、CA 与入口地址，令牌在调用时按 `clusterId` 解密。
- **审计**：每次调用写一条 MCP 审计（`tool` 为 `k8s_workload_status`、`k8s_events`、`k8s_pod_logs`；记录集群入口、命名空间、工作负载、Pod、限额、状态与耗时），不记录令牌、日志内容与事件正文。日志与事件文本输出前经脱敏。

## 资源维护接口（页面用）

配置变更不通过 MCP 工具开放，仅由具备 MCP 资源维护权限的登录用户经页面接口操作：

- SSH 隧道：`GET/POST /api/mcp/bastions`、`PUT /api/mcp/bastions/{id}`、`POST /api/mcp/bastions/test-connection`
- 资源：`GET/POST /api/mcp/resources`、`PUT/DELETE /api/mcp/resources/{id}`、`POST /api/mcp/resources/test-database-connection`、`POST /api/mcp/resources/test-server-connection`
- K8s：`GET/POST /api/mcp/k8s/clusters`、`PUT/DELETE /api/mcp/k8s/clusters/{id}`、`POST /api/mcp/k8s/clusters/test-connection`；`GET/POST /api/mcp/k8s/targets`、`PUT/DELETE /api/mcp/k8s/targets/{id}`、`POST /api/mcp/k8s/targets/test-connection`。权限沿用 `ops:mcp-resource:view/create/update/delete/manage`；集群令牌与 CA 修改时留空表示沿用，`clearCaCert=true` 表示改为不校验服务端证书。`GET /api/mcp/catalog` 多一个 `kubernetesTargets`（启用的目标，没有登记时为空数组，不带令牌）
- 目录与审计：`GET /api/mcp/catalog`、`GET /api/mcp/audits`
- 接入信息：`GET /api/mcp/access`，语义见上文「接入方式」

资源目录在进程内缓存。本服务的资源、K8s 集群与目标新增、修改、删除在事务提交后立即清除缓存。在别处修改业务线、系统配置、 SSH 隧道时最迟 60 秒收敛。工具注册表随目录实例复用。员工仓库读取仍逐次核对分支和远端提交，不受该时间窗口影响。

## 配置项

| 配置 | 说明 |
| --- | --- |
| `workhub.mcp.access-token`（env `WORKHUB_MCP_ACCESS_TOKEN`） | 运行时共享访问令牌；未配置时运行端点实际不可用 |
| `workhub.mcp.public-base-url`（env `WORKHUB_MCP_PUBLIC_BASE_URL`） | 页面展示的接入基地址与 OAuth 发现地址的默认值，如 `https://workhub.example.com`；为空时页面用访问地址拼接。不影响端点本身 |
| `workhub.mcp.oauth.authorize-page-url` | 可选。填写前端授权页完整地址后，`/oauth2/authorize` 转到该页；留空由后端直出同源登录授权页 |
| `workhub.mcp.master-key` | 资源凭据加密主密钥 |
| `WORKHUB_MCP_AUDIT_LOG` | 审计文件路径，默认 `logs/mcp-audit.jsonl` |

## 相关需求

- [REQ-78c9b901 · WorkHub适配K8s](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-78c9b901-2579-4fb1-8126-1e325c7447e7-WorkHub适配K8s/v1.1草案/proposal.md>)（测试环境 K8s 与旧环境并存：提测绑定声明 `platform` 与参数映射、按命名空间核对部署证据、K8s 只读诊断三工具与能力组 `K8S_READ`，迁移 `V20261225_160000`；规格为本机草案，尚未入库）
- [REQ-da3c89c7 · MCP服务器目录与文本文件受控读取](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-da3c89c7-3acc-4a12-9140-b97359d2ea52-MCP服务器目录与文本文件受控读取/tasks.md>)
- [REQ-718a4a66 · 堡垒机共享连接按配置隔离](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-718a4a66-bdd6-492d-9fe5-c771ca94b2a3-堡垒机共享连接按配置隔离/proposal.md>)
- [REQ-0051c0a8 · 禅道Jenkins连接配置与MCP按需查询](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-0051c0a8-bfb5-4f4f-86b5-51e8ca12947e-禅道Jenkins连接配置与MCP按需查询/proposal.md>)
- [REQ-47f4429c · 数字员工企微机器人巡检推送](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-47f4429c-edfd-4572-86e9-cb98647c86d2-数字员工企微机器人巡检推送/proposal.md>)
- [REQ-44953d44 · MCP客户端兼容与便捷接入](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-44953d44-aba5-4995-8b0f-a9c0af8e2089-MCP客户端兼容与便捷接入/proposal.md>)（两代协议、工具注解与参数类型、缓存、接入信息接口和接入页签；规格为本机草案，尚未入库）
- [REQ-12f7aadf · MCP开放能力认证授权与风险治理](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-12f7aadf-db63-478e-b511-0135fdd1cb74-MCP开放能力认证授权与风险治理/proposal.md>)（OAuth 2.1、角色授权、放行清单与脱敏、双层风控与人工二次授权）。[v2 个人访问令牌自助管理](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-12f7aadf-db63-478e-b511-0135fdd1cb74-MCP开放能力认证授权与风险治理/v2草案/tasks.md>) 已完成本地验证，待入库、发布。[v3.0 非生产环境放开登录凭据](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-12f7aadf-db63-478e-b511-0135fdd1cb74-MCP开放能力认证授权与风险治理/v3草案/tasks.md>) 已合入 main，未发布。[v3.1 取消登录凭据的环境限制](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-12f7aadf-db63-478e-b511-0135fdd1cb74-MCP开放能力认证授权与风险治理/v3.1草案/tasks.md>) 已合入 main，未发布。
- [REQ-47e72fa4 · MCP读取需求增加企微审批回退](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-47e72fa4-6e43-41c6-a7e6-a64bdfbcba1d-MCP读取需求增加企微审批回退/proposal.md>)（读三工具在需求清单未命中审批编号时回退查企微审批同步表，不调企微；v1.2 起同步任务把正文也落库，迁移 `V20261218_180000`；v1.3 起附件文件也入库，两个附件工具按 `approvalCode` 读取，迁移 `V20261218_193000`；规格为本机草案，尚未入库）
- [REQ-8537152e · 数字员工巡检团队问题发现与通报闭环](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-8537152e-f758-4e65-bdd9-d625715f4bd1-数字员工巡检团队问题发现与通报闭环/proposal.md>)（不新增工具；会话来源 `SIGNAL`、`TICKET_RECHECK`，信号核实轮次可开子代理，迁移 `V20261219_100000` 到 `V20261219_140000`；在功能分支上完成联调，未合入 `main`）
- [REQ-f28567e3 · 数字分身接入IM协作平台与群聊需求上下文](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-f28567e3-09b8-4c08-8a15-65fdc5abb3a0-数字分身接入IM协作平台与群聊需求上下文/proposal.md>)（数字员工经 Agent 接入协作平台：会话来源 `AGENT_TASK`、按 @ 的人的角色授权的工具范围、`notify_agent_owner`、任务码 `AGENT_CONNECTOR`，迁移 `V20261224_093500`；接口、错误码和库表已改成中性命名，迁移 `V20261224_235900` 执行后旧名字不再可用，一期与改名批都已合入 `main` 并于 2026-12-25 发布；尚未与接入平台联调；Design 3.12 的关联已实现建立、查询、更新、解除和创建的两种模式，不再提供本地运行，迁移 `V20261225_030000`，已合入 `main`、未发布；对方 Agent 的接口与直连推送待实施）
- [REQ-3fc5ff68 · MCP一键接入增加ZCode](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-3fc5ff68-efba-46ce-99a8-350daf657c17-MCP一键接入增加ZCode/proposal.md>)（「AI 插件与一键接入」页签的 ZCode 两步卡片；已合入 main，随后被 REQ-f9aea9cb 连同页签一起下线）
- [REQ-f9aea9cb · MCP令牌与安装指令](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-f9aea9cb-898f-407f-8494-7433b09df47b-MCP令牌与安装指令/proposal.md>)（下线「AI 插件与一键接入」页签；页签改名「MCP 令牌」，创建后给出地址和「复制 MCP 安装指令」；只改前端和文档，已合入 main，2026-12-25 随发布上线）
- [REQ-d3447596 · 个人配置页签与数字员工AI密钥](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-d3447596-5267-4ddf-8f95-54f5cc801dca-个人配置页签与数字员工AI密钥/proposal.md>)（不新增工具；个人访问令牌入口移到「我的」页面，新增权限 `system:personal-config:view`，迁移 `V20261226_100000`；平台数字员工对其他使用者只开放只读与查询类工具，`update_schedule` 限归属人与管理员；同一员工最多同时执行 5 个轮次；开发与本地验证完成，未合入 main、未发布，迁移未在真实 MySQL 上执行）
- [REQ-ac608c0d · 日志采集数据源支持ELK与华为云LTS切换](<../../../workhub-cache/docs/BL000000-工作台/需求/REQ-ac608c0d-8bb0-4833-be7e-8cfa80c60081-日志采集数据源支持ELK与华为云LTS切换/proposal.md>)（不新增工具；系统预警采集与 `search_business_logs` 的日志来源按「关注业务线」范围可选 ELK 或华为云 LTS，响应带 `sourceType`，配置组 `lts.alert`，迁移 `V20261225_000500`；2027-01-01 合入 main、未发布，尚未与真实 LTS 联调）

目录字段在 `get_knowledge_context` 的结果以及 `get_business_line_context` 的 `knowledge` 中提供。使用 `repositoriesRoot`、`standardsRoot`、`workhubDocsRoot`、`playbookRepositoryRoot`、`requirementMaterialsRoot` 定位实例目录，使用 `businessLineWikiRoot` 定位业务线。WorkHub 自身生成文档的正式来源为 `workhubDocumentSource=database`。路径查询不创建目录；文件读取仍受实例白名单控制。

HTTP MCP 使用 `workhub.mcp.repository-read-roots` 中的 `@workhub-docs` 标记开启工作台归档工具。该标记仅授权查询已登记的工作台文档。移除标记后两个工具不再注册。
