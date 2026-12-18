# Design：权限管理升级（菜单按钮权限矩阵）（REQ-7d8d38e3-f153-4368-8711-1aafba1aebcc）

> 归档副本：2026-12-18 随代码合入 `main`。对应 [Proposal v2](proposal.md)；正式规格以工作台文档库（数据库）为准。
>
> v2 依据需求发起人的追加指令“删除行列权限”重定范围：v1.0 里的行、列数据权限及其配套内容已整体移出，本文不再包含。
>
> 2026-12-18 需求发起人回复“开干吧”，D1、D2、D4、D7 与 Q3 按推荐默认值确认，Q4 仍待定（见 §6）。随后在独立工作树里实现；实现时对草案做的调整已写进正文，并以「实施偏差」标出，逐条证据见 [Tasks](tasks.md)。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 权限管理升级（菜单按钮权限矩阵）（REQ-7d8d38e3-f153-4368-8711-1aafba1aebcc） |
| 涉及仓库与功能域 | 沿用 Proposal；各模块职责见 §2 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v2 |
| 状态 | 已确认（2026-12-18，按推荐默认值）；已实现，同步 `main` 后于 2026-12-18 合入。真实前后端的页面走查、运行库迁移与发布后核对还没有做 |
| 当前事实核对环境、分支、时间 | 2026-12-18，本机工作区：后端 `main` / `eac41b6a`（主工作区另有未提交的 MCP 改动，未触碰），前端 `main` / `8a87367`；实现位于独立工作树 `~/.zcode/worktrees/perm-7d8d38e3/` 下的两仓库同名分支 `feature/permission-matrix-7d8d38e3`：后端功能提交 `42225c46`、前端 `d601d37`，各自同步 `main`（后端 `5617a873`、前端 `b711550`）后合入；运行库只读查询 `bl000012-prod-db-10-10-116-32-3306`（schema `workhub`，`readonly` profile） |

## 1. 现状与证据

| 事实 | 来源与结论 |
| --- | --- |
| 权限点表 | `sys_permission(permission_code UNIQUE, permission_name, permission_type, parent_code, route_path, api_method, api_pattern, sort_order, enabled, remark)`，`V2__account_permission_system.sql:29-47`。运行库 121 行：`MENU` 25、`BUTTON` 96，全部启用；`api_method`、`api_pattern` 两列全空且 Java 中从不读取 |
| 权限点读取 | `SysPermissionMapper.findEnabledPermissions`（`:18-25`）只读启用项；`RoleManagementService.permissions()`（`:103-121`）按 `parent_code` 组树。唯一接口是 `GET /api/system/permissions`（`RoleManagementController.java:83-87`），没有写接口 |
| 接口鉴权 | 控制器方法上的 `@PreAuthorize("hasAuthority('x:y:z') or hasAuthority('x:y:manage')")`，共 320 处、112 个不同权限码，全部在 `workhub-controller`；`SecurityConfig.java:20` 开启方法安全 |
| 权限码加载 | `JwtAuthenticationFilter.java:38-59` 每个请求按用户名查库取权限码（`SysPermissionMapper.findPermissionCodesByUserId`，`:27-38`，过滤权限点启用与角色启用）。JWT 只含用户名，后端改权限即时生效。实现后这条查询多了一个条件：上级停用的节点也不再下发（§3.1 的 `enabled`） |
| 登录态返回 | `AuthService.java:81-96` 返回角色码与权限码两个扁平列表（`UserProfileResponse.java:8-13`），没有菜单名称、路由和层级 |
| 前端导航 | 侧边栏写死在 `constants/menu.ts:3-54`（5 组 23 项），`AppLayout.vue:109-120` 按 `authStore.hasPermission(item.permission)` 过滤，MCP 项按 `authStore.mcp.canEnter`；路由守卫 `router/index.ts:239-266` 按静态 `meta.permission` 判定；`stores/auth.ts:22-25,104-124` 把权限码存在 localStorage，只在页面加载时调 `/auth/me` |
| 现有勾选语义 | `rolePermissions.ts:19-46` 与 `tests/role-permissions.test.mjs`：勾选只补祖先、不连带授予下级；取消递归清除下级；回显不推断授权；角色授权里出现树外编码时拒绝展示 |
| 角色授权写法 | `RoleManagementService.updateRolePermissions`（`:128-143`）按角色全量 `DELETE` + `INSERT`；审计只有一句“更新角色权限 X”（`:140-141`） |
| 既有保护 | `RoleManagementService.java:82` 超管不能停用，`:65-67,94-96` 内置角色不能改编码、不能删除。超管没有权限旁路，新权限码必须由迁移显式授予（`V20261214_100000__iteration_tickets.sql:116-125`） |
| 导航漂移 | 库 `intake:record:view → /demands`（`V16:14`），前端是 `/demands/list` 与 `/demands/board`（`router/index.ts:200-215`）；库 `agent:view` 名为“Agent 工作台”，侧边栏为“数字员工”；`work-item:view` 有路由（`router/index.ts:222-227`）没有侧边栏项；需求清单和需求看板共用 `intake:record:view`（`IntakeController.java:165-166`） |
| 技术约束 | 纯 MyBatis 注解 Mapper，没有 XML。`workhub-service` 有 H2 测试依赖，`IntakeMapperPaginationTest` 展示了在 H2（`MODE=MySQL`）上执行生产 SQL 的写法；`workhub-bootstrap` 的 `maintenance` 测试包里有执行生产迁移的先例 |
| 错误约定 | `IllegalArgumentException` → 400 带消息；`AccessDeniedException` → 403（`GlobalExceptionHandler.java:27-39`）；响应统一为 `ApiResponse(code, message, data)` |
| 审计遮盖 | `SystemAuditService.mask`（`:73-80`）会把 `password`、`token`、`secret`、`key` 等词之后、直到英文逗号或 `}` 之前的内容替换为 `***` |
| 运行库数据 | 角色 15 个（内置 8、自定义 7，id 16–22），全部启用；迁移前快照（2026-12-18，存为测试资源 `permission-snapshot-20261218.tsv`）里授权如下：`SUPER_ADMIN` 有全部 121 项（2 人），`TEST_MANAGER` 42 项，`DEV` 25 项（15 人），`TEST` 12 项（3 人），`AI_TEST` 8 项，`SYSTEM_ADMIN` 6 项，其余 9 个角色 0 项；没有任何角色拥有 `system:role:assign-permission` 或 `system:role:manage`。账号 20 个（启用 16 个）。草案初稿写的“14 个角色、`TEST` 35 项”有误，以本行为准 |
| 目标系统当前实现证据及本次重新核对结果 | 以上均在 2026-12-18 重新读取源码或只读查询运行库得到 |
| 尚未核实的假设 | 页面走查需要本机前后端实例，尚未启动：没有获授权启动后端（启动即对共享运行库执行迁移），改用本机模拟接口做冒烟，见 Tasks T-06、T-07。回填本节时 MCP 的只读查询权限已不再对当前账号开放，角色与授权数取自当天早些时候的快照 |

## 2. 系统架构

- 总体方案和设计目标：
  1. **一个数据源**。目录、菜单、按钮只在 `sys_permission` 定义；导航、授权、路由守卫都从它出发，前端不再维护第二份菜单。
  2. **功能权限沿用现有表**。授权仍存 `sys_role_permission`，鉴权仍是 `@PreAuthorize` + 每请求查库，不改鉴权链路。
  3. **默认行为不变**。迁移只对齐菜单树和补齐授权；不配置任何东西时，用户看到的菜单和拥有的权限与改造前一致。
  4. **不新增表、不新增依赖**。

- 主要流程、数据流：

```mermaid
flowchart LR
  subgraph cfg["配置"]
    P["权限管理页"] -->|菜单与按钮| SP[("sys_permission")]
    P -->|菜单权限| RP[("sys_role_permission")]
  end
  subgraph run["运行"]
    L["登录 / GET /api/auth/me"] --> M["menus + permissions"]
    M --> S["侧边栏与路由守卫"]
    R["页面请求"] --> J["权限码鉴权 PreAuthorize"]
  end
  SP -.-> M
  RP -.-> M
```

没有状态机：权限点和授权都是直接写入、立即生效的配置数据。

- 前端页面、交互与后端规则边界：前端负责呈现矩阵、收集点击、提交前确认、用返回结果刷新；补齐上级、清除下级、超管锁定、层级与编码校验全部由后端产生。前端不在本地推断生效结果：每次写入都以后端返回的该角色完整集合刷新所在列。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `service/system/PermissionManagementService`（新增，权限点相关方法从 `RoleManagementService` 迁入） | 权限点维护与校验、矩阵查询、单元格授权及补齐 / 清除规则、角色列批量替换、当前用户的菜单树 | 角色增删改启停 | HTTP 请求 → 响应 | `SysPermissionMapper`、`SysRoleMapper`、`SystemAuditService`；层级、闭包、成树等纯函数在同包的 `PermissionRules` |
| `AuthService` | 登录与 `/auth/me` 的返回里带上 `menus` | 菜单维护 | — | `PermissionManagementService` |
| `RoleManagementService` | 角色增删改、启停；读取单个角色的授权；删除角色时一并删除授权（沿用现状） | 权限点与矩阵 | — | — |
| `workhub-controller` 的 `PermissionManagementController`（新增，`/api/system`） | 矩阵、权限点维护、单元格与全量授权、全量权限树 | 业务规则 | HTTP | 上面的两个服务 |
| `workhub-controller` 的 `RoleManagementController` | 既有角色接口；保留 `GET /roles/{id}/permissions`，迁出的权限读写端点已删除 | 权限点与矩阵 | HTTP | `RoleManagementService` |
| 前端 `PermissionManagementView.vue` 与同目录纯函数模块 | 两个页签的呈现与交互 | 规则判定 | — | `api/system.ts` |
| 前端 `AppLayout.vue`、`stores/auth.ts`、`router/index.ts` | 侧边栏改读菜单树；新增与调整路由 | 判断权限 | — | `/auth/me` |

## 3. 契约与数据模型

- API 提供方与消费者：均由后端提供给前端；没有其他调用方。MCP 工具不经过这些接口。

### 3.1 权限点模型

沿用 `sys_permission`，新增一种类型和两列。

| 项目 | 规则 |
| --- | --- |
| 类型 | `DIR` 目录：没有路由，下级只能是目录或菜单。`MENU` 菜单：必须有路由，下级只能是按钮。`BUTTON` 按钮：没有路由，上级必须是菜单。存量里“菜单挂在菜单下”的 `demand:ticket:view` 在迁移中改挂到目录。类型创建后不能修改：请求里的类型只用于校验层级，库里的类型不变 |
| 顶层 | 目录和菜单都可以直接做顶层；顶层菜单在侧边栏里是不分组的一项（工作台、数字员工） |
| 编码 | `^[a-z0-9][a-z0-9-]*(:[a-z0-9][a-z0-9-]*)+$`，最长 128，全局唯一，创建后不能修改。现有 121 个编码全部满足 |
| 名称与备注 | 名称必填，最长 128；备注最长 255 |
| 路由 | 仅菜单可填；以 `/` 开头，只含字母、数字、`_`、`-`、`/`，最长 255；启用的可见菜单之间不能重复。前端没有对应路由的菜单不进侧边栏 |
| `visible`（新列，默认 1） | 仅菜单使用。0 表示可以按路由访问、不出现在侧边栏（存量 `work-item:view`）。目录是否出现由它有没有可见子菜单决定 |
| `enabled` | 沿用现状：停用后权限码不再下发；停用目录或菜单等于停用它的全部下级。鉴权加载（`findPermissionCodesByUserId`）、权限树查询和菜单节点查询共用同一条规则：节点自身启用，且不在任何停用节点的下级里（SQL 里用递归 CTE `disabled_descendant` 表达） |
| `built_in`（新列，默认 1） | 迁移脚本写入的为 1，页面新建的为 0。内置项不能删除、不能改编码，其余字段可以改 |
| 保护节点 | `system:permission:view`、`system:role:view` 及它们的全部上级不能停用、不能删除，避免管理员失去修复入口 |
| 排序 | `sort_order` 在同一个上级内比较，矩阵与侧边栏都按 `sort_order, id` 排序 |

### 3.2 存量对齐（迁移内容，均可重复执行）

| 节点 | 变更 | 目的 |
| --- | --- | --- |
| `project:view`、`ops:view`、`system:view` | 类型 `MENU` → `DIR`，`route_path` 置空 | 它们是分组；目录没有路由（实施偏差：草案只写了改类型） |
| `intake:view`（新增） | 目录「需求管理」，`sort_order` 20 | 需求清单、需求看板、工单中心需要一个分组 |
| `intake:record:view` | 上级改为 `intake:view`，名称「需求清单」，路由 `/demands/list` | 与前端路由一致 |
| `intake:board:view`（新增） | 菜单「需求看板」，路由 `/demands/board`，上级 `intake:view` | 看板与清单各自可授权 |
| `demand:ticket:view` | 上级由 `intake:record:view` 改为 `intake:view` | 菜单不再挂在菜单下 |
| `system:permission:view` | 类型 `BUTTON` → `MENU`「权限管理」，路由 `/system/permissions`，上级 `system:view`，`sort_order` 54 | 启用预留的权限点 |
| `system:permission:manage` | 名称改为「维护菜单与按钮」，上级改为 `system:permission:view` | 控制菜单与按钮的维护 |
| `system:role:view` 及其后的 5 个系统管理菜单 | `sort_order` 依次改为 55–60 | 给「权限管理」让出位置 |
| `ops:monitor:view`、`ops:accounting:view`、`ops:system-alert:view` | `sort_order` 依次改为 31、32、33 | 与改造前侧边栏的顺序一致（服务监测、业务监测、系统预警）。实施偏差：冒烟时发现库里业务监测排在系统预警之后，草案没有这一条 |
| `agent:view`、`ops:job:view`、`ops:function-call:view` | 名称改为「数字员工」「Job 管理」「Function Call」 | 与现有侧边栏文字一致 |
| `work-item:view` | `visible` = 0 | 有路由、不进侧边栏 |
| 授权补齐 | 有 `intake:record:view` 的角色补 `intake:view`、`intake:board:view`；有 `demand:ticket:view` 的角色补 `intake:view`；有 `system:role:assign-permission` 或 `system:role:manage` 的角色补 `system:permission:view` | 迁移后各角色能看到的菜单、能配置的权限与迁移前一致 |

迁移后权限点共 123 个：`DIR` 4、`MENU` 24、`BUTTON` 95。`system:role:view` 的角色不自动获得 `system:permission:view`：改造前它们也打不开「配置权限」弹窗（`RoleManagementView.vue:91`），只读角色保持只读（Q3 已按此确认）。在运行库快照上，补齐只命中前两条规则：`SYSTEM_ADMIN` +1、`DEV` +2、`TEST` +2、`TEST_MANAGER` +2，加上超级管理员的两个新节点，授权共 223 条；快照里没有角色拥有 `system:role:assign-permission` 或 `system:role:manage`，第三条规则由“缺少来源编码”的测试用例覆盖。

### 3.3 菜单下发

- `LoginResponse`、`UserProfileResponse` 末尾新增 `menus`，类型 `List<MenuNodeResponse>`。`MenuNodeResponse(key, label, path, children)` 与前端 `MenuItem`（`types/menu.ts:1-7`）字段一致，`key` 取权限码。
- 构建规则：取当前用户已授权、`enabled = 1`、`visible = 1` 的菜单，挂到各自的目录上级下；目录没有可见子菜单时不返回；顶层菜单直接返回；同级按 `sort_order, id`。按钮和 `visible = 0` 的菜单不返回。上级链上有节点缺失或停用的菜单不返回。
- 登录与 `/auth/me` 各多 1 条查询，读取启用的目录与菜单节点（迁移后 28 个）；已授权的权限码只读一次，菜单树由它和这 1 条查询的结果在内存里组成。
- 企业微信扫码登录（REQ-1c3cc2f0，同步 `main` 时并入）与密码登录共用 `AuthService.completeLogin`，同样返回 `menus`；前端两条登录路径都经 `establishSession` → `applyProfile` 写入 `menus`。
- 前端：`AppLayout.vue` 的 `visibleMenuItems` 改为“`authStore.menus` 里前端有对应路由的项”；MCP 入口继续按 `authStore.mcp.canEnter` 处理——菜单树里没有 MCP 项且 `canEnter` 为真时补一项，保证只有个人令牌自助资格的账号仍能进入。`constants/menu.ts` 删除，`types/menu.ts` 保留。
- 路由守卫不变，仍按静态 `meta.permission` 判断。新增 `/system/permissions`（`system:permission:view`）；`/demands/board` 的权限码改为 `intake:board:view`。后端 `IntakeController.board` 同步改为 `hasAuthority('intake:board:view')`（`IntakeController.java:166`）。

### 3.4 权限管理页与权限矩阵

- 页面「系统管理 → 权限管理」两个页签：「菜单权限」默认打开；「菜单与按钮」只在操作人有 `system:permission:manage` 时出现（§3.5）。角色管理页的「权限」按钮改为跳转到本页并定位到该角色的列（`/system/permissions?role=<id>`），逐角色的权限弹窗下线。「权限」按钮只在操作人同时拥有 `system:permission:view` 和配置授权的权限时显示：页面路由要求 `system:permission:view`，只有配置授权权限的账号点进去会是 403（实施时发现并补上的条件；迁移已给有配置授权权限的角色补了 `system:permission:view`，但之后在矩阵里只勾「配置权限」不勾「权限管理」仍会出现这种角色，那时这个角色在角色页看不到「权限」按钮。是否改成“授予配置授权时自动带上「权限管理」”属于新的隐式规则，没有擅自加，留给需求发起人定）。
- 两个页签的规则函数（扁平化、上下级闭包、联动预览、表单校验、上级可选范围、同级换位）在 `src/views/system/permissionManagement.ts`，单测 `tests/permission-management.test.mjs`。

以下端点都在新增的 `PermissionManagementController`（`/api/system`）里（实施偏差：草案写的是加在 `RoleManagementController`；后者只删除迁出的 `GET /permissions` 与 `PUT /roles/{id}/permissions`，保留 `GET /roles/{id}/permissions`）。

| 方法与路径 | 权限 | 作用 |
| --- | --- | --- |
| `GET /api/system/permission-matrix?includeDisabled=false` | `system:role:view`、`system:role:manage`、`system:permission:view` 任一 | 一次返回权限树、全部角色和全部授权 |
| `PUT /api/system/roles/{roleId}/permissions/{permissionCode}` | `system:role:assign-permission` 或 `system:role:manage` | 改一个单元格 |
| `PUT /api/system/roles/{id}/permissions`（既有） | 同上 | 按角色全量替换，供列头批量操作使用；语义见下 |
| `GET /api/system/roles/{id}/permissions`（既有） | `system:role:view` 或 `system:role:manage` | 单个角色的授权 |

- 矩阵响应 `PermissionMatrixResponse`：

```json
{
  "permissions": [
    {
      "permissionCode": "intake:view", "permissionName": "需求管理", "permissionType": "DIR",
      "parentCode": null, "routePath": null, "sortOrder": 20, "enabled": true, "visible": true, "builtIn": true,
      "children": [ { "permissionCode": "intake:record:view", "permissionName": "需求清单", "permissionType": "MENU",
                      "parentCode": "intake:view", "routePath": "/demands/list", "children": [ ] } ]
    }
  ],
  "roles": [
    { "id": 19, "roleCode": "TEST", "roleName": "测试人员", "enabled": true, "builtIn": false, "userCount": 3, "locked": false },
    { "id": 1, "roleCode": "SUPER_ADMIN", "roleName": "超级管理员", "enabled": true, "builtIn": true, "userCount": 2, "locked": true }
  ],
  "grants": { "19": ["agent:view", "intake:record:view"], "1": ["..."] }
}
```

- `permissions` 是全量树，默认不含停用项；`roles` 默认只含启用角色（`includeDisabled=true` 时都包含）；`userCount` 是启用且未删除的账号数；`locked` 只有 `SUPER_ADMIN` 为真；`grants` 的键是角色 id，值是该角色当前的全部授权码，包含树外的历史编码。一次请求 4 条查询。
- 单元格写入，请求 `{"granted": true}`，响应 `{"permissionCodes": ["..."]}`（更新后该角色的完整集合）。服务端在一个事务里：
  1. `SELECT id FROM sys_role WHERE id = ? FOR UPDATE` 锁定角色行，读出当前授权集合。
  2. `granted = true`：加入该编码及其沿 `parent_code` 上溯的全部上级。`granted = false`：移除该编码及其全部下级。树外的历史编码不动。
  3. 只对差异执行 `INSERT` / `DELETE`，没有变化的授权行保留原 `created_at`。
- 错误：角色不存在 400「角色不存在」；权限点不存在或已停用 400「权限点不存在或已停用」；目标是 `SUPER_ADMIN` 400「超级管理员固定拥有全部权限，不能修改」。全量替换接口对 `SUPER_ADMIN` 返回同样的 400。
- 全量替换 `PUT /api/system/roles/{id}/permissions` 的语义（实施偏差：原实现是按角色整表 `DELETE` + `INSERT`，这里收窄，保证批量操作与逐格操作等价）：
  1. 同样先锁定角色行、拒绝超管。
  2. 提交的编码里出现不存在或已停用的编码时整体拒绝，400「权限点不存在或已停用」，不写入任何内容。
  3. 只替换“启用权限点”上的授权：该角色原有的停用编码与树外的历史编码原样保留；提交的编码连同它们的上级写进去。
  4. 同样只写差异并写一条 `ASSIGN_PERMISSION` 审计。响应仍是该角色启用权限码的扁平数组，和改造前一致，只发布后端的间隔里旧前端不受影响。
  5. 因此前端的“清空”清掉的是启用权限点上的授权，“从其他角色复制”只带过来源角色在启用权限点上的授权。
- 列头批量操作由前端发起，都先二次确认，目标都是非超管角色：

| 操作 | 目标集合 | 说明 |
| --- | --- | --- |
| 全选 | 树内全部启用编码 | 目录、菜单、按钮 |
| 仅查看权限 | 树内全部目录与菜单编码 | 不含按钮 |
| 清空 | 空集合 | 二次确认里显示将移除的项数 |
| 从其他角色复制 | 源角色的当前授权 | 源可以是超管；确认框里列出差异项数 |

- 审计：`ASSIGN_PERMISSION`，目标 `SYS_ROLE/{roleId}`。`before_snapshot` 写被移除的编码、`after_snapshot` 写新增的编码，形如「新增=code1, code2」「移除=」；超过 20 项时写「新增=共 N 项」；没有变化时不写审计。编码之间用英文逗号分隔，因为 `SystemAuditService.mask` 遇到 `password` 等词会遮盖到下一个英文逗号，换行或其他分隔符会吞掉后面所有编码。

### 3.5 菜单与按钮维护

| 方法与路径 | 权限 | 作用 |
| --- | --- | --- |
| `GET /api/system/permissions?includeDisabled=false` | `system:permission:view`、`system:permission:manage`、`system:role:view`、`system:role:manage` 任一 | 全量树（既有接口，增加参数与字段） |
| `POST /api/system/permissions` | `system:permission:manage` | 新增目录 / 菜单 / 按钮 |
| `PUT /api/system/permissions/{code}` | 同上 | 修改名称、上级、路由、可见、排序、备注 |
| `PUT /api/system/permissions/{code}/status` | 同上 | 启停 |
| `PUT /api/system/permissions/sort-order` | 同上 | 批量调整同一上级下的排序 |
| `DELETE /api/system/permissions/{code}` | 同上 | 删除 |

- 请求模型 `SysPermissionSaveRequest(permissionCode, permissionName, permissionType, parentCode, routePath, visible, sortOrder, remark)`；`SysPermissionStatusRequest(enabled)`；排序请求 `{"orders": [{"permissionCode": "...", "sortOrder": 10}]}`。`SysPermissionResponse` 增加 `visible`、`builtIn`、`remark`。
- 修改时编码和类型都不变：请求里的编码与库中不同返回 400，类型以库中为准。目录和按钮的路由、可见强制为空。修改时没有给出的可见、排序沿用原值；没有任何字段变化时不写审计。新建时没有给排序，排在同级最后（同级最大值加 10）。
- 校验与错误（均为 400）：

| 场景 | 消息 |
| --- | --- |
| 编码格式不合规 | 权限编码格式不正确 |
| 编码已存在 | 权限编码已存在 |
| 修改编码 | 权限编码创建后不能修改 |
| 类型不是目录、菜单、按钮之一 | 权限类型不正确 |
| 名称为空 / 超过 128 字 | 权限名称不能为空 / 权限名称过长 |
| 备注超过 255 字 | 备注过长 |
| 上级不存在 | 上级权限点不存在 |
| 按钮的上级不是菜单 | 按钮只能挂在菜单下 |
| 菜单的上级是菜单或按钮 | 菜单的上级只能是目录 |
| 目录的上级是菜单或按钮 | 目录的上级只能是目录 |
| 菜单没有路由 | 菜单必须填写路由 |
| 路由格式不合规 | 路由格式不正确 |
| 路由与另一个启用的可见菜单重复 | 该路由已被菜单「X」使用 |
| 上级是自身或下级 | 上级不能是自身或下级 |
| 停用或删除保护节点及其上级 | 该权限点是进入权限管理的入口，不能停用 / 不能删除 |
| 删除内置项 | 内置权限点不能删除 |
| 有下级时删除 | 请先移除下级权限点 |
| 仍有角色授权时删除 | 请先在权限矩阵中取消 N 个角色的授权 |
| 排序的编码不同属一个上级 | 只能调整同一上级下的排序 |
| 排序里的编码不存在 / 没给排序值 | 权限点不存在 / 排序不能为空 |

- 新建成功后自动授予 `SUPER_ADMIN`，与现有迁移脚本的做法一致。
- 审计：`CREATE`、`UPDATE`、`STATUS`、`DELETE`，目标 `SYS_PERMISSION/{code}`，快照写变更字段的前后值；`SORT` 一次请求写一条，目标是这些编码的共同上级（没有上级时为 `(根)`），前后快照形如「编码=原排序」「编码=新排序」（实施偏差：草案写的是每个编码一条）。

### 3.6 幂等、并发、重复执行

- 单元格授权和菜单维护都是幂等写入，重复提交结果一致。
- 单元格授权与全量替换都锁定角色行，两个管理员同时改同一角色的不同单元格时串行执行，后执行的一方结果里包含先执行的变化；前端用返回值刷新整列。不同角色之间没有锁。“先锁后读”由单测断言调用顺序，没有在真实数据库上做并发测试。
- 并发新建同一编码的权限点由唯一键兜底，返回 400。
- 前端在写入请求返回前禁用该角色整列（实施偏差：草案写的是禁用对应单元格；整列禁用才能避免同一角色的两次提交互相覆盖），失败时还原并提示，不重试。点击后先按与服务端一致的规则更新显示，再以接口返回的完整集合为准。

### 3.7 数据库变更

单个脚本 `workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_190000__permission_menu_matrix.sql`，随应用启动由 Flyway 执行，不依赖其他未发布脚本。不新增表。共 16 条语句：2 条结构变更、14 条数据变更。版本号是 `20261218_190000`：实施时用的是 `20261218_160000`，合入前同步 `main` 时发现它已被企微通讯录同步的迁移占用，Flyway 不允许两个迁移同版本，所以改名。

```sql
ALTER TABLE `sys_permission` ADD COLUMN `visible` TINYINT(1) NOT NULL DEFAULT 1 AFTER `api_pattern`;
ALTER TABLE `sys_permission` ADD COLUMN `built_in` TINYINT(1) NOT NULL DEFAULT 1 AFTER `visible`;
```

- 两个新列各用一条 `ALTER TABLE`（实施偏差：草案写在一条里；H2 的 MySQL 模式不接受一条语句里连续两个 `ADD COLUMN`，拆开才能在迁移测试里执行同一个脚本）。两列都带注释，含义见 §3.1。
- 其余 14 条是 §3.2 的类型变更、名称与排序对齐、新节点插入和授权补齐，全部带条件，可重复执行；插入沿用现有的 `INSERT … SELECT … WHERE NOT EXISTS` 写法（`V20261214_100000__iteration_tickets.sql:101-125`）。
- 新增的两列有默认值，旧代码不读取。脚本只做结构变更和权限数据的对齐，不触碰业务数据。
- 脚本对 MySQL 语法的合法性由 `workhub-bootstrap` 的 `PermissionMenuMatrixMigrationParseTest` 用 Flyway 的 `MySQLParser` 校验；在 H2 上执行两遍的数据验证在 `workhub-service` 的 `PermissionMenuMatrixMigrationTest`。

## 4. 非功能约束

- 安全与权限：
  1. 矩阵、菜单维护接口都在后端校验操作人权限，不依赖前端隐藏。
  2. 超级管理员固定拥有全部权限：矩阵列锁定，单元格与全量替换接口都拒绝修改，新建权限点自动授予。
  3. 保护节点不能停用或删除，避免管理员失去修复入口。
  4. 测试一律使用合成数据。唯一的例外是迁移测试：它的输入是运行库 `sys_permission`、`sys_role`、`sys_role_permission` 在迁移前的只读快照（`workhub-service/src/test/resources/permission-matrix/permission-snapshot-20261218.tsv`，只有权限编码、名称、类型、上级、路由、排序、备注、角色编码与名称、角色授权，不含账号和业务数据）。迁移对不对取决于存量数据，合成数据证明不了“迁移后各角色看到的菜单与改造前一致”。
- 性能、容量和时效：矩阵接口 4 条小查询，当前规模 123 个权限点 × 15 个角色，页面一次渲染 1845 个勾选框；登录与 `/auth/me` 各多 1 条读取 28 行以内的小查询；鉴权加载的查询多一个递归 CTE——它每个请求都会执行，结构是先取停用节点、再沿 `parent_code` 下探，当前全部启用时递归部分为空；没有做性能实测。
- 失败处理、降级与补偿：没有外部依赖。写入接口失败时前端还原单元格并提示；矩阵加载失败时页面提示并允许重试。
- 日志、监控、审计：权限点和授权的全部变更都写 `sys_operation_log`，在「权限审计」页可见。未预期的异常按项目规范记 `error`。

## 5. 交付与回滚

- 发布顺序：先发布后端（迁移随启动执行），再发布前端。只发布后端的间隔内，旧前端照常工作：`/roles/{id}/permissions` 的读写未变；`system:permission:view` 由按钮变菜单，旧页面不读取路由；旧前端的路由守卫仍按 `intake:record:view` 判断需求看板，迁移已给拥有它的角色补授 `intake:board:view`，后端看板接口因此照常放行。
- 灰度或开关：没有。
- 数据备份与前后校验：迁移前备份 `sys_permission` 与 `sys_role_permission` 到 `bak_sys_permission_<时间戳>`、`bak_sys_role_permission_<时间戳>`。发布后核对：权限点 123 个（`DIR` 4、`MENU` 24、`BUTTON` 95）；授权 223 条（以备份时的数字为准，超级管理员 123、其余角色合计 100）；每个角色迁移前拥有的编码仍然拥有；用超管登录后侧边栏与迁移前一致并多出「权限管理」。这些核对项在 H2 上用快照跑过（`PermissionMenuMatrixMigrationTest`），运行库上的核对等发布时做。
- 回滚条件、步骤与不可逆部分：回滚前后端版本即可恢复旧方案。新增的两列有默认值，旧代码不读取。回滚后旧的角色弹窗里，改成 `DIR` 的三个节点会显示为“接口”标签（`RoleManagementView.vue:361-369`）并挂成根节点，只影响展示，不影响授权。需要完全复原时执行下面的语句（可重复执行；数值取自迁移前快照）；`intake:board:view` 的授权随节点一起删除，回到“看板与清单共用 `intake:record:view`”的旧口径。上线后在新页面上做过的人工调整（改名称、排序、新建的权限点和授权）不在复原范围内，回滚前要先列出确认。没有不可逆操作；Flyway 没有对应的 undo 脚本，复原靠手工执行。

```sql
UPDATE `sys_permission` SET `permission_type` = 'MENU', `route_path` = '/projects' WHERE `permission_code` = 'project:view';
UPDATE `sys_permission` SET `permission_type` = 'MENU', `route_path` = '/ops' WHERE `permission_code` = 'ops:view';
UPDATE `sys_permission` SET `permission_type` = 'MENU', `route_path` = '/system' WHERE `permission_code` = 'system:view';
UPDATE `sys_permission` SET `parent_code` = NULL, `permission_name` = '需求管理', `route_path` = '/demands'
WHERE `permission_code` = 'intake:record:view';
UPDATE `sys_permission` SET `parent_code` = 'intake:record:view' WHERE `permission_code` = 'demand:ticket:view';
UPDATE `sys_permission` SET `permission_type` = 'BUTTON', `parent_code` = 'system:role:view', `route_path` = NULL,
  `permission_name` = '查看权限树', `sort_order` = 76
WHERE `permission_code` = 'system:permission:view';
UPDATE `sys_permission` SET `parent_code` = 'system:role:view', `permission_name` = '权限点维护（预留）', `sort_order` = 77
WHERE `permission_code` = 'system:permission:manage';
UPDATE `sys_permission` SET `sort_order` = CASE `permission_code`
  WHEN 'system:role:view' THEN 54 WHEN 'system:audit:view' THEN 55 WHEN 'system:integration:view' THEN 56
  WHEN 'ops:job:view' THEN 57 WHEN 'ops:mcp-resource:view' THEN 58 WHEN 'ops:function-call:view' THEN 59 END
WHERE `permission_code` IN ('system:role:view', 'system:audit:view', 'system:integration:view',
  'ops:job:view', 'ops:mcp-resource:view', 'ops:function-call:view');
UPDATE `sys_permission` SET `sort_order` = CASE `permission_code`
  WHEN 'ops:monitor:view' THEN 31 WHEN 'ops:accounting:view' THEN 33 WHEN 'ops:system-alert:view' THEN 32 END
WHERE `permission_code` IN ('ops:monitor:view', 'ops:accounting:view', 'ops:system-alert:view');
UPDATE `sys_permission` SET `permission_name` = 'Agent 工作台' WHERE `permission_code` = 'agent:view';
UPDATE `sys_permission` SET `permission_name` = 'Job管理查看' WHERE `permission_code` = 'ops:job:view';
UPDATE `sys_permission` SET `permission_name` = 'Function Call查看' WHERE `permission_code` = 'ops:function-call:view';
UPDATE `sys_permission` SET `visible` = 1 WHERE `permission_code` = 'work-item:view';
DELETE FROM `sys_role_permission` WHERE `permission_code` IN ('intake:view', 'intake:board:view');
DELETE FROM `sys_permission` WHERE `permission_code` IN ('intake:view', 'intake:board:view');
```

- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档：工作台现状补写「身份认证、角色权限与审计边界」一节（目前仍列在待补充）；迭代日志；本需求目录下的测试用例与验证证据。前端 `docs/frontend-architecture.md` 的「角色管理」小节已改写为「角色与权限管理」，`README.md` 与 `AGENTS.md` 里指向已删除的 `constants/menu.ts` 的链接已改为 `layouts/menuTree.ts`。工作台文档的补记内容写在 [Tasks §6](tasks.md)，待入库。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 → §3.4；目标 2 → §3.1、§3.2、§3.5；目标 3 → §3.3；目标 4 → §3.4、§3.5 的审计。
- 明确非范围是否被保持：保持。行、列数据权限及其配套内容已随 v2 移出；没有接口级鉴权、没有改 MCP 角色策略、没有超管旁路、没有在线推送、没有新增依赖、没有新增表。
- 编号说明：决策与问题的编号沿用 v1.0，方便对照。D3、D5、D6、D8 与 Q1、Q2、Q5、Q6 都属于行、列数据权限，已随范围移出，不再列出。

- 确认记录：2026-12-18 需求发起人回复“开干吧”，没有另选候选，D1、D2、D4、D7 与 Q3 按下面的推荐值确认，并同意开始实施。Q4 没有给出顺序，后来由「账号管理优化」先合入、本需求后合入自然解决。

- 关键决策（已按推荐值采纳）：

| 编号 | 决策 | 候选 | 推荐与理由 |
| --- | --- | --- | --- |
| D1 | 「角色可以从这里读取全显示」的界面形态 | 甲：权限矩阵，行是目录 → 菜单 → 按钮，列是全部角色；乙：保留逐角色弹窗，只把菜单和按钮分区显示 | 甲。一屏能看到角色之间的差异；新建角色可以用“从其他角色复制”。指令原话无法从代码和上下文确定含义，这是本规格最大的假设；实现后只做了本机模拟接口的冒烟，是否就是需求发起人要的样子还要看真实页面 |
| D2 | 侧边栏是否改由库里的菜单树驱动 | 甲：后端下发菜单树，前端只保留路由表；乙：仍由前端写死，库里的菜单只用于授权 | 甲。否则菜单维护改了不生效，库里与前端的漂移继续扩大。乙的改动小一半，但“矬”的根因还在 |
| D4 | 权限点的维护方式 | 甲：页面可维护，迁移脚本继续可用；乙：只读，新增仍只靠迁移 | 甲。层级、编码、路由的规则都在后端校验，不会失控；乙则每加一个按钮都要发版 |
| D7 | 矩阵的保存方式 | 甲：打勾即时保存；乙：修改后点「保存」批量提交 | 甲。后端本来改完即生效，批量保存会出现“页面已勾、实际未生效”的间隔；误点可以再点一次撤销，且有审计 |

- 确认结果与遗留问题：

| 编号 | 问题 | 结论 | 说明 |
| --- | --- | --- | --- |
| D1 | 界面形态 | 权限矩阵（已确认） | — |
| D2 | 侧边栏数据源 | 后端下发菜单树（已确认） | `constants/menu.ts` 已删除，引入了 `DIR` 与 `visible` |
| D4 | 权限点维护 | 页面可维护（已确认） | 「菜单与按钮」页签与五个维护接口已实现 |
| D7 | 保存方式 | 打勾即时保存（已确认） | 单元格接口加列头批量操作 |
| Q3 | 只读角色（只有 `system:role:view`）是否允许查看矩阵 | 不授予 `system:permission:view`（已确认） | 与改造前一致：这些角色看不到「权限管理」菜单，角色页也不显示「权限」按钮 |
| Q4 | 「账号管理优化」（REQ-f2d8aa4f）也在改前端 `api/system.ts`、`types/system.ts` | 已由先后顺序解决（2026-12-18） | 「账号管理优化」先合入 `main`；本需求后合入，同步 `main` 时这两个文件自动合并，没有冲突。同步时唯一的人工冲突在前端 `stores/auth.ts` 的 import 行，来自同时合入的企微扫码登录（REQ-1c3cc2f0） |

- 契约、ADR 及 Tasks 的关联链接：契约即本文件 §3；[Tasks](tasks.md)；无独立 ADR（关键决策见上表）。
