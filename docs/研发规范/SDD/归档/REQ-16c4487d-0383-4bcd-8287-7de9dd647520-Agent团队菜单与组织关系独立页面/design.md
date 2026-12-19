# Design：Agent团队菜单与组织关系独立页面（REQ-16c4487d-0383-4bcd-8287-7de9dd647520）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 沿用 Proposal 的固定名称与编码，格式：`需求名称（需求编码）`，不重新生成 |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-server` 只新增一条迁移和它的验收用例；`workhub-web` 负责路由、新页面、配置页入口、测试与前端文档 |
| 所属项目或业务线（适用时） | 沿用 Proposal，格式：`业务线名称（业务线编码）`：`工作台（BL000000）` |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已确认（2026-12-19，需求发起人，记录见 Tasks §4） |
| 当前事实核对环境、分支、时间 | 2026-12-19。后端 `main@2c8867ad`（当前检出目录有未提交的 `application.yml` 改动和未跟踪的 `w`、`原型/`，不属于本需求）；前端 `main@8634b54`（干净）。JDK 25.0.2、Maven 3.9.14、Node 18.20.8 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  1. 菜单链路：登录与 `GET /api/auth/me` 调 `PermissionManagementService.userMenus`（`PermissionManagementService.java:60-62`），用 `SysPermissionMapper.findMenuNodes`（启用的目录与菜单，`SysPermissionMapper.java:47-57`）和已授权编码经 `PermissionRules.buildMenus`（`PermissionRules.java:117-136`）组成 `menus`。规则：目录没有可见子菜单时不返回；菜单要 `visible = 1`、已授权、上级都在；同级按 `sort_order, id`。前端 `AppLayout.vue:30-31` 用 `buildSidebarMenus` 丢掉前端没有对应路由的菜单（`menuTree.ts:34-51`），`AppMenuItem.vue` 把目录渲染成 `el-sub-menu`、菜单渲染成 `el-menu-item`。
  2. 当前权限数据：`agent:view` 是 MENU，上级为空，路由 `/agents`，排序 15（`V20261104_014200__add_agent_workbench.sql:106`），名称在 REQ-7d8d38e3 迁移里改成「数字员工」。顶层顺序与排序值：`dashboard:view` 10、`agent:view` 15、`intake:view` 20、`ops:view` 30、`work-item:view` 40（不进侧边栏）、`project:view` 40、`system:view` 50。数字员工下的按钮（`agent:manage`、`agent:task:view` 等）的 `parent_code` 都是 `agent:view`。
  3. 组织关系：`AgentSettingsView.vue` 的 `:66-139` 是状态与处理函数，`:185-282` 是模板（下属列表与添加表单、上级列表、近期组织任务），`:297-310` 是相关样式。接口三个：`GET /api/agents/{id}/organization`、`POST /api/agents/{id}/subordinates`、`DELETE /api/agents/{id}/organization/{relationId}`（`AgentController.java:29-47`）。读取的可见性是 `agent:view` 且为员工归属人或持 `agent:manage`（`AgentOrganizationService.organization`）。
  4. 前端路由：`/agents`（列表）、`/agents/collaboration/...`（协作工作台，不占菜单）、`/agents/:agentId` 下的对话、记忆、配置三个子页（`src/router/index.ts:45-81`）。布局用 `KeepAlive` 缓存页面，缓存键取布局下第一层路由的路径模式（`layoutViewKey.ts`）。
- 当前接口、数据及配置：没有与菜单或组织关系相关的开关；本需求不新增接口。
- 事实来源（路径、提交、环境或只读证据）：上面列出的文件与行号，在两个仓库 `main` 上读取；权限数据取自运行库快照 `workhub-service/src/test/resources/permission-matrix/permission-snapshot-20261218.tsv` 和其后的迁移脚本。
- 目标系统当前实现证据及本次重新核对结果：2026-12-19 重新读过上述全部文件，与 REQ-7d8d38e3、REQ-2f35ccc2 归档方案里的描述一致。
- 尚未核实的假设：
  1. 运行库 `sys_permission` 的行数和角色授权，等于「快照 + 之后的迁移」的结果。快照取自 2026-12-18 迁移前，之后的迁移可能加过权限点，所以本规格里的数量只对测试输入成立；运行库上的核对在发布时做（§5）。
  2. 本地文档缓存只有 `需求/` 一层，没有工作台现状和迭代日志；本会话没有 WorkHub MCP 工具。建档查重只查了本地缓存的 18 个需求目录和 `docs/研发规范/`，没有重名或同义的既有需求；数据库一侧的索引没有查。

## 2. 系统架构

- 总体方案和设计目标：只动「目录与两个菜单节点」和「前端两个页面」，数据、接口和组织关系的规则都不动。目标是最小改动：菜单结构由一条迁移完成，页面内容从配置页原样迁移。
- 主要流程、数据流和状态流：
  1. 菜单：迁移写入目录 `agent-team:view`，把 `agent:view` 改挂到它下面，再写入菜单 `agent:org:view`。登录后菜单树多一层：`Agent团队` → `数字员工`、`组织关系`。
  2. 组织关系页 `/agents/organization`：
     - 进入时读员工列表（`fetchAgents(1, 100)`，服务端已按归属人加 `agent:manage` 过滤）和选项（`fetchAgentOptions()`，业务线下拉用）。
     - 要展示的员工由纯函数 `initialOrganizationAgent(agents, route.query.agentId)` 决定：地址带 `agentId` 且在列表里就用它，否则用列表第一个；没有可选员工时为空，页面显示提示。选中后用 `router.replace` 把 `agentId` 写回地址，刷新和切换回来还停在这名员工上。
     - 读员工（`fetchAgent`）后判断能否维护：持 `agent:manage`，或登录人就是员工的归属人。能维护才读 `fetchAgentOrganization`；不能时显示只读提示、不发请求，与原区块一致。
     - 下属（列表与添加表单）、上级、近期组织任务三个区块的模板与处理函数从 `AgentSettingsView.vue` 原样迁移，样式随迁。读取失败显示服务端返回的原因，不显示成「没有关系」。
     - 切换员工或页面被 `KeepAlive` 停用后，迟到的响应丢弃（按读取序号）；页面重新激活时重读员工列表和当前员工的关系。
  3. 配置页：删除组织关系区块和它的状态；原位置留一个入口区块，持 `agent:org:view` 时显示「维护组织关系」按钮，跳到 `{ name: 'agent-organization', query: { agentId } }`。
- 前端页面、交互与后端规则边界（涉及时）：前端只负责选员工、展示和收集输入；关系能否读取、能否添加或解除、成环与层级与数量上限，全部在服务端。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| 迁移 `V20261219_200000__agent_team_menu.sql` | 目录与菜单节点、`agent:view` 改挂、授权补齐 | 表结构、业务数据 | 输入运行库两张权限表；输出新的目录与授权 | Flyway |
| `AgentTeamMenuMigrationTest` | 迁移的验收（结构、顺序、授权、可重复） | 运行库上的执行 | 输入快照加上一轮迁移结果 | `PermissionTestSchema` |
| `src/router/index.ts`、`menuTree.ts` | 注册 `/agents/organization`；按后端菜单树显示目录 | 授权 | 输入 `menus`；输出侧边栏 | `AppLayout.vue` |
| `AgentOrganizationView.vue`（新增） | 选员工、展示与维护关系、近期任务 | 权限与校验 | 输入三个既有接口、员工列表与选项；输出页面 | `agentOrganization.ts` |
| `AgentSettingsView.vue` | 基本配置、定时、组织关系入口 | 组织关系的展示与维护 | 输入工位外壳提供的员工与可编辑状态；输出入口跳转 | 路由 |

## 3. 契约与数据模型

- API/事件提供方与消费者：没有新增、修改或废弃的接口。前端继续调用 `GET /api/agents/{id}/organization`、`POST /api/agents/{id}/subordinates`、`DELETE /api/agents/{id}/organization/{relationId}`，以及列表、详情和选项三个读取接口。
- 新增、修改或废弃的契约及权威文件路径：只有权限点目录。权威文件是迁移脚本 `workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql`。

| 编码 | 名称 | 类型 | 上级 | 路由 | 排序 | 变化 |
| --- | --- | --- | --- | --- | --- | --- |
| `agent-team:view` | Agent团队 | DIR | 空 | 空 | 15 | 新增，内置；占数字员工原来的位置 |
| `agent:view` | 数字员工 | MENU | `agent-team:view` | `/agents` | 11 | 只改上级与排序；名称、路由、可见、内置标记和它下面的按钮不变 |
| `agent:org:view` | 组织关系 | MENU | `agent-team:view` | `/agents/organization` | 12 | 新增，内置、可见 |

- 请求、响应、字段语义、默认值/空值、错误码和状态：不涉及。页面沿用的三个接口的请求与响应见 REQ-2f35ccc2 的 Design §3，没有变化。
- 幂等、并发、重试和重复执行行为：迁移由 Flyway 启动时执行一次，数据部分可以重复执行——两条权限点插入带 `NOT EXISTS`，`agent:view` 是定值更新，两条授权插入带 `NOT EXISTS`。没有并发写入的场景。
- 数据归属、关键约束、迁移及历史兼容：
  - 两个新节点的 `built_in`、`visible` 取列默认值 1：内置项不能删除、不能改编码；可以在权限管理页改名、排序、停用。停用目录等于停用它下面的全部节点（`NOT_UNDER_DISABLED`），与既有目录一致。
  - 菜单的上级只能是目录、目录没有路由、启用且可见的菜单之间路由不能重复，三条既有规则都满足。
  - 菜单路由 `/agents/organization` 与前端路由表的路径完全一致；前端按路由裁剪菜单，任何一侧先发布都不会出现点不开的菜单（§5）。
  - 授权补齐在快照上的结果：角色 19（TEST）、20（AI_TEST）、22（TEST_MANAGER）各有 `agent:view`，各补 `agent-team:view` 与 `agent:org:view`；超级管理员补两个新节点；其余角色不变。运行库以迁移时的实际授权为准，规则相同。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：脚本全文如下，5 条语句，没有结构变更；排在 `V20261219_150000__patrol_exception_checked.sql` 之后。回滚见 §5。

```sql
-- REQ-16c4487d Agent团队菜单：新增目录「Agent团队」，数字员工挂到目录下，新增菜单「组织关系」。
-- 不改表结构，不新增表，不触碰业务数据；全部语句都是带条件的定值写入，可重复执行。

-- 新增目录「Agent团队」：占数字员工原来的位置。目录没有路由，是否出现在侧边栏由它有没有可见子菜单决定。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent-team:view' AS `permission_code`, 'Agent团队' AS `permission_name`, 'DIR' AS `permission_type`, NULL AS `parent_code`, NULL AS `route_path`, 15 AS `sort_order`, 1 AS `enabled`, '目录：数字员工、组织关系' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 新增菜单「组织关系」：从数字员工配置页移出来的独立页面，与数字员工分别授权。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:org:view' AS `permission_code`, '组织关系' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/organization' AS `route_path`, 12 AS `sort_order`, 1 AS `enabled`, '数字员工的上下级关系与近期组织任务，与数字员工分别授权' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 数字员工挂到「Agent团队」目录下，排在组织关系前面；它下面的按钮不变。
UPDATE `sys_permission`
SET `parent_code` = 'agent-team:view',
    `sort_order` = 11
WHERE `permission_code` = 'agent:view';

-- 超级管理员固定拥有全部权限：新增的两个节点先授予超管。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('agent-team:view', 'agent:org:view')
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 授权补齐，保证迁移后各角色能看到的菜单不减少：能看到数字员工的角色继续看得到目录，
-- 并默认获得「组织关系」菜单——改造前他们能在员工配置页里维护组织关系。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp.`role_id`, mapping.`permission_code`
FROM `sys_role_permission` rp
JOIN (
  SELECT 'agent:view' AS `source_permission_code`, 'agent-team:view' AS `permission_code` UNION ALL
  SELECT 'agent:view', 'agent:org:view'
) AS mapping ON mapping.`source_permission_code` = rp.`permission_code`
JOIN `sys_permission` p
  ON p.`permission_code` = mapping.`permission_code`
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_role_permission` existing
  WHERE existing.`role_id` = rp.`role_id`
    AND existing.`permission_code` = mapping.`permission_code`
);
```

- 关键业务数据的来源、口径与质量边界：组织关系的数据来源与口径不变，仍以 REQ-2f35ccc2 为准。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：
  - `agent:org:view` 只决定「组织关系」菜单是否出现和页面能否进入。关系数据能否读取、能否添加或解除，仍由 `AgentOrganizationService` 按员工判定（归属人或 `agent:manage`，添加时对两名员工都要有管理权）。新菜单不放宽任何接口权限。
  - 在权限矩阵里可以单独勾出「有 `agent:org:view`、没有 `agent:view`」的角色。这种角色进页面后员工列表读不到（列表接口要求 `agent:view`），页面显示服务端返回的原因，不显示成「没有员工」。
  - 迁移测试只用权限点目录与角色授权的快照，不含账号与业务数据。
- 性能、容量和时效：菜单节点的读取多 2 行，登录与 `/auth/me` 的查询次数不变。页面最多读 100 名员工，与原区块选人时的口径一致。
- 失败处理、降级与补偿：员工列表、选项、关系读取失败时显示服务端返回的原因并保留重试入口（刷新）；不把失败显示成空数据。迁移失败时 Flyway 中止启动，按 §5 的复原语句处理后重新发布。
- 日志、监控、告警与审计：不新增审计动作；添加与解除关系的审计沿用 `ADD_SUBORDINATE`、`REMOVE_SUBORDINATE`。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：后端（含迁移）先发，前端后发。反过来也不会出错：旧前端没有 `/agents/organization` 路由，新菜单被裁掉，只看到目录「Agent团队」下的「数字员工」；新前端在后端之前发布时菜单树里还没有目录，侧边栏与现在一致。
- 灰度或开关：没有。
- 数据备份与前后校验：迁移前把 `sys_permission` 与 `sys_role_permission` 备份到 `bak_sys_permission_<时间戳>`、`bak_sys_role_permission_<时间戳>`（做法同 REQ-7d8d38e3）。发布后核对：权限点数量等于迁移前加 2；顶层顺序 `dashboard:view`、`agent-team:view`、`intake:view`、`ops:view`、`work-item:view`、`project:view`、`system:view`；`agent-team:view` 下依次是 `agent:view`、`agent:org:view`；迁移前拥有 `agent:view` 的角色都拥有两个新编码；授权条数等于迁移前加上「拥有 `agent:view` 的角色数 × 2」。用超级管理员登录，侧边栏与 AC-01 一致。这些核对项在 H2 上用快照跑过，运行库上的核对等发布时做。
- 回滚条件、步骤与不可逆部分：回滚前后端版本即可恢复旧方案，旧代码不认识两个新节点，不受影响。需要完全复原时手工执行下面的语句（可重复执行）。上线后在权限管理页做过的调整不在复原范围内，回滚前先列出确认。没有不可逆操作；Flyway 没有 undo 脚本，复原靠手工执行。

```sql
UPDATE `sys_permission` SET `parent_code` = NULL, `sort_order` = 15 WHERE `permission_code` = 'agent:view';
DELETE FROM `sys_role_permission` WHERE `permission_code` IN ('agent-team:view', 'agent:org:view');
DELETE FROM `sys_permission` WHERE `permission_code` IN ('agent-team:view', 'agent:org:view');
```

- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：
  - 前端 `docs/frontend-architecture.md`：数字员工一节里配置页的描述去掉组织关系区块；「2026-12-18 数字员工组织关系」一节注明区块已移走；新增「2026-12-19 Agent团队菜单与组织关系独立页面」一节。
  - 工作台现状与迭代日志在文档库，本地没有缓存、本会话读不到；要补记的内容写在 Tasks §6，待入库。
  - 本需求三份规格的副本与 `docs/研发规范/SDD/归档/README.md` 的登记，在合入 `main` 时做。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：
  - 目标 1（目录与两个并列菜单）：§3 的迁移脚本；Tasks T-01。
  - 目标 2（独立页面与两种进入方式）：§2 第 2、3 点；Tasks T-02、T-03。
  - 目标 3（授权不减少、可分别授权）：§3 的授权补齐与 `agent:org:view` 独立编码；Tasks T-01。
- 明确非范围是否被保持：不新增接口、不改组织关系规则、不动协作工作台与数字员工行内操作，§2 与 §3 都没有涉及。
- 待确认问题及影响：Proposal §2.2 的 Q1、Q2、Q3。
  - Q1 选「全局关系总表」：范围、接口、工期都要改，需重新起草 Design §2、§3 和 Tasks。
  - Q2 选「仅管理员」：只改迁移里最后一条授权语句的来源条件（`agent:manage`）和对应的测试断言。
  - Q3 选「两处都保留」：配置页不改，Tasks T-03 缩为只加入口；AC-05 相应改写。
- 契约、ADR 及 Tasks 的关联链接：没有独立契约和 ADR，决定记在 Proposal §2.2 与本节。与 REQ-2f35ccc2 的关系：它定义的组织关系接口与规则不变；它的 AC-01、AC-16 写的「员工配置页区块」自本需求起改为独立页面。与 REQ-7d8d38e3 的关系：沿用它定义的目录、菜单、授权规则和迁移写法。
