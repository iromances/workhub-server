# Design：企微通讯录同步与扫码登录（REQ-1c3cc2f0-3dca-40b7-8c1a-bcea8b1d4bc7）

> 归档副本：2026-12-18 随代码合入 `main`，以 Proposal v1.0 和已核实的环境事实为输入。正式规格以工作台文档库（数据库）为准。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 企微通讯录同步与扫码登录（REQ-1c3cc2f0-3dca-40b7-8c1a-bcea8b1d4bc7） |
| 涉及仓库与功能域 | `workhub-server`：认证、账号管理、企微客户端、定时任务、迁移。`workhub-web`：登录页、账号管理页 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已于 2026-12-18 确认实施（确认记录见 Tasks §4）；§2、§3、§6 含实施中并入的两处收紧 |
| 当前事实核对环境、分支、时间 | 2026-12-18；工作树 `~/.zcode/worktrees/account-f2d8aa4f/{workhub-server,workhub-web}`，分支 `feature/wecom-contact-login-1c3cc2f0`（后端基线 1722f9d1、前端 94d21dd）；运行库只读查询与企微接口只读探测 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 登录：`AuthController.login` → `AuthService.login`（用户名密码、停用与锁定校验、`markLoginSuccess`、登录日志、JWT）。`LoginResponse(token, userName, displayName, avatarUrl, mustChangePassword, roles, permissions)`。
  - 登录态：JWT（`sub=用户名`，默认 720 分钟），没有服务端会话；`JwtAuthenticationFilter` 每次请求调用 `PermissionContextService.requireActiveUser`，停用和锁定即时生效。
  - 账号：`UserManagementService`、`WecomUserLinkService`（userid 占用校验、手机号/邮箱反查）、`UserHistoryService`（账号历史）。`UserHistoryService` 把 `CREATE` 归入账号信息、`STATUS` 归入状态。
  - 企微客户端：`WecomContactClient`，按凭据缓存令牌，40014/42001 刷新后重试一次，46004 按未匹配处理。
  - 定时任务：`workhub-job` 模块的 `WorkhubJob` 实现由 `DynamicJobScheduler` 自动登记到 `sys_job_config`，执行记录写 `sys_job_execution_log`；FIXED_DELAY 取值范围 1 秒到 1 小时；同一任务在跑时，定时触发跳过、手动触发报错。
  - 前端：`LoginView.vue`、`stores/auth.ts`（`signIn` 写 localStorage）、`router/index.ts`（`/login` 是唯一的公开路由）。
- 当前接口、数据及配置：
  - `sys_user.wecom_userid` 已有唯一键 `uk_sys_user_wecom_userid`；`password_hash` 非空。
  - 角色 `NORMAL_USER`（普通用户）是内置角色，种子数据没有授任何权限；系统没有“默认角色”概念。
  - 企微配置：`wecom.contact`（corpId、secret）优先，其次 `wecom.approval`。`wecom.approval` 在运行库已启用，含 corpId 与 secret。
- 事实来源：
  - 代码：上述工作树（只读探查，带行号的结论已核对）。
  - 企微接口（2026-12-18 用 `wecom.approval` 凭据只读探测，输出只有错误码和数量）：
    - `gettoken` 成功。
    - `department/simplelist?id=1`：errcode 0，72 个部门。
    - `user/list?department_id=1&fetch_child=1`：errcode 0，84 名成员，字段含 userid、name、department、position、status；mobile、email、biz_mail、avatar 不返回。
    - `user/get`：errcode 0，字段同上，另有 main_department、alias、direct_leader 等。
    - `user/list_id`：errcode 48002（api forbidden）。
    - `agent/list`：errcode 0，结果为空，取不到 AgentId。
  - 运行库：22 个账号，14 个已填企微 userid。
- 尚未核实的假设：
  - 企微 Web 登录链接参数与 `auth/getuserinfo` 的返回形态依据官方文档（98174、91023），未实测；实测只能在配置了可信域名的部署环境做。
  - `user/list` 单次返回的人数上限未核实，当前 84 人远低于常见上限；人数增长后需要复核。
  - 应用的 AgentId 和 WorkHub 的访问域名未知，需要管理员提供。

## 2. 系统架构

- 总体方案和设计目标：
  - 通讯录以企微为事实来源，WorkHub 只读同步到本地表；账号通过 `wecom_userid` 关联到成员行，部门、职位从成员表联查，不复制到 `sys_user`。
  - 同步分三步：拉取 → 计算变更计划 → 落库。计划可以先预览（不写库），再执行，便于首次上线前核对。
  - 扫码登录复用现有登录成功的收尾逻辑（登录日志、JWT、角色与权限），只增加“企微 code 换 userid”这一步。
- 主要流程、数据流和状态流：

  同步：

  1. 取凭据（`wecom.contact` → `wecom.approval`）。
  2. 调企微两次：`GET department/simplelist?id=1`、`GET user/list?department_id=1&fetch_child=1`。企微 status 为 1（已激活）或 4（未激活）的成员视为在职，其余（2 禁用、5 退出企业）视为离开。
  3. 计算计划：
     - 部门、成员及其部门关系：新增或更新有变化的行，刷新 `last_seen_at`；本轮不在返回里的成员置为离开。
     - 对每个在职成员：
       - 已有账号的 `wecom_userid` 等于该 userid：已关联，不动账号。
       - 否则找候选账号：`wecom_userid` 为空、用户名不是 `admin`、未删除，且（昵称等于成员姓名，或用户名等于成员 userid）。候选恰有 1 个，并且（账号名等于成员 userid，或该成员姓名在职成员中唯一）：记为“建议关联”，不建号。
       - 有候选但对应关系不唯一（同名成员不止一个，或同名的未关联账号不止一个，又没有按账号名等于 userid 命中）：不建号，结果里列为「需手工关联」并给出警示。系统没有删除账号的接口，建错了很难撤销。
       - 没有候选的在职成员：新建账号。
     - 离开的成员如果已关联到启用中的账号：停用。本轮离开人数不小于 max(5, 上次在职人数 × 30%) 时，本轮全部不停用，结果带警示。
  4. `dryRun=false` 时在单个事务里落库并写审计；返回结果摘要。
  5. 定时任务在通讯录从没同步过时不执行，只报出提示：首次同步会成批建号，必须由管理员在页面预览后确认；确认过一次之后才由定时任务接管。

  扫码登录：

  1. 登录页调 `GET /api/auth/wecom/status`，启用时显示入口。
  2. 点入口：前端把登录前的目标路径存入 sessionStorage，调 `GET /api/auth/wecom/authorize`；服务端生成 state 存入内存（10 分钟、一次性），返回登录链接；前端整页跳转。
  3. 企微扫码确认后跳回配置的 `redirectUrl`（前端回调页 `/login/wecom`），带上 `code` 和 `state`。
  4. 回调页调 `POST /api/auth/wecom/login`：校验 state → `GET auth/getuserinfo` → 得到 userid → 账号存在、启用、未锁定 → `markLoginSuccess`、登录日志、JWT → 返回与密码登录相同的 `LoginResponse`，其中 `mustChangePassword` 固定为 false。
  5. 失败文案：
     - state 不存在、已用过或过期：「登录状态已失效，请重新发起企业微信登录」。
     - 企微只返回 openid（不在应用可见范围）：「当前企业微信账号不在应用范围，尚未开通 WorkHub，请联系运维」。
     - 没有对应账号：「企业微信账号尚未开通 WorkHub，请联系运维」。
     - 账号未启用：「账号已停用，请联系运维」。账号锁定：「账号已锁定，请稍后再试」。
     - 企微接口失败：沿用客户端的管理员向文案。

- 前端页面、交互与后端规则边界：

  | 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
  | --- | --- | --- | --- | --- |
  | `WecomContactClient`（扩展） | 拉部门、拉成员、code 换 userid、令牌缓存、错误码转文案 | 落库、账号规则 | 凭据 → 企微数据 | 系统配置 |
  | `WecomContactSyncService` | 拉取、计划、预览、落库、审计、防重入 | 定时调度 | 企微数据 → 本地表、账号、审计 | 客户端、Mapper |
  | `WecomContactSyncJob` | 定时触发同步 | 同步逻辑 | — | `WorkhubJob` 框架 |
  | `WecomLoginService` | state 管理、换 userid、账号校验、发令牌 | 建号、绑定 | code、state → `LoginResponse` | 客户端、`AuthService`、`JwtTokenService` |
  | `UserManagementController/Service` | 列表新字段与筛选、候选成员、手动同步入口 | 同步逻辑 | — | 同步服务、Mapper |
  | 登录页、回调页 | 入口显示、跳转、回调后登录 | 账号规则 | — | `stores/auth.ts` |
  | 账号管理页 | 部门职位列、未关联筛选、同步预览、候选关联 | — | — | API 模块 |

## 3. 契约与数据模型

- API/事件提供方与消费者：后端提供，前端消费；企微提供通讯录与登录身份。
- 新增契约：
  - `GET /api/auth/wecom/status`（公开）→ `{enabled}`。`wecom.login.agentId`、`wecom.login.redirectUrl` 和凭据都齐全时为 true。
  - `GET /api/auth/wecom/authorize`（公开）→ `{url}`。未启用时 400「未配置企业微信登录」。
  - `POST /api/auth/wecom/login`（公开），请求 `{code, state}` → `LoginResponse`。
  - `POST /api/system/users/wecom-sync?dryRun=true|false`（权限 `system:user:manage`）→ `WecomSyncResponse{dryRun, departmentCount, memberCount, created, disabled, suggestedLinks, warnings[], preview[]}`。`preview` 最多 50 条，每条 `{userid, name, action}`，action 取 `CREATE`、`DISABLE`、`SUGGEST_LINK`、`MANUAL`（需手工关联）、`WOULD_DISABLE`（触发保护线，本轮没有停用）。`dryRun=true` 不写库、不写审计。同步进行中返回 400「企微通讯录同步进行中，请稍后再试」。
  - `GET /api/system/users`：响应项新增 `position`、`departmentNames[]`、`wecomActive`（`ACTIVE` 在职、`LEFT` 离职、`NONE` 未同步到）；新增查询参数 `wecomUnlinked=true`，只返回未关联且非 admin 的账号。
  - `GET /api/system/users/{id}/wecom-candidates`（权限 `system:user:update` 或 `manage`）→ `[{userid, name, position, departmentNames[]}]`。账号已关联时返回空数组。
  - 候选关联沿用 `PUT /api/system/users/{id}`：把 userid 回填到表单后保存，走既有的占用校验与 `UPDATE` 审计。
- 修改或废弃的契约：`GET /api/system/users` 只增字段，不改既有字段。
- 幂等、并发、重复执行：
  - 同步服务内用一把 `AtomicBoolean` 防重入，定时触发和手动触发共用。
  - 企微调用在事务外；落库在单个事务内，任一步失败整体回滚，不会出现半同步状态。
  - 没有变化的行不写库；重复执行结果不变。
- 数据归属、关键约束、迁移及历史兼容：
  - 数据归 WorkHub，来源是企微应用可见范围内的通讯录。可见范围外的人不同步，也登录不了。
  - 存量账号不受影响：没有 `wecom_userid` 的账号（除候选规则外）不动。

  数据库变更（迁移 `V<yyyyMMdd>_<HHmmss>__wecom_contact_sync.sql`，三张新表，不改 `sys_user`）：

  ```sql
  CREATE TABLE sys_wecom_department (
    id            BIGINT       NOT NULL PRIMARY KEY COMMENT '企微部门ID',
    name          VARCHAR(128) NOT NULL,
    parent_id     BIGINT       NULL,
    sort_order    INT          NOT NULL DEFAULT 0,
    last_seen_at  DATETIME     NOT NULL
  );
  CREATE TABLE sys_wecom_member (
    wecom_userid       VARCHAR(128) NOT NULL PRIMARY KEY,
    name               VARCHAR(128) NOT NULL,
    position           VARCHAR(128) NULL,
    wecom_status       INT          NULL,
    main_department_id BIGINT       NULL,
    active             TINYINT(1)   NOT NULL DEFAULT 1,
    first_seen_at      DATETIME     NOT NULL,
    last_seen_at       DATETIME     NOT NULL
  );
  CREATE TABLE sys_wecom_member_department (
    wecom_userid  VARCHAR(128) NOT NULL,
    department_id BIGINT       NOT NULL,
    PRIMARY KEY (wecom_userid, department_id)
  );
  ```

  - 执行方式：Flyway，`out-of-order` 已开启；只有 DDL，可重复执行由 Flyway 版本保证。
  - 回滚：删三张表即可，数据可以从企微重新同步。已自动建的账号和已停用的账号不随回滚恢复，属于不可逆部分。

- 自动建号规则：
  - `user_name` 取企微 userid；不符合 `^[A-Za-z][A-Za-z0-9._-]*$`（如纯数字）或已被占用时，用 `w` 加清洗后的 userid，再冲突追加 `-2`、`-3`。
  - `display_name` 取企微姓名；`status` 为 `ACTIVE`；角色 `NORMAL_USER`（找不到启用的该角色时不授角色，并在结果里加警示）。
  - `password_hash` 存一个随机串的哈希，密码登录必然失败；`must_change_password` 为 0。
- 审计：操作人 `wecom-sync`，权限码 `system:user:manage`。建号写 `CREATE`，after 快照含「来源=企业微信通讯录同步」及昵称、企业微信用户 ID、状态；停用写 `STATUS`（状态启用→停用）。两者自动进入账号历史的「账号信息」和「状态」分类。
- 配置：
  - `wecom.login` 分组：`agentId`（文本，必填）、`redirectUrl`（文本，必填，形如 `https://<WorkHub 域名>/login/wecom`）、`corpId` 与 `secret`（可选，缺省沿用通讯录凭据；登录用的应用与通讯录不是同一个应用时才需要填）。
  - 定时任务的间隔在 Job 管理里调整，默认 600000 毫秒。

## 4. 非功能约束

- 安全与权限：
  - state 为 32 字节随机数的 base64url，内存缓存，有效期 10 分钟，校验后立即删除；缓存上限 1000 条，超出时先清过期项。
  - `redirectUrl` 只取配置，不接受请求参数；登录链接里的参数逐个 URL 编码。
  - 密钥、令牌、带令牌的请求地址不进入异常文案和日志（沿用客户端现有做法）。
  - 扫码登录不绕过停用和锁定校验；不自动建号、不自动绑定；admin 没有企微身份，扫码登录命中不了。
  - 同步只会停用账号，从不启用；手动同步和候选查询分别需要 `manage`、`update` 权限。
  - 验证时不使用真实员工个人数据做断言，单测全部用打桩数据。
- 性能、容量和时效：每次同步 2 次企微调用；84 名成员、72 个部门的量级落库在 1 秒内；默认每 10 分钟同步一次，新人最迟 10 分钟后可登录，也可以由管理员手动同步。
- 失败处理、降级与补偿：
  - 企微调用失败或返回异常：本轮失败，不改库；手动同步返回错误文案，定时任务记为失败，等下一轮。
  - 凭据缺失：定时任务记为跳过；手动同步 400 并提示配置位置。
  - 离开比例异常：跳过停用并在结果里警示，下一轮照常判断；再次出现时账号保持原状态，不会自动恢复。
  - 登录侧企微失败：返回管理员向文案，用户可改用密码登录。
- 日志、监控、告警与审计：同步结果摘要进入 `sys_job_execution_log`，Job 管理可查；登录成功和失败都写 `sys_login_log`，没有账号时用企微 userid 作为用户名记失败；建号、停用进入账号历史。

## 5. 交付与回滚

- 影响系统和发布顺序：先发后端（含迁移），再发前端；之后由管理员配置 `wecom.login` 的 AgentId 和回调地址，并在企微后台配置可信域名。
- 灰度或开关：登录入口随配置自动出现和隐藏；定时任务可在 Job 管理停用；同步在配置齐全前不会自动运行。
- 数据备份与前后校验：迁移只新增表，不涉及存量数据；首次同步前用 `dryRun=true` 预览，核对将建号、将停用、建议关联的数量后再执行。
- 回滚条件、步骤与不可逆部分：登录或同步异常时回退前后端版本并停用任务；三张表可以保留也可以删除；已建的账号、已停用的账号不自动恢复，需要人工处理。
- 生效后需要更新的文档：工作台现状（登录方式、账号来源、配置项 `wecom.login`）和迭代日志。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接：目标 1 → 同步服务、定时任务、迁移（§2、§3）；目标 2 → 关联与建号规则、账号列表字段、候选查询（§2、§3）；目标 3 → 登录接口、登录页与回调页（§2、§3）。
- 明确非范围是否被保持：保持，见 Proposal §2。
- 待确认问题及影响（已给默认值，不确认则按默认实施）：
  1. 存量未关联账号采用“唯一同名给候选、管理员确认后关联”，不做自动绑定。同名不同人时自动绑定会让对方以这个账号的身份扫码登录。如果改为自动绑定，需要重新确认安全口径。
  2. 自动建的账号默认启用并授予 `NORMAL_USER`（没有业务权限）。如果希望先停用、等管理员分配角色，需要改规则和文案。
  3. 同步默认间隔 10 分钟。
  4. 验证口径：开发验证只做打桩单测和 `dryRun=true` 的真实预览，不对运行库执行真实同步。真实同步会在运行库新建账号：确认前估约 65 个，2026-12-18 的真实预览为自动建号 67 个、建议关联 3 个。真实同步和真实扫码在部署后由需求发起人触发。
  5. 密码登录对所有账号保留；自动建的账号因为密码是随机的，实际只能扫码登录，管理员可以用「修改密码」给它设密码。
  6. 候选匹配键是“昵称同名，或账号名等于企微 userid”。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v1.0](proposal.md)、[Tasks v1.0](tasks.md)。
- 实施中收紧的两条规则（已并入上文，偏差记录在 Tasks §4）：
  1. 定时任务不执行首次同步（§2 第 5 步）。原因是调度器对 FIXED_DELAY 任务在后端启动后立即执行第一次，而首次同步会成批建号。
  2. 同名但对应关系不唯一的成员不自动建号（§2 第 3 步）。原因是系统没有删除账号的接口。
