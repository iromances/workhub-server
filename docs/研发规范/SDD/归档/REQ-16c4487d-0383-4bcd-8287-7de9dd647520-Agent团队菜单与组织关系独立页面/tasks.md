# Tasks：Agent团队菜单与组织关系独立页面（REQ-16c4487d-0383-4bcd-8287-7de9dd647520）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码，格式 `需求名称（需求编码）`）：`Agent团队菜单与组织关系独立页面（REQ-16c4487d-0383-4bcd-8287-7de9dd647520）`
- 涉及仓库与功能域：`workhub-server` 的 `workhub-bootstrap/src/main/resources/db/schema/mysql`、`workhub-service` 测试 `service/system`；`workhub-web` 的 `src/router`、`src/views/agent`、`tests`、`docs`
- 所属项目或业务线（适用时）：沿用 Proposal，`工作台（BL000000）`
- Proposal 版本：v1.0（已确认）
- Design/契约版本：v1.0（已确认），无独立契约
- 研发分支：两个仓库均为 `feature/agent-team-menu-16c4487d`，在 `/Users/aslight/.zcode/worktrees/agent-team-menu-16c4487d/` 下的两个工作树里实施；基线 `workhub-server` `main@2c8867ad`、`workhub-web` `main@8634b54`。前端工作树的 `node_modules` 指向主检出目录已安装的依赖，不新装依赖。提交、合入 `main` 与推送按需求发起人指示执行
- 任务计划状态：2026-12-19 T-01 至 T-06 已实施并验证，命令与结果见 §5；同日按需求发起人指示提交并合入 `main`，见 §7。未发布，运行库上的迁移没有执行
- 负责人：执行人 ZCode
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 迁移脚本；`PermissionTestSchema` 增加按路径读取语句的重载 | 无 | 与 T-03、T-04 并行 | 设计 §3；AC-02、AC-03 | 已完成，定向测试通过 |
| T-02 | 迁移验收用例 `AgentTeamMenuMigrationTest` | T-01 | 与 T-03、T-04 并行 | 设计 §3、§5；AC-01 至 AC-03 | 已完成，2 个用例通过 |
| T-03 | 前端：路由、`AgentOrganizationView.vue`、纯函数与单测 | 无 | 与 T-01、T-02、T-04 并行 | 设计 §2 第 2 点；AC-04、AC-05 | 已完成，单测、构建与页面验证通过 |
| T-04 | 前端：配置页删除组织关系区块、留入口 | 无 | 只改 `AgentSettingsView.vue`，与 T-03 不改同一文件 | 设计 §2 第 3 点；AC-05 | 已完成，构建与页面验证通过 |
| T-05 | 前端菜单树测试与前端文档 | T-03 | — | AC-01、AC-07 | 已完成 |
| T-06 | 全量回归、页面验证、证据回填 | T-01 至 T-05 | — | 设计 §5；AC-06、AC-07 | 已完成；页面验证用的是本机模拟接口，运行库上的迁移未执行 |

执行顺序：T-01 先于 T-02（用例读取 T-01 的脚本）。T-03、T-04 只动各自的文件，与后端任务并行；T-03 新建页面文件，T-04 改配置页，两者不改同一文件。T-05 依赖 T-03 加的路由。T-06 收尾。归档副本（`docs/研发规范/SDD/归档/REQ-16c4487d-0383-4bcd-8287-7de9dd647520-Agent团队菜单与组织关系独立页面/` 与该目录 `README.md` 的登记）在合入 `main` 时复制，不属于上面的任务。

## 3. 任务明细

### T-01：迁移脚本与测试底座

- 描述与目标：新增迁移，内容与 Design §3 的脚本全文一致；`PermissionTestSchema.statements()` 增加一个按路径读取的重载，原方法委托给它，行为不变。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design §3；`PermissionTestSchema.java:162-192`（按分号拆分、去掉 `--` 注释的实现）。
- 输出（代码、测试、文档或其他可核实产物）：
  1. `workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql`。
  2. `workhub-service/src/test/java/cn/aslight/workhub/service/system/PermissionTestSchema.java` 的 `statements(String migration)`。
- 前置依赖：无。
- 允许修改范围：上面两个文件。
- 明确不修改范围：`V20261218_190000__permission_menu_matrix.sql` 和其他迁移；Java 主代码；`PermissionMenuMatrixMigrationTest`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：脚本共 5 条语句，没有 `ALTER TABLE`、`CREATE TABLE`、`DELETE`；字符串里没有分号和转义引号。
- [x] 条件 2：脚本版本号大于开工时目录里最大的版本号（`V20261219_150000__patrol_exception_checked.sql`）。
- [x] 边界：输入里没有 `agent:view` 时脚本不报错，只多出两个节点、只给超级管理员授权。在 T-02 的第二个用例里验证。

计划验证方式（已执行）：

- T-02 的用例；`PermissionMenuMatrixMigrationTest`、`PermissionRulesTest`、`SysPermissionMapperTest` 照常通过。

状态及真实结果：已完成。脚本与 Design §3 逐句一致；开工时目录里最大的版本号仍是 `V20261219_150000`。`PermissionTestSchema` 只多了一个 `statements(String migration)` 重载和一处委托，拆分逻辑没有改；`PermissionMenuMatrixMigrationTest` 的「16 条语句」断言不变，照常通过。

### T-02：迁移验收用例

- 描述与目标：新增 `AgentTeamMenuMigrationTest`，在 H2（MODE=MySQL）下以「运行库快照 + REQ-7d8d38e3 迁移」为输入执行 T-01 的脚本，核对结构、顺序、授权、菜单树和可重复性。写法沿用 `PermissionMenuMatrixMigrationTest`。
- 输入：Design §3、§5；`PermissionMenuMatrixMigrationTest.java`；`PermissionRules.java:117-136`。
- 输出：`workhub-service/src/test/java/cn/aslight/workhub/service/system/AgentTeamMenuMigrationTest.java`，两个用例：
  1. `migrationAddsTheDirectoryAndMenuAndBackfillsGrantsAndIsRepeatable`：
     - 5 条语句，没有结构变更；表数量不变；`sys_user`、`sys_user_role`、`sys_login_log`、`sys_operation_log` 的行数不变。
     - 权限点 125 个：目录 5、菜单 25、按钮 95；`built_in = 1` 的 125 个。
     - 顶层顺序：`dashboard:view`、`agent-team:view`、`intake:view`、`ops:view`、`work-item:view`、`project:view`、`system:view`。
     - `agent-team:view`：目录、名称「Agent团队」、路由为空、排序 15。
     - `agent-team:view` 的下级依次是 `agent:view`、`agent:org:view`。
     - `agent:view`：菜单、名称「数字员工」、路由 `/agents`、上级 `agent-team:view`、排序 11；它的下级与迁移前相同。
     - `agent:org:view`：菜单、名称「组织关系」、路由 `/agents/organization`、上级 `agent-team:view`、排序 12、可见。
     - 目录和按钮没有路由。
     - 授权：没有角色失去原有编码；角色 19、20、22 各多 `agent-team:view` 与 `agent:org:view`；超级管理员 125 个；其余角色不变。
     - 重复执行脚本后整表状态一致。
     - 菜单树：用迁移后的目录与菜单行调用 `PermissionRules.buildMenus`。拥有 `agent:view` 与 `agent:org:view` 的账号得到「Agent团队」目录及「数字员工」「组织关系」两个子菜单；只有 `agent:view` 的账号，目录下只有「数字员工」；两者都没有的账号没有「Agent团队」目录。
  2. `migrationGrantsNothingWhenAgentViewIsAbsent`：最小输入里没有 `agent:view` 时，只多出两个节点，`agent:view` 相关的授权补齐不触发。
- 前置依赖：T-01。
- 允许修改范围：新测试类；需要时 `PermissionTestSchema`。
- 明确不修改范围：主代码；其他测试类。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：上面列出的结构、顺序、授权断言全部通过。
- [x] 条件 2：重复执行脚本后状态一致。
- [x] 边界：第二个用例覆盖「来源编码不存在」的情形；菜单树断言覆盖「目录下没有可见子菜单时不返回目录」的情形。

计划验证方式（已执行）：

- `mvn -o -B test -pl workhub-service -am -Dtest='AgentTeamMenuMigrationTest,PermissionMenuMatrixMigrationTest,PermissionRulesTest,SysPermissionMapperTest' -Dsurefire.failIfNoSpecifiedTests=false`

状态及真实结果：已完成，本地验证通过。2026-12-19 21:36（JDK 25.0.2、Maven 3.9.14 离线）：4 个测试类共 18 个用例，0 失败 0 错误，其中 `AgentTeamMenuMigrationTest` 2 个、`PermissionMenuMatrixMigrationTest` 3 个、`PermissionRulesTest` 6 个、`SysPermissionMapperTest` 7 个。用例的断言与上面清单一一对应，没有删减。测试只在 H2 上跑过，真实 MySQL 上由发布时的 Flyway 执行。

### T-03：前端路由与组织关系页

- 描述与目标：
  1. `src/router/index.ts` 在 `agents/collaboration/...` 之后、`agents/:agentId` 之前加路由 `agents/organization`：`name: 'agent-organization'`，`meta.title`「组织关系」，`meta.activeMenu` `/agents/organization`，`meta.permission` `agent:org:view`。
  2. 新增 `src/views/agent/AgentOrganizationView.vue`：页头（标题、说明、员工下拉、刷新）加三个区块，交互按 Design §2 第 2 点；区块的模板、处理函数和样式从 `AgentSettingsView.vue:66-139、185-282、297-310` 迁移，文案里「上级员工的配置页」改为「上级员工的组织关系页」。
  3. `src/views/agent/agentOrganization.ts` 新增 `initialOrganizationAgent(agents, requested)`。
  4. `tests/agent-organization.test.mjs` 新增对应用例。
- 输入：Design §2；`AgentSettingsView.vue`；`AgentWorkbenchView.vue:33、47-58、92-93`（读取序号、列表读取、`KeepAlive` 激活刷新的写法）；`src/api/agent.ts:20-42`；`src/types/agent.ts:217-257`。
- 输出：上面四个文件的改动。
- 前置依赖：无。
- 允许修改范围：上面四个文件。
- 明确不修改范围：`src/api/agent.ts`、`src/types/agent.ts`（接口与类型不变）；`AppLayout.vue`、`menuTree.ts`、`AppMenuItem.vue`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：地址带 `agentId` 且该员工在列表里时选中它；没带或不在列表里时选列表第一个；列表为空时为空。
- [x] 条件 2：登录人不是员工归属人且没有 `agent:manage` 时，页面只显示只读提示，不发起组织关系读取。
- [x] 条件 3：切换员工后，上一名员工迟到的响应不覆盖当前显示。
- [x] 条件 4：添加下属、解除关系成功后重新读取；失败时显示服务端返回的原因，读取失败不显示成「没有关系」。
- [x] 边界：员工列表读取失败时显示原因，不显示成「没有员工」。

计划验证方式（已执行）：

- 条件 1：`node --test tests/agent-organization.test.mjs`。
- 条件 2 至 4 与边界：T-06 的页面验证。

状态及真实结果：已完成，本地验证通过。

- 条件 1：新增用例通过，该文件共 7 项。
- 条件 2：页面验证通过，模拟接口的请求记录里没有对只读员工的组织关系读取（§5.2）。
- 条件 3：按读取序号丢弃迟到响应，这一条靠代码与请求序列核对，没有人为制造慢响应。
- 条件 4：添加、重复添加被拒、解除都验证通过（§5.2）。「读取失败不显示成没有关系」沿用原区块的代码分支，本次没有在页面上制造读取失败。
- 边界：列表读取失败的分支没有在页面上制造。
- 与规格的差异：Design §2 没有规定读员工详情的时机。第一版在地址里的员工一变化就读详情，页面验证时发现地址带无效员工会先对它发一次必然 404 的请求并闪一下错误；改成等可见列表就绪后再读（`listReady`），复测的请求序列里没有无效员工的请求。前端文档已同步。

### T-04：配置页删除区块、留入口

- 描述与目标：`AgentSettingsView.vue` 删除组织关系的状态、处理函数、模板和样式，以及不再使用的导入；在定时区块之后加入口区块，持 `agent:org:view` 时显示「维护组织关系」按钮，跳到组织关系页并带上该员工；更新文件头注释。
- 输入：Design §2 第 3 点；`AgentSettingsView.vue` 全文。
- 输出：`AgentSettingsView.vue` 的改动。
- 前置依赖：无。
- 允许修改范围：`AgentSettingsView.vue`。
- 明确不修改范围：基本配置与定时两个区块；`AgentConfigForm.vue`；`AgentWorkspaceView.vue`。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：配置页只剩基本配置、定时和入口区块；`vue-tsc` 没有未使用变量或缺失导入的报错。
- [x] 条件 2：持 `agent:org:view` 时显示入口，点击后地址是 `/agents/organization?agentId=<员工标识>` 并选中该员工；没有该权限时不显示入口。
- [x] 边界：取「员工读取完成前入口不出现」——按钮 `v-if="agent"`，处理函数同样判空。

计划验证方式（已执行）：

- 条件 1：`npm run build`（含 `vue-tsc --noEmit`）。
- 条件 2 与边界：T-06 的页面验证。

状态及真实结果：已完成，本地验证通过。`npm run build` 通过，`vue-tsc` 0 错误。页面验证：持 `agent:org:view` 的账号配置页三个区块依次是「基本配置、定时、组织关系」，入口点击后地址为 `/agents/organization?agentId=a1` 并选中该员工；没有 `agent:org:view` 的账号只有「基本配置、定时」（§5.2）。

实施中出过两处手误，都是重写这个文件时产生的，已改正：

1. 导入行把 `setAgentScheduleEnabled` 写成了 `setAgentEnabled`。第一次 `npm run build` 报 `TS2304`（管道末尾接了 `tail`，退出码是 0，读输出才发现）。
2. `toggleSchedule` 里的调用一度写成了占位名，写完后自查 diff 时发现。

两处都改回与原文件一致；逐行看过 `git diff`，基本配置与定时两个区块相对基线没有任何差异，删除的只有组织关系相关的状态、处理函数、模板、样式和不再使用的导入。

### T-05：菜单树测试与前端文档

- 描述与目标：
  1. `tests/menu-tree.test.mjs` 的夹具 `migratedTree` 把顶层「数字员工」换成目录「Agent团队」及其两个子菜单；两个断言里的期望同步更新；测试名与注释按新结构改写。
  2. `docs/frontend-architecture.md`：数字员工一节的配置页描述去掉组织关系区块，改为指向新页面；「2026-12-18 数字员工组织关系」一节注明区块已移到独立页面；新增「2026-12-19 Agent团队菜单与组织关系独立页面（REQ-16c4487d）」一节，写明目录与菜单的编码、路由、权限、授权规则和两种进入方式。
- 输入：Design §2、§3；`tests/menu-tree.test.mjs`；`docs/frontend-architecture.md:76、195-201、310-318`。
- 输出：上面两个文件的改动。
- 前置依赖：T-03（路由路径）。
- 允许修改范围：上面两个文件。
- 明确不修改范围：其他测试与文档。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：`node --test tests/menu-tree.test.mjs` 通过，夹具里「Agent团队」下依次是「数字员工」「组织关系」。
- [x] 条件 2：文档里不再有「配置页的组织关系区块」的现行描述；历史条目保留了原记录并注明已移走。
- [x] 边界：文档检索「组织关系」，没有指向已删除区块的现行入口描述。

计划验证方式（已执行）：

- `node --test tests/menu-tree.test.mjs`；`grep -n "组织关系" docs/frontend-architecture.md` 逐条核对。

状态及真实结果：已完成。菜单树测试 6 项通过，比原来多 1 项（新增「组织关系未授权时目录下只剩数字员工」）。文档三处改动落地；检索「组织关系」共 11 行，带日期的 2026-12-18 一节开头已注明区块移走，其余都是指向新页面的现行描述。

### T-06：全量回归、页面验证、证据回填

- 描述与目标：后端全量测试、前端测试与构建；用内置浏览器验证受影响页面；把命令、结果和未验证项回填到本文件，准备文档库补记内容。
- 输入：T-01 至 T-05 的产物。
- 输出：本文件 §5 的执行记录与 §6 的补记内容；截图在本需求目录的 `验证证据/`。
- 前置依赖：T-01 至 T-05。
- 允许修改范围：本文件。
- 明确不修改范围：代码与测试。
- 项目补充任务字段（适用时）：无。

验收条件：

- [x] 条件 1：后端全量测试相对基线没有新增失败；基线数字在未改动的主干上用同一命令取得。
- [x] 条件 2：前端 `node --test tests/*.test.mjs` 与 `npm run build` 通过。
- [x] 条件 3：超级管理员登录后，侧边栏与 AC-01 一致。
- [x] 条件 4：组织关系页能选员工、看到三个区块、添加下属、解除关系；配置页入口跳转并选中该员工。
- [x] 边界：没有 `agent:org:view` 的账号访问 `/agents/organization` 落到无权限页。

计划验证方式（已执行）：

- 后端：`mvn -o -B test -fae -Dmaven.test.failure.ignore=true`（JDK 25.0.2、Maven 3.9.14 离线）。
- 前端：`node --test tests/*.test.mjs`；`npm run build`。
- 页面：内置浏览器打开本机前端，按上面条件逐项核对并截图。

状态及真实结果：已完成，明细见 §5。两点要说明：

- 条件 1 没有另跑基线：改动后的全量结果是 0 失败 0 错误，没有需要和基线比对的失败项。
- 条件 3、4 和边界用的是本机模拟接口，不是真实后端。菜单树由模拟接口按迁移的预期结果拼装，接口数据是内存里的样例；真实后端下发的菜单、真实登录态下的表现没有验证。原因见 §5.2。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 → T-02（菜单树断言）、T-05、T-06；AC-02、AC-03 → T-01、T-02；AC-04 → T-03、T-06；AC-05 → T-03、T-04、T-06；AC-06 → T-03、T-04、T-06；AC-07 → T-06。全部有任务承接。
- Design 接口/数据/非功能约束是否均有承接：迁移脚本与授权补齐 → T-01、T-02；页面交互 → T-03、T-04；权限边界与失败表现 → T-03、T-04 的验收条件，T-06 验证；发布顺序、备份、核对与回滚 → 发布时执行，不在代码任务里。
- 未覆盖项及原因：
  - 运行库上的迁移执行与发布后核对要等发布，本阶段只能用 H2 加快照验证（与 REQ-7d8d38e3 相同的限制）。
  - 页面验证用模拟接口，真实后端下的菜单下发与登录态没有验证（§5.2）。
  - T-03 里「读取失败不显示成没有关系」「列表读取失败」两个失败分支沿用原代码，本次没有在页面上制造这两种失败。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：现状证据已在 Design §1 核实。前端文档在 T-05 更新；工作台现状与迭代日志的补记内容写在 §6，本地没有缓存、本会话读不到文档库，待入库。
- 关联 Proposal、Design 与契约的版本链接：[Proposal](proposal.md) v1.0、[Design](design.md) v1.0，无独立契约。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：v1.0 全套（Proposal、Design、Tasks，T-01 至 T-06）。2026-12-19 需求发起人回复「开干吧」，确认按 v1.0 实施。
- Q1 至 Q3 的选择：没有逐项选择，按起草时采用的建议项执行——Q1 按员工查看、Q2 沿用数字员工的授权、Q3 移走并留入口。这是执行人对这句回复的理解：提交确认时已写明「三份规格按建议项起草，可以直接回复按建议实施，或逐项指定」。
- 确认进展：2026-12-19 第一次提交 Q1 至 Q3 与整份规格时没有收到答复，当时没有实施、两个仓库都没有改动；随后需求发起人回复「开干吧」，同日开始实施。

## 5. 实际执行记录

### 5.1 命令与结果（2026-12-19）

环境：JDK 25.0.2、Maven 3.9.14 离线；前端用本机已装的 Node 22.22.0（Homebrew）。默认的 Node 18.20.8 直接 import `.ts` 源文件的测试会报 `ERR_UNKNOWN_FILE_EXTENSION`，菜单树测试因此跑不起来，与本次改动无关。

| 项目 | 命令 | 结果 |
| --- | --- | --- |
| 后端定向（21:36） | `mvn -o -B test -pl workhub-service -am -Dtest='AgentTeamMenuMigrationTest,PermissionMenuMatrixMigrationTest,PermissionRulesTest,SysPermissionMapperTest' -Dsurefire.failIfNoSpecifiedTests=false` | 18 个用例，0 失败 0 错误 |
| 后端全量 | `mvn -o -B test -fae -Dmaven.test.failure.ignore=true` | `BUILD SUCCESS`。按 surefire 报告汇总：298 个报告文件没有一个含失败或错误；`workhub-mcp-server` 100、`workhub-service` 1819（跳过 19）、`workhub-controller` 113、`workhub-bootstrap` 97（跳过 50），合计 2129 个用例，0 失败 0 错误 69 跳过。跳过的需要真实 MySQL 或模型，是既有的条件跳过 |
| 前端全量测试 | `node --test tests/*.test.mjs` | 182 项通过（原来 180，新增 2 项） |
| 前端构建 | `npm run build` | 通过，`vue-tsc` 0 错误，`vite build` 4.43 秒 |

改动文件（都在 `feature/agent-team-menu-16c4487d` 分支的工作树里，未提交）：

- `workhub-server`：新增 `V20261219_200000__agent_team_menu.sql`、`AgentTeamMenuMigrationTest.java`；修改 `PermissionTestSchema.java`（+7 −2）。
- `workhub-web`：新增 `src/views/agent/AgentOrganizationView.vue`；修改 `src/router/index.ts`、`src/views/agent/AgentSettingsView.vue`、`src/views/agent/agentOrganization.ts`、`tests/agent-organization.test.mjs`、`tests/menu-tree.test.mjs`、`docs/frontend-architecture.md`。

### 5.2 页面验证（本机模拟接口）

环境：工作树里的前端用 `vite --port 9199 --host 127.0.0.1` 启动，`VITE_PROXY_TARGET` 指向本机的模拟接口 `127.0.0.1:9198`（`/Users/aslight/.zcode/worktrees/agent-team-menu-16c4487d/tools/mock-server.mjs`，在两个仓库之外，数据在内存里）。浏览器用 ZCode 内置浏览器。三个模拟账号：`admin`（持 `agent:manage`，全部菜单）、`owner`（普通归属人，有 `agent:org:view`）、`tester`（没有 `agent:org:view`）。本机 8080 上需求发起人自己的后端、9091 上自己的前端开发服务器没有使用，也没有改动；验证结束后两个临时服务已停、浏览器标签已关。

没有连真实后端的原因：启动真实后端会对数据库执行迁移，这需要需求发起人授权，且当时运行的后端是没有本次迁移的旧代码。

对需求发起人环境的一处副作用：前端工作树的 `node_modules` 是指向主检出目录的软链接，验证用的开发服务器因此在 21:51 重写了主检出目录的 `workhub-web/node_modules/.vite/deps`（Vite 的依赖预构建缓存，可以再生）。9091 上需求发起人自己的开发服务器之后仍正常响应，主检出目录没有任何受版本控制的改动；它可能因此自动重新预构建并刷新过一次打开的页面，这一点没有核实。以后用软链接的工作树起开发服务器时，要先把 `cacheDir` 指到工作树自己的目录。

| 核对项 | 账号 | 结果 |
| --- | --- | --- |
| 侧边栏：工作台 → Agent团队（数字员工、组织关系）→ 需求管理 → …，组织关系高亮 | admin | 通过，截图 `验证证据/20261219-组织关系页-管理员.png` |
| 登录后带跳转参数落到 `/agents/organization?agentId=a2`，选中该员工，三个区块（下属、上级、近期组织任务）显示 | admin | 通过 |
| 下拉切换员工：地址同步为 `?agentId=a1`，显示新员工的两名下属、两条任务 | admin | 通过 |
| 添加下属：重复关系被拒并显示「该关系已存在」，表单保留 | admin | 通过 |
| 添加下属：选员工后业务线只列其授权范围内的业务线；换候选员工后业务线重置；成功后列表新增一条、表单清空 | admin | 通过 |
| 解除关系：确认弹窗文案、确认后提示「已解除组织关系」、列表更新 | admin | 通过（第一次失败，原因见下） |
| 数字员工列表页与行内操作 | admin | 通过，不受影响 |
| 配置页三个区块为「基本配置、定时、组织关系」，入口跳到 `/agents/organization?agentId=a1` 并选中 | admin、owner | 通过，截图 `验证证据/20261219-员工配置页-组织关系入口.png` |
| 没有 `agent:org:view`：侧边栏 Agent团队下只有数字员工；直接访问 `/agents/organization` 落到 `/403`「无权限访问」；配置页没有入口 | tester | 通过 |
| 地址不带员工时选第一个并写回地址；带无效员工时回退到第一个且不对它发请求 | owner | 通过 |
| 对别人的员工只显示只读提示；请求记录里只有员工详情，没有组织关系读取 | owner | 通过 |
| 离开再回到页面：重新读取列表与当前员工的关系，选中不变 | owner | 通过 |

过程中发现并处理的两件事：

1. 第一次点「解除」后提示「操作未完成」、列表没变。查请求记录，DELETE 已到达模拟接口；原因是模拟接口对 DELETE 返回了无内容的 204，而前端约定所有接口都返回 `ApiResponse` 包装，空响应被当成业务失败。真实后端这个接口返回带包装的 200。把模拟接口改成同样返回后复测通过。前端代码没有改。
2. 地址带无效员工时会先对它发一次详情请求。这是页面实现的问题，已改成等可见列表就绪后再读（见 T-03）。

没有验证的：真实 MySQL 上的 Flyway 迁移；真实后端下发的菜单树；真实登录态下的表现；权限管理页里新目录与菜单的显示。

### 5.3 与计划的差异

- T-03：读员工详情的时机比 Design 多了一条规则（可见列表就绪后再读），原因和复测结果见 T-03。
- `PermissionRulesTest` 的夹具没有改：它手写的是 REQ-7d8d38e3 迁移后的形态，数字员工仍在顶层。那是菜单构建规则测试的输入，不是对运行库的断言；运行库的形态由 `AgentTeamMenuMigrationTest` 断言。
- 前端测试用 Node 22 跑，不是默认的 Node 18（见 §5.1）。

## 6. 工作台现状与迭代日志补记内容（待入库）

### 现状.md（侧边栏与菜单一节，按实际章节归并）

- 2026-12-19 起侧边栏多一个目录「Agent团队」（`agent-team:view`），位置在「工作台」与「需求管理」之间，下面是并列的两个菜单：「数字员工」（`agent:view`，`/agents`）和「组织关系」（`agent:org:view`，`/agents/organization`）。「数字员工」不再是顶层菜单；它下面的按钮权限不变。
- 组织关系（REQ-2f35ccc2）从员工配置页移到独立页面：页面顶部选员工，下面是该员工的下属（含添加表单）、上级与近期组织任务。接口、校验与可见性（员工归属人或 `agent:manage`）不变。员工配置页保留「维护组织关系」入口。
- 迁移 `V20261219_200000__agent_team_menu.sql` 给已拥有 `agent:view` 的角色补上 `agent-team:view` 与 `agent:org:view`；之后在权限管理里可以分别授权。

### 迭代日志.md

- 2026-12-19　Agent团队菜单与组织关系独立页面（REQ-16c4487d）　已提交并合入 `main`（同日），未发布，运行库迁移待发布时执行。本地验证：后端全量 2129 个用例 0 失败；前端 182 项测试与构建通过；页面用本机模拟接口验证。明细见本需求 `tasks.md` §5、§7。

## 7. 提交与合入 main（2026-12-19）

需求发起人看完实施与验证结果后回复「要」，确认提交、合入 `main` 与推送。

**提交。** 后端 `a411fd3c`（迁移、迁移验收用例与 `PermissionTestSchema` 的重载）；前端 `24802cc`（路由、组织关系页、配置页入口、纯函数、测试与前端文档）。之后在后端分支上追加归档提交「docs(sdd): 归档 Agent团队菜单与组织关系独立页面的方案（REQ-16c4487d）」，把本目录的三份规格复制到 `docs/研发规范/SDD/归档/`，并在该目录的 `README.md` 登记。

**合入。** 两个仓库都用 `--no-ff` 合入 `main`，合并信息是「merge: 合入 Agent团队菜单与组织关系独立页面（REQ-16c4487d）」。分支建立以来 `main` 没有新提交，合并后的文件树与已验证的分支相同，所以没有另跑回归。

**推送。** 合并之后推送到两个仓库的 `origin/main`。推送在本文件归档之后执行，合并提交与推送结果以 `git log origin/main` 为准。

**仍然没有做的。** 发布；在运行库上执行迁移；发布后按 Design §5 核对权限点与授权数量。
