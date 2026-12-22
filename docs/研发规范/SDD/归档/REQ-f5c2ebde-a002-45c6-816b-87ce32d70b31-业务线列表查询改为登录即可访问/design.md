# Design：业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31） |
| 涉及仓库与功能域 | 沿用 Proposal：`workhub-server` 的 `workhub-controller`（去掉业务线列表查询的方法级权限）；`workhub-service`、`workhub-web` 不改 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.1 |
| 状态 | v1.1；2026-12-22 需求发起人在会话中确认实施（范围见 Proposal「状态」一栏） |
| 当前事实核对环境、分支、时间 | 2026-12-22 11:06–11:30（本地时间）；`workhub-server` `main`=`origin/main`=023fc316，`workhub-web` `main`=`origin/main`=07f7d178；生产权限数据经 WorkHub MCP 只读查询工作台运行库 |

## 1. 现状与证据

- 当前流程、模块和代码位置：前端各页面的 `fetchProjectGroups()`（`workhub-web/src/api/project.ts:23-35`）→ `GET /api/projects/business-lines` → `ProjectController.listBusinessLines`（`ProjectController.java:63-70`，`@PreAuthorize("hasAuthority('project:business-line:view') or hasAuthority('project:business-line:manage')")`）→ `ProjectService.listBusinessLines(keyword)`（`ProjectService.java:79-95`）→ `page(...)` 分页（`ProjectController.java:246-255`）。
- 当前接口、数据及配置：安全配置 `SecurityConfig.java:61` 是 `anyRequest().authenticated()`，接口没有方法级注解时登录即可访问；`@EnableMethodSecurity`（`:20`）。拒绝访问时 `RestAuthenticationHandlers.java:65-66` 写 403「当前账号无权访问该资源」。同一控制器里的 `GET /involved-systems/selectable`（`ProjectController.java:97-98`）已经把使用它的页面权限放进了校验，业务线列表没有。
- 事实来源（路径、提交、环境或只读证据）：Proposal §1（生产库 `sys_role`、`sys_role_permission`、`sys_user_role`、`sys_user`、`sys_operation_log` 的查询结果与时间线）。
- 目标系统当前实现证据及本次重新核对结果：`git log -S"project:business-line:view" -- workhub-controller` 只命中 f837c7b8（2026-07-07）；`PageResponse` 只有 `total`、`items` 两个字段（`PageResponse.java:9`）。
- 尚未核实的假设：WorkHub 自身日志读不到，403 没有从日志或浏览器复现里看到（见 Proposal §1）；部署后用受影响账号核对（AC-04）。

## 2. 系统架构

- 总体方案和设计目标：业务线列表查询改为登录即可访问，返回内容不变。前端各页面不用改，也不再需要为了下拉去配业务线管理的权限。
- 主要流程、数据流和状态流：登录用户调用 `GET /api/projects/business-lines` → `SecurityConfig` 放行已登录请求 → 控制器把 `keyword` 交给 `ProjectService.listBusinessLines` → `page(...)` 分页后返回。与改动前相比只少了方法级权限这一步。
- 没有采用的方案：
  1. 照 `GET /involved-systems/selectable` 的做法，把服务监测、系统预警、需求清单等页面的权限逐个加进 `@PreAuthorize`。每新增一个用到下拉的页面都要再改一次接口权限；需求发起人已确定查询不限制权限。
  2. v1.0 草案里「按调用人权限决定是否带访问入口配置」。需求发起人确认不需要区别对待，去掉。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `ProjectController.listBusinessLines` | 登录即可调用；透传 `keyword`；分页 | 查库；权限数据本身的维护 | 入：`keyword`、`page`、`pageSize`；出：`PageResponse<BusinessLineResponse>` | `SecurityConfig` 的登录校验；`ProjectService`（不改） |
| `workhub-web` 各页面 | 无改动 | — | 调用同一个接口 | — |

## 3. 契约与数据模型

- API/事件提供方与消费者：提供方 `workhub-server`；消费者是前端所有调 `fetchProjectGroups()` 的页面（需求清单、服务监测、系统预警，以及支付配置、MCP 资源、角色管理、项目与业务线管理页）。没有 MCP 或其他服务消费这个接口。
- 新增、修改或废弃的契约及权威文件路径：修改 `GET /api/projects/business-lines` 的调用门槛，路径、参数、响应结构都不变。权威文件：`workhub-controller/src/main/java/cn/aslight/workhub/controller/project/ProjectController.java`、`workhub-model/src/main/java/cn/aslight/workhub/model/project/BusinessLineResponse.java`。
- 请求、响应、字段语义、默认值/空值、错误码和状态：

  | 调用人 | 改动前 | 改动后 |
  | --- | --- | --- |
  | 未登录 | 401 | 401（不变，`SecurityConfig` 没有改动） |
  | 已登录，没有 `project:business-line:view`、`project:business-line:manage` | 403 | 200，响应与有权限的账号相同 |
  | 已登录，有上述任一权限 | 200 | 不变 |

  `keyword`、`page`、`pageSize` 的语义不变（`keyword` 为空时返回全部业务线，含停用的）。服务端出错时仍是原有的兜底 500。
- 幂等、并发、重试和重复执行行为：只读查询，幂等；没有新增并发或重试行为。
- 数据归属、关键约束、迁移及历史兼容：不改表、不迁移；响应结构不变，旧前端无需配合。
- 关键业务数据的来源、口径与质量边界：不适用（没有新的业务数据）。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：没有数据库变更。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：业务线主数据与访问入口配置（各环境地址、登录账号名）的可见范围从 4 个角色扩大到全部登录用户，都是内部员工账号，停用账号登录不了（需求发起人确认）。登录校验沿用 `SecurityConfig`，没有改动。测试用模拟的 `ProjectService`，不碰真实账号。
- 性能、容量和时效：查询次数与改动前相同，业务线只有十几条。
- 失败处理、降级与补偿：无外部依赖。
- 日志、监控、告警与审计：只读接口，改动前后都不写审计，不新增日志。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只发 `workhub-server`；`workhub-web`、数据库都不动，没有发布顺序要求。
- 灰度或开关：没有开关。改动只影响一个只读接口的调用门槛，回滚就是回退版本。
- 数据备份与前后校验：无数据变更。部署后用只带 `DEV`（或 `DEV,OPS_VIEWER`）的账号打开服务监测、系统预警、需求清单核对（AC-04）。
- 回滚条件、步骤与不可逆部分：出现与该接口相关的异常时回退 `workhub-server` 版本即可，没有不可逆部分。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：迭代日志补记（Tasks §6）；工作台现状文档里如果有接口权限的描述，入库时顺带核对（本会话没有读取现状文档的入口）。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1、2 由 §2「只少了方法级权限这一步」承接（AC-01、AC-02、AC-03）；目标 3 由 §3「响应结构不变」承接（AC-05）。
- 明确非范围是否被保持：写接口、其他查询接口、服务层、权限码、角色数据、前端都没有改动项（Tasks T-01 的「明确不修改范围」）。
- 待确认问题及影响：无。v1.0 草案的待确认问题（访问入口配置要不要按调用人裁剪）已由需求发起人答复「不需要」。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v1.1](proposal.md)、[Tasks v1.1](tasks.md)；没有接口新增，不另写契约文件和 ADR。
