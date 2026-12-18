# Tasks：账号管理优化（REQ-f2d8aa4f-703d-4775-b295-75de6b6ca1ff）

> 归档副本：2026-12-18 随代码合入 `main`。关联 [Proposal v1.0](proposal.md) 与 [Design v1.0](design.md)。正式规格以工作台文档库（数据库）为准；状态不凭 AI 自述改为「已完成」。

## 1. 元信息

- 需求名称与编码：账号管理优化（REQ-f2d8aa4f-703d-4775-b295-75de6b6ca1ff）
- 涉及仓库与功能域：`workhub-server`（账号管理后端、企微通讯录客户端）；`workhub-web`（账号管理页）
- 所属项目或业务线：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（契约见 Design §3）
- 研发分支：两仓库同名 `feature/account-management-f2d8aa4f`，已自 `main`（后端 1722f9d1、前端 94d21dd）拉出，代码在独立工作树 `~/.zcode/worktrees/account-f2d8aa4f/workhub-server` 与 `~/.zcode/worktrees/account-f2d8aa4f/workhub-web`。2026-12-18 已提交并合入 `main`（见 §4 合入记录）。走查期间 `main` 各前进 1 个提交（后端 ccc9d306、前端 fa27e19，均为 REQ-12f7aadf 的 MCP 个人令牌改动），与本次改动文件不重叠。web 工作树里没有 `node_modules`（走查时临时建的符号链接已移除，避免被误提交），在其中跑前端测试或构建前先执行 `ln -s /Users/aslight/Documents/workspace/IDEAWorkspace/workhub-web/node_modules node_modules`。
- 任务计划状态：T-01~T-08 已实施并完成自验，已合入 main 并推送，待需求发起人评审；未部署。
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 复制降级与时间格式化（前端） | 统一确认 | 与 T-03~T-06 的后端部分并行 | Design §2、AC-02、AC-03 | 已实施，自验通过，待评审 |
| T-02 | 列表分页（后端 + 前端） | 统一确认 | 与 T-04~T-06 并行 | Design §3.1、AC-06 | 已实施，自验通过，待评审 |
| T-03 | 管理员修改密码（后端 + 前端） | 统一确认 | 与 T-02、T-04~T-06 并行 | Design §3.2、AC-01 | 已实施，自验通过，待评审 |
| T-04 | 账号变更审计写入字段级前后值（后端） | 统一确认 | 与 T-02、T-03、T-06 并行 | Design §3.4、AC-04、AC-07 | 已实施，自验通过，待评审 |
| T-05 | 账号历史查询与历史弹窗（后端 + 前端） | T-04 | 后端查询部分可先做 | Design §3.3、AC-04 | 已实施，自验通过，待评审 |
| T-06 | 企微 userid 解析接口与通讯录客户端（后端） | 统一确认 | 与 T-02~T-05 并行 | Design §3.5、AC-05 | 已实施，自验通过，真实调用已打通到「未匹配」，待评审 |
| T-07 | 企微同步按钮与新建自动关联（前端） | T-06 | — | Design §3.5、AC-05 | 已实施，自验通过，待评审；同步回填未验证 |
| T-08 | 回归验证、文档补记与证据回填 | T-01~T-07 | — | AC-01~AC-07 | 回归已执行，证据已回填，待评审 |

执行顺序：T-01 → T-02 → T-03 → T-04 → T-05 → T-06 → T-07 → T-08，在同一分支上串行进行。`UserManagementView.vue`、`api/system.ts`、`types/system.ts` 被 T-01、T-02、T-03、T-05、T-07 共同修改，`UserManagementService.java`、`SysUserMapper.java` 被 T-02、T-03、T-04、T-06 共同修改，由同一执行人按上述顺序落地，不并行写入。无数据库对象和外部环境的写入。

## 3. 任务明细

### T-01：复制降级与时间格式化

- 描述与目标：一次性密码弹窗的「复制」在非安全上下文下可用且失败有提示；「最后登录」不带 `T`。
- 输入：Design §2；`UserManagementView.vue:185`、`:239`；`AppLayout.vue:298` 的 `copyTextToClipboard` 做法。
- 输出：新增 `src/views/system/userManagement.ts`（`copyTextToClipboard`、`formatDateTime`、请求错误文案提取）；`UserManagementView.vue` 改用上述函数；新增 `tests/account-management.test.mjs`。
- 前置依赖：统一确认。
- 允许修改范围：`workhub-web` 的 `src/views/system/UserManagementView.vue`、`src/views/system/userManagement.ts`、`tests/account-management.test.mjs`。
- 明确不修改范围：其他页面的复制函数；「权限审计」页。
- 计划验证方式：单测覆盖「没有 Clipboard API 时走降级」「降级失败时抛错」「格式化去掉 T、秒级截断、空值返回 `-`」；页面用局域网 IP 访问验证粘贴内容。

验收条件：

- [x] 条件 1：`navigator.clipboard` 不存在时，调用降级路径后返回成功并提示「一次性密码已复制」。
- [x] 条件 2：两条路径都不可用时提示「复制失败，请手动复制」，控制台有错误，不出现未处理的 Promise 拒绝。（控制台输出未单独查看）
- [x] 条件 3：`2026-12-18T10:30:00` 显示为 `2026-12-18 10:30:00`；空值显示 `-`。
- [ ] 条件 4：点击一次性密码输入框时全选文本，复制按钮不可用时可用快捷键手动复制。（仅代码核对，见下）

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`src/views/system/userManagement.ts`（`copyTextToClipboard`、`formatDateTime`、`requestMessage`，另含 T-03、T-07 用到的 `passwordChangeError`、`wecomLinkNotice`、`wecomLinkFailure`）；`tests/account-management.test.mjs` 8 项通过。
- 条件 1、2 的页面证据：经 `http://10.10.20.116:9091` 访问（`window.isSecureContext=false`、`navigator.clipboard` 不存在，与出问题的访问方式一致）。重置临时账号密码后点「复制」：文档有焦点时提示「一次性密码已复制」，`pbpaste` 读到的 12 位内容与弹窗一致；文档无焦点时 `document.execCommand('copy')` 返回 false，提示「复制失败，请手动复制」，弹窗保留供手动复制。
- 条件 3：单测通过；页面「最后登录」与历史弹窗时间列显示为 `2026-12-18 14:34:40` 形式，空值显示 `-`。
- 条件 4 未在页面验证：一次性密码输入框的 `@click` 调用 `select()`。嵌入式浏览器的真实点击没有落到页面元素，选区无法取证。
- 走查副作用：验证复制时系统剪贴板被一次性密码覆盖。

### T-02：列表分页

- 描述与目标：列表接口按页返回，页面提供分页控件。
- 输入：Design §3.1；`AgentController` 的 `page/pageSize` 用法；`ProjectListView.vue` 的 `el-pagination` 写法。
- 输出：后端 `SysUserMapper.count/findPage`、`SysUserRoleMapper.findRoleCodesByUserIds`、`UserManagementService.list`、`UserManagementController.list`；前端 `fetchSystemUsers` 返回 `PageResponse<SysUser>`、页面分页状态与控件；`UserManagementServiceTest`。
- 前置依赖：统一确认。
- 允许修改范围：上述后端 4 个文件与新增测试；前端 `UserManagementView.vue`、`api/system.ts`。
- 明确不修改范围：`SysUserResponse` 字段；其他调用 `SysUserMapper` 的服务。
- 计划验证方式：单测断言 `page/pageSize` 换算为 `offset/limit`、越界取边界、总数与角色批量查询参数；页面核对翻页、改每页条数、改筛选回到第 1 页、增改后停留当前页。

验收条件：

- [x] 条件 1：`page=2,pageSize=10` 时查询 `OFFSET 10 LIMIT 10`，`total` 等于筛选总数。
- [x] 条件 2：`pageSize=0`、`pageSize=500`、`page=0` 分别按 1、100、1 处理。
- [x] 条件 3：某页为空时 `items` 为空数组且 `total` 不变。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`SysUserMapper.count/findPage`（`ORDER BY id ASC`，`LIMIT #{limit} OFFSET #{offset}`），移除 `findAll`；`SysUserRoleMapper.findRoleCodesByUserIds`；新增 `SysPageResponse<T>`（service 层不能依赖 controller 模块的 `PageResponse`）；`UserManagementService.list` 与控制器的 `page`（默认 1）、`pageSize`（默认 20，上限 100）。
- 条件 1~3：`UserManagementServiceTest.listQueriesTheRequestedPageAndLoadsRoleCodesInOneBatch`、`listNormalizesPageAndPageSizeAndKeepsTotalForEmptyPage` 通过（`page=3,pageSize=10` → `offset=20,limit=10`、`total=25`；`pageSize=0/500`、`page=0` 分别按 1/100/1 处理；越界页 `items` 为空且 `total` 不变；角色编码一次批量查询）。`UserAccountMapperSqlTest.listPagingCountsAndSlicesByTheSameFilters` 在 H2（MySQL 模式）验证了 SQL 本身。
- 页面（AC-06）：分页控件可用（每页 10/20/50/100），改筛选回第 1 页。「增改后停留当前页」未专门取证。
- 偏差：列表接口返回由数组改为 `{total, items}`，属不兼容变更。后端只有 `UserManagementController` 调用 `list`，前端只有账号管理页调用 `fetchSystemUsers`，没有其他调用方。
- 遗留现象：分页控件文案为英文（Element Plus 未配置中文 locale），是全局既有现象，本次未处理。

### T-03：管理员修改密码

- 描述与目标：列表新增「修改密码」，管理员为指定账号设置新密码。
- 输入：Design §3.2；`AuthService.changePassword` 的长度规则；`PasswordGenerator`、`SysUserMapper.updatePassword`。
- 输出：`SysUserPasswordRequest` 模型、`UserManagementService.changePassword`、`UserManagementController` 新端点；前端 `updateSystemUserPassword`、修改密码弹窗（新密码、确认新密码、「首次登录须修改密码」勾选）；操作列加入「修改密码」；单测。
- 前置依赖：统一确认。
- 允许修改范围：上述后端文件与测试；前端 `UserManagementView.vue`、`userManagement.ts`、`api/system.ts`、`types/system.ts`、测试文件。
- 明确不修改范围：`AuthController`、本人改密逻辑、权限数据。
- 计划验证方式：单测断言长度校验、`mustChangePassword` 缺省为 true、写入使用编码后的哈希、审计内容不含密码；页面核对两次不一致被拦截、保存后用新密码登录。

验收条件：

- [x] 条件 1：新密码少于 8 位返回「新密码至少 8 位」，不调用 `updatePassword`，不写审计。
- [x] 条件 2：保存后 `updatePassword` 的参数为 BCrypt 哈希与勾选值，审计 `action_type=UPDATE_PASSWORD` 且不含明文。
- [x] 条件 3：两次输入不一致时前端拦截，不发请求。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 产物：`SysUserPasswordRequest`；`UserManagementService.changePassword`；`POST /api/system/users/{id}/password`（权限 `system:user:reset-password` 或 `system:user:manage`）；前端 `updateSystemUserPassword`、修改密码弹窗；操作列新增「修改密码」。
- 条件 1：单测 `changePasswordAppliesLengthRuleAndDefaultsToForcedChange` 通过；页面输入少于 8 位被拦截。
- 条件 2：单测断言 `updatePassword(7L, "hashed-new", true)`，取消勾选时为 `false`；审计 `action_type=UPDATE_PASSWORD`、`after_snapshot=管理员修改账号密码`，不含密码。运行库实际记录的 `after_snapshot` 为「管理员修改账号密码***」（被既有遮盖规则改写），同样不含明文。
- 条件 3：单测 `passwordChangeError` 与页面拦截（提示「两次输入的新密码不一致」）均通过，未发请求。
- 页面（AC-01）：保存后用新密码调用登录接口成功并返回 `mustChangePassword: true`，旧密码返回「用户名或密码错误」。

### T-04：账号变更审计写入字段级前后值

- 描述与目标：创建、编辑、启停、改角色、本人改昵称的审计带上 Design §3.4 约定的前后值；无变化的编辑不写审计。
- 输入：Design §3.4；`UserManagementService` 各写方法；`AuthService.updateProfile`。
- 输出：`UserManagementService` 内的快照构建与变更比较；`update`、`updateStatus`、`updateRoles`、`updateProfile` 的审计调用调整；单测。
- 前置依赖：统一确认。
- 允许修改范围：`UserManagementService.java`、`AuthService.java`、新增或扩展的服务测试。
- 明确不修改范围：`SystemAuditService` 的遮盖规则；`sys_operation_log` 结构；存量数据。
- 计划验证方式：单测用 `ArgumentCaptor` 断言每种动作的 `before/after` 文本、无变化时不调用审计与 UPDATE、状态与角色未变化时不写。

验收条件：

- [x] 条件 1：只改邮箱时 `before_snapshot=邮箱=旧`、`after_snapshot=邮箱=新`；同一次改邮箱和状态时两行顺序一致。
- [x] 条件 2：保存时所有追踪字段都没变，则不调用 `userMapper.update` 和审计。
- [x] 条件 3：`CREATE` 的 `after_snapshot` 含 5 个初始字段，`before_snapshot` 为空。（偏差：实际 6 个字段，见下）

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 条件 1：单测 `updateRecordsOnlyChangedFields`（`邮箱=old@corp.com`、`状态=启用` → `邮箱=new@corp.com`、`状态=停用`，两行顺序一致）；页面走查改昵称和手机号，运行库记录 `before=昵称=走查临时账号⏎手机号=空`、`after=昵称=走查临时账号2⏎手机号=138****8000`。
- 条件 2：单测 `updateWithoutChangesWritesNothing`；页面无变化保存后历史里没有新增记录（AC-07）。
- 条件 3 的偏差：`CREATE` 的 `after_snapshot` 实际为 6 个字段（昵称、邮箱、手机号、企业微信用户 ID、头像、状态），比设计多「头像」；`before_snapshot` 为空。
- 其他：`updateStatus`、`updateRoles`、`AuthService.updateProfile` 无变化时不写库、不写审计（`statusChangeRecordsTheTransition`、`unchangedStatusIsIgnoredAndBuiltInAdminIsStillProtected`、`roleChangeRecordsBeforeAndAfterAndUnchangedSetIsIgnored`）；状态按原始值比较、只在展示时转成启用/停用（`statusIsComparedByRawValueAndOnlyLabelledForDisplay`）。

### T-05：账号历史查询与历史弹窗

- 描述与目标：按账号聚合登录与操作记录，分页、可筛选，展示字段级前后值。
- 输入：Design §3.3；`SysAuditMapper`、`SysUserMapper.findById`。
- 输出：`SysAuditMapper.findUserHistory/countUserHistory`、行记录 `SysUserHistoryRow`、响应 `SysUserHistoryResponse`、`UserHistoryService`、控制器端点；前端 `fetchSystemUserHistory`、类型、历史弹窗（筛选、表格、分页）；单测。
- 前置依赖：T-04（新记录的前后值格式）。
- 允许修改范围：上述后端文件与测试；前端 `UserManagementView.vue`、`api/system.ts`、`types/system.ts`、测试文件。
- 明确不修改范围：`AuditLogView.vue`；`findLoginLogs`、`findOperationLogs` 既有查询。
- 计划验证方式：单测断言分类到查询条件的映射、非法分类 400、分页参数、标题映射、前后值配对、存量描述回退；页面核对倒序、筛选、翻页、登录失败原因与 User-Agent 提示。

验收条件：

- [x] 条件 1：`category=STATUS` 时只查操作日志分支且 `action_type='STATUS'`；`ALL` 时两个分支都包含。
- [x] 条件 2：`before=状态=启用`、`after=状态=停用` 解析为一条 `changes`；`after_snapshot=更新账号 zhangsan`（无等号）时 `changes` 为空且 `description` 为原文。
- [x] 条件 3：账号不存在时返回「账号不存在」；`category=ABC` 返回 400。

状态及真实结果：已实施，自验通过，待评审（2026-12-18）。

- 条件 1：`UserHistoryServiceTest.categoryDecidesWhichLogsAreQueried`、`UserAccountMapperSqlTest.historyMergesBothLogsNewestFirstAndFiltersByCategory`（H2）通过。
- 条件 2：`UserHistoryServiceTest.snapshotsArePairedIntoFieldChanges`、`legacyDescriptionsAndLoginFailuresFallBackToDescription` 通过；页面 admin 历史里存量记录「修改账号信息 / 更新账号 admin」按描述展示。
- 条件 3：`UserHistoryServiceTest.missingAccountAndUnknownCategoryAreRejected` 通过。
- 页面（AC-04）：admin 历史 140 条 14 页，第 2 页与第 14 页加载正常；「登录 / 账号信息 / 状态 / 角色 / 密码」筛选可用；登录记录显示失败原因或「MCP OAuth 授权登录成功」等说明。
- 未验证：IP 列的 User-Agent 悬停提示只做了代码核对。
- 偏差：密码类记录的「内容」列固定显示 `-`。审计遮盖规则会把含「密码」的描述改写成 `***`，展示原文没有意义（`passwordRecordsRelyOnTitleBecauseAuditMasksTheDescription`）。

### T-06：企微 userid 解析接口与通讯录客户端

- 描述与目标：按手机号/邮箱解析企微 userid，包含格式校验、凭据读取、匹配顺序、占用校验和错误文案。
- 输入：Design §3.5；`WecomApprovalClient` 与 `WecomApprovalClientTest` 的做法；`SysConfigService.findPlainValue/requireSecretValue`。
- 输出：`integration/wecom/WecomContactClient`、`service/system/WecomUserLinkService`、`WecomLinkRequest`/`WecomLinkResponse`、`SysUserMapper.findByWecomUserid`、控制器端点；创建与编辑中的 userid 占用校验；`WecomContactClientTest`、`WecomUserLinkServiceTest`。
- 前置依赖：统一确认。
- 允许修改范围：上述新增文件；`UserManagementController.java`、`UserManagementService.java`（仅占用校验与依赖注入）、`SysUserMapper.java`。
- 明确不修改范围：`WecomApprovalClient` 及审批相关代码；`SysConfigService`；系统配置数据。
- 计划验证方式：`HttpClient` 打桩的单测断言令牌缓存与过期重试、两个接口的请求体、未匹配两种形态、错误码到文案的映射、匹配顺序与调用次数、格式校验不调企微、未配置提示、占用校验；真实企微调用需管理员先配置 `wecom.contact`，本轮不计划执行。

验收条件：

- [x] 条件 1：手机号命中时只调用 `user/getuserid` 一次；手机号为空时依次调用企业邮箱、个人邮箱。
- [x] 条件 2：`errcode=0` 且 `userid` 为空时返回 `NOT_FOUND`；`errcode=60020` 返回「可信 IP」文案；`errcode=42001` 时刷新令牌后重试一次。
- [x] 条件 3：手机号格式不合规时返回 400 且不发起任何 HTTP 请求；未配置时返回「未配置企微通讯录凭据」。
- [x] 条件 4：创建账号时填入已被其他账号占用的 userid，返回 400 并带上对方用户名。

状态及真实结果：已实施，自验通过，真实企微调用已打通到「未匹配」，待评审（2026-12-18）。

- 条件 1：`WecomUserLinkServiceTest.mobileMatchStopsAfterOneCall`、`emailFallsBackFromEnterpriseToPersonalMailbox` 通过。
- 条件 2：`WecomContactClientTest.emailLookupSendsMailboxTypeAndBlankUseridMeansNotMatched`、`errorCodesBecomeAdminFacingMessages`、`expiredTokenIsRefreshedOnce` 通过。
- 条件 3：`WecomUserLinkServiceTest.malformedInputsAreRejectedBeforeAnyWecomCall`、`missingOrPlainTextCredentialIsReportedAsNotConfigured` 通过。
- 条件 4：`WecomUserLinkServiceTest.useridTakenByAnotherAccountIsRejectedButOwnUseridPasses`、`UserManagementServiceTest.createStopsWhenWecomUseridIsTakenByAnotherAccount` 通过；页面编辑账号填入已被占用的 `20163` 返回「企业微信用户 20163 已关联账号 cairui」。
- 页面（AC-05）：点「同步」未填手机号和邮箱时提示「请先填写手机号或邮箱」且不发请求。
- 凭据来源的调整：需求发起人指出企微凭据已经配置在 `wecom.approval` 分组。凭据读取改为先读 `wecom.contact`，没有则沿用 `wecom.approval`，不再要求新增配置（单测 `approvalCredentialIsReusedWhenTheContactGroupIsNotConfigured`、`contactGroupTakesPrecedenceAndTheApprovalGroupIsNotRead`）。这与 Design §3.5「独立配置」有偏差，见 §4。
- 真实企微调用（2026-12-18 14:57、15:02，从工作树启动后端，在页面点「同步」，号码为测试用的 13800138000）：
  - 第一次返回 `errcode=46004`，被当成未知错误提示「企微返回错误码 46004」。对照企微全局错误码，46004 是「用户不存在」（手机号或邮箱不在企业通讯录中），已在客户端按未匹配处理（单测 `mobileOrEmailOutsideTheAddressBookIsNotMatchedRatherThanAnError`）。
  - 第二次页面提示「未找到匹配的企业微信成员，请核对手机号或邮箱」，输入框保持为空。
  - 结论：用现有凭据取令牌、通过可信 IP 校验、调用接口都正常。
- 未验证：匹配成功后的回填。运行库现有 20 个真实账号都没有填手机号和邮箱，没有可用的匹配依据，见 T-07 条件 1。
- 剩余风险：企微对该接口按出错次数封禁（超过企业人数 20% 时当天不可调用），查无此人（46004）也计入出错，批量录入错误手机号可能触发。

### T-07：企微同步按钮与新建自动关联

- 描述与目标：账号弹窗的企业微信用户 ID 旁增加「同步」；新建保存时未填写则先解析再保存，并提示结果。
- 输入：Design §3.5、§6 第 2、3 点；T-06 的接口。
- 输出：`resolveWecomUserLink` API 与类型；`UserManagementView.vue` 的同步按钮、新建保存前的解析编排、一次性密码弹窗内的关联结果提示；单测（提示文案）。
- 前置依赖：T-06。
- 允许修改范围：前端 `UserManagementView.vue`、`userManagement.ts`、`api/system.ts`、`types/system.ts`、测试文件。
- 明确不修改范围：后端创建、编辑接口的语义。
- 计划验证方式：单测断言四种结果的提示文案；页面核对同步回填后保存生效、未匹配与未配置的提示、解析失败时账号仍创建成功。

验收条件：

- [ ] 条件 1：点「同步」后输入框被回填为解析结果，未保存前列表数据不变。（未验证，见下）
- [x] 条件 2：新建时未填 userid 且解析失败（含 400），账号仍创建成功并弹出一次性密码，弹窗内显示关联未完成的原因。
- [ ] 条件 3：新建时手工填写了 userid，不调用解析接口。（仅代码核对，见下）

状态及真实结果：已实施，自验通过，待评审（2026-12-18）；条件 1、3 未在页面验证。

- 条件 2 的页面证据：新建账号（手机号 13900139000、未填 userid）提示「账号已创建」，账号已写入；一次性密码弹窗内显示警告「企业微信自动关联未完成：未配置企微通讯录凭据…」，只发出一次解析请求。
- 条件 3 仅代码核对：`form.wecomUserid` 非空时不调用 `autoLinkWecomUser`。
- 条件 1 未验证：企微调用已打通，但现有 20 个真实账号都没有填手机号和邮箱，没有可用的匹配依据。新建账号填了真实手机号或邮箱后才能验证。
- 单测 `account-management.test.mjs` 覆盖已匹配、未匹配、跳过、解析失败四种提示文案（`wecomLinkNotice`、`wecomLinkFailure`）。

### T-08：回归验证、文档补记与证据回填

- 描述与目标：整体回归并记录证据。
- 输入：T-01~T-07 的产物；本仓库代码审查方法。
- 输出：后端定向单测与相关模块全量单测结果、前端单测与 `npm run build` 输出、页面走查记录（如获授权启动本机前后端）；Tasks 各任务的真实结果；工作台现状与迭代日志补记（待入库）。
- 前置依赖：T-01~T-07。
- 允许修改范围：本文件；文档补记内容。
- 明确不修改范围：未授权时不启动应用、不部署、不提交或推送。
- 计划验证方式：

  ```sh
  mvn -o -pl workhub-service -am -Dtest='UserManagementServiceTest,UserHistoryServiceTest,WecomContactClientTest,WecomUserLinkServiceTest' -Dsurefire.failIfNoSpecifiedTests=false test
  /opt/homebrew/opt/node@22/bin/node --test tests/*.test.mjs
  npm run build
  git diff --check
  ```

验收条件：

- [x] 条件 1：新增单测全部通过；`AuthServiceAvatarTest`、`WecomApprovalClientTest` 等相邻测试不受影响。
- [x] 条件 2：前端单测与构建通过，类型检查无错误。
- [x] 条件 3：AC-01~AC-07 逐条有证据或明确标注未验证及原因。

状态及真实结果：回归已执行，证据已回填，待评审（2026-12-18）。

- 后端：新增 40 项全部通过（`UserManagementServiceTest` 13、`UserHistoryServiceTest` 6、`WecomUserLinkServiceTest` 10、`UserAccountMapperSqlTest` 3、`WecomContactClientTest` 8）。全量 reactor（`mvn -o -Dmaven.test.failure.ignore=true test`，最后一次在凭据回退和 46004 映射之后重跑，2026-12-18 15:05，BUILD SUCCESS）共 1567 项：2 个 error、19 项跳过（mcp-server 100、service 1356、controller 80、bootstrap 31）。2 个 error 来自 `PromptTemplateMigrationConsistencyTest`，在 `main` 1722f9d1 上同样失败，与本次无关，未处理。相邻的 `WecomApprovalClientTest`（8 项）、`AuthServiceAvatarTest`（5 项）通过。
- 前端：`node --test tests/*.test.mjs` 105 项通过（既有 97 + 新增 8）；`npm run build` 通过；两仓库 `git diff --check` 无输出。
- 页面走查（2026-12-18，从工作树启动后端 8080 与 Vite 9091，共两轮，均已停止）：AC-01~AC-06 的证据见各任务。AC-05 用现有 `wecom.approval` 凭据打通到「未匹配」，匹配成功路径因没有账号填了手机号或邮箱而未验证；AC-07 见 T-04。
- 运行库核对：`sys_login_log(user_name, occurred_at)`、`sys_operation_log(target_type, target_id)` 已有索引，历史查询不需要新增索引或迁移；本次没有数据库结构变更。
- 走查遗留（运行库 10.10.116.32:3306/workhub 与开发环境共用，需人工处理）：临时账号 `zcodewalk01`（id 293，已停用，角色 NORMAL_USER，密码已被重置为一次性密码）、`zcodewalk02`（id 294，已停用）；admin 的若干登录日志和上述账号的操作日志；系统剪贴板内容被一次性密码覆盖。没有删除账号的接口。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01→T-03；AC-02、AC-03→T-01；AC-04→T-04、T-05；AC-05→T-06、T-07；AC-06→T-02；AC-07→T-02、T-04、T-08。
- Design 接口/数据/非功能约束是否均有承接：§3.1→T-02；§3.2→T-03；§3.3→T-05；§3.4→T-04；§3.5→T-06、T-07；§3.6 的唯一键兜底→T-06；§4→T-06（日志与校验）、T-08（回归）。
- 未覆盖项及原因：真实企微的匹配成功路径未覆盖，原因是现有账号都没有填手机号和邮箱；未匹配路径已用现有的 `wecom.approval` 凭据实际调用验证（T-06）。Design §6 第 5 点的既有问题未列入任务，原因是默认不在本次范围。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-08 产出补记内容，见 §6；工作台文档写入能力当前 MCP 未提供，补记先保存在本文件。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.0](proposal.md)、[Design v1.0](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-18，需求发起人在当前会话对 Proposal、Design、Tasks v1.0 回复「都可以做了」，按规格默认值统一确认并开始实施。确认的默认值：验证含本机启动前后端页面走查；「修改密码」为管理员代设并保留「首次登录须修改密码」勾选（默认勾选）；企微凭据用独立配置 `wecom.contact`；编辑弹窗绕过状态校验的既有问题本次不处理。未授权提交、推送、部署或修改系统配置数据。
- 合入记录（2026-12-18，需求发起人指示「合并到main，并且push」）：两个仓库各一个功能提交加一个合并提交，已推送到 `origin/main`。后端 `workhub-server`：功能提交 `cf2d87b5`（分支 `feature/account-management-f2d8aa4f`），合并提交 `48e7ec54`「merge: 合入 账号管理优化（REQ-f2d8aa4f）」。前端 `workhub-web`：功能提交 `5336f49`，合并提交 `6a4ea0d`。与 REQ-1c3cc2f0 一起合入，推送前在合并结果上重新回归（结果见 REQ-1c3cc2f0 的 Tasks T-09）。未部署。
- 实施后的偏差汇总：列表接口返回结构由数组改为 `{total, items}`（T-02）；`CREATE` 快照多「头像」字段（T-04）；密码类历史记录不展示内容（T-05）；操作列因按钮增多加宽到 330px 并用 8px 间距的容器包裹（T-03、T-05、T-07）；企微凭据不再只认 `wecom.contact`，没有时沿用 `wecom.approval`（T-06，与 Design §3.5 和确认默认值「独立配置」不同，起因是需求发起人指出凭据已配置）；企微 `errcode=46004` 按未匹配处理（T-06，Design 未约定未匹配的错误码形态）。
- 评审时需决定的事项：遗留临时账号 `zcodewalk01`、`zcodewalk02` 是否保留；是否另行处理分页控件英文文案与 Design §6 第 5 点的既有问题；企微凭据回退到 `wecom.approval` 是否接受，接受的话 Design §3.5 需同步修订；匹配成功路径待有账号填了手机号或邮箱后补验。

## 5. 确认前准备记录

2026-12-18，规格已提交需求发起人确认，尚未收到答复。此阶段没有修改业务代码、没有创建分支，只做了不依赖确认结论的准备：

- 后端基线：`mvn -o -q -pl workhub-service -am -Dtest='WecomApprovalClientTest,AuthServiceAvatarTest' -Dsurefire.failIfNoSpecifiedTests=false test` 退出码 0（Mockito 自行挂载，仅有告警）。
- 前端基线：Node 22.22.0 下 `node --test tests/*.test.mjs` 97 项全部通过；`npm run build` 通过，产物在已忽略的 `dist/`，工作区保持干净。
- 账号历史 SQL：登录日志与操作日志 `UNION ALL` 派生表分页查询及同条件 `COUNT` 已在运行库只读执行通过（`NULL` 与 `TEXT` 列合并、按派生列排序、`LIMIT/OFFSET`）。MCP 只读守卫会按整词拦截 `UPDATE`、`CREATE` 等字面量，核对含这些动作名的查询时要避开。
- 复制问题的补充：运行库里 admin 最近的登录 IP 都是 `127.0.0.1`（本机经 Vite 代理访问），无法据此判断出问题的访问来源。除「HTTP + IP 不是安全上下文」外，嵌入式浏览器拒绝剪贴板授权也会造成同样的静默失败；降级加失败提示两种情况都覆盖，并让密码输入框点击全选以便手动复制。

## 6. 现状与迭代日志补记（待入库）

工作台文档以数据库为准，当前 MCP 没有文档写入能力，以下内容待需求发起人评审后入库。

迭代日志（2026-12-18，账号管理优化 REQ-f2d8aa4f-703d-4775-b295-75de6b6ca1ff，分支 `feature/account-management-f2d8aa4f`，开发完成、已自验，已合入 `main` 并推送，未部署）：

- 账号管理列表改为分页：`GET /api/system/users` 新增 `page`（默认 1）、`pageSize`（默认 20，上限 100），返回 `{total, items}`，原数组返回不再保留。
- 新增管理员代设密码：`POST /api/system/users/{id}/password`，请求体 `{newPassword, mustChangePassword}`，密码至少 8 位，`mustChangePassword` 缺省为 true；权限 `system:user:reset-password` 或 `system:user:manage`；审计动作 `UPDATE_PASSWORD`。
- 新增账号历史：`GET /api/system/users/{id}/history?category=ALL|LOGIN|PROFILE|STATUS|ROLE|PASSWORD|OTHER&page=&pageSize=`，合并登录日志（按账号名）与操作日志（`SYS_USER` 目标）；权限 `system:user:view` 或 `system:user:manage`。
- 账号审计快照改为「字段名=值」多行文本：`CREATE`、`UPDATE`、`STATUS`、`ASSIGN_ROLE`、`UPDATE_PROFILE`；编辑、启停、改角色、改昵称没有实际变化时不写库、不写审计。存量记录仍是旧的描述文本，历史弹窗按描述展示。
- 企微通讯录解析：`POST /api/system/users/wecom-link/resolve`，请求体 `{userId, mobile, email}`，返回 `{status: LINKED|NOT_FOUND|SKIPPED, userid, message}`；按手机号、企业邮箱、个人邮箱依次匹配。凭据先取系统配置分组 `wecom.contact`（`corpId` 文本、`secret` 敏感值），没有配置时沿用企微审批同步的 `wecom.approval`，当前环境靠后者即可工作。前提：所用应用具有成员查看权限，服务器出口 IP 在企微可信 IP 内。企微对「查无此人」返回 `errcode=46004`，按未匹配提示；查无此人也计入企微的出错次数，出错过多当天不可调用。创建和编辑账号时会校验企业微信用户 ID 未被其他账号占用。
- 账号管理页：操作列为「编辑 / 角色 / 修改密码 / 重置密码 / 历史 / 停用或启用」；编辑弹窗的企业微信用户 ID 旁有「同步」；新建账号未填企业微信用户 ID 时自动按手机号或邮箱关联，结果在一次性密码弹窗内提示；一次性密码的「复制」在 HTTP 加 IP 访问时走降级复制，失败有提示；「最后登录」按 `yyyy-MM-dd HH:mm:ss` 展示。
- 数据库：无结构变更，历史查询用到现有索引 `idx_sys_login_log_user_time`、`idx_sys_operation_log_target`。
- 未处理：分页控件英文文案（全局既有）；编辑弹窗的状态下拉可直接改状态，绕过 `updateStatus` 对内置管理员和最后一个超管的保护及 `system:user:status` 权限（既有问题，本次范围外，见 Design §6 第 5 点）；`PromptTemplateMigrationConsistencyTest` 在 `main` 上既有的 2 个 error。
