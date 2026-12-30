# Tasks：MCP令牌与安装指令（REQ-f9aea9cb-898f-407f-8494-7433b09df47b）

> SDD 流程的 Tasks。任务来自本次 Design 和契约。各任务的真实结果写在该任务的「状态及真实结果」里。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码）：MCP令牌与安装指令（REQ-f9aea9cb-898f-407f-8494-7433b09df47b）
- 涉及仓库与功能域：`workhub-web`（系统管理 → MCP 页）；`workhub-server`（只改文档：`docs/研发规范/mcp-server.md`、`plugins/workhub-mcp-marketplace/README.md`、SDD 归档副本及其 README 索引）
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：Design v1.0（函数约定写在 Design 第 3 节）
- 研发分支：`feature/REQ-f9aea9cb-mcp-token-install`（两仓同名）。用 `git worktree` 另开目录开发：前端 `D:\IDEAWorkspace\workhub-web-mcp-token`、后端 `D:\IDEAWorkspace\workhub-server-mcp-token`；共用的 `main` 工作区没有改动
- 任务计划状态：已实施并验证。用户 2026-12-25 指示「都合并到main并推送」后合入两仓 `main` 并推送；默认口径 D-1 到 D-5 已汇报，用户没有要求修改
- 负责人：待确认
- 评审人：待确认

提交说明：前端的主体改动（T-01 到 T-04）由开发本需求的会话完成实现和验证。该会话 2026-12-25 01:01 中断后，协调会话于 06:48 把工作区里的改动原样提交成 `b1f3f95`（15 个文件，没有新增改动），06:49 提交了它自己写的 `mcp-server.md` 五行改动 `58b5459`。协调取消后这两个提交交回原会话：`58b5459` 的内容读过，与实现一致，保留并在其基础上补齐；之后原会话提交了 `1829706`（安装指令两处措辞）和后端文档的补充。用户 2026-12-25 指示合并推送后，原会话在后端功能分支上补了一笔规格状态的更新，然后在独立工作树里基于远端 `main`（`workhub-server` `70981c5`、`workhub-web` `0f66fe7`）各生成一个合并提交并推送，标题是 `merge: MCP令牌与安装指令（REQ-f9aea9cb）`。后端合并时 `mcp-server.md` 有两处冲突，手工合并：令牌相关的两步和相关需求清单里新增的两行用本需求的，分身运行方式的第三步和 REQ-f28567e3 一行用远端 `main` 的。

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 删除「AI 插件与一键接入」页签及其专用代码 | `McpResourceView.vue`、`api/mcp.ts`、`types/mcp.ts`；删除三个文件 | 无 | 无 | Design 第 3 节；AC-01 | 已完成 |
| T-02 | 文案改称「MCP 令牌」 | 十个 `.vue` / `.ts` 文件 | 无 | 与 T-01 同一提交 | AC-02 | 已完成 |
| T-03 | 安装指令的生成函数和单测 | `mcpInstallInstruction.ts`、`tests/mcp-personal-token.test.mjs` | 无 | 无 | Design 第 3 节；AC-04 | 已完成 |
| T-04 | 创建后的提示区、两个复制入口和明文的内存保存 | `McpPersonalTokensPanel.vue` | T-01、T-03 | 无 | Design 第 2 节；AC-03 到 AC-06 | 已完成 |
| T-05 | 文档与方案归档 | `mcp-server.md`、插件市场 `README.md`、SDD 归档副本、README 索引 | T-04 | 无 | Design 第 5 节 | 已完成 |
| T-06 | 验证和交付 | 验证记录 | T-01 到 T-05 | 无 | AC-01 到 AC-07 | 已完成 |

执行顺序：T-01 到 T-04 在同一个前端提交 `b1f3f95` 里；T-05 在后端功能分支的提交里。

## 3. 任务明细

### T-01：删除「AI 插件与一键接入」页签及其专用代码

- 描述与目标：从 `McpResourceView.vue` 删掉 `ACCESS` 页签和它的数据加载、样式；删除只被这个页签使用的 `McpPluginAccessPanel.vue`、`mcpClientAccess.ts`、`mcpClientAccess.test.ts`、`fetchMcpAccess()`、`fetchMcpPluginBundle()`、`McpAccess`、`McpPluginBundle`。
- 允许修改范围：`src/views/system/McpResourceView.vue`、`src/api/mcp.ts`、`src/types/mcp.ts`，以及被删除的三个文件。
- 明确不修改范围：后端；其余六个页签；`McpCapabilityGroupSummary`（别处还在用，保留）。

验收条件：

- [x] `activeTab` 的取值里没有 `ACCESS`，模板里没有 `name="ACCESS"` 的页签。
- [x] 前端源码里不再有 `McpPluginAccessPanel`、`mcpClientAccess`、`fetchMcpAccess`、`fetchMcpPluginBundle` 的引用。
- [ ] 登录后的正式页面上「AI 插件与一键接入」页签消失。没有验证：本会话没有登录态。

状态及真实结果：已完成，在提交 `b1f3f95` 里。按提交统计，`McpResourceView.vue` 改动 177 行（几乎全是删除，只新增两行），`api/mcp.ts` 改动 14 行，`types/mcp.ts` 删除 28 行；另删除 `McpPluginAccessPanel.vue`（232 行）、`mcpClientAccess.ts`（97 行）、`mcpClientAccess.test.ts`（36 行）。2026-12-25 07:55 检索 `src` 和 `tests`，上述名字零命中。

### T-02：文案改称「MCP 令牌」

- 描述与目标：页面上的「个人令牌」「个人访问令牌」统一改称「MCP 令牌」。
- 允许修改范围：`McpView.vue`、`McpResourceView.vue`、`McpPersonalTokensPanel.vue`、`McpPersonalTokenTab.vue`、`mcpPersonalToken.ts`、`McpGovernancePanel.vue`、`api/mcp.ts`、`layouts/menuTree.ts`、`types/menu.ts`、`mcpInstallInstruction.ts`。
- 明确不修改范围：后端代码及其报错文案（Proposal 的 D-4）。

验收条件：

- [x] 两个入口的页签名都是「MCP 令牌」。
- [x] 列表标题「我的 MCP 令牌」、创建按钮「生成 MCP 令牌」、空列表「暂无 MCP 令牌」、吊销确认「吊销 MCP 令牌」、吊销成功「MCP 令牌已吊销」。
- [x] 开放治理页的开关标签是「MCP 令牌(PAT)」。
- [x] 前端源码和用例里检索「个人访问令牌」「个人令牌」，零命中。

状态及真实结果：已完成，在提交 `b1f3f95` 里；`mcpInstallInstruction.ts` 里剩下的一处「个人令牌」由 `1829706` 改掉。2026-12-25 07:55 检索 `src` 和 `tests`，「个人访问令牌」「个人令牌」「AI 插件与一键接入」零命中。

### T-03：安装指令的生成函数和单测

- 描述与目标：新增 `buildMcpInstallInstruction(endpoint, token)`，按 Design 第 3 节输出一段给 AI 的话；在 `tests/mcp-personal-token.test.mjs` 里补两条用例。
- 允许修改范围：`src/views/system/mcpInstallInstruction.ts`、`tests/mcp-personal-token.test.mjs`。
- 明确不修改范围：其余源码。

验收条件：

- [x] 指令里有地址和 `Authorization: Bearer <令牌>`，并交代 AI 不要写进项目仓库。
- [x] `token` 为 `null` 时令牌处是 `<你的 MCP 令牌>`，不出现 `null` 或 `undefined`。

状态及真实结果：已完成，在提交 `b1f3f95` 里。`1829706` 把指令里的「连接方式：HTTP」改成「连接方式：Streamable HTTP」、「这是我的个人令牌」改成「这是我的 MCP 令牌」。用例断言的是地址、请求头和「不要写进任何项目仓库」，不受这两处影响。

### T-04：创建后的提示区、两个复制入口和明文的内存保存

- 描述与目标：创建成功后显示提示区；「关闭」后列表操作列仍能复制安装指令。
- 允许修改范围：`src/views/system/McpPersonalTokensPanel.vue`。
- 明确不修改范围：后端；`McpPersonalTokenTab.vue` 的进入条件。

验收条件：

- [x] 提示区的引导文字写明：点「复制 MCP 安装指令」，把复制到的内容发给自己电脑上的 AI（例如 ZCode），它会自动配置好 WorkHub MCP。
- [x] 提示区同时列出「MCP 地址」和「MCP 令牌」，有「查看安装指令内容」（默认收起）、「复制 MCP 安装指令」和「关闭」。
- [x] 点「关闭」后提示区消失。
- [x] 操作列有「复制安装指令」；已吊销的令牌置灰。
- [x] 明文只在内存：`clearPanel()` 清空 `createdTokens`，路由失活、组件卸载、登录令牌或用户名变化都会触发。

状态及真实结果：已完成，在提交 `b1f3f95` 里，`McpPersonalTokensPanel.vue` 改动 104 行。实测结果见 T-06。

### T-05：文档与方案归档

- 描述与目标：让文档与页面一致，并把本方案归档。
- 允许修改范围：`docs/研发规范/mcp-server.md`；`plugins/workhub-mcp-marketplace/README.md`；`docs/研发规范/SDD/归档/` 下本需求的目录与 `README.md` 索引；REQ-3fc5ff68 归档副本里加「已被取代」的说明。
- 明确不修改范围：其余文档；`workhub-cache` 里其他需求的草稿。

验收条件：

- [x] `mcp-server.md` 写明页签已下线、两个接入信息接口保留但没有页面调用、页签改称「MCP 令牌」、安装指令的全文和操作列按钮的行为。
- [x] 插件市场 `README.md` 的分发步骤不再指向被删的页签。
- [x] 归档目录含 `proposal.md`、`design.md`、`tasks.md`，README 索引加一行。
- [x] REQ-3fc5ff68 的 `proposal.md` 和 `tasks.md` 注明已被本需求取代。

状态及真实结果：已完成。`58b5459` 改了 `mcp-server.md` 的五处（页签改名、页签下线、令牌页给安装指令、「IM 数字分身的本地运行方式」第二步，该节在远端 `main` 上已改名「接入平台数字分身的本地运行方式」）；之后在后端功能分支上补了开关叫法、安装指令全文、相关需求两行、插件市场 `README.md`、归档副本与索引。

### T-06：验证和交付

- 描述与目标：七条验收逐条有证据；未经用户指示不合并、不推送、不重启前后端。
- 明确不修改范围：运行中的 8080、9091 和两个主目录（按用户指示，发布前不在主目录里拉取或合并 `main`）。

验收条件：

- [x] AC-01 到 AC-07 逐条有证据，没有证据的写明没有验证。
- [x] 测试或走查有失败时如实记录。
- [x] 合并与推送。用户 2026-12-25 指示「都合并到main并推送」后完成，做法见本节。

状态及真实结果：

2026-12-25 00:40 前后，在前端 worktree 里对与 `b1f3f95` 相同的代码：

- 类型检查：`vue-tsc --noEmit -p tsconfig.app.json` 和 `tsc --noEmit -p tsconfig.node.json` 均无报错（退出码 0）。
- 构建：`vite build` 输出到临时目录，`✓ built in 1m 35s`（退出码 0），没有动仓库的 `dist`。
- 前端全部用例：`node --test tests/*.test.mjs` 共 314 项，通过 314、失败 0。
- 临时页面实测。内置浏览器本轮不可用，改用无头 Edge 打开一张临时页面，挂载 `McpPersonalTokensPanel`，接口换成假数据（`mcpEndpoint` 为 `http://10.10.116.88:8080/api/mcp/runtime`），并记录剪贴板内容：
  - 初始列表：旧令牌行有可点的「复制安装指令」和「吊销」；已吊销行的「复制安装指令」置灰。
  - 点「生成 MCP 令牌」后：引导文字、「MCP 地址」行、「MCP 令牌」行都在，「查看安装指令内容」默认收起。
  - 提示区点「复制 MCP 安装指令」：剪贴板里是带这枚令牌明文的完整指令，提示「MCP 安装指令已复制」。
  - 点「关闭」：提示区消失。
  - 列表里刚创建的令牌点「复制安装指令」：剪贴板里是带明文的指令。
  - 以前创建的令牌点「复制安装指令」：令牌处是 `<你的 MCP 令牌>`，提示「安装指令已复制，请把其中的占位符换成你保存的这枚令牌」。
  - 页面没有脚本错误。
- 临时页面、临时配置和临时实例（9092）在验证后删除、停止，没有进入提交。

2026-12-25 06:46，协调会话用备份的临时页面复跑了一次，截图在 `%TEMP%\wh-mcp-token-shots-20261225\`（`created.png` 是创建后的提示区，`list.png` 是关闭后的列表）。

2026-12-25 07:52 至 07:53，在前端 worktree 里对 `1829706` 重跑（走共享构建锁，可提交内存余量 3.81 GB）：

- 前端全部用例：共 314 项，通过 314、失败 0（17.3 秒）。
- 类型检查：`vue-tsc`、`tsc` 均无报错（退出码 0）。
- 构建：`vite build` 输出到临时目录，`✓ built in 1m 4s`（退出码 0），133 个文件。

验收逐条：

| 验收 | 状态 | 证据 |
| --- | --- | --- |
| AC-01 | 通过，正式页面未走查 | T-01 的源码核对与构建 |
| AC-02 | 通过 | T-02 的源码检索；截图里的页签名、标题、按钮 |
| AC-03 | 通过 | `created.png`；实测的提示区内容 |
| AC-04 | 通过 | 实测的剪贴板内容；T-03 的两条用例 |
| AC-05 | 通过 | `created.png` 里的引导文字 |
| AC-06 | 通过 | 实测的关闭与两个列表入口；`list.png` |
| AC-07 | 通过 | 两次的类型检查、构建、用例 |

剩余风险：

- 没有在登录后的正式页面上走查，只在临时页面上验证了令牌面板；被删页签这一侧只有源码核对和构建。
- 页面上不再展示内部共享 Token 和各客户端配置片段（Proposal 的 D-1）；接口 `GET /api/mcp/access` 仍对有权限的管理员返回 Token。
- 后端接口 `GET /api/mcp/access`、`GET /api/mcp/access/plugin-bundle` 没有页面调用了，但保留着；后端 3 句报错文案仍写「个人令牌」（Proposal 的 D-4）。
- 没有做真实连接验证（把安装指令交给 ZCode，确认它能写对配置并连上）。
- 工作台《现状》《迭代日志》没有回填。
- 已合入两仓远端 `main`，但本机两个主目录的 `main` 按用户指示没有拉取（上面有一批未发布的 Agent 接入改名改动），9091 要等下一次发布才更新。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 → T-01、T-06；AC-02 → T-02、T-06；AC-03 到 AC-06 → T-03、T-04、T-06；AC-07 → T-06。
- Design 接口/数据/非功能约束是否均有承接：函数 → T-03；提示区、复制入口、明文内存保存 → T-04；文档 → T-05；没有接口、数据库和新增的非功能项。
- 未覆盖项及原因：登录后正式页面走查、真实连接验证，没有做，原因是没有登录态和授权。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-05 已更新研发规范与 SDD 归档；工作台《现状》《迭代日志》未回填。
- 关联 Proposal、Design 与契约的版本链接：Proposal v1.0、Design v1.0。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：**合并推送已获用户指示。** 用户 shihao 于 2026-12-25 给出六点指示（原文见 Proposal 1.1），要求先在独立分支上改和验证；看到实施汇报（含默认口径 D-1 到 D-5 和四项待定事项）后回复「都合并到main并推送」，没有要求修改。本规格是实施后补记。
