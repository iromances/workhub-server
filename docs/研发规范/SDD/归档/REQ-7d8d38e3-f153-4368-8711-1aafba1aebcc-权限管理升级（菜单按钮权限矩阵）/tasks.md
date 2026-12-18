# Tasks：权限管理升级（菜单按钮权限矩阵）（REQ-7d8d38e3-f153-4368-8711-1aafba1aebcc）

> 归档副本：2026-12-18 随代码合入 `main`。关联 [Proposal v2](proposal.md) 与 [Design v2](design.md)；正式规格以工作台文档库（数据库）为准，状态不凭 AI 自述改为「已完成」。
>
> v2 依据需求发起人的追加指令“删除行列权限”重定范围；v1.0 的 T-06～T-11、T-14（行、列数据权限及其接入）已移除，其余任务重新编号。
>
> 2026-12-18 需求发起人回复“开干吧”，按 Design §6 的推荐默认值确认 v2 并同意实施。T-01～T-07 已在独立工作树实现，T-08 的回归与文档补记已做。下文「状态及真实结果」是实施后回填：验收项打勾只表示有单测或本机模拟接口冒烟的证据；真实前后端的页面走查与运行库迁移还没有做，所以任务状态不写「已完成」。代码已于 2026-12-18 合入 `main`（§6.5）；与计划的偏差集中在 §6.3。

## 1. 元信息

- 需求名称与编码：权限管理升级（菜单按钮权限矩阵）（REQ-7d8d38e3-f153-4368-8711-1aafba1aebcc）
- 涉及仓库与功能域：`workhub-server`（迁移、权限点模型、菜单下发、权限矩阵与菜单维护接口）；`workhub-web`（权限管理页、侧边栏与路由、角色页）
- 所属项目或业务线：工作台（BL000000）
- Proposal 版本：v2（实施后订正）
- Design/契约版本：v2（实施后订正，契约见 Design §3）
- 研发分支：两仓库同名 `feature/permission-matrix-7d8d38e3`，在独立工作树 `~/.zcode/worktrees/perm-7d8d38e3/` 里自 `main` 拉出：后端基线 `eac41b6a`，前端基线 `8a87367`。后端主工作区（有未提交的 MCP 改动）没有动。2026-12-18 晚按需求发起人指示提交并合入 `main`：后端功能提交 `42225c46`、同步 `main` 的合并提交 `5617a873`；前端 `d601d37`、`b711550`。详见 §6.5。
- 任务计划状态：T-01～T-07 已实现并通过单测；T-08 的回归、文档补记与证据回填已做，真实环境的页面走查与运行库迁移待发布时执行。代码已合入 `main` 并推送远端。
- 负责人：实施由 AI（ZCode）在需求发起人授权下完成；提交、合入待需求发起人安排。
- 评审人：待确认。

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 迁移脚本与迁移测试（后端） | 统一确认 | — | Design §3.1、§3.2、§3.7；AC-06、AC-09 | 已实现，迁移测试通过；运行库未执行 |
| T-02 | 权限点的模型与 Mapper（后端） | T-01 | — | Design §3.1、§3.7 | 已实现，H2 测试通过 |
| T-03 | 菜单下发与需求看板权限码（后端 + 前端路由） | T-02 | 与 T-04、T-05 并行 | Design §3.3；AC-04、AC-06、AC-09 | 已实现，单测通过；接口调用未验证 |
| T-04 | 权限矩阵与单元格授权（后端） | T-02 | 与 T-03、T-05 并行 | Design §3.4；AC-01～AC-05 | 已实现，单测通过 |
| T-05 | 菜单与按钮维护接口（后端） | T-02 | 与 T-03、T-04 并行 | Design §3.5；AC-07、AC-08 | 已实现，单测通过 |
| T-06 | 权限管理页（前端） | T-04、T-05 的接口 | 纯函数部分可提前 | Design §3.4、§3.5；AC-01～AC-05、AC-08 | 已实现；单测、构建、本机模拟接口冒烟通过，真实后端走查未做 |
| T-07 | 侧边栏改读菜单树、角色页跳转（前端） | T-03 | 与 T-06 并行 | Design §3.3、§3.4；AC-06、AC-07 | 已实现；单测、构建、本机模拟接口冒烟通过，真实后端走查未做 |
| T-08 | 回归验证、文档补记与证据回填 | T-01～T-07 | — | AC-01～AC-09 | 回归与文档已做；真实环境走查、运行库迁移与发布后核对未做 |

执行顺序：T-01 → T-02 → T-03 → T-04 → T-05 → T-06 → T-07 → T-08，由同一执行人在同一分支上推进（实际按此顺序完成）。

共享文件的写入协调：

- 后端 `RoleManagementService`、`RoleManagementController`（T-04 迁出权限读写）、`IntakeController`（T-03）。新增的 `PermissionManagementController` 承接矩阵与权限点接口。
- 前端 `api/system.ts`、`types/system.ts`（T-06、T-07 都改）。
- 「账号管理优化」（REQ-f2d8aa4f）也在改前端的 `api/system.ts`、`types/system.ts`。回填时前端 `main`（`8a87367`）还没有合入该需求；本需求对这两个文件以末尾追加为主，另把 `fetchSystemPermissions` 加了一个可选参数。「账号管理优化」先合入 `main`；本需求同步 `main` 时这两个文件自动合并，没有冲突（Design Q4 已由先后顺序解决）。
- 数据库只由 T-01 产生一个迁移脚本，不新增表，没有并行的数据库对象写入，也不涉及外部环境。

## 3. 任务明细

### T-01：迁移脚本与迁移测试

- 描述与目标：一个可重复执行的 Flyway 脚本完成结构变更、存量对齐和授权补齐。
- 输入：Design §3.1、§3.2、§3.7；权限点插入的现有写法 `V20261214_100000__iteration_tickets.sql:101-125`；`workhub-bootstrap/src/test/java/cn/aslight/workhub/maintenance/` 下已有的迁移测试做法。
- 输出：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_190000__permission_menu_matrix.sql`；迁移测试。
- 前置依赖：统一确认。
- 允许修改范围：新增的迁移脚本与测试文件。
- 明确不修改范围：既有迁移脚本；业务数据。

验收条件：

- [x] 执行后 `sys_permission` 多出 `visible`、`built_in` 两列，存量行两列都是 1；没有新增任何表。
- [x] 以运行库快照（121 个权限点、15 个角色及其授权）为输入，迁移后权限点 123 个（`DIR` 4、`MENU` 24、`BUTTON` 95）；`intake:view`、`project:view`、`ops:view`、`system:view` 为 `DIR`；`intake:record:view` 的上级、名称、路由为 `intake:view`、「需求清单」、`/demands/list`；`system:permission:view` 为菜单且路由 `/system/permissions`、`sort_order` 54；`work-item:view` 的 `visible` 为 0。
- [x] 迁移前拥有 `intake:record:view` 的角色同时拥有 `intake:view`、`intake:board:view`；拥有 `demand:ticket:view` 的角色拥有 `intake:view`；拥有 `system:role:assign-permission` 或 `system:role:manage` 的角色拥有 `system:permission:view`；没有角色失去迁移前的任何编码。
- [x] 脚本连续执行两遍结果一致；`sys_permission`、`sys_role_permission` 以外的表行数不变。
- [x] 边界：输入里没有 `intake:record:view`、没有 `system:role:assign-permission` 时脚本照常完成，不产生多余授权。

验证方式：迁移测试在 H2（`MODE=MySQL`）上执行脚本两遍并逐项断言；Flyway `MySQLParser` 解析校验。运行库上的执行与发布后核对未做。

状态及真实结果：已实现，迁移测试通过；运行库迁移未执行。

- 产出：脚本共 16 条语句（2 条 `ALTER TABLE`、14 条数据）。`workhub-service` 的 `PermissionMenuMatrixMigrationTest`（3 项：对齐树与补齐授权并验证可重复、缺少来源编码时不产生授权、快照里的编码与路由满足模型规则）与 `PermissionTestSchema`；`workhub-bootstrap` 的 `PermissionMenuMatrixMigrationParseTest`（1 项：16 条语句，只改 `sys_permission`、`sys_role_permission`）。
- 输入快照 `workhub-service/src/test/resources/permission-matrix/permission-snapshot-20261218.tsv`：运行库迁移前的 121 个权限点、15 个角色和授权。
- 结果：迁移后 123 个（`DIR` 4、`MENU` 24、`BUTTON` 95），`built_in = 1` 共 123 个，`visible = 0` 只有 `work-item:view`。授权由 214 条变为 223 条：超级管理员 +2（两个新节点），`SYSTEM_ADMIN` +1，`DEV`、`TEST`、`TEST_MANAGER` 各 +2；没有角色失去原有编码。只有 `system:role:view` 的 `TEST` 没有获得 `system:permission:view`。快照里没有角色拥有 `system:role:assign-permission` 或 `system:role:manage`，这条补齐规则在快照上没有命中，由第二个用例覆盖。
- 偏差见 §6.3 第 1～5 条。

### T-02：权限点的模型与 Mapper

- 描述与目标：为权限点维护和矩阵查询提供实体与数据访问。
- 输入：Design §3.1、§3.7；`SysPermissionEntity`、`SysPermissionResponse`、`SysPermissionMapper`、`SysRoleMapper`。
- 输出：实体与响应的新字段；`SysPermissionMapper` 新增含停用项的全量查询、插入、更新、启停、批量排序、按编码删除、按编码统计角色授权、一次取出全部角色的授权；`SysRoleMapper` 新增按主键行锁、按角色统计启用账号数；请求模型 `SysPermissionSaveRequest`、`SysPermissionStatusRequest`、`SysPermissionSortRequest`、`SysRolePermissionGrantRequest(granted)`。
- 前置依赖：T-01。
- 允许修改范围：`workhub-model`、`workhub-dao` 的 system 包。
- 明确不修改范围：`SysPermissionMapper.findPermissionCodesByUserId`（鉴权加载路径不变）；各业务模块的 Mapper。实际偏差见下。

验收条件：

- [x] 全量查询默认只返回启用项并按 `sort_order, id` 排序；带参数时包含停用项。
- [x] 按编码统计角色授权时统计全部角色（含停用角色），删除前据此拦截。
- [x] 一次取出全部角色的授权只发 1 条查询，结果按角色分组后与逐角色查询一致。
- [x] H2 上执行新增语句通过。

验证方式：`SysPermissionMapperTest`（7 项）在 H2 上执行生产 SQL，沿用 `IntakeMapperPaginationTest` 的做法。

状态及真实结果：已实现，7 项全部通过。

- 「停用目录或菜单等于停用它的全部下级」在 SQL 层统一表达：`findAll`、`findMenuNodes`、`findPermissionCodesByUserId` 三个查询开头共用递归 CTE `disabled_descendant`，条件是节点自身启用且不在任何停用节点的下级里（`disablingADirectoryOrMenuHidesItsDescendantsEverywhere`）。
- **偏差**：修改了「明确不修改范围」里的 `findPermissionCodesByUserId`。原计划只让菜单树过滤停用节点的下级，鉴权加载不变；那样停用一个目录后，它下面的按钮对应的接口仍然放行，与 Design §3.1 的 `enabled` 规则和 AC-07 矛盾。改动只替换了原来的 `p.enabled = 1` 条件，角色启用、用户角色关联、排序都没变，原有的 `r.enabled = 1` 保留（改写时一度漏掉，被 Mapper 测试发现后恢复）。这条查询每个请求都执行，没有做性能实测。

### T-03：菜单下发与需求看板权限码

- 描述与目标：登录与 `/auth/me` 返回菜单树；需求看板使用独立权限码；前端增加路由。
- 输入：Design §3.3；`AuthService.java:81-96`、`LoginResponse`、`UserProfileResponse`、`IntakeController.java:165-166`、`router/index.ts:200-221`。
- 输出：`MenuNodeResponse`；`PermissionManagementService.userMenus`；两个响应模型末尾增加 `menus`；`IntakeController.board` 的权限码改为 `intake:board:view`；前端 `types/auth.ts`、`router/index.ts`（新增 `/system/permissions`，看板路由权限码改为 `intake:board:view`）。
- 前置依赖：T-02。
- 允许修改范围：上述文件。
- 明确不修改范围：`AppLayout.vue`、`stores/auth.ts`（T-07）；`PermissionContextService` 的权限码加载。

验收条件：

- [x] 已授权的可见启用菜单按目录成树返回，同级按 `sort_order, id`；没有可见子菜单的目录不返回；`visible = 0` 的菜单和按钮不返回。
- [x] 停用菜单后，该菜单和它的按钮都不在 `permissions` 与 `menus` 里。
- [x] 用户没有任何菜单时 `menus` 为空数组，登录与 `/auth/me` 正常返回。
- [ ] `/api/intake/board` 对只有 `intake:record:view` 的账号返回 403，对有 `intake:board:view` 的账号正常返回。未验证：只断言了 `board` 方法上的 `@PreAuthorize`，没有经安全链路发请求。
- [x] 登录与 `/auth/me` 各只比改造前多 1 条查询（菜单节点只读取一次，已授权的权限码只读取一次）。
- [x] 边界：`parent_code` 指向不存在或已停用的节点时，该节点不进菜单树。

验证方式：`PermissionRulesTest`（6 项）、`PermissionManagementServiceTest` 的菜单用例、`AuthServiceMenusTest`（2 项）、`PermissionManagementControllerTest.endpointsDeclareTheirPermissions`。

状态及真实结果：已实现，上述单测全部通过；接口调用未验证。

### T-04：权限矩阵与单元格授权

- 描述与目标：一次取回矩阵数据；单元格增量授权并由服务端计算补齐与清除。
- 输入：Design §3.4；`RoleManagementService.java:103-143`、`RoleManagementController.java:83-102`、前端 `rolePermissions.ts:19-46`（现有语义）。
- 输出：`PermissionMatrixResponse` 等模型；`PermissionManagementService` 的矩阵查询、单元格授权、全量替换（从 `RoleManagementService.updateRolePermissions` 迁入并加超管保护）；新端点；`RoleManagementService` 去掉已迁出的方法。
- 前置依赖：T-02。
- 允许修改范围：上述文件与新增测试。
- 明确不修改范围：`SysPermissionMapper.findPermissionCodesByUserId`（本任务没有改它，见 T-02）。

验收条件：

- [x] 勾选按钮：结果集合等于原集合加上该编码及其全部上级；返回值与库中一致。
- [x] 取消菜单或目录：结果集合等于原集合减去该编码及其全部下级；树外的历史编码保持不变。
- [x] 目标是 `SUPER_ADMIN` 时，单元格与全量替换都抛出 400，库中没有变化。
- [x] 没有变化的授权行保留原 `created_at`（只对差异执行 `INSERT` / `DELETE`）；单测断言单元格授权先 `SELECT … FOR UPDATE` 再读授权。
- [ ] 同一角色的两个单元格并发提交，后提交的结果包含先提交的变化。未验证：没有在真实数据库上做并发测试。
- [x] 矩阵响应里的 `userCount` 只计启用且未删除的账号；`grants` 包含树外的历史编码。
- [x] 审计的前后快照符合 Design §3.4；编码里含 `password` 字样时，遮盖只影响该编码，后面的编码保留（用真实的 `SystemAuditService` 验证）。
- [x] 没有配置权限的用户调用写入接口返回 403；没有查看权限的用户调用矩阵接口返回 403。证据是控制器注解断言，没有经真实安全链路发请求。

验证方式：`PermissionManagementServiceTest` 的授权与矩阵用例（单元格、目录取消、重复提交、审计上限、审计遮盖、超管、未知角色或权限点、加锁顺序、全量替换、清空、矩阵 4 条查询、含停用项）、`PermissionManagementControllerTest`（6 项）。

状态及真实结果：已实现，单测通过。偏差见 §6.3 第 6、7 条。

### T-05：菜单与按钮维护接口

- 描述与目标：页面上维护目录、菜单、按钮，并守住层级、编码、路由和保护规则。
- 输入：Design §3.1、§3.5。
- 输出：`PermissionManagementService` 的增改、启停、排序、删除方法；`PermissionManagementController` 的端点；校验用的纯函数 `PermissionRules`（层级规则、成环检测、编码与路由格式）。
- 前置依赖：T-02。
- 允许修改范围：上述文件与新增测试。
- 明确不修改范围：既有迁移脚本写入的权限数据。

验收条件：

- [x] 新增合法的目录、菜单、按钮成功，`built_in = 0`，并自动授予 `SUPER_ADMIN`。
- [x] Design §3.5 错误表里的每种场景都返回对应消息（含实施时补上的名称过长、备注过长、上级不存在、排序值为空）。
- [x] 内置项不能删除、不能改编码；可以改名称、上级、路由、可见、排序。
- [x] 停用或删除保护节点及其上级被拒绝。
- [x] 有下级、或仍有角色授权的权限点不能删除，消息里带上角色数。
- [x] 排序接口只接受同一上级下的编码。
- [x] 每种写入都有一条对应 `action_type` 的审计记录；没有字段变化时不写审计。

验证方式：`PermissionManagementServiceTest` 的维护用例、`PermissionRulesTest`、`PermissionManagementControllerTest`（含 `/permissions/sort-order` 不被 `/permissions/{code}` 抢占的用例）。

状态及真实结果：已实现，单测通过。偏差见 §6.3 第 8、9 条。

### T-06：权限管理页（前端）

- 描述与目标：两个页签——菜单权限、菜单与按钮。
- 输入：Design §3.4、§3.5；`RoleManagementView.vue` 的样式与交互惯例。
- 输出：`src/views/system/PermissionManagementView.vue`；同目录的纯函数模块 `permissionManagement.ts`（扁平化、上下级闭包、联动预览、表单校验、上级可选范围、同级换位）；`src/api/system.ts` 的新接口；`src/types/system.ts` 的新类型；`tests/permission-management.test.mjs`。
- 前置依赖：T-04、T-05 的接口；纯函数部分可提前。
- 允许修改范围：上述文件。
- 明确不修改范围：`AppLayout.vue`、`router/index.ts`、角色页（T-07）。

验收条件：

- [x] 默认打开「菜单权限」：全部启用角色为列、全部权限点为行；角色可筛选，停用角色可切换显示；名称列固定，横向滚动。
- [x] 勾选按钮后本地立即按补齐上级预览，再用返回值刷新整列；失败时还原并提示。
- [x] 超管列全部勾选且不可操作，带说明；停用角色列有标记。
- [x] 列头四个批量操作都有二次确认，确认框显示影响的项数。
- [x] 「菜单与按钮」页签只在有 `system:permission:manage` 时出现；表单按类型显示对应字段，前端校验与后端规则一致。
- [x] 从角色页带 `?role=<id>` 进入时，该角色的列在筛选后可见并高亮。
- [x] 纯函数单测覆盖扁平化、联动预览和表单校验。
- [x] 边界：矩阵接口返回的角色授权里出现树外编码时不报错，照常展示树内部分。

说明：打勾的证据是单测加本机模拟接口冒烟（§6.2），不是真实后端；「失败时还原」「停用角色列有标记」「固定列」只有代码和单测依据，冒烟没有制造失败响应，运行库里也没有停用角色。

验证方式：`node --test tests/*.test.mjs`、`npm run build`、本机模拟接口冒烟。页面走查未做。

状态及真实结果：已实现；`tests/permission-management.test.mjs` 11 项通过，构建通过。偏差见 §6.3 第 10 条。

### T-07：侧边栏改读菜单树、角色页跳转（前端）

- 描述与目标：侧边栏由后端菜单树驱动；角色页的逐角色权限弹窗下线。
- 输入：Design §3.3、§3.4；`AppLayout.vue:14-120`、`stores/auth.ts`、`RoleManagementView.vue:210-286,445-489`。
- 输出：`stores/auth.ts` 保存 `menus`；`src/layouts/menuTree.ts`（过滤没有路由的项、补 MCP 入口）与递归渲染的 `AppMenuItem.vue`；`AppLayout.vue` 改读 `authStore.menus`；删除 `src/constants/menu.ts`；角色页移除「配置权限」弹窗、`rolePermissions.ts` 与 `tests/role-permissions.test.mjs`，「权限」按钮改为跳转 `/system/permissions?role=<id>`；`docs/frontend-architecture.md`、`README.md`、`AGENTS.md`。
- 前置依赖：T-03。
- 允许修改范围：上述文件。
- 明确不修改范围：路由守卫的判断方式；MCP 个人令牌的入口规则。

验收条件：

- [x] 以迁移后的菜单数据和一份角色授权为输入，构建出的侧边栏项目与改造前一致，并多出「权限管理」。
- [x] 菜单树里前端没有对应路由的项不显示；`canEnter` 为真且树里没有 MCP 项时补一项。
- [x] 角色页不再有权限弹窗；有配置授权权限且能进入权限管理页的用户点「权限」跳到矩阵；没有配置授权权限的用户不显示该按钮。
- [x] 边界：`menus` 缺失或不是数组时侧边栏为空且不抛错。

说明：打勾的证据是单测加本机模拟接口冒烟（§6.2），不是真实后端。「没有配置授权权限的用户不显示该按钮」只有代码依据，冒烟没有用这种账号打开角色页。

验证方式：`tests/menu-tree.test.mjs`（5 项）、`npm run build`、本机模拟接口冒烟。页面走查未做。

状态及真实结果：已实现，单测与构建通过。偏差见 §6.3 第 11 条。

### T-08：回归验证、文档补记与证据回填

- 描述与目标：整体回归，记录证据，补记文档。
- 输入：T-01～T-07 的产物；本仓库代码审查方法。
- 输出：后端定向单测与相关模块全量单测结果、前端单测与 `npm run build` 输出、本机模拟接口冒烟记录、各任务的真实结果；工作台现状与迭代日志的补记内容（§6.4，待入库）；`docs/frontend-architecture.md`、`README.md`、`AGENTS.md` 的更新。
- 前置依赖：T-01～T-07。
- 允许修改范围：本文件；文档补记内容。
- 明确不修改范围：未授权时不启动应用、不执行运行库迁移、不提交或推送、不修改系统配置数据。

验证命令：

```sh
mvn -o -pl workhub-service,workhub-controller,workhub-bootstrap -am test
/opt/homebrew/opt/node@22/bin/node --test tests/*.test.mjs
npm run build
git diff --check
```

页面走查原计划按 AC-01～AC-09 逐条进行，至少准备超管和一个自定义角色两个账号。实际没有做，原因见 §6.2。

验收条件：

- [x] 新增单测全部通过；受影响的既有测试（`IterationTicketControllerTest`、`McpResourceControllerTest` 等）结果与改动前一致。
- [x] 前端单测与 `npm run build` 通过；`tests/role-permissions.test.mjs` 删除后没有残留引用。
- [ ] 迁移在开发库由 Flyway 执行成功；Design §5 的发布后核对项逐项有证据。未做：没有获授权启动后端或连接运行库执行迁移。
- [x] AC-01～AC-09 逐条有证据，或明确标注未验证及原因（Proposal §3「验证状态」）。

状态及真实结果：回归与文档已做；真实环境走查、运行库迁移未做。

- 后端全量（2026-12-18）：`mvn -o -pl workhub-service,workhub-controller,workhub-bootstrap -am test`，`workhub-mcp-server` 100、`workhub-service` 1424、`workhub-controller` 87、`workhub-bootstrap` 32，共 1643 项，0 失败，19 项跳过（都是依赖本机环境或真实模型的既有用例），`BUILD SUCCESS`。其后补了 2 项服务单测（名称与备注长度、审计遮盖），补完后重跑 `workhub-service` 的定向 78 项全部通过；控制器与 `workhub-bootstrap` 没有再改，沿用全量结果。
- 后端新增单测共 71 项：`SysPermissionMapperTest` 7、`PermissionMenuMatrixMigrationTest` 3、`PermissionRulesTest` 6、`PermissionManagementServiceTest` 46、`AuthServiceMenusTest` 2、`PermissionManagementControllerTest` 6、`PermissionMenuMatrixMigrationParseTest` 1。改动前这些模块里与本需求相关的既有用例 30 项（`IntakeMapperPaginationTest` 9、`AuthServiceAvatarTest` 5、`JwtAuthenticationFilterTest` 2、`McpResourceControllerTest` 6、`IterationTicketControllerTest` 2、`SecurityConfigTest` 6）改动前后都通过。
- 前端（2026-12-18）：`node --test tests/*.test.mjs` 108 项全部通过（新增 `menu-tree` 5 项、`permission-management` 11 项，删除 `role-permissions` 用例）；`npm run build`（vue-tsc、tsc、vite build）通过；全仓库没有 `constants/menu`、`rolePermissions`、`role-permissions` 的残留引用。
- 合入 `main` 后重跑（2026-12-18）：后端同一条命令全量 `workhub-mcp-server` 100、`workhub-service` 1521、`workhub-controller` 87、`workhub-bootstrap` 86，0 失败；跳过 70 项，其中 19 项同上，另 51 项是 `main` 上企业级 Agent 协作平台依赖本机 MySQL 的用例。前端 128 项单测与 `npm run build` 通过。合并后的前端产物用本机模拟接口冒烟：密码登录、侧边栏、权限矩阵（1845 个勾选框、223 个已勾选）正常，`main` 新增的协作工作台路由 `/agents/collaboration` 能打开，侧边栏高亮「数字员工」。
- `git diff --check` 两个工作树的暂存与未暂存改动都没有空白问题。
- 文档：`docs/frontend-architecture.md` 的「角色管理」改为「角色与权限管理」，页面地图补「权限管理」；`README.md`、`AGENTS.md` 指向已删除的 `constants/menu.ts` 的链接改为 `layouts/menuTree.ts`，`AGENTS.md` 增加“调整角色授权、菜单或按钮”的入口行。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01→T-04、T-06；AC-02→T-04、T-06；AC-03→T-04；AC-04→T-03、T-04；AC-05→T-04、T-06；AC-06→T-01、T-03、T-07；AC-07→T-05、T-07（实现上落在 T-02 的查询条件）；AC-08→T-05、T-06；AC-09→T-08。
- Design 接口/数据/非功能约束是否均有承接：§3.1、§3.2、§3.7→T-01、T-02；§3.3→T-03、T-07；§3.4→T-04、T-06；§3.5→T-05、T-06；§3.6→T-04 的加锁顺序用例；§4 的安全条款→T-04、T-05。
- 未覆盖项及原因：行、列数据权限及其配套内容不在 v2 范围；接口级鉴权、MCP 角色策略、权限变更在线推送不做。原因见 Proposal「明确不做」。真实数据库上的并发、真实安全链路上的 401 / 403、鉴权查询的性能没有测，见各任务的未验证项。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：补记内容在 §6.4；工作台文档写入能力当前 MCP 未提供，补记先保存在本文件。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v2](proposal.md)、[Design v2](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：v2 全文（Proposal、Design、本文件），2026-12-18，需求发起人回复“开干吧”，按 Design §6 的推荐默认值确认——D1 权限矩阵、D2 后端下发菜单树、D4 页面可维护、D7 打勾即时保存、Q3 只读角色不授予 `system:permission:view`；Q4（与「账号管理优化」的合入顺序）没有答复，后来由「账号管理优化」先合入、本需求后合入自然解决。
- 代码评审：没有做独立评审——需求发起人指示直接合入（2026-12-18）。需要补审时按本仓库代码审查方法进行。

## 5. 确认前准备记录

2026-12-18，v1.0 规格提交需求发起人后收到追加指令“删除行列权限”，已据此改为 v2。此阶段没有修改业务代码、没有创建分支或工作树，只做了不依赖确认结论的准备：

- 现状取证：读取后端鉴权链路、角色与权限的 Service / Mapper / Controller、迁移写法、前端布局 / 路由 / 状态与角色页；运行库只读查询了权限点、角色与授权。
- 基线测试在 v2 确认后、建立工作树时执行：后端 30 项既有定向用例、前端单测与构建全部通过。

## 6. 实施记录（2026-12-18）

### 6.1 确认

需求发起人回复“开干吧”，按推荐默认值确认 v2。实施在独立工作树里进行，没有提交、推送、启动应用或执行运行库迁移。

### 6.2 页面验证的方式与范围

页面走查需要启动本机后端，而后端一启动就会对共享运行库执行新的迁移脚本，这需要需求发起人授权，所以没有做。替代方式：用一个一次性的本机 Node 服务托管 `npm run build` 的产物，按运行库快照在内存里模拟登录态、矩阵、授权和权限点维护接口（不连数据库），在内置浏览器里走页面。模拟服务和浏览器标签页在验证结束后已关闭。它是前端与接口契约之间的验证，不覆盖真实后端、真实安全链路和真实数据库。

冒烟通过的项目：

- 侧边栏由后端菜单树生成：超管看到的分组、名称、顺序与改造前一致，并多出「权限管理」。只有「开发人员」角色加「权限管理」查看权限的账号（28 个权限码）只看到 工作台、需求管理 3 项、运维 2 项和「权限管理」；没有「权限管理」权限的账号（「测试人员」角色）侧边栏没有这一项，直接访问 `/system/permissions` 跳到 `/403`。
- 矩阵：123 行 × 15 列共 1845 个勾选框，223 个已勾选，与迁移后的授权数一致；超级管理员列 123 个全部勾选且禁用；带 `?role=19`、`?role=22` 进入时清除角色筛选并高亮该列。
- 单元格：勾选补齐上级、取消清掉下级，同列即时更新；同一列的请求返回前再点，显示状态保持正确。
- 批量：清空（确认框显示移除项数）、仅查看权限（28 项）、全选（123 项）、从其他角色复制（来源列表不含目标角色，确认框显示差异）。
- 只读：只有查看权限的账号看到「当前账号只能查看权限矩阵，不能修改授权。」，1845 个勾选框全部禁用，没有「批量」和「菜单与按钮」页签。
- 「菜单与按钮」：树表 123 行，行内操作可用（首位的「上移」禁用）；新增弹窗的校验提示（「权限编码格式不正确」「该路由已被菜单「角色管理」使用」）与成功提示；新建的行标「自定义」并带「删除」。
- 角色页：15 个角色，操作为 编辑 / 权限 / MCP 授权 / 停用，没有权限弹窗；点「权限」跳到 `/system/permissions?role=22` 并高亮。

冒烟中发现并已修正的问题：运维分组的顺序与改造前不一致（见 §6.3 第 4 条）；同一列请求返回前的点击会让勾选框显示错位；矩阵容器过高；「菜单与按钮」页签第一次打开显示「No Data」；确认框按钮是英文。

### 6.3 与计划的偏差

1. 迁移测试放在 `workhub-service`：H2 只在该模块的测试依赖里，不新增依赖；`workhub-bootstrap` 只保留 Flyway `MySQLParser` 解析测试。
2. `ALTER TABLE` 拆成两条语句：H2 的 MySQL 模式不接受一条语句里连续两个 `ADD COLUMN`。
3. 三个改为目录的节点同时把 `route_path` 置空：Design §3.1 规定目录没有路由。
4. 迁移多一条排序更新（`ops:monitor:view`、`ops:accounting:view`、`ops:system-alert:view` 依次为 31、32、33）：冒烟时发现按库里的顺序，侧边栏的运维分组会变成“服务监测、系统预警、业务监测”。
5. 测试数据：Design §4 原写“测试一律使用合成数据”。迁移测试用了运行库权限点目录与角色授权的只读快照（不含账号与业务数据），因为迁移对不对取决于存量数据。Design §4 已补上这个例外。
6. 修改了鉴权加载查询 `findPermissionCodesByUserId` 的过滤条件（T-02），原计划不改。
7. 新端点放在新增的 `PermissionManagementController`（`/api/system`），没有加在 `RoleManagementController`；后者只删掉迁出的两个端点。全量替换接口的语义收窄为“只替换启用权限点上的授权”，提交未知或停用编码整体拒绝，响应仍是扁平编码数组；Design §3.4 已补上。
8. 排序接口的审计一次请求写一条，目标是共同上级的编码（根为 `(根)`），不是每个编码一条。
9. 类型创建后也不能修改（请求里的类型只用于校验层级）；Design §3.5 已补上。
10. 矩阵页在写入请求返回前禁用该角色整列，不是单个单元格；角色页的「权限」按钮要求同时有 `system:permission:view`（见 Design §3.4 的说明和一个留给需求发起人定的问题）。
11. 快照里的角色数是 15（内置 8、自定义 7），草案写的 14 是错的；`TEST` 是 12 项、`TEST_MANAGER` 是 42 项，草案写的 `TEST` 35 项有误。Proposal 与 Design 已订正。
12. 迁移脚本的版本号由 `20261218_160000` 改为 `20261218_190000`（合入前发现与 `main` 上一个迁移的版本号相同，见 §6.5）。

### 6.4 补记内容（待写入工作台现状与迭代日志）

工作台现状「身份认证、角色权限与审计边界」一节：

- 权限点分目录（`DIR`）、菜单（`MENU`）、按钮（`BUTTON`）三级，存在 `sys_permission`，2026-12-18 起有 `visible`（是否进侧边栏）、`built_in`（迁移写入为 1，页面新建为 0）两列。目录没有路由；菜单必须有路由；按钮只挂在菜单下。编码创建后不能改，格式为小写字母、数字、连字符加分段冒号。
- 接口鉴权仍是控制器方法上的 `@PreAuthorize` + 每个请求查库取权限码，JWT 只含用户名，改权限即时生效。停用目录或菜单等于停用它的全部下级。`sys_permission.api_method`、`api_pattern` 两列闲置，`*:manage` 兼容权限码保留。没有超管旁路：超级管理员靠显式授权拥有全部权限，新建的权限点自动授予它，任何入口都不能削减它。
- 「系统管理 → 权限管理」是权限的唯一维护入口：①「菜单权限」是角色 × 权限点的矩阵，勾选即保存，勾选补齐上级、取消清掉下级，列头可全选、仅查看权限、从其他角色复制、清空；进入页面需要 `system:permission:view`，修改授权需要 `system:role:assign-permission` 或 `system:role:manage`；矩阵读取接口在后端允许这三个权限码里的任一个。②「菜单与按钮」维护目录、菜单、按钮，需要 `system:permission:manage`。角色管理页只管角色本身和 MCP 授权，行内「权限」跳到矩阵。
- 侧边栏由后端随登录态（`POST /api/auth/login`、`GET /api/auth/me` 的 `menus`）下发，前端不再维护菜单表。新增页面 = 前端加带 `meta.permission` 的路由 + 在「菜单与按钮」登记菜单（路由填前端路由路径）+ 授权。能否进入页面以路由的权限码为准，菜单只决定入口是否出现。
- 保护规则：「权限管理」「角色管理」及其上级不能停用或删除；内置权限点不能删除、不能改编码；有下级或仍有角色授权的权限点要先清理才能删除；菜单路由在启用的可见菜单之间唯一。
- 审计：授权变更写 `ASSIGN_PERMISSION`（目标 `SYS_ROLE/{roleId}`，前后快照为「新增=…」「移除=…」，超过 20 项写「共 N 项」）；权限点维护写 `CREATE`、`UPDATE`、`STATUS`、`SORT`、`DELETE`（目标 `SYS_PERMISSION/{编码}`，排序的目标是共同上级）。都在「权限审计」页可见。
- 已知边界：给角色勾「配置权限」或角色管理的写权限时要一起勾上「权限管理」菜单，否则这个角色在角色页看不到「权限」按钮；没有权限变更的在线推送，其他页面和其他用户要刷新后才更新。行、列数据权限没有做。

迭代日志（2026-12-18，REQ-7d8d38e3 v2，权限管理升级）：

- 新增权限管理页（矩阵 + 菜单按钮维护）与 7 个后端接口（另有 2 个既有接口调整了语义），登录态下发菜单树，侧边栏改读菜单树，删除前端写死的 `constants/menu.ts` 和角色页的权限弹窗；需求看板改用独立权限码 `intake:board:view`；迁移脚本 `V20261218_190000__permission_menu_matrix.sql`（16 条语句，新增两列，不新增表）。
- 验证：后端新增单测 71 项，合入 `main` 后受影响模块全量 1794 项通过；前端 128 项单测与构建通过；本机模拟接口冒烟覆盖侧边栏、矩阵、批量、只读、菜单维护和角色页跳转。
- 已于 2026-12-18 合入 `main`（先后端后前端）。
- 待办：真实环境页面走查（按 AC-01～AC-09）；备份后执行迁移并做 Design §5 的发布后核对；按需补代码评审；发布顺序为先后端后前端。

### 6.5 合入记录（2026-12-18）

需求发起人指示“处理冲突然后合并到 main，并且推送到远端”。

- 后端：功能提交 `42225c46`。同步 `origin/main`（`120470ad`，比分支基线多 14 个提交）时 `AuthService.java` 自动合并——`main` 已把登录收尾抽成 `completeLogin`（密码登录与企业微信扫码登录共用），合并结果里这个方法带上了 `menus`；`WecomLoginServiceTest` 里 `LoginResponse` 的构造补了 `menus` 参数。合并提交 `5617a873`。
- 前端：功能提交 `d601d37`。同步 `origin/main`（`6b41af4`，多 9 个提交）只有一处人工冲突：`stores/auth.ts` 的 import 行（扫码登录需求加了 `LoginResponse`、`WecomLoginRequest`，本需求加了 `MenuItem`），两边都保留。`api/system.ts`、`types/system.ts`、`types/auth.ts`、`router/index.ts`、`docs/frontend-architecture.md` 自动合并，逐个核对过两边的内容都在。合并提交 `b711550`。
- 迁移脚本改名为 `V20261218_190000__permission_menu_matrix.sql`：实施时用的版本号 `20261218_160000` 在 `main` 上已被企微通讯录同步的迁移占用，Flyway 不允许两个迁移同版本。两处测试里的文件名已同步。
- 与 `main` 当天新增内容的交叉核对：新增的 18 个迁移都不涉及 `sys_permission`、`sys_role_permission`；新增接口用的都是既有权限码；协作工作台走 `/agents/collaboration` 路由并高亮「数字员工」，不需要侧边栏项；`constants/menu.ts`、`rolePermissions.ts` 在 `main` 上没有被别处引用。
- 合入后的验证见 T-08 的真实结果。
- 方案副本按 `main` 当天新增的约定归档到 `docs/研发规范/SDD/归档/`（后端仓库）。
- 合入方式：在独立工作树里以 `origin/main` 为起点做 `--no-ff` 合并后推送。本机其他目录里签出的 `main`（后端 `mcp-wecom-fallback-47e72fa4` 工作树、前端主工作区）没有动，需要在各自目录里拉取才会看到这次合入。
