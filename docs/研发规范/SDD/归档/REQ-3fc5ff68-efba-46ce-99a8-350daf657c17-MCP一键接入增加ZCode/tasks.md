# Tasks：MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17）

> SDD 流程的 Tasks。任务来自本次 Design 和契约。各任务的真实结果写在该任务的「状态及真实结果」里。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码）：MCP一键接入增加ZCode（REQ-3fc5ff68-efba-46ce-99a8-350daf657c17）
- 涉及仓库与功能域：`workhub-web`（「AI 插件与一键接入」页签）；`workhub-server`（只改文档：`docs/研发规范/mcp-server.md`、SDD 归档副本及其 README 索引）
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.2
- Design/契约版本：Design v1.2（函数约定写在 Design 第 3 节）
- 研发分支：`feature/REQ-3fc5ff68-mcp-zcode-access`（两仓同名）。2026-12-25 用 `git worktree` 另开目录开发：前端 `D:\IDEAWorkspace\workhub-web-mcp-zcode`、后端 `D:\IDEAWorkspace\workhub-server-mcp-zcode`；共用的 `main` 工作区在开发期间没有改动
- 任务计划状态：已确认，已实施。2026-12-25 凌晨按用户授权合并到两仓 `main` 并推送。2026-12-25 上午：本需求交付的「ZCode 接入」卡片随「AI 插件与一键接入」页签一并下线，由 REQ-f9aea9cb 的「MCP 安装指令」取代
- 负责人：待确认
- 评审人：待确认

版本关系：2026-12-24 的 v1.0 是「后端加 `zcodeConfig` 字段、ZCode 不填 Token 靠 OAuth 自动登录」，第一个任务是实测自动登录；同日的 v1.1 改为「后端不改、前端给出两段 JSON 配置（先地址、后地址加令牌）」。用户 2026-12-25 凌晨要求简化为「第一步配置 MCP 地址、第二步生成并配置令牌」，定稿 v1.2，前两版的任务全部由下面四个任务取代。

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 请求头写法的生成函数和单测 | `mcpClientAccess.ts`、`mcpClientAccess.test.ts` | 无 | 无 | Design 第 3 节；AC-03 | 已完成 |
| T-02 | 页签里新增「ZCode 接入」卡片 | `McpPluginAccessPanel.vue` | T-01 | 无 | Design 第 2 节；AC-01、AC-02、AC-03、AC-04 | 已完成 |
| T-03 | 文档与方案归档 | `mcp-server.md`、SDD 归档副本、README 索引 | T-02 | 无 | Design 第 5 节 | 已完成 |
| T-04 | 验证和交付 | 验证记录 | T-01 到 T-03 | 无 | AC-01 到 AC-04 | 已完成 |

执行顺序：T-01 → T-02 → T-03 → T-04。T-01 和 T-02 在同一个提交里。

## 3. 任务明细

### T-01：请求头写法的生成函数和单测

- 描述与目标：在 `mcpClientAccess.ts` 里加 `buildAuthorizationHeader`，按 Design 第 3 节输出 `Authorization: Bearer <令牌>`；在 `mcpClientAccess.test.ts` 里补断言。
- 允许修改范围：`src/views/system/mcpClientAccess.ts`、`src/views/system/mcpClientAccess.test.ts`。
- 明确不修改范围：`ACCESS_CLIENTS` 里各客户端的 `build` 输出；`buildAccessEndpoint`、`buildClientSnippet`。

验收条件：

- [x] `buildAuthorizationHeader(null)` 等于 `Authorization: Bearer <TOKEN>`。
- [x] `buildAuthorizationHeader('secret')` 等于 `Authorization: Bearer secret`。
- [x] 原有断言全部保留并通过。

状态及真实结果：已完成。2026-12-25 在前端 worktree 里用主工作区 `node_modules` 自带的 esbuild 打包测试文件后用 node 运行，输出 `mcpClientAccess checks passed: 13`（原有 11 项加新增 2 项），退出码 0。

### T-02：页签里新增「ZCode 接入」卡片

- 描述与目标：在「一键免密钥安装」卡片之后、插件市场壳卡片之前加一张「ZCode 接入」卡片，两步各显示一项内容并带复制按钮。
- 允许修改范围：`src/views/system/McpPluginAccessPanel.vue`。
- 明确不修改范围：`McpResourceView.vue`（页签结构、折叠区）；面板里原有的两个卡片；`types/mcp.ts`、`api/mcp.ts`。

验收条件：

- [x] 「一键免密钥安装」卡片之后出现「ZCode 接入」卡片，两步的标题是「第一步：配置 MCP 地址」「第二步：生成并配置令牌」。
- [x] 第一步显示的内容等于 `bundle.mcpEndpoint`，「复制地址」复制到同样的内容。
- [x] 第二步显示 `Authorization: Bearer <TOKEN>`，「复制请求头」复制到同样的内容；说明里写明到「个人访问令牌」页签生成令牌、把 `<TOKEN>` 换成令牌。
- [x] 原有两个卡片不变。

状态及真实结果：已完成，提交 `2216119`。验证方式：正式页面需要登录，所以在前端 worktree 里用临时配置另起了一个前端实例（9092 端口，依赖缓存指到临时目录，不影响主工作区正在运行的 9091），用一张临时页面挂载 `McpPluginAccessPanel`、把接口数据换成假的（`mcpEndpoint` 为 `http://10.10.116.88:8080/api/mcp/runtime`），在内置浏览器里核对：

- 卡片顺序为「一键免密钥安装」→「ZCode 接入」→ 插件市场壳；新卡片的前一个兄弟节点就是「一键免密钥安装」。
- 第一步：标题、说明、显示的地址与假数据一致；第二步：标题、说明（含 `<TOKEN>`）、显示 `Authorization: Bearer <TOKEN>`。
- 点两个按钮后，剪贴板收到的内容依次是 `http://10.10.116.88:8080/api/mcp/runtime` 和 `Authorization: Bearer <TOKEN>`，页面提示「MCP 地址已复制」「请求头已复制」。
- 页面没有脚本错误；截图核对了版式（两步标题加粗、两步间隔 14 像素）。

临时页面、临时配置和临时实例在验证后已删除、停止，没有进入提交。内置浏览器在后台时滚动和整页截图拿不到新帧，最后是把窗口调高后重新加载才截到卡片。

### T-03：文档与方案归档

- 描述与目标：让 `docs/研发规范/mcp-server.md`「接入方式」与页面一致，并把本方案副本归档。
- 允许修改范围：`docs/研发规范/mcp-server.md`「接入方式」；`docs/研发规范/SDD/归档/` 下本需求的目录与 `README.md` 索引。

验收条件：

- [x] 「接入方式」写明页签里的「ZCode 接入」卡片分两步、ZCode 不属于免密钥接入。
- [x] 归档目录含 `proposal.md`、`design.md`、`tasks.md`，README 索引加一行。

状态及真实结果：已完成，随后端同名分支合入 `main`。

### T-04：验证和交付

- 描述与目标：四条验收逐条有证据，再按用户指示合并、推送。
- 明确不修改范围：未经用户指示不合并、不推送、不重启前后端。

验收条件：

- [x] AC-01 到 AC-04 逐条有证据。
- [x] 测试或走查有失败时如实记录。

状态及真实结果：已完成。2026-12-25 凌晨在前端 worktree 里：

- 类型检查：`vue-tsc --noEmit -p tsconfig.app.json` 和 `tsc --noEmit -p tsconfig.node.json` 均无报错（退出码 0）。
- 构建：`vite build` 输出到临时目录，`✓ built in 1m 34s`（退出码 0），没有动仓库的 `dist`。
- 前端全部用例：`node --test tests/*.test.mjs` 共 312 项，通过 312、失败 0。
- AC-01、AC-02、AC-03 的证据见 T-02；AC-04 的证据是改动范围只有 `McpPluginAccessPanel.vue`、`mcpClientAccess.ts`、`mcpClientAccess.test.ts` 三个文件，且 T-02 的验证里原有两个卡片照常显示。
- 前端功能分支提交 `2216119`。按用户 2026-12-25 的授权（「改完后合并到main并推送」），两仓功能分支合并到各自的 `main` 并推送，合并提交的标题是 `merge: MCP一键接入增加ZCode（REQ-3fc5ff68）`。后端只有文档变更，运行中的后端不需要重启；前端开发服务会自动加载新代码。

剩余风险：

- 没有在登录后的正式页面上走查（本次会话没有登录态），只在临时页面上验证了组件本身。
- 没有做真实连接验证（把地址和真实令牌放进 ZCode），文档 ZCode 行的核对状态没有变。
- 工作台《现状》《迭代日志》没有回填。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 → T-02、T-04；AC-02 → T-02、T-04；AC-03 → T-01、T-02、T-04；AC-04 → T-02、T-04。可选项（真实连接验证）没有做，原因是没有取得授权。
- Design 接口/数据/非功能约束是否均有承接：函数 → T-01；卡片与复制 → T-02；文档 → T-03；没有接口、数据库和新增的非功能项。
- 未覆盖项及原因：真实连接验证，未授权，未做。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-03 已更新研发规范与 SDD 归档；工作台《现状》《迭代日志》未回填。
- 关联 Proposal、Design 与契约的版本链接：Proposal v1.2、Design v1.2。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：**已确认。** 用户 shihao 在会话中分三次定口径：2026-12-24「mcp下增加zcode」；看过 v1.0 说明后「页面写两步， 配置mcp的地址， 第二步配置令牌」；2026-12-24 深夜至 12-25 凌晨看过 v1.1 说明后给出最终口径「第一步：配置 MCP 地址  http://<WorkHub地址>/api/mcp/runtime」「第二步：生成并配置令牌」「简化下，改完后合并到main并推送」。第三条是对规格 v1.2 的确认，同时授权改完后合并到 `main` 并推送。确认记录在实施开始前写入，实施结果随后补记。
