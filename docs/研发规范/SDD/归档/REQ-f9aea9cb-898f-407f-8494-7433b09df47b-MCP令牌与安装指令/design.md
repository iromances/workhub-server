# Design：MCP令牌与安装指令（REQ-f9aea9cb-898f-407f-8494-7433b09df47b）

> SDD 流程的 Design，承接 [Proposal](proposal.md) v1.0。按用户 2026-12-25 的六点指示实施后补记。默认口径 D-1 到 D-5 汇报给用户后，用户没有要求修改。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | MCP令牌与安装指令（REQ-f9aea9cb-898f-407f-8494-7433b09df47b） |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-web` 负责页面和安装指令；`workhub-server` 只改文档 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | 已实施，已合入两仓 `main` 并推送 |
| 当前事实核对环境、分支、时间 | Windows 本机；起草时 `workhub-web` `main` `448bd0d`、`workhub-server` `main` `c5f4e59`（两仓与 `origin/main` 一致）；2026-12-25 核对并实施 |

## 1. 现状与证据

- 当前流程、模块和代码位置（改动前）：
  - 页签结构：`McpResourceView.vue` 的 `activeTab` 有七个取值，`ACCESS` 就是「AI 插件与一键接入」。页签上半部分是 `McpPluginAccessPanel`，下半部分是折叠区「内部共享 Token 兼容接入」。数据来自 `fetchMcpAccess()` 和 `fetchMcpPluginBundle()`。
  - 令牌页：`McpPersonalTokensPanel.vue`。`context.mcpEndpoint` 是接入地址，`createMyMcpPersonalToken()` 的响应里有 `meta`（记录）和 `token`（明文，只返回这一次）。路由被 KeepAlive 缓存，面板用 `generation` 计数丢弃离开页面后才返回的请求结果。
  - 自助入口：只有自助资格的账号由 `McpView.vue` 进入，只挂载一个页签；`menuTree.ts` 和 `types/menu.ts` 里只有注释提到页签名。
- 当前接口、数据及配置：没有接口变更，没有数据库读写。开发库 2026-12-24 查得外部 MCP 总开关和个人令牌开关均已打开。
- 事实来源：`workhub-web` `448bd0d`；`workhub-server` `c5f4e59`。
- 尚未核实的假设：
  1. AI 客户端收到安装指令后能否正确写入自己的 MCP 配置，没有做真实验证。
  2. 本轮验证时内置浏览器不可用（报 `browser guest not attached`），页面实测改用无头 Edge 完成；登录后的正式页面没有走查。

## 2. 系统架构

- 总体方案和设计目标：只改前端。删除一个页签及其专用代码；令牌页增加一个纯函数生成安装指令，把地址和令牌拼成一段话。不加接口字段、不加数据、不加开关。
- 主要流程、数据流和状态流：员工填用途、客户端等级和期限 → 点「生成 MCP 令牌」→ 服务端返回记录和明文 → 页面显示提示区（引导文字、地址、明文、可展开的指令全文）→ 点「复制 MCP 安装指令」把整段话写入剪贴板 → 员工把这段话发给自己电脑上的 AI，由 AI 写入客户端配置 → 员工点「关闭」，提示区消失 → 以后在列表操作列点「复制安装指令」。
- 明文在页面里的生命周期：创建成功时写入面板内的 `createdTokens`（记录 ID 到明文的 `Map`，不是响应式数据）。路由失活、组件卸载、登录令牌或用户名变化时，`clearPanel()` 清空它。它不写 localStorage、sessionStorage 或 Cookie。
- 前端页面、交互与后端规则边界：后端不变。令牌能不能用，仍由服务端的开关和角色 MCP 授权决定。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `mcpInstallInstruction.ts`（web，新增） | 把地址和令牌拼成安装指令；提供占位符常量 | 展示、复制 | 入参 `endpoint`、`token`（可为 `null`）；出参字符串 | 无 |
| `McpPersonalTokensPanel.vue`（web） | 提示区、两个复制入口、明文的内存保存、复制失败的兜底 | 拼指令内容 | `context.mcpEndpoint`、创建响应 | 上面的函数 |
| `McpResourceView.vue`、`api/mcp.ts`、`types/mcp.ts`（web） | 删除页签及其专用代码 | — | — | — |
| `workhub-server` | 不改代码，只改文档 | — | — | — |

## 3. 契约与数据模型

- API/事件提供方与消费者：没有接口变更，没有数据变更。以下是前端内部的函数约定，权威文件是 `src/views/system/mcpInstallInstruction.ts`。
- 新增契约：`buildMcpInstallInstruction(endpoint: string, token: string | null): string`；占位符常量 `TOKEN_PLACEHOLDER` 的值是 `<你的 MCP 令牌>`。

安装指令全文（`<接入地址>` 即 `endpoint`，`<令牌>` 即 `token`；`token` 为 `null` 时放占位符）：

```text
请帮我把下面这个 MCP 服务配置到我正在用的 AI 客户端里，配置完确认能连上。

- 服务名：workhub
- 连接方式：Streamable HTTP
- 地址：<接入地址>
- 认证：请求头 Authorization: Bearer <令牌>

要求：
1. 按你所在客户端的 MCP 配置方式写入，例如 ZCode 写在 ~/.zcode/cli/config.json 的 mcp.servers。
2. 这是我的 MCP 令牌，只写进我这台电脑的客户端配置，不要写进任何项目仓库，也不要发给其他人。
3. 配置后新开一个会话，列出 workhub 的工具，确认连接成功。
```

- 请求、响应、字段语义、默认值/空值、错误码和状态：纯函数，没有错误分支。`endpoint` 为空时「地址」一行后面是空的；页面传入的是接口返回的 `mcpEndpoint`，没有另做空值处理。
- 幂等、并发、重试和重复执行行为：没有副作用。
- 两个复制入口的成功提示：带明文时「MCP 安装指令已复制」；带占位符时「安装指令已复制，请把其中的占位符换成你保存的这枚令牌」。
- 复制失败：浏览器限制自动复制时（例如页面没有焦点），提示区里会展开「查看安装指令内容」并选中全文，提示「浏览器限制自动复制，请按 Ctrl+C 或 ⌘C 复制选中内容」；列表入口没有可展开的内容，提示「浏览器限制自动复制，请点击页面后再试一次」。
- 数据归属、关键约束、迁移及历史兼容：不涉及。
- 数据库变更：不适用。
- 删除的接口封装和类型：`fetchMcpAccess()`、`fetchMcpPluginBundle()`、`McpAccess`、`McpPluginBundle`。对应的后端接口保留（Proposal 的 D-4）。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：
  - 令牌明文只留在页面内存，离开页面或切换账号即清空；不写浏览器存储。
  - 安装指令里有令牌明文，复制后剪贴板里也就有了。指令正文要求 AI 只写进本机客户端配置、不写进项目仓库、不发给他人；这只是对 AI 的要求，页面不做技术限制。
  - 实测用的是临时页面和假数据（假地址、`wh_pat_SCRATCH` 开头的假令牌），没有创建真实令牌。
- 性能、容量和时效：一个字符串拼接，可忽略。
- 失败处理、降级与补偿：复制失败见第 3 节。创建和吊销失败的提示沿用原有逻辑，接口封装的兜底文案是「MCP 令牌操作失败」。
- 日志、监控、告警与审计：不新增。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只发前端。后端没有代码变更，不需要重启。文档在 `workhub-server` 单独提交。合并时远端 `main` 上已有一批未发布的 Agent 接入改名改动，本机两个主目录的 `main` 按用户指示没有拉取，所以合并是在独立工作树里基于远端 `main` 完成后直接推送的；前端页面要等下一次发布才更新。
- 灰度或开关：没有新开关。员工实际能否用，仍由「外部 MCP 开放总开关」、「MCP 令牌」开关和角色 MCP 授权决定。
- 数据备份与前后校验：不涉及数据。
- 回滚条件、步骤与不可逆部分：还原前端提交即可；没有不可逆部分。删除的三个文件在 Git 历史里。
- 生效并核实后需要更新的文档：`docs/研发规范/mcp-server.md` 和 `plugins/workhub-mcp-marketplace/README.md` 已随本需求修改；本方案副本在 `docs/研发规范/SDD/归档/` 并在 README 索引加行；工作台《现状》《迭代日志》尚未回填。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 的六点 → 第 2 节的流程、第 3 节的函数。
- 明确非范围是否被保持：保持。后端、数据库、其余页签都没有动。
- 默认口径：Proposal 的 D-1 到 D-5 已汇报给用户，用户没有要求修改，按现状保留。D-1（页面上不再展示内部共享 Token）和 D-4（后端接口与报错文案保留）影响管理员和后续清理，将来要调整时另立需求。
- 契约、ADR 及 Tasks 的关联链接：[Proposal](proposal.md)、[Tasks](tasks.md)；本需求不需要单独的契约文件和 ADR。上一版接入卡片方案见 [REQ-3fc5ff68](../REQ-3fc5ff68-efba-46ce-99a8-350daf657c17-MCP一键接入增加ZCode/proposal.md)，已由本需求取代。
