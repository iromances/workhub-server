# Tasks：企微通讯录同步与扫码登录（REQ-1c3cc2f0-3dca-40b7-8c1a-bcea8b1d4bc7）

> 归档副本：2026-12-18 随代码合入 `main`。关联 [Proposal v1.0](proposal.md) 与 [Design v1.0](design.md)。正式规格以工作台文档库（数据库）为准；状态不凭 AI 自述改为「已完成」，下文「已实施，自验通过」均指开发自验，待评审。

## 1. 元信息

- 需求名称与编码：企微通讯录同步与扫码登录（REQ-1c3cc2f0-3dca-40b7-8c1a-bcea8b1d4bc7）
- 涉及仓库与功能域：`workhub-server`（认证、账号管理、企微客户端、定时任务、迁移）；`workhub-web`（登录页、账号管理页）
- 所属项目或业务线：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（契约见 Design §3）
- 研发分支：两仓库同名 `feature/wecom-contact-login-1c3cc2f0`，在独立工作树 `~/.zcode/worktrees/account-f2d8aa4f/{workhub-server,workhub-web}` 上从 `feature/account-management-f2d8aa4f` 建出（后端基线 1722f9d1、前端 94d21dd），不动主检出。两个需求各自提交在自己的分支上（REQ-f2d8aa4f 一个功能提交，本需求一个功能提交），之后一起合入 `main`，见 §4 合入记录。
- 任务计划状态：已实施并自验，待评审（2026-12-18）
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 通讯录三张表的迁移、实体与 Mapper（后端） | 统一确认 | 与 T-02、T-06 并行 | Design §3、AC-01 | 已实施，自验通过，待评审 |
| T-02 | 企微客户端扩展：拉部门、拉成员、code 换 userid（后端） | 统一确认 | 与 T-01 并行 | Design §2、§3、AC-01、AC-06 | 已实施，自验通过，待评审 |
| T-03 | 同步服务：计划、预览、落库、建号、停用、审计（后端） | T-01、T-02 | — | Design §2、§3、AC-01、AC-03、AC-04、AC-05 | 已实施，自验通过，待评审 |
| T-04 | 定时任务与手动同步接口（后端） | T-03 | — | Design §3、AC-01 | 已实施，自验通过，待评审 |
| T-05 | 账号列表字段、筛选与候选成员接口（后端） | T-01、T-03 | — | Design §3、AC-02、AC-03 | 已实施，自验通过，待评审 |
| T-06 | 扫码登录三个接口（后端） | T-02 | 与 T-03~T-05 并行 | Design §2、§3、AC-06、AC-07 | 已实施，自验通过，待评审 |
| T-07 | 登录页入口与回调页（前端） | T-06 | 与 T-08 并行 | Design §2、AC-06 | 已实施，自验通过，待评审 |
| T-08 | 账号管理页：部门职位、筛选、同步预览、候选关联（前端） | T-04、T-05 | 与 T-07 并行 | Design §2、§3、AC-02、AC-03 | 已实施，自验通过，待评审 |
| T-09 | 回归验证、文档补记与证据回填 | T-01~T-08 | — | AC-01~AC-08 | 回归已执行，证据已回填，待评审 |

执行顺序：T-01 → T-02 → T-03 → T-04 → T-05 → T-06 → T-07 → T-08 → T-09，在同一分支上串行进行。`UserManagementController.java`、`SysUserMapper.java`、`UserManagementService.java` 被 T-03、T-04、T-05 共同修改；`UserManagementView.vue`、`api/system.ts`、`types/system.ts` 被 T-08 修改；由同一执行人按顺序落地，不并行写入。数据库只有新增表的迁移，没有存量数据改写；验证阶段不对运行库执行真实同步（见 §4 待确认第 4 条）。

## 3. 任务明细

### T-01：通讯录三张表的迁移、实体与 Mapper

- 描述与目标：按 Design §3 建立 `sys_wecom_department`、`sys_wecom_member`、`sys_wecom_member_department`，并提供同步和查询需要的 SQL。
- 输入：Design §3 的建表语句；`V20261217_235900__wecom_approval_sync.sql` 的写法；`SysUserMapper` 的注解 SQL 风格。
- 输出：迁移脚本；`WecomDepartmentEntity`、`WecomMemberEntity`、`WecomMemberDepartmentEntity`；`WecomContactMapper`（部门与成员的批量查询、按主键 upsert、置离开、按 userid 集合查询）；`SysUserMapper` 的列表联查（部门名、职位、企微在职状态）与「未关联企微」筛选、按 userid 集合查询账号。
- 前置依赖：统一确认。
- 允许修改范围：`workhub-bootstrap/src/main/resources/db/schema/mysql/` 新增迁移；`workhub-model`、`workhub-dao` 的新增文件；`SysUserMapper.java`。
- 明确不修改范围：`sys_user` 表结构；既有列表 SQL 的排序与分页语义。
- 计划验证方式：H2（MySQL 模式）Mapper 测试，断言 upsert 幂等、置离开、联查字段、未关联筛选；迁移脚本在测试库执行通过。

验收条件：

- [x] 条件 1：同一份数据执行两次，行数不变。没有变化的行不写库，`last_seen_at` 只在新增或内容变化时写入（计划原文是「`last_seen_at` 被刷新」，见下方偏差）。
- [x] 条件 2：列表联查对已关联账号返回部门名列表和职位，未关联账号两者为空、`wecomActive=NONE`。
- [x] 条件 3：`wecomUnlinked=true` 时只返回 `wecom_userid` 为空且用户名不是 `admin` 的账号，`total` 与之一致。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：迁移 `V20261218_160000__wecom_contact_sync.sql`（只建三张表）；`WecomDepartmentEntity`、`WecomMemberEntity`、`WecomMemberDepartmentRow`（成员与部门的联查行，计划里写作 `WecomMemberDepartmentEntity`）；`WecomContactMapper`；`SysUserMapper` 新增「未关联企微」筛选、`findByWecomUserids`（含已删除账号）、`findUnlinked`、`findUserNames`。
- 单测：`WecomContactMapperSqlTest` 2 项（H2 `MODE=MySQL`），断言部门按主键新增和更新、成员与部门关系先删后插不残留、置离开后不再按在职查询、也不作为候选；`findUnlinked` 不含 admin，`count(null, null, true)` 只数未关联的未删除账号，按 userid 批量查找能查到已删除账号，`findUserNames` 含已删除账号。`UserAccountMapperSqlTest` 3 项随签名更新后通过。
- 页面（走查）：列表新增「部门」「职位」「企微」三列；勾选「仅看未关联企微」后 Total 由 22 变为 7（22 个账号减 14 个已关联，再减 admin）。
- 迁移执行：从工作树启动后端时由 Flyway 自动执行，日志为「Successfully applied 1 migration … now at version v20261218.160000」，运行库 `flyway_schema_history` 有 1 条成功记录，三张表已建立。
- 偏差：列表的部门、职位不在 `SysUserMapper` 的列表 SQL 里联查，而是由 `UserManagementService` 按本页账号的 userid 批量查成员行后拼装，列表 SQL 只增加了筛选条件，排序与分页语义不变。

### T-02：企微客户端扩展

- 描述与目标：在 `WecomContactClient` 上增加拉部门、拉成员、code 换 userid 三个调用。
- 输入：Design §1 的实测结果（接口、字段、错误码）；现有令牌缓存和错误码处理。
- 输出：`departments(corpId, secret)`、`members(corpId, secret)`、`useridByLoginCode(corpId, secret, code)`；新增错误码文案（48002、60011 等映射为「企微应用缺少通讯录权限…」）；凭据读取抽成同步和登录共用的方法。
- 前置依赖：统一确认。
- 允许修改范围：`WecomContactClient.java`、`WecomContactClientTest.java`、`WecomUserLinkService.java`（仅抽出凭据读取）。
- 明确不修改范围：`WecomApprovalClient` 及审批相关代码；手机号/邮箱反查的既有行为。
- 计划验证方式：`HttpClient` 打桩单测，断言请求路径与参数、令牌复用、成员字段映射、在职状态判定、`getuserinfo` 返回 userid 与只返回 openid 两种形态、48002 文案、密钥和令牌不进入异常文案。

验收条件：

- [x] 条件 1：`departments` 请求 `department/simplelist?id=1`；`members` 请求 `user/list?department_id=1&fetch_child=1`，同一凭据只取一次令牌。
- [x] 条件 2：`useridByLoginCode` 在返回 `userid` 时给出 userid；只有 `openid` 时抛出「不在应用范围」文案。
- [x] 条件 3：`errcode=48002` 的异常文案提示管理员开通通讯录权限，且不含 secret 与 access_token。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`WecomContactClient` 新增 `departments`、`members`、`useridByLoginCode`，响应体上限 4MB；新增 48002、60011（缺少通讯录权限）、40029（登录凭证无效或已使用）的文案；期望的数组缺失时按异常响应处理。`WecomUserLinkService` 抽出 `credential()` 和 `findCredential()`，同步和登录共用，凭据先取 `wecom.contact`，没有时取 `wecom.approval`。
- 单测：`WecomContactClientTest` 由 8 项增至 12 项，新增 `directoryCallsFetchDepartmentsAndMembersWithOneToken`、`loginCodeBecomesUseridAndOpenidOnlyMeansOutOfScope`、`directoryWithoutPermissionNamesTheAdminAction`、`directoryResponseWithoutExpectedArrayIsRejected`，既有 8 项（手机号、邮箱反查，令牌刷新，错误码文案，密钥不外泄）通过。
- 真实调用：拉部门、拉成员两个接口在走查的 `dryRun` 预览里实际调用成功，解析出 72 个部门、84 名在职成员（T-09）。`useridByLoginCode` 需要有效的一次性 code，没有真实调用。
- 真实数据的形态：成员 userid 有「20001」这样的工号，也有 11 位手机号形态的纯数字。纯数字不符合账号名规则 `^[A-Za-z][A-Za-z0-9._-]*$`，建号时账号名为 `w` 加 userid（T-03 的 `userNameFor`）。

### T-03：同步服务

- 描述与目标：实现 Design §2 的同步流程：拉取、计划、预览、落库、建号、停用、审计、防重入。
- 输入：T-01、T-02；Design §2、§3 的关联与建号规则。
- 输出：`WecomContactSyncService`（`sync(boolean dryRun)`、结果模型 `WecomSyncResponse`）；计划计算与用户名生成抽成可单测的纯逻辑；审计写入。
- 前置依赖：T-01、T-02。
- 允许修改范围：`workhub-service` 新增的同步服务及模型；`UserManagementService.java`（仅复用建号与停用的内部方法，如有必要抽出）。
- 明确不修改范围：`UserHistoryService` 的分类（建号用 `CREATE`、停用用 `STATUS`，自动归类）；`SystemAuditService` 的遮盖规则。
- 计划验证方式：单测（企微与 Mapper 打桩）断言：已关联成员不动账号；唯一同名给建议关联且不建号；重名不给建议；其余成员建号且用户名符合规则、角色为 NORMAL_USER、密码不可用；离开成员停用并写 `STATUS` 审计；启用中的账号不会被同步启用；离开数量达到阈值时全部不停用并带警示；admin 不参与候选；`dryRun=true` 不调用任何写方法；重复执行计划为空。

验收条件：

- [x] 条件 1：`dryRun=true` 时只读，返回的 `created`、`disabled`、`suggestedLinks` 与执行时一致。（只读有用例和运行库核对；「与执行时一致」依据预览和执行共用同一个 `plan(...)`，真实执行未做）
- [x] 条件 2：执行后的审计里，建号为 `CREATE`、操作人 `wecom-sync`，停用为 `STATUS` 且前后值为「状态=启用」「状态=停用」。（单测）
- [x] 条件 3：同一份输入连续执行两次，第二次 `created=0`、`disabled=0`。（单测）
- [x] 条件 4：admin 账号在任一分支都不会被关联、建号或停用。（单测）

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`WecomContactSyncService`（`sync(boolean dryRun)`、`plan(...)`、`runScheduled()`）、`SyncPlan`（计划及分类）、`WecomContactSyncStore`（单个事务落库、建号、停用、审计）、`WecomSyncResponse`。预览和执行共用同一个 `plan(...)`。
- 单测：`WecomContactSyncServiceTest` 12 项，覆盖首次同步的分类（已关联、建议关联、建号、需手工关联）、同一份数据重跑计划为空、成员变化后重写和离开后回来重新置为在职、大量消失时不停用而少量离开照常停用、建议关联需要清楚的对应关系、admin 不参与、`dryRun` 不调用任何写方法、真实执行后第二次无写入、同步进行中再触发被拒、没配凭据时定时任务跳过并把企微错误转成任务失败、定时任务不做首次同步、账号名规则。`WecomContactSyncStoreTest` 3 项，覆盖落库和审计（建号 `CREATE`、停用 `STATUS`，操作人 `wecom-sync`）、保护线和停用范围（只停用启用中的非 admin 账号）、落库时账号名被占用则整轮失败。
- 真实数据上的预览（T-09）：84 名在职成员里，14 名已关联，3 名建议关联（宋阳、邓若飞、喻芳华，与未关联账号昵称同名），67 名自动建号，没有需手工关联的，停用 0 个，没有警示。
- 偏差（两条收紧，已并入 Design §2）：
  1. 有同名候选但对应关系不唯一时不建号，列为「需手工关联」（action `MANUAL`）并给警示。Proposal AC-04 的字面是「没有唯一同名未关联账号时自动建号」，按字面这种情况会建号；因为系统没有删除账号的接口，建错了很难撤销，所以收紧。当前真实数据里没有这种情况。
  2. 定时任务不做首次同步：通讯录从没同步过时 `runScheduled()` 直接报出「企微通讯录还没有做过首次同步：请在账号管理里点「同步企微通讯录」，预览后确认执行；之后由本任务定时同步」，任务记为失败。原因是调度器对 FIXED_DELAY 任务在后端启动后立即执行第一次，首次同步会成批建号。
- 预览明细新增两种动作：`MANUAL`（需手工关联）、`WOULD_DISABLE`（触发保护线，本轮没有停用）。

### T-04：定时任务与手动同步接口

- 描述与目标：把同步挂到 Job 管理，并提供带预览的手动入口。
- 输入：`WecomApprovalSyncJob` 的写法；`UserManagementController` 的权限写法。
- 输出：`workhub-job` 模块的 `WecomContactSyncJob`（code `WECOM_CONTACT_SYNC`，名称「企微通讯录同步」，FIXED_DELAY 默认 600000，默认启用）；`POST /api/system/users/wecom-sync?dryRun=`。
- 前置依赖：T-03。
- 允许修改范围：`workhub-job` 新增文件；`UserManagementController.java`。
- 明确不修改范围：`DynamicJobScheduler`；Job 管理页面。
- 计划验证方式：单测断言任务登记信息、默认间隔在框架允许范围内、同步进行中时接口返回 400；页面核对 Job 管理里出现该任务。

验收条件：

- [x] 条件 1：任务在 Job 管理中可见，默认启用，间隔 600000 毫秒。
- [x] 条件 2：接口需要 `system:user:manage`，`dryRun` 缺省为 `false`。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`workhub-job` 的 `WecomContactSyncJob`（code `WECOM_CONTACT_SYNC`，名称「企微通讯录同步」，FIXED_DELAY `600000`，参数说明里写明首次同步须在账号管理里预览并确认）；`POST /api/system/users/wecom-sync?dryRun=`，`@PreAuthorize("hasAuthority('system:user:manage')")`，`@RequestParam(defaultValue = "false") boolean dryRun`。
- 单测：`WecomContactSyncJobTest` 2 项，断言登记信息且默认间隔在框架允许范围内、`run` 委托给 `runScheduled()`。同步进行中时接口返回 400 由 `aSecondRunWhileOneIsInProgressIsRejected` 覆盖。
- 页面（走查）：Job 管理出现「WECOM_CONTACT_SYNC / 企微通讯录同步 / FIXED_DELAY 600000 ms / 已启用」，最近执行显示为「失败 … 企微通讯录还没有做过首次同步：…」。这是首次同步保护的预期结果，管理员确认过一次之后不再出现。
- 接口：不带登录态调用 `POST /api/system/users/wecom-sync?dryRun=true` 返回 401「登录已失效，请重新登录」。
- 偏差：定时任务在首次同步前不执行并记为失败（见 T-03 偏差第 2 条）。任务框架只有成功和失败两种状态，没有「跳过并带说明」，所以提示通过失败信息给出。

### T-05：账号列表字段、筛选与候选成员接口

- 描述与目标：列表返回部门、职位、企微在职状态，支持只看未关联账号；编辑未关联账号时能拿到候选成员。
- 输入：T-01 的 SQL；Design §3 的契约。
- 输出：`SysUserResponse` 新增 `position`、`departmentNames`、`wecomActive`；列表参数 `wecomUnlinked`；`GET /api/system/users/{id}/wecom-candidates`。
- 前置依赖：T-01、T-03。
- 允许修改范围：`SysUserResponse.java`、`UserManagementService.java`、`UserManagementController.java` 及对应测试。
- 明确不修改范围：既有字段；`UserHistoryService`。
- 计划验证方式：单测断言候选规则（昵称同名或用户名等于 userid、唯一才返回、admin 与已关联账号返回空）；页面核对列与筛选。

验收条件：

- [x] 条件 1：列表项包含三个新字段，已关联账号的部门、职位来自成员表。（单测；成员表在走查时为空，页面上一律显示 `-`，见下）
- [x] 条件 2：候选接口在重名时返回空数组，在唯一时返回 1 条，包含部门名列表。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`SysUserResponse` 新增 `position`、`departmentNames`、`wecomActive`；列表参数 `wecomUnlinked`；`GET /api/system/users/{id}/wecom-candidates`（权限 `system:user:update` 或 `manage`）；`WecomCandidateResponse`。
- 单测：`UserManagementServiceTest` 由 13 项增至 15 项，新增 `listShowsDepartmentAndPositionOfTheLinkedWecomMember`（已关联账号带出部门和职位，未关联账号为空）、`wecomCandidatesRequireExactlyOneActiveMember`（按账号名等于 userid、再按昵称同名查找，恰有一个在职成员才返回；已关联账号和 admin 返回空）。
- 页面（走查）：未同步前成员表为空，所有账号的「部门」「职位」「企微」都显示 `-`。编辑未关联账号（songyang，id 292）时页面请求了 `GET /api/system/users/292/wecom-candidates`，没有报错，弹窗里没有候选提示。
- 未验证：已关联账号在列表里显示企微的部门和职位、编辑弹窗出现候选并一键回填，都要等首次真实同步把成员写进成员表之后才能在页面上看到。
- 候选规则的一处明确：按「账号名等于成员 userid」命中的候选不要求成员姓名唯一；按昵称同名命中的才要求在职成员里同名唯一。

### T-06：扫码登录

- 描述与目标：按 Design §2 实现状态查询、获取登录链接、回调登录三个接口。
- 输入：Design §2、§3；`AuthService.login` 的收尾逻辑；`SecurityConfig` 的 `permitAll`。
- 输出：`WecomLoginService`（state 缓存、登录链接拼接、`login(code, state, ip, userAgent)`）；`AuthController` 的三个接口；`SecurityConfig` 放行三个路径；登录日志。
- 前置依赖：T-02。
- 允许修改范围：`workhub-service` 新增的登录服务及模型；`AuthController.java`；`AuthService.java`（仅抽出登录成功后的公共收尾）；`SecurityConfig.java`。
- 明确不修改范围：密码登录的校验顺序与文案；JWT 的签发方式与有效期；MCP 授权相关代码。
- 计划验证方式：单测断言：state 一次性、过期失效、上限清理；登录链接的参数与编码、回调地址只取配置；三种失败文案；成功时写登录日志、调用 `markLoginSuccess`、返回与密码登录相同的响应且 `mustChangePassword=false`；未配置 `wecom.login` 时 `enabled=false`。

验收条件：

- [x] 条件 1：同一个 state 第二次使用返回「登录状态已失效」；超过 10 分钟同样失效。
- [x] 条件 2：企微只返回 openid 时提示「不在应用范围…请联系运维」；没有账号时提示「尚未开通 WorkHub，请联系运维」；停用账号提示「账号已停用，请联系运维」。
- [x] 条件 3：成功登录的响应字段与密码登录一致；admin 的 userid 不存在，任何 code 都登录不到 admin。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`WecomLoginService`（state 缓存、登录链接、`login(code, state, ip, userAgent)`）；`AuthController` 的 `GET /api/auth/wecom/status`、`GET /api/auth/wecom/authorize`、`POST /api/auth/wecom/login`；`SecurityConfig` 放行这三个路径；`AuthService` 抽出 `completeLogin(...)`，密码登录和扫码登录共用登录成功后的收尾（登录日志、角色与权限、JWT）。`wecom.login` 分组只需 `agentId` 和 `redirectUrl`，`corpId`、`secret` 可选，缺省沿用通讯录凭据。
- 单测：`WecomLoginServiceTest` 7 项，覆盖未配置时不启用、登录链接用配置的应用和回调地址且 state 一次性、state 十分钟后过期、未知或空 state 不调用企微、不在范围、未开通、已停用、已锁定、admin 五种拒绝各有文案、成功登录委托给公共收尾、登录分组自带凭据时优先使用。`SecurityConfigTest` 6 项、`AuthServiceAvatarTest` 等相邻测试通过。
- 接口（不带登录态实际调用）：`GET /api/auth/wecom/status` 返回 200 `{"enabled":false}`（当前没有配置 `wecom.login`）；`GET /api/auth/wecom/authorize` 返回 400，提示「未配置企业微信登录：请在系统配置的 wecom.login 分组添加 agentId（文本）和 redirectUrl（文本，形如 https://<WorkHub域名>/login/wecom）」；`POST /api/auth/wecom/login` 空请求体返回 400「state 不能为空」。三个路径都不带登录态就能到达接口，说明放行生效。
- 条件 3 的补充：即使某人的企微 userid 被写进 admin 账号，登录时也会按「内置管理员不支持企业微信登录」拒绝，不依赖占用校验。
- 未验证：真实扫码登录需要 AgentId、回调地址和企微后台的可信域名，localhost 配不了，部署后验证。

### T-07：登录页入口与回调页（前端）

- 描述与目标：登录页显示企业微信登录入口；新增回调页完成登录并跳转到登录前的页面。
- 输入：T-06 的接口；`stores/auth.ts` 的 `signIn`；`router/index.ts` 的公开路由写法。
- 输出：`api/auth` 的新方法；`stores/auth.ts` 的 `signInWithWecom`；`LoginView.vue` 的入口按钮；`/login/wecom` 路由与回调页；纯函数辅助模块（回调参数解析、目标路径校验、失败文案）。
- 前置依赖：T-06。
- 允许修改范围：`src/api/auth.ts`、`src/stores/auth.ts`、`src/views/auth/`、`src/router/index.ts`、`tests/` 新增测试。
- 明确不修改范围：密码登录表单与校验；`http.ts` 的拦截器。
- 计划验证方式：`node:test` 断言辅助函数；页面核对入口在未配置时不显示、配置后显示，回调页失败时展示文案并提供「使用账号密码登录」。

验收条件：

- [x] 条件 1：`enabled=false` 时登录页没有企业微信入口；为 true 时点击后跳到返回的链接。（后半句仅代码核对：入口按钮点击后先记下当前路径，再 `window.location.assign` 到接口返回的链接）
- [ ] 条件 2：回调成功后 token 与用户信息写入 localStorage，并跳回登录前的页面（只接受以 `/` 开头且不是 `//` 的路径）。（仅单测：路径过滤和「取一次即清除」有用例，写入 localStorage 与密码登录共用 `establishSession`；真实回调要部署后验证）
- [x] 条件 3：回调失败时停留在回调页并显示后端文案。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`api/auth.ts` 三个方法；`stores/auth.ts` 的 `signInWithWecom`；`LoginView.vue` 的入口按钮（进入页面时调 `/auth/wecom/status`，启用时才显示）；公开路由 `/login/wecom` 与回调页 `WecomLoginCallbackView.vue`；纯函数 `views/auth/wecomLogin.ts`（`parseWecomCallback`、`callbackProblem`、`safeRedirect`、`rememberRedirect`、`takeRememberedRedirect`，登录前的路径记在 sessionStorage）。
- 单测：`tests/wecom-contact-login.test.mjs` 里 4 项，覆盖回调参数解析与缺失时的文案、只跳回站内路径（拒绝外链、`//` 开头、登录页和回调页自身、空值）、路径记取一次即清除且不记外链。
- 页面（走查）：登录页只显示账号密码表单，没有企业微信入口，页面请求了 `/api/auth/wecom/status`。直接访问 `/login/wecom`（无参数）显示「企业微信没有返回登录凭证，请重新发起企业微信登录」和「使用账号密码登录」链接；带无效的 `code`、`state` 访问时页面请求了 `POST /api/auth/wecom/login`，显示后端文案「登录状态已失效，请重新发起企业微信登录」，停留在回调页。
- 未验证：入口显示、点击跳转、扫码后回调成功这三步需要真实的 AgentId 和可信域名，部署后验证。

### T-08：账号管理页

- 描述与目标：列表展示部门与职位，支持只看未关联账号，提供同步预览与执行，编辑弹窗里一键关联候选成员。
- 输入：T-04、T-05 的接口；`UserManagementView.vue` 现有结构。
- 输出：新增两列与「仅看未关联企微」开关；「同步企微通讯录」按钮与预览弹窗（数量、明细、警示，确认后执行）；编辑弹窗在未关联时显示候选成员及「使用该成员」，回填后沿用保存。
- 前置依赖：T-04、T-05。
- 允许修改范围：`src/views/system/UserManagementView.vue`、`src/views/system/userManagement.ts`、`src/api/system.ts`、`src/types/system.ts`、`tests/`。
- 明确不修改范围：登录相关页面；角色管理页。
- 计划验证方式：`node:test` 断言预览摘要文案与警示拼装；页面用 `dryRun=true` 核对预览数量、列、筛选和候选关联。

验收条件：

- [x] 条件 1：预览弹窗显示将建号、将停用、建议关联的数量和明细，取消时不发执行请求。
- [x] 条件 2：「仅看未关联企微」打开后列表只含未关联账号。
- [ ] 条件 3：编辑未关联账号且存在候选时，点「使用该成员」回填企业微信用户 ID，保存后列表显示该成员的部门、职位。（仅代码核对，见下）

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：列表新增「部门」「职位」「企微」（在职、已离开、`-`）三列和「仅看未关联企微」勾选；「同步企微通讯录」按钮（需 `system:user:manage`）与预览弹窗；编辑弹窗在账号未关联时请求候选成员，有候选时显示「通讯录里能对上的企微成员：…（使用该成员）」，点击后提示「已填入企业微信用户 …，保存后生效」；纯函数 `wecomActiveLabel`、`syncActionLabel`、`syncSummary`、`syncPreviewTruncated`、`candidateText`。
- 单测：`tests/wecom-contact-login.test.mjs` 里 4 项，覆盖在职状态和动作的文案（服务端新增的动作原样展示）、预览和完成的摘要、明细被截断的判断、候选成员「姓名 · 部门 · 职位」的展示。
- 页面（走查，真实企微数据）：点「同步企微通讯录」只发出 `POST /api/system/users/wecom-sync?dryRun=true`。弹窗标题「同步企微通讯录 - 预览」，摘要两行：「预览：部门 72 个，在职成员 84 人」「自动建号 67 个，停用账号 0 个，建议关联 3 个」；明细表列「动作 / 企微姓名 / 企微 userid」，前 3 行是「建议关联」，其后是「自动建号」，最多 50 条，下方提示「变更较多，明细只列出前 50 条；数量以上方汇总为准。」；本轮没有警示。底部是「取消」「确认执行」。点「取消」后弹窗关闭，整个过程中没有发出 `dryRun=false` 的请求，「确认执行」没有点。
- 截断提示是走查第一轮之后补的：真实数据首轮就会建 67 个账号，明细只列得出 50 条，没有提示会让人以为只有 50 条。补完后第二轮走查确认提示出现。
- 条件 3 未在页面验证：成员表在走查时是空的，编辑弹窗拿不到候选。回填只是把候选的 userid 写进表单，保存走既有的编辑接口。
- 布局说明：列较多，1280 宽的窗口里「职位」「企微」在固定列「操作」的后面，需要横向滚动才能看到；「部门」列可见。

### T-09：回归验证、文档补记与证据回填

- 描述与目标：整体回归并记录证据。
- 输入：T-01~T-08 的产物；本仓库代码审查方法。
- 输出：后端新增单测与全量单测结果、前端单测与 `npm run build` 输出、页面走查记录（限 `dryRun` 预览与只读页面）；Tasks 各任务的真实结果；工作台现状与迭代日志补记（待入库）。
- 前置依赖：T-01~T-08。
- 允许修改范围：本文件；文档补记内容。
- 明确不修改范围：未经授权不对运行库执行真实同步，不修改系统配置数据，不提交、不推送、不部署。
- 计划验证方式：

  ```sh
  mvn -o -Dmaven.test.failure.ignore=true test
  /opt/homebrew/opt/node@22/bin/node --test tests/*.test.mjs
  npm run build
  git diff --check
  ```

  另：从工作树启动后端，调用 `POST /api/system/users/wecom-sync?dryRun=true`，核对 `departmentCount=72`、`memberCount=84`（以当时的企微数据为准），并确认三张表没有写入。

验收条件：

- [x] 条件 1：新增单测全部通过；密码登录、账号管理、企微审批同步的相邻测试不受影响。
- [x] 条件 2：前端单测与构建通过。
- [x] 条件 3：AC-01~AC-08 逐条有证据，或明确标注未验证及原因（真实同步、真实扫码属于部署后验证）。

状态及真实结果：回归已执行，证据已回填，待评审（2026-12-18）。

- 后端：新增 32 项全部通过（`WecomContactClientTest` 4、`WecomContactSyncServiceTest` 12、`WecomContactSyncStoreTest` 3、`WecomContactMapperSqlTest` 2、`WecomLoginServiceTest` 7、`WecomContactSyncJobTest` 2、`UserManagementServiceTest` 2）。全量 reactor（`mvn -o -Dmaven.test.failure.ignore=true test`，2026-12-18 16:27，BUILD SUCCESS）共 1599 项：2 个 error、19 项跳过（mcp-server 100、service 1386、controller 80、bootstrap 33）。2 个 error 来自 `PromptTemplateMigrationConsistencyTest`，在 `main` 上同样失败，与本次无关，未处理。相邻的 `WecomApprovalClientTest`、`AuthServiceAvatarTest`、`WecomApprovalSyncJob` 相关测试通过。`mvn -o -q -DskipTests package` 成功。只构建 `workhub-bootstrap` 一个模块去跑测试时会拿到本机仓库里旧的 `workhub-service` 快照而报 `NoClassDefFoundError`，要带 `-am` 走完整 reactor。
- 前端：`node --test tests/*.test.mjs` 113 项通过（既有 97 + REQ-f2d8aa4f 的 8 + 本次 8）；`npm run build` 通过；两仓库 `git diff --check` 无输出。
- 合入 `main` 前的回归（在合并了当时最新 `origin/main` 的结果上，2026-12-18 17:20）：后端全量 1665 项，0 失败 0 错误，19 项跳过，打包成功；前端 115 项通过，构建通过。
- `dryRun` 预览（2026-12-18 16:36 起，从工作树启动后端 8080 与 Vite 9091，用页面上的「同步企微通讯录」，两轮，均已停止）：`departmentCount=72`、`memberCount=84`、`created=67`、`disabled=0`、`suggestedLinks=3`、`warnings=[]`。与 Design §6 第 4 条写的「约 65 个」略有出入，那是确认前的估算，以这次真实预览为准。
- 运行库前后核对（只读，输出只有数量）：

  | 项目 | 走查前 | 走查后 |
  | --- | --- | --- |
  | 三张新表 | 不存在 | 存在，均为 0 行 |
  | `sys_user` 行数 / 已填企微 userid / 未删除且启用 / 最大 id | 22 / 14 / 16 / 294 | 22 / 14 / 16 / 294 |
  | 操作人 `wecom-sync` 的操作日志 | 0 | 0 |
  | 迁移 `20261218.160000` 成功记录 | 0 | 1 |
  | `WECOM_CONTACT_SYNC` 任务配置 | 无 | 已启用，FIXED_DELAY 600000 |
  | `WECOM_CONTACT_SYNC` 执行记录 | 0 | 2 条，均为失败并带首次同步提示 |

- 走查副作用（运行库 10.10.116.32:3306/workhub 与开发环境共用）：Flyway 迁移已执行（三张空表和一条历史记录）；`sys_job_config` 多了 `WECOM_CONTACT_SYNC` 的种子配置（已启用）；本机后端运行期间（合计约 10 分钟）定时任务照常执行，其中 `WECOM_CONTACT_SYNC` 每次启动各失败一次，共 2 条失败记录。没有执行真实同步，没有建号、停用或写审计。
- 逐条验收标准的证据：

  | 验收标准 | 证据 | 结论 |
  | --- | --- | --- |
  | AC-01 | T-01、T-03 单测；预览拿到 72 个部门、84 名成员 | 落库和重复执行只有单测，真实落库待部署后首次同步 |
  | AC-02 | T-05 单测；页面三列已出现 | 已关联账号显示部门和职位待同步后验证 |
  | AC-03 | T-05 单测（唯一才给候选，重名和 admin 不给） | 页面一键关联待同步后验证 |
  | AC-04 | T-03 单测；预览 67 个自动建号 | 有一处收紧，见 T-03 偏差第 1 条 |
  | AC-05 | T-03 单测 | 未在真实数据上出现离职，只有单测 |
  | AC-06 | T-02、T-06、T-07 单测；回调页失败路径已在页面走通 | 入口显示和真实扫码待部署后验证 |
  | AC-07 | T-06 单测；无效 state 在页面走通 | 通过 |
  | AC-08 | 全量回归 1599 项、前端 113 项、构建通过 | 通过 |

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01→T-01、T-02、T-03、T-04；AC-02→T-01、T-05、T-08；AC-03→T-03、T-05、T-08；AC-04→T-03；AC-05→T-03；AC-06→T-02、T-06、T-07；AC-07→T-06；AC-08→T-09。
- Design 接口/数据/非功能约束是否均有承接：§3 的三个登录接口→T-06；同步接口→T-04；列表与候选接口→T-05；三张表→T-01、T-03；§4 的 state、回调地址、防重入、审计→T-03、T-06。
- 未覆盖项及原因：真实同步落库与真实扫码登录不在开发验证里执行，原因是前者会在运行库新建 67 个账号，后者需要 AgentId 和可信域名；两项都在部署后验证。已关联账号的部门职位展示、编辑弹窗的候选关联依赖同步后的成员数据，同样待首次同步后验证。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：补记内容见 §6；工作台文档写入能力当前 MCP 未提供，补记先保存在本文件。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.0](proposal.md)、[Design v1.0](design.md)（§2、§3、§6 已并入实施中的两条收紧）。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-18，需求发起人在当前会话对 Proposal、Design、Tasks v1.0 回复「开发吧」，按规格及 6 条默认值统一确认并开始实施。此前需求发起人已给出 5 点结论：存量账号应能关联；WorkHub 没有同步到的企微用户不能登录、提示找运维；离职同步停用；admin 保留密码登录；通讯录同步和扫码登录都做。未授权提交、推送、部署、修改系统配置数据，也未授权对运行库执行真实同步。
- 合入记录（2026-12-18，需求发起人指示「合并到main，并且push」）：两个需求分开提交，两个仓库各两个功能提交加两个合并提交，已推送到 `origin/main`，没有冲突。后端 `workhub-server`：功能提交 `cf2d87b5`（REQ-f2d8aa4f）、`8d2ac2b6`（REQ-1c3cc2f0），合并提交 `48e7ec54`「merge: 合入 账号管理优化（REQ-f2d8aa4f）」、`fac57071`「merge: 合入 企微通讯录同步与扫码登录（REQ-1c3cc2f0）」。前端 `workhub-web`：功能提交 `5336f49`、`4600582`，合并提交 `6a4ea0d`、`93bd1fd`。合并基线是当时最新的 `origin/main`（后端 `436a6e71`，比本需求的基线多 13 个提交；前端 `0804c27`，多 3 个提交）。推送前在合并结果上重新回归：后端全量 1665 项，0 失败 0 错误，19 项跳过，`PromptTemplateMigrationConsistencyTest` 的 2 个既有 error 已在 `main` 上修复，打包成功；前端 115 项通过，构建通过。功能分支只在本地保留，没有推送。未部署。
- 待确认事项（默认值见 Design §6）：存量账号采用“候选加管理员确认”；自动建的账号默认启用并授予 `NORMAL_USER`；同步间隔 10 分钟；开发验证只做 `dryRun` 预览；密码登录对所有账号保留；候选匹配键为昵称同名或账号名等于 userid。
- 需要管理员提供：应用的 AgentId；WorkHub 的访问域名（用于企微后台可信域名配置和 `wecom.login.redirectUrl`）。
- 实施后的偏差汇总：
  - 定时任务不做首次同步：通讯录从没同步过时任务失败并提示到账号管理里预览确认（T-03、T-04）。
  - 同名但对应关系不唯一的成员不自动建号，列为「需手工关联」；Proposal AC-04 按字面这种情况会建号（T-03）。
  - 建议关联的判定放宽一处：按「账号名等于成员 userid」命中的候选不要求成员姓名唯一，按昵称同名命中的仍要求唯一（T-03、T-05）。
  - 没有变化的行不写库，`last_seen_at` 只在新增或内容变化时写入，是否在职看 `active`（T-01）。
  - 列表的部门、职位由服务层批量查成员行拼装，不在列表 SQL 里联查（T-01）。
  - 联查行的类名是 `WecomMemberDepartmentRow`，不是计划里的 `WecomMemberDepartmentEntity`（T-01）。
  - 预览明细多两种动作 `MANUAL`、`WOULD_DISABLE`，明细上限 50 条，前端补了截断提示（T-03、T-08）。
- 评审时需决定的事项：
  - 上述前两条收紧是否接受；接受的话 Proposal AC-04 的文字需要同步修订。
  - 首次同步之前，定时任务每 10 分钟失败一次直到管理员确认过一次。可以接受，也可以改成静默跳过；任务框架没有「跳过并带说明」的状态。
  - `last_seen_at` 维持现在的含义，还是改成每轮都刷新（每 10 分钟多写一百多行）。
  - 遗留临时账号 `zcodewalk01`、`zcodewalk02` 是否保留（来自 REQ-f2d8aa4f 的走查）。
- 部署后由需求发起人做的事：在系统配置 `wecom.login` 分组填 `agentId` 和 `redirectUrl`（`https://<WorkHub 域名>/login/wecom`），在企微后台把 WorkHub 域名加进可信域名；在账号管理点「同步企微通讯录」，核对预览后点「确认执行」。按 2026-12-18 的预览，首轮会新建 67 个账号、建议关联 3 个（宋阳、邓若飞、喻芳华），这 3 个要在各自的编辑弹窗里点「使用该成员」后保存。

## 5. 确认前准备记录

2026-12-18，规格已起草，尚未确认。此阶段没有修改业务代码、没有创建分支，只做了不依赖确认结论的准备：

- 代码现状：只读探查了登录链路、JWT 与过滤器、账号与角色数据模型、定时任务框架、系统配置、前端登录页与路由守卫，结论见 Design §1。
- 企微接口（用现有 `wecom.approval` 凭据只读探测，临时探测类已删除，输出只有错误码和数量）：`department/simplelist` 72 个部门；`user/list?department_id=1&fetch_child=1` 84 名成员，含姓名、部门、职位、状态；`user/get` 可用；`user/list_id` 返回 48002；`agent/list` 返回空；手机号、邮箱、头像不返回。
- 官方文档核对：Web 登录链接、`auth/getuserinfo` 的 code 一次性且 5 分钟有效、非成员返回 openid；`user/list` 等旧接口对 2022-08-15 之后新增的 IP 停用，当前出口 IP 仍可调用。
- 基线（账号管理优化分支）：后端新增 40 项单测通过，全量 1567 项仅 `PromptTemplateMigrationConsistencyTest` 2 个既有 error；前端 105 项通过，构建通过。

## 6. 现状与迭代日志补记（待入库）

工作台文档以数据库为准，当前 MCP 没有文档写入能力，以下内容待需求发起人评审后入库。

迭代日志（2026-12-18，企微通讯录同步与扫码登录 REQ-1c3cc2f0-3dca-40b7-8c1a-bcea8b1d4bc7，分支 `feature/wecom-contact-login-1c3cc2f0`，开发完成、已自验，已合入 `main` 并推送，未部署）：

- 新增企微通讯录同步：`POST /api/system/users/wecom-sync?dryRun=true|false`（权限 `system:user:manage`）。`dryRun=true` 只返回计划；`false` 在单个事务里把应用可见范围内的部门和在职成员写入本地镜像，给没有账号的成员建号，给离开的成员停用账号，并写审计（操作人 `wecom-sync`，建号 `CREATE`，停用 `STATUS`）。企微 status 为 1 或 4 视为在职。本轮离开人数达到 max(5, 上次在职人数 × 30%) 时全部不停用并警示。
- 新增定时任务 `WECOM_CONTACT_SYNC`（企微通讯录同步，FIXED_DELAY 默认 600000 毫秒，默认启用）。通讯录从没同步过时任务不执行，记为失败并提示先在账号管理里预览确认；没有配置企微凭据时空跑。
- 关联与建号规则：已按 `wecom_userid` 关联的成员不动账号。未关联的在职成员如果恰有一个未关联账号与之对应（昵称同名，或账号名等于成员 userid），记为「建议关联」，由管理员在编辑弹窗里确认，不自动绑定。有同名候选但对应关系不唯一的，不建号，列为「需手工关联」。其余成员自动建号：账号名取 userid（不符合账号名规则的加前缀 `w`，冲突追加 `-2`、`-3`），昵称取企微姓名，启用，角色 `NORMAL_USER`，密码是随机串的哈希，`must_change_password` 为 0。admin 不参与关联、建号和停用。
- 新增三张表（迁移 `V20261218_160000__wecom_contact_sync.sql`）：`sys_wecom_department`、`sys_wecom_member`（`active=0` 表示最近一轮没有返回）、`sys_wecom_member_department`。账号通过 `sys_user.wecom_userid` 关联成员行，部门、职位从成员表查，不复制到 `sys_user`。
- 账号列表 `GET /api/system/users` 响应项新增 `position`、`departmentNames`、`wecomActive`（`ACTIVE` 在职、`LEFT` 离职、`NONE` 未同步到），新增查询参数 `wecomUnlinked=true`（只看未关联且非 admin 的账号）。新增 `GET /api/system/users/{id}/wecom-candidates`（权限 `system:user:update` 或 `manage`）。
- 新增企业微信扫码登录：`GET /api/auth/wecom/status`、`GET /api/auth/wecom/authorize`、`POST /api/auth/wecom/login`，三个接口都不需要登录态。登录成功的收尾与密码登录共用（登录日志、角色与权限、JWT），`mustChangePassword` 为 false。不在应用可见范围、没有账号、已停用、已锁定各有提示；扫码登录不建号、不绑定，内置管理员不能用扫码登录。state 一次性、10 分钟有效，回调地址只取配置。
- 新增配置分组 `wecom.login`：`agentId`（文本）、`redirectUrl`（文本，形如 `https://<WorkHub 域名>/login/wecom`）必填；`corpId`、`secret` 可选，缺省沿用通讯录同步的凭据（`wecom.contact`，没有时 `wecom.approval`）。配置齐全后登录页自动出现「企业微信扫码登录」入口。企微后台需要把 WorkHub 域名加进可信域名。
- 前端：登录页的企业微信入口和回调页 `/login/wecom`；账号管理页的「部门」「职位」「企微」三列、「仅看未关联企微」、「同步企微通讯录」按钮和预览弹窗、编辑弹窗里的候选成员一键关联。
- 首次同步（待需求发起人执行）：2026-12-18 的预览为部门 72 个、在职成员 84 人，自动建号 67 个、建议关联 3 个、停用 0 个。纯数字的 userid 建出的账号名是 `w` 加 userid。
- 未处理：真实同步落库、真实扫码登录、已关联账号的部门职位展示、编辑弹窗的候选关联都要部署后验证；`PromptTemplateMigrationConsistencyTest` 在 `main` 上既有的 2 个 error。
