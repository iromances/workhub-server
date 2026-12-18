# Design：账号管理优化（REQ-f2d8aa4f-703d-4775-b295-75de6b6ca1ff）

> 归档副本：2026-12-18 随代码合入 `main`。对应 [Proposal v1.0](proposal.md)。正式规格以工作台文档库（数据库）为准。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 账号管理优化（REQ-f2d8aa4f-703d-4775-b295-75de6b6ca1ff） |
| 涉及仓库与功能域 | `workhub-server`：账号管理后端与企微通讯录客户端；`workhub-web`：账号管理页、API 与类型。跨仓库共用本需求目录，前后端契约见 §3 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已于 2026-12-18 确认实施（确认记录见 Tasks §4） |
| 当前事实核对环境、分支、时间 | 本地工作区，`main`（后端 1722f9d1、前端 94d21dd，均无未提交改动），2026-12-18；运行库只读查询：`bl000012-prod-db-10-10-116-32-3306`（schema `workhub`）；企微官方文档在开发者中心页面核对 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 页面：`workhub-web/src/views/system/UserManagementView.vue`（列表、账号弹窗、角色弹窗、一次性密码弹窗），API 在 `src/api/system.ts`，类型在 `src/types/system.ts`。
  - 后端：`UserManagementController`（`/api/system/users`）、`UserManagementService`、`SysUserMapper`、`SysAuditMapper`、`SystemAuditService`；本人改密/昵称在 `AuthService`（`POST /api/auth/change-password`、`PUT /api/auth/me`）。
  - 企微：`service/intake/WecomApprovalClient`（审批接口客户端，令牌按凭据缓存、限流与令牌过期处理），凭据在系统配置 `wecom.approval` 分组。
- 当前接口、数据及配置：
  - `GET /api/system/users` 返回全部账号（`PageResponse` 的 `total` 即条数）；`toResponse` 每个账号单独查一次角色。
  - `sys_login_log(user_name, login_result, fail_reason, ip, user_agent, occurred_at)` 记录每次登录；`sys_operation_log` 的账号操作 `target_type='SYS_USER'`、`target_id=账号 id`，`after_snapshot` 是一句描述，`before_snapshot` 为空。两表都有命中本次查询的索引（`idx_sys_login_log_user_time`、`idx_sys_operation_log_target`）。
  - `sys_user.wecom_userid` 有唯一键 `uk_sys_user_wecom_userid`；创建、编辑时没有占用预检，重复时落入全局兜底 500。
  - 系统配置现有 `wecom.approval.{enabled,allowedUsers,corpId,developmentTemplateId,operationsTemplateId,secret}`，没有通讯录相关配置。
- 事实来源：上述源码；企微文档「手机号获取 userid」（`POST /cgi-bin/user/getuserid`，`{"mobile"}`，手机号 5~32 字节）与「邮箱获取userid」（`POST /cgi-bin/user/get_userid_by_email`，`{"email","email_type"}`，1 企业邮箱/默认、2 个人邮箱），权限均为「应用须拥有指定成员的查看权限」，且「出错的次数超出企业人数上限的 20%，会导致 1 天不可调用」。
- 目标系统当前实现证据及本次重新核对结果：运行库 19 个账号、14 个已关联企微 userid；账号操作日志 34 条、登录日志 184 条（数量小，分页主要为交互一致性和后续增长）。
- 尚未核实的假设：企微在「手机号/邮箱不存在」时的返回形态（文档只给了成功示例）。实现按两种形态兼容：`errcode=0` 且 `userid` 为空、或已知「成员不存在」错误码，均按未匹配处理，不算硬错误。

## 2. 系统架构

- 总体方案和设计目标：不新增表。账号历史复用两张审计表并补齐字段级前后值；企微匹配新增一个只读客户端和一个解析服务，凭据独立配置；列表分页沿用现有 `page/pageSize + LIMIT/OFFSET` 做法。
- 主要流程、数据流和状态流：
  1. 账号变更（创建、编辑、启停、改角色、管理员改密、本人改昵称）→ 业务写入 → 同事务内写 `sys_operation_log`，`before_snapshot`/`after_snapshot` 存字段级前后值 → 「账号历史」按账号聚合两张审计表分页展示。
  2. 企微关联：前端触发（编辑弹窗「同步」或新建保存前）→ `POST /api/system/users/wecom-link/resolve` → 校验入参 → 读取 `wecom.contact` 凭据 → 企微接口按「手机号 → 企业邮箱 → 个人邮箱」顺序匹配 → 占用校验 → 返回 userid → 前端回填表单，随「保存」写入账号。
- 前端页面、交互与后端规则边界：前端负责分页交互、弹窗、格式化、复制降级，以及「新建保存前先解析」的操作编排；字段级前后值、历史分类与标题、匹配顺序、占用校验、错误文案全部由后端产生。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `UserManagementService` | 分页列表、创建/编辑/启停/角色的占用校验与审计快照、管理员改密 | 企微调用 | 请求 → `SysUserResponse` 等 | `SysUserMapper`、`SysRoleMapper`、`SysUserRoleMapper`、`SystemAuditService` |
| `UserHistoryService`（新增） | 账号历史的分类、分页、标题与前后值配对 | 写审计 | 账号 id、分类、分页 → 历史页 | `SysAuditMapper`、`SysUserMapper` |
| `WecomContactClient`（新增，`integration/wecom`） | 取令牌、调企微两个接口、错误码转文案 | 业务校验、占用校验 | 凭据 + 手机号/邮箱 → userid 或未匹配 | `HttpClient`、`ObjectMapper` |
| `WecomUserLinkService`（新增） | 入参格式校验、读取凭据、匹配顺序、占用校验 | 写库 | `userId/mobile/email` → 关联结果 | `WecomContactClient`、`SysConfigService`、`SysUserMapper` |
| `AuthService.updateProfile` | 本人改昵称写前后值 | — | — | `SystemAuditService` |
| `UserManagementView.vue` + `userManagement.ts` | 分页、修改密码、历史、企微同步与新建自动关联、复制降级、时间格式化 | 业务规则 | — | `api/system.ts` |

## 3. 契约与数据模型

- API 提供方与消费者：均由后端提供给账号管理页；无其他调用方（`fetchSystemUsers` 只在本页使用，已检索确认）。

### 3.1 列表分页（变更）

`GET /api/system/users?keyword&status&page&pageSize`，权限不变。

- `page` 默认 1 且不小于 1；`pageSize` 默认 20，范围 1~100，越界按边界处理。
- 响应 `PageResponse<SysUserResponse>`：`total` 为满足筛选条件的总数，`items` 为当前页；`page` 超出末页时 `items` 为空、`total` 不变。排序保持 `id ASC`。
- 角色编码按页一次批量查询（`sys_user_role JOIN sys_role ... WHERE user_id IN (...)`），不再逐行查询。
- 兼容性：此前不传参返回全部，本次起默认返回第 1 页 20 条，前后端须同批发布。

### 3.2 管理员修改密码（新增）

`POST /api/system/users/{id}/password`，权限 `system:user:reset-password` 或 `system:user:manage`。

- 请求：`{ "newPassword": "必填", "mustChangePassword": true }`；`mustChangePassword` 缺省为 `true`。
- 规则：新密码至少 8 位（与本人改密一致）；写入新密码哈希，登录失败次数清零并解锁；`mustChangePassword=true` 时下次登录后强制改密。响应体为空，不回显密码。
- 审计：`action_type=UPDATE_PASSWORD`，`after_snapshot` 为「管理员修改账号密码」，不含密码。
- 错误：账号不存在 400「账号不存在」；长度不足 400「新密码至少 8 位」；请求体缺字段 400。

### 3.3 账号历史（新增）

`GET /api/system/users/{id}/history?category&page&pageSize`，权限 `system:user:view` 或 `system:user:manage`。

- `category`：`ALL`（默认）、`LOGIN`、`PROFILE`、`STATUS`、`ROLE`、`PASSWORD`、`OTHER`，其他值 400。`page` 默认 1，`pageSize` 默认 20、范围 1~100。
- 数据来源：`sys_login_log` 按 `user_name`（账号名创建后不可改）；`sys_operation_log` 按 `target_type='SYS_USER' AND target_id=账号 id`。单条 SQL（`UNION ALL` 派生表）分页，另有一条同条件的 `COUNT`。
- 分类与标题（后端判定）：

  | 分类 | 来源与条件 | 标题 |
  | --- | --- | --- |
  | LOGIN | 登录日志 `SUCCESS` / `FAILED` | 登录成功 / 登录失败 |
  | PROFILE | 操作 `CREATE`、`UPDATE`、`UPDATE_PROFILE`、`UPLOAD_AVATAR` | 创建账号 / 修改账号信息 / 修改昵称（本人）/ 上传头像（本人） |
  | STATUS | 操作 `STATUS` | 账号启停 |
  | ROLE | 操作 `ASSIGN_ROLE` | 角色变更 |
  | PASSWORD | 操作 `RESET_PASSWORD`、`UPDATE_PASSWORD`、`CHANGE_PASSWORD` | 重置密码 / 管理员修改密码 / 修改密码（本人） |
  | OTHER | 该账号其余操作 | 动作编码原样 |

  通过编辑弹窗保存的状态变化记在「账号信息」下（与同次保存的其他字段一起展示）；列表上的「启用/停用」记在「状态」下。
- 排序：`occurred_at DESC, kind ASC, log_id DESC`（同一秒内保持稳定）。
- 响应项 `SysUserHistoryResponse`：`category`、`action`、`title`、`changes[{label, before, after}]`、`description`、`operatorUserName`、`ip`、`userAgent`、`occurredAt`。`changes` 由前后快照按字段名配对得到；无法配对（存量描述、密码类记录）时为空数组，文字放 `description`（登录失败为失败原因）。登录记录的 `operatorUserName` 为账号自身。

### 3.4 审计快照格式（写入约定）

`before_snapshot` 与 `after_snapshot` 每行一条 `字段名=值`，只写发生变化的字段，两侧行序一致；空值写「空」，状态写「启用/停用」，角色写角色编码并用「, 」分隔。采用行文本而非 JSON 的原因：审计写入会对快照做敏感词遮盖，昵称等自由文本里出现 `key`、`password` 等词时 JSON 会被破坏成不可解析，行文本最多只影响该字段的值。

| 动作 | `action_type` | `before_snapshot` | `after_snapshot` |
| --- | --- | --- | --- |
| 创建账号 | `CREATE` | 空 | 昵称、邮箱、手机号、企业微信用户 ID、状态的初始值 |
| 修改账号信息（有变化） | `UPDATE` | 变化字段的旧值 | 变化字段的新值 |
| 修改账号信息（无变化） | 不写审计、不执行 UPDATE | — | — |
| 账号启停 | `STATUS` | `状态=旧` | `状态=新`（状态未变则不写） |
| 角色变更 | `ASSIGN_ROLE` | `角色=旧` | `角色=新`（集合未变则不写） |
| 管理员修改密码 | `UPDATE_PASSWORD` | 空 | 管理员修改账号密码 |
| 本人修改昵称 | `UPDATE_PROFILE` | `昵称=旧` | `昵称=新` |

追踪字段：昵称、邮箱、手机号、企业微信用户 ID、状态（账号弹窗可编辑的全部业务字段）；头像地址不在弹窗内编辑，不追踪。存量记录不改写，历史里按原描述展示。

### 3.5 企微 userid 解析（新增）

`POST /api/system/users/wecom-link/resolve`，权限 `system:user:create`、`system:user:update` 或 `system:user:manage`。只读：不写库、不写审计。

- 请求：`{ "userId": 编辑中账号的 id（可省）, "mobile": 可省, "email": 可省 }`。
- 响应：`{ "status": "LINKED" | "NOT_FOUND" | "SKIPPED", "userid": "仅 LINKED 返回", "message": "说明" }`。`SKIPPED` 仅用于手机号和邮箱都为空。
- 匹配顺序：手机号命中即返回；否则邮箱先按企业邮箱（`email_type=1`）再按个人邮箱（`email_type=2`）。每次解析最多调用企微 2 次。
- 入参校验（不调企微）：手机号须为可选 `+` 前缀加 5~32 位数字；邮箱须含 `@`、域名含 `.`、无空白。不合规返回 400 并指明字段。
- 占用校验：解析到的 userid（查询不排除已删除账号，与唯一键一致）已属于另一个账号时返回 400「企业微信用户 {userid} 已关联账号 {用户名}」。创建、编辑时对手工填写的 userid 做同样校验，替代原先的唯一键 500。
- 硬错误（400，文案可直接展示）：未配置 `wecom.contact.corpId` / `wecom.contact.secret`；企微凭据无效；应用缺少通讯录查看权限；服务器 IP 不在可信 IP；调用频繁；网络或超时；其他企微错误码（文案带 `errcode`）。未匹配不是错误。
- 凭据：新增系统配置分组 `wecom.contact`，`corpId`（TEXT，企业微信企业ID）、`secret`（SECRET，具有通讯录查看权限的应用密钥），由管理员在系统配置页维护。不复用 `wecom.approval`：审批应用密钥的权限范围是审批接口，且该分组带审批导入开关，账号关联不应受其影响；若审批应用本身具备通讯录查看权限，填同一个密钥即可。
- 客户端行为：令牌按凭据缓存、凭据变化即失效，令牌过期（40014/42001）刷新后重试一次；连接 5 秒、单次请求 10 秒、响应上限 64KB；不跟随重定向；日志不输出密钥、令牌和请求地址。

### 3.6 幂等、并发、重试和重复执行行为

- 列表、历史为只读查询，可重复执行。
- 修改密码、启停、改角色可重复执行，每次都写一条审计（状态、角色未变化时除外）。
- 解析接口可重复调用；连续点击「同步」时前端按钮进入加载态，不并发请求。
- 占用校验与写入之间存在并发窗口，极端情况下由唯一键兜底，返回 400「企业微信用户已被其他账号关联」。

### 3.7 数据库变更

无表结构变更，不新增迁移脚本；新增的两条系统配置由管理员在页面创建。回滚不需要处理数据。

## 4. 非功能约束

- 安全与权限：密码不出现在响应、审计、日志；企微密钥仅在服务端解密使用，接口不回显；解析接口限定账号管理权限，且先做格式校验，避免无效查询触发企微的封禁规则；历史与列表使用现有权限点。
- 性能与容量：列表每页 2 次查询（`COUNT` + 分页）加 1 次角色批量查询；历史每页 2 次查询；单账号日志量为几十到几百行，派生表排序开销可忽略。
- 失败处理：企微解析失败不阻断账号保存——新建时前端先解析，失败则不带 userid 保存并提示原因；编辑时由管理员决定是否保存。
- 日志、监控、审计：企微调用异常记 WARN（不含凭据）；账号变更全部进 `sys_operation_log`，在「权限审计」和「账号历史」均可见。

## 5. 交付与回滚

- 发布顺序：前后端同批发布，后端先于前端；两者之间的间隔内，旧页面只能看到前 20 个账号且没有分页控件。
- 灰度或开关：无。企微关联在未配置 `wecom.contact` 时返回明确的「未配置」提示，其余功能不依赖该配置。
- 数据备份与前后校验：无数据迁移。发布后按 AC-01~AC-06 在页面核对。
- 回滚：回滚前后端即可。新格式的审计快照对旧版本只读不解析，无需处理；`wecom.contact` 配置项可保留。
- 生效并核实后更新：工作台现状的「账号管理」与「系统集成配置」说明、迭代日志补记（待入库，Tasks 记录）。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 → §3.2；目标 2 → 前端复制降级（Tasks T-01）；目标 3 → 前端格式化（T-01）；目标 4 → §3.3、§3.4（T-04、T-05）；目标 5 → §3.5（T-06、T-07）；目标 6 → §3.1（T-02）。
- 明确非范围是否被保持：保持。不新增表、权限点和迁移。
- 待确认问题及影响：
  1. 「修改密码」理解为管理员为指定账号设置密码，弹窗默认勾选「首次登录须修改密码」。若希望永不强制改密，去掉勾选项即可，接口不变。
  2. 编辑时点「同步」只回填表单，点「保存」后才生效；不点同步直接保存则不改关联。
  3. 新建自动关联由前端在保存前调用解析接口完成，创建接口保持纯写库、事务内不调企微。
  4. 企微通讯录凭据用独立配置 `wecom.contact`，不复用审批密钥。发布前需管理员在系统配置页添加，并在企微后台确认该应用有成员查看权限和可信 IP。
  5. 既有问题：编辑弹窗的状态下拉可绕过 `updateStatus` 的保护与权限（`UserManagementService.update` 直接写入状态）。默认不在本次处理；如需一并修复，可在 `update` 中复用同一校验并在弹窗中按权限显示状态下拉，需重新确认范围。
- 关联：[Proposal v1.0](proposal.md)、[Tasks v1.0](tasks.md)。无独立契约文件和 ADR。
