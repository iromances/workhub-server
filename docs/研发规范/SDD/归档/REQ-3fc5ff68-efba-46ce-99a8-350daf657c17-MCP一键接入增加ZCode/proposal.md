# Proposal：MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17）

> SDD 流程的 Proposal，作为 Design 的需求边界。规格已由用户在会话中确认，确认记录见 [Tasks](tasks.md) 第 4 节。AI 不得自行填写“已批准”。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17） |
| 涉及仓库与功能域 | `workhub-web`：系统管理 → MCP →「AI 插件与一键接入」页签（`McpPluginAccessPanel.vue`、`mcpClientAccess.ts` 及其单测）。`workhub-server`：只改文档——`docs/研发规范/mcp-server.md`「接入方式」一句和本方案的归档副本，不改代码 |
| 所属项目或业务线 | 工作台（BL000000） |
| 版本 | v1.2 |
| 状态 | 已确认，随同名分支合入两仓 `main`。2026-12-24 起草 v1.0（ZCode 不填 Token、靠 OAuth 自动登录，后端加字段）；同日按用户「页面写两步，配置mcp的地址， 第二步配置令牌」改为 v1.1；2026-12-25 凌晨用户给出最终口径并授权合并推送，定稿 v1.2。2026-12-25 上午被 [REQ-f9aea9cb](../REQ-f9aea9cb-898f-407f-8494-7433b09df47b-MCP令牌与安装指令/proposal.md) 取代：「AI 插件与一键接入」页签整体下线，ZCode 改为用「MCP 令牌」页签的「MCP 安装指令」接入 |
| 目标系统 | WorkHub 前端。外部依赖 ZCode 的 MCP 配置格式（ZCode 配置指引，已核对） |
| 原始需求来源及版本 | 用户 2026-12-24 至 12-25 会话，按时间顺序：<br>① 「mcp下增加zcode」——没有指明位置，本方案按现状核实定为「AI 插件与一键接入」页签<br>② 看过 v1.0 的说明后：「页面写两步， 配置mcp的地址， 第二步配置令牌」<br>③ 看过 v1.1 的说明后：「第一步：配置 MCP 地址  http://<WorkHub地址>/api/mcp/runtime」「第二步：生成并配置令牌」「简化下，改完后合并到main并推送」 |
| 研发分支 | `feature/REQ-3fc5ff68-mcp-zcode-access`（两仓同名；各自在独立的 worktree 目录开发） |
| 负责人 | 待确认 |
| 评审人 | 待确认 |

## 1. Why：背景与问题

### 1.1 「一键免密钥安装」卡片里没有 ZCode

「系统管理 → MCP → AI 插件与一键接入」页签的第一张卡片叫「一键免密钥安装（OAuth 2.1 自动登录 · 安装一次随服务端热更新）」，有五个按钮：Cursor 一键安装、VS Code 一键安装、复制 Claude Code 命令、复制 Codex 命令、复制 ChatGPT / Claude 地址。没有 ZCode。

### 1.2 ZCode 只藏在页签下方的折叠区里

同一个页签下方有一个折叠区「内部共享 Token 兼容接入（仅供管理员与数字员工内部通道使用）」，里面的客户端单选第一个就是 ZCode，显示带 Token 的「静态 Token 兼容片段」。折叠区的提示写着「普通员工请使用上方 OAuth 2.1 免密钥一键接入」，而上方没有 ZCode。顶部网络提示和第三张卡片的标题（「ZCode / Claude Code / Codex 私有插件市场壳」）又都把 ZCode 列为可接入的客户端。

### 1.3 影响与后果

- 受影响用户/角色：用 ZCode 连 WorkHub MCP 的员工。
- 不解决的后果：用 ZCode 的员工在这个页签里找不到自己客户端的接法，只能照 Claude Code 的写法自己猜，或者展开写着「仅供管理员」的折叠区去找。

## 2. What：目标与范围

### 本期目标

1. 「AI 插件与一键接入」页签增加 ZCode 的接法，按两步写：第一步配置 MCP 地址，第二步生成并配置令牌。

### 本期交付范围

1. 前端：页签里新增一张「ZCode 接入」卡片。第一步给出 MCP 地址；第二步说明到「个人访问令牌」页签生成令牌，并给出请求头写法 `Authorization: Bearer <TOKEN>`。两步各带一个复制按钮。
2. 前端：请求头写法由 `mcpClientAccess.ts` 的 `buildAuthorizationHeader` 生成，并补单测。
3. 文档：`docs/研发规范/mcp-server.md` 的「接入方式」补一句。

### 明确不做

1. 不做 ZCode 的深链接，也不做「一条命令添加 MCP」。核实过：ZCode 命令行 0.18.4 的命令只有 app-server、commands、doctor、login、logout、plugins、skills、tui、version，没有 `mcp add`；MCP 只能在会话里用 `/mcp list|status|connect|disconnect` 查看和连接。
2. 不改「一键免密钥安装」卡片里的五项。那是 OAuth 免密钥的接法，ZCode 这次要填令牌，不混进去。
3. 不改折叠区「内部共享 Token 兼容接入」、「个人访问令牌」页签和插件市场壳。
4. 后端不改代码。卡片里的地址直接取接口已经返回的 `mcpEndpoint`。
5. 卡片里不放整段 JSON 配置（用户要求简化）。需要配置文件写法的，折叠区里 ZCode 的「静态 Token 兼容片段」仍然保留。

### 约束与依赖

- 依赖的代码和文档：REQ-12f7aadf 做的页签和接口；`mcpClientAccess.ts` 里已有的占位符常量。
- ZCode 配置格式（ZCode 配置指引）：`~/.zcode/cli/config.json` 的 `mcp.servers`，`http` 类型必填 `url`，可选 `headers`、`enabled`、`timeoutMs`；多写未知字段时这个服务会被整个丢弃。请求头 `Authorization: Bearer <令牌>` 就是文档客户端表 ZCode 行标「已核对」的那一种写法。
- 令牌来源：员工用本人在「个人访问令牌」页签创建的令牌（要求个人令牌开关已开，开发库 2026-12-24 已开）；没有权限的找管理员。管理员测试可以用折叠区里的内部共享 Token，页面原有的「请勿分发给普通员工」提示继续有效。
- 安全：卡片上只放占位符 `<TOKEN>`，页面不展示、也不接收任何真实令牌。

## 3. Done：成功标准

| 编号 | 可观察的验收条件 | 核对方式 | 来源/确认人 |
| --- | --- | --- | --- |
| AC-01 | 页签里「一键免密钥安装」卡片之后出现「ZCode 接入」卡片，分「第一步：配置 MCP 地址」「第二步：生成并配置令牌」两步 | 页面走查 | 用户 2026-12-25 的最终口径 |
| AC-02 | 第一步显示的地址等于上方卡片的「统一远程 MCP 地址」（接口返回的 `mcpEndpoint`）；点「复制地址」复制到同一个地址 | 页面走查 | 同上 |
| AC-03 | 第二步显示 `Authorization: Bearer <TOKEN>`，说明里写明到「个人访问令牌」页签生成令牌、把 `<TOKEN>` 换成令牌；点「复制请求头」复制到同样的内容 | 单测 + 页面走查 | 同上 |
| AC-04 | 「一键免密钥安装」卡片、插件市场壳卡片、折叠区和其他页签不变 | 对比改动范围与页面 | 同上 |

**可选，不计入交付，本次没有做：** 真实连接验证——把卡片上的地址和一枚真实令牌放进 ZCode，确认能连上并列出工具。文档对 ZCode 行的口径仍是「核对过写法，不等于做过真实连接」。要做这一步需要用户授权（用到本机 ZCode 和真实令牌）。
