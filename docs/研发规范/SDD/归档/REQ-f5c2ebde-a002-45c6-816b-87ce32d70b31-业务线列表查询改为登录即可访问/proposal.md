# Proposal：业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31）

> SDD 流程的 Proposal 模板，作为 Design 的需求边界；可与 Design、Tasks 连续起草，随完整规格在实施前统一确认。AI 不得自行填写“已批准”。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31） |
| 涉及仓库与功能域 | `workhub-server`：`workhub-controller`（`ProjectController` 的业务线列表查询）。`workhub-service`、`workhub-web` 不改代码、不发版 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 版本 | v1.1（v1.0 草案里另有「访问入口配置只返回给有业务线权限的人」，需求发起人确认不需要，已去掉） |
| 状态 | v1.1；2026-12-22 需求发起人在会话中确认实施，原话「不需要吧， 我说的是系统里的业务线下拉框里的数据。 正常从业务线菜单查询数据就好了」，范围是只去掉查询接口的方法级权限，响应内容不裁剪；已提交、合入 `main` 并推送（事实见 Tasks §7）；未部署，规格与证据未入工作台文档库 |
| 目标系统 | WorkHub 后端 |
| 原始需求来源及版本 | 2026-12-22 需求发起人在会话中提出：「好多页面的业务线下拉框查询好像都有问题， 蔡锐还有别人登录的时候都看不到，页面提示报错」；看过根因与修复方式的选项后答复「查询业务线不需要限制权限吧？」；看过改动说明后答复见「状态」一栏，v1 |
| 研发分支 | `workhub-server` 的 `fix/business-line-query-f5c2ebde`，2026-12-22 11:30 在独立工作树 `/Users/aslight/.zcode/worktrees/business-line-query-f5c2ebde/workhub-server` 里自 `main`（023fc316）创建。主检出停在 `feature/agent-generic-config-33693caf` 且有未提交的改动，本需求不在主检出上做 |
| 负责人 | ZCode（实施） |
| 评审人 | 需求发起人 |

## 1. Why：背景与问题

- 当前问题及证据（2026-12-22 11:06–11:25 核对；`workhub-server` `main`=`origin/main`=023fc316，`workhub-web` `main`=07f7d178；生产数据经 WorkHub MCP 只读查询工作台运行库 `bl000012-prod-db-10-10-116-32-3306`）：
  1. 页面上所有业务线下拉都调同一个接口 `GET /api/projects/business-lines`（前端 `src/api/project.ts:23-35` 的 `fetchProjectGroupPage`、`fetchProjectGroups`），也就是「业务线」菜单页自己用的查询。后端 `ProjectController.java:63-64` 要求 `project:business-line:view` 或 `project:business-line:manage`，这是「业务线」管理页的权限（前端路由 `/projects/business-lines` 的 `meta.permission` 就是它）。不满足时按 `RestAuthenticationHandlers.java:65-66` 返回 403「当前账号无权访问该资源」。这条校验自 f837c7b8（2026-07-07）起就有。
  2. 生产库 14 个角色里只有 SUPER_ADMIN、TEST、AI_TEST、TEST_MANAGER 四个有 `project:business-line:view`（`sys_role_permission`）。开发人员 DEV（角色 17，32 项权限）和运维查看员 OPS_VIEWER（角色 5，30 项权限）都没有任何 `project:*` 权限。
  3. 受影响账号：蔡锐（`sys_user` id 1，角色 `DEV,OPS_VIEWER`，最近登录 2026-12-22 11:00:15），以及 10 个只带 `DEV` 的启用账号（曹彬、杨刚、喻芳华、江敏、王文龙、曹峰、智云涛、薛文韬、吕刘浩、韩猛）。
  4. 为什么现在才暴露：运维查看员的 29 项权限全部创建于 2026-12-21 16:14:30–16:17:01（`sys_operation_log` 3701–3730：操作人 `s**`，`ASSIGN_PERMISSION`，目标 `SYS_ROLE` 5），18:24:36 又追加 `agent:patrol-center:view`；DEV 的 `intake:view`、`intake:board:view` 创建于 2026-12-18 21:09:49。这些角色是最近才第一次能进下面这些页面。现存记录里 `project:business-line:view` 从未授予这两个角色（已删除的授权记录库里看不到）。
  5. 页面现象与代码的对应：

     | 页面 | 进入页面的权限 | 下拉的数据来源 | DEV / 运维查看员看到的现象 |
     | --- | --- | --- | --- |
     | 服务监测 `/ops/monitors` | `ops:monitor:view` | `GET /projects/business-lines`（`OpsMonitorView.vue:126-133`） | 弹「加载业务线失败」，下拉为空；表格里按编码查名称的地方只显示编码（`OpsMonitorView.vue:109-112`） |
     | 系统预警 `/ops/system-alerts` | `ops:system-alert:view` | 同上（`SystemAlertView.vue:194-200`） | 同上 |
     | 需求清单 `/demands/list` | `intake:record:view` | 同上（`IntakeListView.vue:464-470`） | 不弹提示（只写控制台），下拉为空 |
     | 业务监测 `/ops/accounting` | `ops:accounting:view` | 监测配置里的业务线（`AccountingMonitorView.vue:114`） | 不受影响 |
     | 巡检中心、工单中心 | `agent:patrol-center:view`、`demand:ticket:view` | `GET /api/iteration-tickets/options` | 不受影响 |

     支付配置、MCP 资源、角色管理、项目与业务线管理页也调这个接口，但进入这些页面要的权限 DEV 和运维查看员都没有，走不到那一步。
  6. 与 REQ-a4dda753（业务线展示统一为名称（编码））无关：那次提交没有改 `ProjectController` 的权限（`git log -S"project:business-line:view" -- workhub-controller` 只命中 f837c7b8），前端下拉仍调同一个接口。
- 尚未核实的部分：WorkHub 自身的访问日志和应用日志读不到——`search_business_logs` 对工作台业务线的范围只有 `intf-paychannel`、`xxt-pay`、`xxt-pay-gateway` 三个支付服务，工作台也没有服务器日志目标。所以 403 是从代码与权限数据推出来的，没有从日志里看到，也没有用受影响账号在浏览器里复现。
- 受影响用户/角色：今天是没有 `project:business-line:view` 却能进服务监测、系统预警、需求清单的账号（DEV、运维查看员，共 11 个启用账号）；以后每给一个角色开这三页都会再碰到。
- 不解决的后果：每给一个角色开这三页，都得额外配「业务线」管理的查看权限，否则页面报错、下拉为空、按业务线筛不了；而配了之后该角色会多出「业务线」管理页。

## 2. What：目标与范围

### 本期目标

1. 业务线列表查询不再要求业务线管理的查看权限，登录即可访问，各页面的下拉按页面自己的权限工作。
2. 查询返回的内容与「业务线」管理页拿到的一致，不按调用人裁剪。
3. 前端不改代码。

### 本期交付范围

1. `workhub-server`：`ProjectController.listBusinessLines` 删除方法级权限注解（登录由 `SecurityConfig` 的 `anyRequest().authenticated()` 保证）；补单测。
2. Tasks 记录证据，迭代日志补记。

### 明确不做

1. 响应内容不裁剪：访问入口配置（地址、登录账号名）随业务线一起返回给所有登录用户。需求发起人确认不需要区别对待。
2. 「业务线」管理页的路由与菜单权限（`project:business-line:view`）不变；`/business-lines` 的新增、修改、删除、同步涉及系统四个写接口的权限不变。
3. `GET /api/projects`（项目列表）、`GET /api/projects/involved-systems` 的权限不变。`GET /api/projects/involved-systems/selectable` 已经包含使用它的页面权限（需求清单、支付配置都能用），不动。
4. 不新增接口、不新增权限码、不改数据库；生产库里 DEV、运维查看员的权限数据不动。
5. `workhub-service` 不改；`workhub-web` 不改代码、不发版，各页面「加载业务线失败」的提示逻辑保留。
6. 其余按页面权限返回业务线选项的接口（`/api/iteration-tickets/options`、`/api/agent/options`、`/api/ops/oncall/options` 等）不动。

### 约束与依赖

- 依赖的代码和文档：`SecurityConfig.java:61`（`anyRequest().authenticated()`，没有方法级注解的接口登录即可访问，先例是 `NotificationController`、`AuthController` 的 `/me`）；`BusinessLineResponse`。
- 业务/合规约束：业务线主数据与访问入口配置的可见范围从 4 个角色扩大到全部登录用户，都是内部员工账号，停用账号登录不了。
- 既有系统/接口/数据约束：响应结构不变，字段不增不删；`keyword`、`page`、`pageSize` 的语义不变。
- 外部依赖与前置条件：无。

## 3. Done：成功标准

| 编号 | 可观察的验收条件 | 核对方式 | 来源/确认人 |
| --- | --- | --- | --- |
| AC-01 | 已登录但没有 `project:business-line:view`、`project:business-line:manage` 的账号调用 `GET /api/projects/business-lines`，返回 200，响应与有权限的账号完全相同（含访问入口配置，支持 `keyword`、分页） | 单测（接口上不再有方法级权限；响应字段完整）与代码核对 | 需求发起人，2026-12-22 确认 v1.1 |
| AC-02 | 有上述任一权限的账号调用，响应与改动前逐字段一致 | 单测与代码核对（服务层没有改动） | 需求发起人，2026-12-22 确认 v1.1 |
| AC-03 | 未登录调用仍是 401（`SecurityConfig` 没有改动）；`/business-lines` 的新增、修改、删除、同步涉及系统四个接口的权限注解不变；「业务线」管理页的路由权限不变 | 单测与代码核对 | 需求发起人，2026-12-22 确认 v1.1 |
| AC-04 | 用只带 `DEV`（或 `DEV,OPS_VIEWER`）的账号打开服务监测、系统预警、需求清单：业务线下拉有数据，不再出现「加载业务线失败」 | 部署后页面核对（需求发起人或持有这类账号的同事） | 需求发起人，2026-12-22 确认 v1.1 |
| AC-05 | `workhub-service`、`workhub-web` 没有代码改动 | `git status` 核对 | 需求发起人，2026-12-22 确认 v1.1 |
| AC-06 | 回归：`mvn -o test` 没有失败 | 命令 | 需求发起人，2026-12-22 确认 v1.1 |

应覆盖主流程、关键边界和失败场景；涉及性能、金额、时效等指标时给出可核实口径与数值，不能写“尽量快”“基本正确”。
