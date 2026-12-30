# Design：MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17）

> SDD 流程的 Design，承接 [Proposal](proposal.md) v1.2，随完整规格由用户在会话中确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17） |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-web` 负责生成请求头写法并展示；`workhub-server` 只改文档 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.2 |
| 状态 | 已确认，已实施 |
| 当前事实核对环境、分支、时间 | Windows 本机；起草时 `workhub-web` `main` `8c12a62`、`workhub-server` `main` `5f4dd82`（两仓与 `origin/main` 一致、工作区干净）；2026-12-24 核对，2026-12-25 凌晨实施 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 页签结构：`McpResourceView.vue` 的「AI 插件与一键接入」页签（`name="ACCESS"`）由两部分组成。上面是 `McpPluginAccessPanel`：「一键免密钥安装」卡片（五个按钮、三行说明）和插件市场壳卡片。下面是折叠区「内部共享 Token 兼容接入（仅供管理员与数字员工内部通道使用）」：接入地址、内部共享 Token（有 MCP 资源管理权限才显示明文）、客户端单选（`ACCESS_CLIENTS`，默认选中 ZCode）和「静态 Token 兼容片段」。
  - 地址来源：`McpPluginAccessPanel` 用 `fetchMcpPluginBundle()` 取到 `McpPluginBundle`，其中 `mcpEndpoint` 就是卡片上显示的「统一远程 MCP 地址」，由后端按对外地址生成。
  - 现有生成逻辑：`mcpClientAccess.ts` 已有 `remoteServer(endpoint, token)`、占位符常量 `TOKEN_PLACEHOLDER`（`<TOKEN>`）和 `buildClientSnippet`。
- 当前接口、数据及配置：`GET /api/mcp/access/plugin-bundle` 的响应不变；没有数据库读写。
- 事实来源（路径、提交、环境或只读证据）：
  - 上述代码：`workhub-web` `8c12a62`。
  - ZCode 命令行能力：本机 `D:\zcode\resources\glm\zcode.cjs`，`--help` 输出版本 0.18.4；在一次性临时目录的隔离环境变量下执行，没有碰真实的 `~/.zcode`。
  - ZCode 配置格式：ZCode 配置指引与 MCP 诊断指引（zcode-guide 插件 0.3.0）。用户级配置 `~/.zcode/cli/config.json` 的 `mcp.servers`；`http` 类型必填 `url`，可选 `headers`、`enabled`、`timeoutMs`；字段名是严格的，多出未知字段该服务被丢弃；桌面端可以在「设置 → MCP」里查看状态和修改；改完要重开会话。
- 尚未核实的假设：
  1. 带令牌的 ZCode 配置没有在本机做过真实连接（文档口径是「核对 ≠ 真实连接」）。本需求的页面改动不依赖它，列为可选验证，本次没有做。
  2. 「在 ZCode 的『设置 → MCP』里新增一个 HTTP 服务」这句指引来自 ZCode 配置指引的文字，没有在桌面端界面上逐个核对过菜单和按钮名称。
  3. v1.0 依赖的「ZCode 收到 401 会自动发起 OAuth 登录」仍未验证。v1.1 起把令牌写进配置，不再依赖它，页面上也不对 ZCode 写「免密钥」。

## 2. 系统架构

- 总体方案和设计目标：只改前端。地址用页面已经拿到的 `mcpEndpoint`，请求头写法由一个纯函数生成，页面只展示和复制。不加接口字段、不加数据、不加开关。
- 主要流程、数据流和状态流：员工打开页签 → 面板取到 `mcpEndpoint` → 卡片第一步显示这个地址 → 员工复制地址放进 ZCode → 到「个人访问令牌」页签生成令牌 → 回来复制第二步的请求头并把 `<TOKEN>` 换成令牌，配置到该服务 → 新开会话时 ZCode 带着令牌连接 MCP。
- 前端页面、交互与后端规则边界：请求头写法只在 `mcpClientAccess.ts` 里拼；后端不改。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `mcpClientAccess.ts`（web） | 生成请求头写法 | 展示 | 入参 `token`；出参字符串 | 无 |
| `McpPluginAccessPanel.vue`（web） | 新卡片、两步说明、复制到剪贴板 | 拼请求头内容 | `bundle.mcpEndpoint` | 上面的函数 |
| `workhub-server` | 不改代码，只改文档 | — | — | — |

## 3. 契约与数据模型

- API/事件提供方与消费者：没有接口变更，没有数据变更。以下只是前端内部的一个函数约定，权威文件是 `src/views/system/mcpClientAccess.ts`。
- 新增契约：`buildAuthorizationHeader(token)`，返回 `Authorization: Bearer ` 加令牌；`token` 为空时用占位符 `<TOKEN>`。

```text
Authorization: Bearer <TOKEN>
```

- 请求、响应、字段语义、默认值/空值、错误码和状态：`Authorization`、冒号、一个空格、`Bearer`、一个空格、令牌，顺序固定。纯函数，没有错误分支。
- 幂等、并发、重试和重复执行行为：没有副作用。
- 数据归属、关键约束、迁移及历史兼容：不涉及。
- 数据库变更：不适用。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：页面不接收、不展示真实令牌，只有占位符；`mcpEndpoint` 本来就显示在页面上。看到这张卡片不需要新增权限（页签现有权限不变）。
- 性能、容量和时效：一个字符串拼接，可忽略。
- 失败处理、降级与补偿：复制失败沿用面板现有的「浏览器限制自动复制，请手动选择复制」提示。没有外部调用。
- 日志、监控、告警与审计：不新增。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只发前端；后端没有代码变更，不需要重启。文档在 `workhub-server` 单独提交。
- 灰度或开关：没有新开关。ZCode 用户实际能否用，仍由「外部 MCP 总开关」、个人令牌开关和角色 MCP 授权决定。
- 数据备份与前后校验：不涉及数据。
- 回滚条件、步骤与不可逆部分：还原前端提交即可；没有不可逆部分。
- 生效并核实后需要更新的文档：`docs/研发规范/mcp-server.md`「接入方式」已补；本方案副本已复制到 `docs/研发规范/SDD/归档/` 并在 README 索引加行；工作台《现状》《迭代日志》尚未回填。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 → 第 3 节的函数与第 2 节的新卡片。
- 明确非范围是否被保持：保持。后端、折叠区、「一键免密钥安装」卡片、插件市场壳都没有动。
- 待确认问题：无。v1.1 列出的三个默认口径（卡片单独一张、放在「一键免密钥安装」之后；令牌写员工自己的个人访问令牌；可选验证）已随用户 2026-12-25 的最终口径定稿，其中卡片内容由用户改写为「地址 + 生成并配置令牌」两步。
- 契约、ADR 及 Tasks 的关联链接：[Proposal](proposal.md)、[Tasks](tasks.md)；本需求不需要单独的契约文件和 ADR。
