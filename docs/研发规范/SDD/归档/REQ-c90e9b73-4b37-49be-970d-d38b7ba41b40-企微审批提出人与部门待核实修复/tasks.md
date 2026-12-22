# Tasks：企微审批提出人与部门待核实修复（REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：企微审批提出人与部门待核实修复（REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40）
- 涉及仓库与功能域：`workhub-server`（`workhub-service` 的企微审批取名、审批单同步、已收录需求回填；`workhub-dao` 的两个 Mapper）；`workhub-web` 不改
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（没有接口新增，只有内部方法签名和 SQL；实施中的一处 SQL 落点调整见 §5，不改范围和验收）
- 研发分支：`workhub-server` 的 `fix/wecom-approval-applicant-c90e9b73`，2026-12-22 15:21 在独立工作树 `/Users/aslight/.zcode/worktrees/wecom-approval-applicant-c90e9b73/workhub-server` 里自 `main`（12a87113，=`origin/main`）创建
- 任务计划状态：v1.0 已于 2026-12-22 确认并实施（T-01 到 T-04 都已执行，证据见各任务）；15:54 已提交到分支（cbe5ddbb），15:55 合入本地 `main`（fd02319c），没有推送、没有部署（事实见 §7）
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 取名入口接上企微通讯录：新增 `WecomApprovalDirectory`，`displayName` 增加通讯录查找，5 处调用点改签名；单测 | 统一确认 | — | Design §2「取名」「通讯录缓存」，AC-01、AC-05、AC-06 | 已实施，单测通过，待评审 |
| T-02 | 审批单同步回填：不回退、新增 `updateIdentity`、重读条件、回填张数；单测 | T-01 | — | Design §2「同步写库」「不回退」「重读范围」，AC-02、AC-03、AC-04、AC-08 | 已实施，单测通过，待评审 |
| T-03 | 已收录需求回填：`IntakeService.backfillApprovalIdentity`、四条窄范围 SQL、每轮对账；单测 | T-02 | — | Design §2「对账」「回填需求」，AC-07、AC-08 | 已实施，单测通过，待评审 |
| T-04 | 回归验证、证据回填、迭代日志补记 | T-03 | — | AC-09；AC-10 的核对安排 | 回归已执行，证据已回填，待评审 |

执行顺序：T-01 → T-02 → T-03 → T-04，都在同一个工作树里顺序完成；T-01 到 T-03 都改到了 `WecomApprovalSyncService.java`，按顺序改，没有并行。没有数据库对象的写入（不改表），测试不调真实企微。

## 3. 任务明细

### T-01：取名入口接上企微通讯录

- 描述与目标：让提出人、部门、不在 WorkHub 建过号的审批人，能按企微通讯录显示姓名和部门名称；取不到时与改动前完全一样。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design §2「取名」「通讯录缓存」；`WecomApprovalAccess.java:53-61`；`WecomContactClient.java:75-112`。
- 输出（代码、测试、文档或其他可核实产物）：
  1. 新增 `workhub-service/src/main/java/cn/aslight/workhub/service/intake/WecomApprovalDirectory.java`：`load(Scope)` 调一次 `members()`、一次 `departments()`，建成 userid→姓名、部门 id→名称两张只读表；按凭据的摘要缓存 10 分钟；拉取抛任何异常都按空目录处理并记一条告警，缓存期内不再试。没有名字、或名字超过 128 个字符（两列的长度上限）的不采用。带 `Clock` 的包内构造器供测试用。
  2. `WecomApprovalAccess.displayName(Scope scope, String prefix, String id, String fallback)`：管理员映射 → 通讯录（`user` 按 userid，`department` 按部门 id）→ fallback；id 不合法时直接返回 fallback，不读配置也不读通讯录。
  3. 调用点改签名：`WecomApprovalSyncService.applicant(scope, info, code)`；`WecomApprovalContent.parse`、`stored`、`department` 多一个 `Scope`，由 `WecomApprovalService.load` 和 `WecomApprovalSyncService.content(scope, code, info)` 传进去；`WecomApprovalService.approvers`、`approverName(scope, userid)`（`search` 把 scope 传进来）。`approvers` 里原本对每个审批人都先算一次兜底再丢弃，改成先查 WorkHub 用户、查不到才算，结果不变，少读配置和通讯录。类注释和 `search` 的注释里「不调企微」的说法按新情况改准确。
  4. 测试：新增 `WecomApprovalDirectoryTest`（4 项）、`WecomApprovalAccessTest`（6 项）；`WecomApprovalServiceTest` 加 2 项（共 15 项），`WecomApprovalSearchTest` 加 1 项（共 6 项）；`WecomApprovalAttachmentsTest` 只跟着改了构造 `WecomApprovalAccess` 的写法。
- 前置依赖：统一确认。
- 允许修改范围：上面列出的主类，以及 `workhub-service` 测试目录里 `WecomApproval*` 开头的测试。
- 明确不修改范围：`WecomContactClient`；`WecomContactSyncService` 及通讯录镜像表；`WecomApprovalParser` 的解析逻辑；`WecomApprovalMaterial.apply`；管理员映射的键名和优先级；`workhub-web`；系统配置数据。

验收条件：

- [ ] 条件 1：有映射用映射；没映射且 userid 在通讯录里，用通讯录姓名；都没有时返回 fallback，与改动前逐字相同。（AC-01）
- [ ] 条件 2：`department` 前缀按部门 id 取到部门名称；`user` 前缀按 userid 取姓名。（AC-01）
- [ ] 条件 3：通讯录客户端抛异常（无权限、限流）时 `load` 返回空目录、记一条告警；10 分钟内再调不碰客户端；换了凭据会重新拉。（AC-05）
- [ ] 条件 4：预览和收录拿到的 `summary.applicant`、部门，审批人下拉里的姓名，与同步走同一个入口。（AC-06）
- [ ] 条件 5：通讯录失败时预览、收录、下拉不抛错，结果与改动前相同。（AC-05）

计划验证方式（已执行，结果见下）：

- `mvn -o -pl workhub-service -am test -Dtest='WecomApproval*Test,IntakeServiceTest,IntakeMapperApprovalIdentityTest' -Dsurefire.failIfNoSpecifiedTests=false`，随后 T-04 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-22）。

- 产物：`WecomApprovalDirectory.java`（新增）、`WecomApprovalAccess.java`、`WecomApprovalContent.java`、`WecomApprovalService.java`、`WecomApprovalSyncService.java`；测试 `WecomApprovalDirectoryTest`、`WecomApprovalAccessTest`（新增），`WecomApprovalServiceTest`、`WecomApprovalSearchTest`、`WecomApprovalAttachmentsTest`。
- 测试（定向一轮 147 项全部通过，其中本任务新增 13 项）：
  - `WecomApprovalAccessTest` 6 项：`prefersTheMappingMaintainedByTheAdmin`（条件 1 的前半）、`doesNotLoadTheDirectoryWhenTheMappingAlreadyAnswers`、`resolvesUsersAndDepartmentsFromTheWecomDirectory`（条件 1 的后半、条件 2）、`keepsTheCallersFallbackWhenNothingMatches`（条件 1 的兜底）、`anInvalidIdNeitherReadsTheConfigNorTheDirectory`、`aDirectoryFailureKeepsTheFallback`（条件 5 的取名入口部分）。
  - `WecomApprovalDirectoryTest` 4 项：`buildsUserAndDepartmentTablesAndCachesThemForTenMinutes`、`aChangedCredentialIsNotServedFromTheCacheOfThePreviousOne`、`aFailedFetchYieldsAnEmptyDirectoryAndIsNotRetriedWithinTheCachePeriod`（条件 3）、`unexpectedFailuresAreSwallowedTheSameWay`。
  - `WecomApprovalServiceTest`：`resolvesApplicantAndDepartmentFromTheWecomDirectoryWhenNoMappingExists`（条件 4：预览是「张三 / 研发部」，收录后两列、动态字段、原文两行是同一个值）、`aDirectoryFailureKeepsPreviewAndImportWorking`（条件 5：预览、收录照常，结果是待核实）。
  - `WecomApprovalSearchTest.approverOptionsFallBackToTheWecomDirectoryNames`（条件 4 的审批人下拉：不在 WorkHub 建过号的人显示通讯录姓名，通讯录里也没有的显示 userid）。
- 没有验证到的：「记一条告警」只做了代码核对，没有断言日志内容。

### T-02：审批单同步回填

- 描述与目标：存量审批单在同步里把提出人、部门解析出来；以后仍是「待核实」的行每天重读；已经解析出的名字不会被改回去。
- 输入：Design §2「同步写库」「不回退」「重读范围」；`WecomApprovalSyncService.fetch`（`:248-335`）、`finish`（`:590-609`）；`WecomApprovalSyncMapper.findRefreshCandidates`（`:105-135`）。
- 输出：
  1. `fetch`：给已有行算提出人、部门时，新值是「待核实」而库里已是具体值就沿用库里的值（`keepResolved`；部门靠新加的 `Stored.withDepartment`）；除详情摘要外再比这两项；「正文没同步完」的分支里这两项也变了时改用 `updateIdentity`，否则仍用 `fillContent`；新分支写 `updateIdentity`、计入「更新」和回填张数。审批详情里申请人 userid 和 name 都为空时记一条告警（带审批编号）。`WecomApprovalParser.UNVERIFIED` 改为包内可见，新增 `WecomApprovalParser.unresolved(String)`。
  2. `WecomApprovalSyncMapper.findRefreshCandidates` 多一个条件：`applicant_name` 等于传入的占位值且 `detail_synced_at` 不晚于 `staleBefore`。新增 `updateIdentity`（写 `applicant_name`、`content_json`、`content_status`，推进 `detail_synced_at`）。
  3. `finish`：有回填时在消息里加「；提出人或部门回填 N 张」。
  4. 测试：`WecomApprovalSyncServiceTest` 加 4 项（共 31 项，另有 T-03 的 1 项），`WecomApprovalSyncMapperTest` 加 2 项（共 13 项）。
- 前置依赖：T-01。
- 允许修改范围：`WecomApprovalSyncService.java`、`WecomApprovalSyncMapper.java`、`WecomApprovalContent.java`（只加 `withDepartment`）、`WecomApprovalParser.java`（只改常量可见性、加 `unresolved`），以及对应的测试。
- 明确不修改范围：`hash(info)` 和 `detail_hash` 列；`insertApproval`、`updateApproval`、`fillContent`、`touchApproval` 四条 SQL；附件下载逻辑；同步预算、限速和租约；同步表结构；`WecomApproval.SyncResult` 等响应模型。

验收条件：

- [ ] 条件 1：详情摘要没变，提出人从「待核实」变成姓名：`applicant_name`、`content_json` 被重写，`detail_synced_at` 前进，`detail_hash` 不变，审批人表的行数和内容不变，计入「更新」。（AC-02）
- [ ] 条件 2：库里已是具体值、这次算出来是「待核实」（通讯录为空或 userid 查不到）：摘要没变时不写；摘要变了走 `updateApproval` 时 `applicant_name` 保持原值。（AC-03）
- [ ] 条件 3：`applicant_name` 为「待核实」且上次读取在一天前的行在重读范围里；不满一天的不在；已解析的不在。（AC-04）
- [ ] 条件 4：本轮有回填时消息含「提出人或部门回填 N 张」，没有时消息与改动前逐字相同。（AC-08）
- [ ] 条件 5：通讯录失败时本轮状态是 SUCCESS，已有行的提出人不变。（AC-05）

计划验证方式（已执行，结果见下）：

- 同 T-01 的定向测试命令；SQL 用 H2（MySQL 模式）跑生产 Mapper 原文。

状态及真实结果：已实施，单测通过，待评审（2026-12-22）。

- 产物：`WecomApprovalSyncService.java`、`WecomApprovalSyncMapper.java`、`WecomApprovalContent.java`（`Stored.withDepartment`）、`WecomApprovalParser.java`（`UNVERIFIED` 包内可见、`unresolved`）；测试 `WecomApprovalSyncServiceTest`、`WecomApprovalSyncMapperTest`。
- 测试：
  - `resolvesApplicantAndDepartmentFromTheDirectoryWhenTheDetailIsUnchanged`：条件 1，并断言消息含「提出人或部门回填 1 张」、下一轮不再读这张单。
  - `neverReplacesAResolvedIdentityWithThePlaceholder`：条件 2 的两种情况（摘要没变只推进读取时间；审批通过后走整行更新，提出人、部门照样保留，且不算回填）。
  - `rereadsUnresolvedApplicantsOnceADayUntilTheyResolve`：条件 4 的前半（已结束超过 31 天的单因为提出人没解析也被读；不到一天不重复读；解析出来后不再因为这一条被读）。
  - `aDirectoryFailureNeitherFailsTheRunNorStopsTheSync`：条件 5。
  - `WecomApprovalSyncMapperTest.refreshCandidatesRereadUnresolvedApplicantsOnceADay`：条件 3；`updateIdentityRewritesApplicantAndContentOnly`：只动提出人、正文、读取时间，`detail_hash`、概要、审批人不变。
- 没有验证到的：「申请人 userid 为空时记告警」只做了代码核对。

### T-03：已收录需求回填

- 描述与目标：让 5 条已收录的需求（包括 202612170001）的提出人、所在部门跟上审批单解析出的值，以后先收录后解析的需求也能自动补上。
- 输入：Design §2「对账」「回填需求」；`IntakeService.updateApprovalCode`（`:934-972`，历史和变更说明的写法照它）；`IntakeMapper.findByExternalMessageId`（`:347`）；`WecomApprovalMaterial.apply`（`:31-70`，收录时写了哪几处）。
- 输出：
  1. `IntakeService.backfillApprovalIdentity(Long id, String applicant, String department)`（`@Transactional`）：只处理企微审批来源、未删除的需求；按「两列优先、其次 JSON」的显示口径判断现在是不是待核实；只把仍是「待核实」的提出人、所在部门换成具体值（新值也是「待核实」的不换）；五处一起改：两列、结构化 JSON 里的 `proposerName`、`department` 和 `fields` 里的这两项（JSON 无效或为空时跳过这一处）、动态字段表里按标签的两行、原文里的「标签：待核实」两行（那一行不是这个样子时原文不动）；记一条历史「回填提出人与部门」，操作人 `wecom-sync`。返回是否有改动。没有走 `normalizeStructuredData` 那一套，避免后台任务顺带改别的字段。
  2. SQL（都在 `IntakeMapper`）：`findImportedAwaitingIdentity`（按来源、未删除、提出人或部门等于占位值，上限 500）、`updateApprovalIdentity`（只改两列）、`updateRawContent`（只改原文）、`updateFieldValueByLabel`（只改动态字段表里指定标签的值）。
  3. `WecomApprovalSyncService`：构造器多 `IntakeMapper`、`IntakeService` 两个依赖；每轮在发现、跟进之后做对账（`reconcile`），按来源键找同步单（`sourceApproval`）；单条出错只记告警；有回填时消息加「；需求回填 M 条」。
  4. 测试：`IntakeServiceTest` 加 5 项（共 53 项）；新增 `IntakeMapperApprovalIdentityTest`（2 项，在 H2 上跑生产 Mapper 原文）；`WecomApprovalSyncServiceTest.reconcileBackfillsImportedIntakesFromTheApprovalRows`。
- 前置依赖：T-02。
- 允许修改范围：`IntakeService.java`（只新增一个常量、一个公开方法和它用到的私有辅助）、`IntakeMapper.java`、`WecomApprovalSyncService.java`，以及对应的测试。
- 明确不修改范围：`IntakeService` 的其他方法，特别是 `normalizeStructuredData`、`toStructuredData`、`updateApprovalCode`；需求的读取和列表；`IntakeStructuredFieldMapper` 及它的两处手写空实现；`pm_intake_record`、`pm_intake_structured_field` 的表结构；`IntakeEnrichmentService`；需求目录导出；`workhub-web`。

验收条件：

- [ ] 条件 1：提出人、部门都是「待核实」的需求，回填后两列、JSON 的两项和 `fields` 两项、动态字段两行、原文两行都是新值，历史里多一条，返回 true。（AC-07）
- [ ] 条件 2：提出人已是具体值（哪怕和审批单不同）的不改提出人，只改仍是「待核实」的部门；两格都不是「待核实」时不写任何东西、不记历史，返回 false。（AC-07）
- [ ] 条件 3：非企微审批来源的需求、已删除的需求不处理；新值是「待核实」的那一格不换。（AC-07）
- [ ] 条件 4：对账只挑出仍是「待核实」的已收录需求，按来源键找到审批单，用审批单当前的值调用回填；某一条抛错时记告警并继续下一条；消息含「需求回填 M 条」。（AC-07、AC-08）
- [ ] 条件 5：对账不调企微，回填的 SQL 只动指定的列和行。（AC-07）

计划验证方式（已执行，结果见下）：

- 定向测试同上；对账查询和回填的 SQL 在 H2 上跑原文。

状态及真实结果：已实施，单测通过，待评审（2026-12-22）。

- 产物：`IntakeService.java`（`backfillApprovalIdentity` 及 5 个私有辅助、常量 `APPROVAL_SYNC_OPERATOR`）、`IntakeMapper.java`（4 条 SQL）、`WecomApprovalSyncService.java`（构造器、`reconcile`、`sourceApproval`、`departmentOf`、消息）；测试 `IntakeServiceTest`、`IntakeMapperApprovalIdentityTest`（新增）、`WecomApprovalSyncServiceTest`。
- 测试：
  - `IntakeServiceTest.backfillApprovalIdentity_replacesThePlaceholdersEverywhereAndRecordsHistory`：条件 1，并断言没有走 `updateFormalFields`（不整体重写）。
  - `backfillApprovalIdentity_keepsAProposerThatIsNotAPlaceholder`：条件 2 的前半。
  - `backfillApprovalIdentity_doesNothingWhenNoPlaceholderCanBeReplaced`：条件 2 的后半、条件 3（两格都已解析、新值是待核实、新值为空、别的来源、没有来源键、需求不存在）。
  - `backfillApprovalIdentity_toleratesMissingOrUnreadableStructuredJson`、`backfillApprovalIdentity_leavesRawContentAloneWhenTheLineIsNotThePlaceholder`：JSON 没有或读不出来、原文那一行不是待核实的样子时，其余几处照常改。
  - `IntakeMapperApprovalIdentityTest.findsImportedIntakesWhoseProposerOrDepartmentIsStillUnresolved`：只挑出提出的或部门是待核实的（空值不算），已删除的、别的来源的不算，受上限约束；`backfillStatementsOnlyTouchTheirOwnColumnsAndRows`：条件 5。
  - `WecomApprovalSyncServiceTest.reconcileBackfillsImportedIntakesFromTheApprovalRows`：条件 4，并断言下一轮（手动同步也做对账）会再试出错的那条。
- 与草案的两处出入（都不改范围和验收）：按标签改动态字段的那条 SQL 放在 `IntakeMapper`，没有加到 `IntakeStructuredFieldMapper`，原因见 §5；测试基座 `WecomApprovalSyncTestBase` 里 `pm_intake_record` 没有加列，对账查询在同步服务的测试里用替身，SQL 本身放到 `IntakeMapperApprovalIdentityTest` 里跑。

### T-04：回归验证、证据回填与迭代日志补记

- 描述与目标：在最终代码上跑全量回归，核对改动范围，把证据写回本文件，准备迭代日志的补记内容。
- 输入：T-01 到 T-03 的产物；Proposal 的 AC-09、AC-10。
- 输出：本文件的回归数字与证据；§6 的迭代日志补记内容。
- 前置依赖：T-03。
- 允许修改范围：本文件。
- 明确不修改范围：源码；`workhub-web`。

验收条件：

- [ ] 条件 1：`mvn -o test` BUILD SUCCESS，0 失败、0 错误。（AC-09）
- [ ] 条件 2：`git status` 里只有本需求列出的文件；`workhub-web` 没有本需求产生的改动。
- [ ] 条件 3：AC-10 在部署后由需求发起人核对；执行前在证据表里记为「未做」。

计划验证方式（已执行，结果见下）：

- 在工作树里执行 `mvn -o test`；工作树的 `git status --short`。

状态及真实结果：已执行，待评审（2026-12-22）。

- 全量回归：工作树里 `mvn -o test`，BUILD SUCCESS，用时 1 分 40 秒。`workhub-mcp-server` 113、`workhub-service` 2013（跳过 19）、`workhub-controller` 117、`workhub-bootstrap` 102（跳过 50），合计 2345 项、0 失败、0 错误、69 项跳过。
- 与不带本需求改动的基线对比：主检出 `target/surefire-reports` 里 2026-12-22 14:32:57 那一轮（代码是 f9de97bf，与 `main` 12a87113 在代码模块上没有差异）合计 2326 项、0 失败。逐个测试类对比，两边 324 个类的用例数完全一致；基线报告目录里另有 4 个类共 8 项是早先构建留下的旧报告，代码里已经没有这些测试类（`AsyncTaskConfigTest`、`AgentToolControllerTest`、`AgentVerificationReadControllerTest`、`McpResourceCatalogTest`）。所以基线是 2318 项，本次新增 27 项（T-01 13 项、T-02 6 项、T-03 8 项），2318 + 27 = 2345，对得上。没有另跑一次不带本需求改动的基线。
- 改动范围（条件 2）：工作树 `git status` 共 18 个路径。主代码 9 个：`IntakeMapper.java`、`WecomApprovalSyncMapper.java`、`IntakeService.java`、`WecomApprovalAccess.java`、`WecomApprovalContent.java`、`WecomApprovalParser.java`、`WecomApprovalService.java`、`WecomApprovalSyncService.java`，新增 `WecomApprovalDirectory.java`。测试 9 个：`IntakeServiceTest`、`WecomApprovalAttachmentsTest`、`WecomApprovalSearchTest`、`WecomApprovalServiceTest`、`WecomApprovalSyncMapperTest`、`WecomApprovalSyncServiceTest`，新增 `WecomApprovalDirectoryTest`、`WecomApprovalAccessTest`、`IntakeMapperApprovalIdentityTest`。已跟踪文件的 `git diff --stat` 是 14 个文件、831 行新增、50 行删除（不含 4 个未跟踪的新文件）。`workhub-web` 实施方没有碰。
- AC-10（部署后核对）：未做。后端没有部署。

**验收条件逐条**（勾选留给评审人）

| 验收 | 结果 | 证据 |
| --- | --- | --- |
| AC-01 | 通过（单测） | `WecomApprovalAccessTest` 6 项 |
| AC-02 | 通过（单测） | `resolvesApplicantAndDepartmentFromTheDirectoryWhenTheDetailIsUnchanged`、`updateIdentityRewritesApplicantAndContentOnly` |
| AC-03 | 通过（单测） | `neverReplacesAResolvedIdentityWithThePlaceholder` |
| AC-04 | 通过（单测） | `rereadsUnresolvedApplicantsOnceADayUntilTheyResolve`、`refreshCandidatesRereadUnresolvedApplicantsOnceADay` |
| AC-05 | 通过（单测；「记一条告警」只做了代码核对） | `WecomApprovalDirectoryTest` 4 项、`aDirectoryFailureNeitherFailsTheRunNorStopsTheSync`、`aDirectoryFailureKeepsPreviewAndImportWorking` |
| AC-06 | 通过（单测） | `resolvesApplicantAndDepartmentFromTheWecomDirectoryWhenNoMappingExists`、`approverOptionsFallBackToTheWecomDirectoryNames` |
| AC-07 | 通过（单测） | `IntakeServiceTest` 的 `backfillApprovalIdentity_*` 5 项、`IntakeMapperApprovalIdentityTest` 2 项、`reconcileBackfillsImportedIntakesFromTheApprovalRows` |
| AC-08 | 通过（单测） | 上述用例里对同步消息的断言 |
| AC-09 | 通过 | 上面的回归数字 |
| AC-10 | 未做 | 需要部署后核对，并依赖 Proposal 里两项未核实的事 |

**单测覆盖不到、需要知道的**

- Spring 容器没有在测试里真正启动（启动模块 50 个跳过的用例要真实 MySQL）。`WecomApprovalSyncService` 新增的两个依赖只做了两件事：代码核对（全仓库只有控制器和定时任务依赖它，`IntakeService` 的依赖链不经过它，没有循环）；`BeanConstructorWiringTest` 通过（它检查多构造器的 Bean 恰有一个标了注入，新增的 `WecomApprovalDirectory` 有两个构造器）。
- 新增的 SQL 只在 H2（MySQL 模式）上跑过。其中 `updateStructuredData` 存库时去掉 `businessLine` 的行为在 H2 下是空实现，没有断言，这是既有 SQL。
- 真实的企微通讯录接口、审批详情是否返回 `applyer.userid`、审批应用有没有通讯录权限，都只能在部署后确认。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01、AC-05、AC-06 由 T-01 实施与验证；AC-02、AC-03、AC-04 和 AC-08 的审批单部分由 T-02；AC-07 和 AC-08 的需求部分由 T-03；AC-09 由 T-04；AC-10 需要部署后核对，由 T-04 记录安排。
- Design 接口/数据/非功能约束是否均有承接：取名、缓存、降级由 T-01；写库分支、不回退、重读范围由 T-02；对账与五处回填由 T-03；日志与消息由 T-02、T-03（三种告警里两种只做了代码核对）；发布、回滚与文档更新在 §6。
- 未覆盖项及原因：AC-10 在部署前无法执行，并依赖 Proposal 里两项未核实的事；通讯录权限只能在真实环境确认。其余见 T-04 末尾「单测覆盖不到、需要知道的」。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：代码已合入本地 `main`，但没有推送、没有部署，对线上没有生效。入库内容见 §6。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.0](proposal.md)、[Design v1.0](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-22 需求发起人在会话里确认规格 v1.0，三项都做，原话「都做」（问的是「规格还在等你确认：三项都做，还是只做前两项？」）。确认前需求发起人问过「需求收录的时候会用userid去企微查询名字并记录到需求单上吗」，答复会：收录时实时取提出人和部门并写进需求单的五处，这一步的代码本来就有，本次只改取名。

## 5. 并行改动与操作记录

- 主检出 `/Users/aslight/IDEAWorkspace/workhub-server`（`/Users/aslight/Documents/workspace/IDEAWorkspace/workhub-server` 指向同一处）停在 `feature/agent-generic-config-33693caf`（f9de97bf），2026-12-22 14:57 时没有未提交的改动。本需求的代码只写在独立工作树里，不在主检出上做。
- 2026-12-22 15:21 在主检出执行 `git fetch origin`（本地 `main` 与 `origin/main` 同为 12a87113），随后 `git worktree add -b fix/wecom-approval-applicant-c90e9b73 /Users/aslight/.zcode/worktrees/wecom-approval-applicant-c90e9b73/workhub-server main`，没有提交、推送。
- 规格写在文档缓存 `workhub-cache/docs/BL000000-工作台/需求/REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40-企微审批提出人与部门待核实修复/`（该目录在 `.gitignore` 里，不进 Git）。按归档指引，需求合入 `main` 时把三份规格复制到 `docs/研发规范/SDD/归档/` 的同名目录并在 `README.md` 登记。
- 实施中与规格草案的出入（不改范围、关键方案和验收）：草案把「按标签只改一行动态字段」的 SQL 放在 `IntakeStructuredFieldMapper`。编译时发现那个接口在 `IntakeService`（`:441`）和 `IntakeEnrichmentService`（`:116`）里各有一处手写的空实现，往接口上加方法就得改这两个类，其中 `IntakeEnrichmentService` 在「明确不修改范围」里。改成放在 `IntakeMapper`（`updateFieldValueByLabel`），SQL 本身不变。Proposal、Design 里对应的文字已按实际落点改过来。
- 2026-12-22 15:25–15:45 在工作树里跑了六次 Maven，产物只写在工作树的 `target/` 和 `/tmp/wa-*.log`：
  1. `mvn -o -q -pl workhub-service -am test-compile`：编译失败，原因就是上一条说的两处空实现；改完落点再跑通过。
  2. 定向 `WecomApproval*Test`：72 项全部通过（改完签名、还没加新用例时）。
  3. 定向（加上新用例）147 项：3 失败、1 错误，都是测试自身的问题——H2 测试表漏建 `updated_at` 列；重读条件的用例里种子行默认是「正文待补读」，被别的重读规则选中；两处期望值与测试数据不一致（空值不等于待核实；`fields` 里的值与列不一致）。
  4. 定向 147 项：1 失败——H2 的 `JSON_REMOVE` 是空实现，相应断言去掉（那是既有 SQL 的行为）。
  5. 定向 147 项全部通过。
  6. 全量 `mvn -o test`：BUILD SUCCESS，数字见 T-04。
- 2026-12-22 需求发起人看过实施汇报后指示「代码都合并到main」。15:54 在分支上提交 `cbe5ddbb`（`fix(intake): 企微审批提出人与部门待核实修复：按企微通讯录解析并回填（REQ-c90e9b73）`，18 个文件）。合入前的核对见 §7。
- 2026-12-21 至 2026-12-22 经 WorkHub MCP 对工作台运行库做的只读操作：`list_mcp_targets` 1 次、`search_intakes` 1 次、`get_intake_detail` 1 次、`run_readonly_query` 8 次（审批单及其申请人分布、系统配置分组、通讯录镜像表与账号绑定、审批人、已收录需求、各项数量的快照）。没有写入、配置变更或部署。
- 2026-12-21 两次尝试读取企微官方文档页「获取审批申请详情」，页面是前端渲染的，没有取到正文；`applyer` 的字段形状以仓库用例和生产数据为据。

## 6. 现状与迭代日志补记（待入库）

入库内容（状态由需求发起人确定，这里不写「已完成」）：

- 2026-12-22｜REQ-c90e9b73 企微审批提出人与部门待核实修复｜工作台（BL000000）｜分支 `fix/wecom-approval-applicant-c90e9b73`（`workhub-server`），已实施并通过全量回归，已提交并合入本地 `main`（fd02319c），没有推送、没有部署。
- 来历：需求发起人提出「需求202612170001提出人为啥是空的」。库里存的不是空值，是占位值「待核实」：生产 380 张企微审批单和 5 条已收录的企微审批需求全部如此。根因是提出人的取名只靠企微详情里的 `applyer.name`（接口实际只给 userid 和部门 id）和管理员手工映射（生产一条都没配），而 WorkHub 已有的企微通讯录客户端没有接到审批这边。规格 v1.0 在会话里确认后实施。
- 内容：
  1. 取名顺序改为 管理员映射 → 企微通讯录 → 原兜底，收录、预览、同步、审批人下拉共用；通讯录按凭据缓存 10 分钟，读不到就保持「待核实」并记一条告警，不影响任何流程。
  2. 审批单同步：详情没变但提出人或部门变了也写库；已是具体值的不会被改回「待核实」；提出人仍是「待核实」的行每天重读一次。
  3. 每轮同步末尾对账：提出人或部门仍是「待核实」的已收录需求，按审批单当前的值回填（两列、结构化 JSON、动态字段、原文一起改），记一条历史，操作人 `wecom-sync`。
- 没有变的：表结构、HTTP 接口、`detail_hash` 算法、管理员映射的优先级、企微通讯录同步及其镜像表、系统配置、前端。
- 验证：后端 `mvn -o test` 2345 项、0 失败、0 错误（本次新增 27 项）。
- 待办：推送 `main`；部署后核对 380 张单、5 条需求的提出人和部门是否解析出来（依赖审批应用有通讯录查看权限、企微审批详情返回 `applyer.userid` 两项未核实的事；仍是「待核实」的按日志区分原因）；规格、证据与迭代日志入工作台文档库。

## 7. 提交与合入 main（2026-12-22）

2026-12-22 需求发起人看过实施汇报后指示「代码都合并到main」。

**合入前的核对。** `git fetch origin` 后 `origin/main`=12a87113，与分支基线相同；本地 `main`=6c544f6d，比基线多一次合入（15:42，REQ-33693caf 的三份归档文档）。`12a87113..main` 只改了这三个 .md，与本需求的 18 个文件没有重叠。

**提交。** 功能分支 `fix/wecom-approval-applicant-c90e9b73`（基线 `main` 12a87113）：

- `cbe5ddbb`：代码与测试，18 个文件（9 个主代码、9 个测试），1328 行新增、50 行删除。
- `014a69c1`：规格归档，`docs/研发规范/SDD/归档/` 下本需求的目录（三份规格）和 `README.md` 的一行登记，4 个文件。

**合入。**

- 主检出停在 `codex/agent-model-reasoning-33693caf` 且有未提交的改动（`AgentController.java` 等，是需求发起人的另一条需求），所以 `main` 在临时工作树 `/Users/aslight/.zcode/worktrees/main-c90e9b73/workhub-server` 里操作，没有动主检出。
- 15:55 用 `--no-ff` 合入 `main`，合并提交 `fd02319c`，合并信息「merge: 合入 企微审批提出人与部门待核实修复：取名接入企微通讯录、同步与已收录需求回填、规格归档（REQ-c90e9b73）」，没有冲突。
- 合并后的 `main` 与分支逐文件比较（`git diff --name-only`），只有 REQ-33693caf 那三份文档不同，是 `12a87113..main` 带进来的；`pom.xml` 和各代码模块完全一致。所以没有另跑回归：T-04 的全量回归跑的就是这份代码。
- 本地 `main` 领先 `origin/main` 5 个提交，其中 2 个是需求发起人此前合入的 REQ-33693caf 归档。**没有推送**：需求发起人这次只说了合并到 `main`。
- 这段补记本身所在的提交随后的合入不再另记。
- 功能分支没有推送到远端，与这个仓库以往的做法一致（远端只有 `main`）。

**归档。** 按本仓库归档指引的规则（需求合入 `main` 时复制到这里），把文档缓存里的三份规格复制到 `docs/研发规范/SDD/归档/REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40-企微审批提出人与部门待核实修复/`，并在该目录的 `README.md` 登记，作为本分支上的提交 `014a69c1`。

**没有做的。**

- 推送：没有。
- 规格、证据与迭代日志入工作台文档库（数据库）：本会话的 WorkHub MCP 只有只读工具，没有写入入口；入库内容见 §6。
- 工作台现状文档：本会话没有读取文档的工具，没有核对。本次改动涉及企微审批导入里提出人、部门的取名，现状文档里如果有相关描述，入库时需要顺带核对。
- 部署：没有部署。部署后核对 AC-10。
- 验收条件的勾选：留给需求发起人，逐条结果见 T-04。
- `workhub-web`：没有改动，没有提交。
