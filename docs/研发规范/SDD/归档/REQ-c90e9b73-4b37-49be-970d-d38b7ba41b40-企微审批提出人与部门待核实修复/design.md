# Design：企微审批提出人与部门待核实修复（REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 企微审批提出人与部门待核实修复（REQ-c90e9b73-4b37-49be-970d-d38b7ba41b40） |
| 涉及仓库与功能域 | 沿用 Proposal：`workhub-server` 的 `workhub-service`（取名、审批单同步、已收录需求回填）与 `workhub-dao`（两个 Mapper 的 6 条 SQL：改 1 条、新增 5 条）；`workhub-web` 不改 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0；2026-12-22 需求发起人在会话中确认实施并已按此实施（范围见 Proposal「状态」一栏；实施中的一处落点调整见 Tasks §5） |
| 当前事实核对环境、分支、时间 | 2026-12-22 14:30–15:05（本地时间）；`workhub-server` `main`=`origin/main`=12a87113，主检出 `feature/agent-generic-config-33693caf`=f9de97bf，两者在 `workhub-service`、`workhub-dao`、`workhub-model`、`workhub-job`、`workhub-controller` 上没有差异（`git diff --stat` 为空）；生产数据经 WorkHub MCP 只读查询工作台运行库 `bl000012-prod-db-10-10-116-32-3306`，2026-12-22 14:59:41 的快照 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 同步：`WecomApprovalSyncJob`（默认每 120 秒一轮）→ `WecomApprovalSyncService.execute`（`:138-176`）→ 发现、跟进、历史回溯 → `fetch`（`:248-335`）。`fetch` 读一张单的详情，`applicant(scope, info)`（`:509-512`）取提出人，`content(code, info)`（`:358-365`）解析正文（部门在 `WecomApprovalContent.department`，`:63-66`），再在事务里按四个分支落库：新行 `insertApproval`、详情摘要变了 `updateApproval`、摘要没变但正文没同步完 `fillContent`、其余只推进读取时间 `touchApproval`。要重读哪些行由 `findRefreshCandidates`（`WecomApprovalSyncMapper.java:105-135`）决定。
  - 页面：`WecomApprovalService.search`（`:62-94`）列表读同步表的 `applicant_name`，不实时取名；`preview`、`importApproval` → `load`（`:232-253`）实时读详情，`summary`（`:266-273`）取提出人。收录走 `IntakeService.saveApproval`（`:1217-1242`），`WecomApprovalMaterial.apply`（`:31-70`）把提出人、部门抄进需求记录的列、结构化 JSON、动态字段和原文，之后不再变。
  - MCP 回退：`WecomApprovalService.lookup`（`:191-209`）读同步表。
- 当前接口、数据及配置：取名只有一个入口 `WecomApprovalAccess.displayName(prefix, id, fallback)`（`:53-61`），只查系统配置 `wecom.approval.<prefix>.<id>`，查不到返回 fallback。调用点 5 处：同步的申请人、`WecomApprovalContent.department`、`WecomApprovalService.summary`、`approvers`（`:97-115`）、`approverName`（`:117-124`）。通讯录客户端 `WecomContactClient`（`integration/wecom/WecomContactClient.java`）的 `departments()`（`:75-87`）返回可见范围内部门的 id、名称，`members()`（`:93-112`）返回可见范围内成员的 userid、姓名和在职状态；失败一律转成 `IllegalArgumentException`，文案不含密钥（`:249-264`）。
- 事实来源（路径、提交、环境或只读证据）：Proposal §1。2026-12-22 14:59:41 的快照：`pm_intake_wecom_approval` 380 行、`applicant_name` 为「待核实」的 380 行、正文部门为「待核实」的 380 行；`pm_intake_record` 里来源为企微审批导入且未删除的 5 行，提出人为「待核实」的 5 行；`wecom.approval` 下 `user.%`、`department.%` 映射 0 条；`wecom.contact` 分组 0 条；`sys_wecom_member` 0 行、`sys_wecom_department` 0 行；同步状态表最近一轮结束于 14:58:17。
- 目标系统当前实现证据及本次重新核对结果：`git diff --stat f9de97bf main -- <代码模块>` 为空，上面的行号对 `main` 同样成立。`pm_intake_structured_field` 的唯一键是 `(intake_id, sort_order)`（`V1__init.sql:641`），不是按标签唯一。`IntakeMapper.findByExternalMessageId`（`:347`）按来源键取未删除的需求。`IntakeService.updateApprovalCode`（`:934-972`）是现成的「只改一格并记历史」的先例。
- 尚未核实的假设：审批应用凭据的通讯录权限；审批详情是否返回 `applyer.userid`（见 Proposal §1）。两者都不改变本设计的结构，只影响上线后的效果（AC-10）。

## 2. 系统架构

- 总体方案和设计目标：取名入口接上企微通讯录（只读、带缓存、失败即降级）；同步把「提出人或部门变了」也当成要写库的变化，并让仍是「待核实」的行每天重读；每轮同步末尾对一次账，把仍是「待核实」的已收录需求按审批单的当前值回填。
- 主要流程、数据流和状态流：
  1. 取名。`displayName(scope, prefix, id, fallback)` 依次：① 管理员映射 `wecom.approval.<prefix>.<id>`，有就用；② 通讯录，`user` 前缀按 userid 查成员姓名，`department` 前缀按部门 id 查部门名称；③ 都没有，返回 fallback（与改动前相同）。id 不合法时直接返回 fallback，不去拉通讯录。
  2. 通讯录缓存。新增 `WecomApprovalDirectory.load(scope)`：调一次 `members()`、一次 `departments()`，建成两张只读表；按凭据缓存 10 分钟，同一凭据并发只拉一次。拉取抛任何异常都按空目录处理，记一条告警，10 分钟内不再试。
  3. 同步写库。`fetch` 里除了比详情摘要，再比提出人和部门（部门比的是正文 JSON 里的 `department`）。摘要没变、正文已同步完、但这两项变了时，走新分支 `updateIdentity`：写 `applicant_name`、`content_json`、`content_status`，推进 `detail_synced_at`，审批人不重写，计入「更新」。正文没同步完的分支里，这两项也变了时同样改用 `updateIdentity`。
  4. 不回退。给已有行算提出人、部门时，新值是「待核实」而库里已是具体值，就沿用库里的值。通讯录临时拉不到，不会把已经解析出的名字改回去。
  5. 重读范围。`findRefreshCandidates` 多一个条件：`applicant_name` 等于「待核实」且上次读取在一天前。解析出名字的行自动退出这个条件。
  6. 对账。每轮的发现、跟进之后，查来源为企微审批导入、未删除、提出人或部门仍是「待核实」的需求（上限 500 条）。逐条按来源键 `WECOM:<企业>:<编号>` 找到审批单，用审批单当前的 `applicant_name` 和正文部门调 `IntakeService.backfillApprovalIdentity`。单条出错只记告警，本轮继续；因为条件仍是「待核实」，下一轮会再试。对账不调企微。
  7. 回填需求。只把仍是「待核实」的提出人、所在部门换成具体值，五处一起改：需求记录的两列、结构化 JSON 里的 `proposerName`、`department` 和 `fields` 里的这两项、动态字段表里这两行、原文里的两行；再记一条历史。
- 没有采用的方案：
  1. 读本地通讯录镜像表 `sys_wecom_member`。生产是空的，首次同步要管理员预览确认，还会成批建号；上线后不会生效。
  2. 每张单调 `user/get`。拉一次成员表在本地查就够了。
  3. 同步表加列存申请人 userid、部门 id。要改表；这次的问题用「未解析的行每天重读」就覆盖了。
  4. 在需求读取时动态替换「待核实」。需求的读取出口多（列表、详情、看板、MCP），容易漏，而且不改库。
  5. 把需求回填挂在单张审批单的处理里。那样审批单写成功、需求回填失败后不会再试；对账是幂等的，失败自然重试。
  6. 回填时照 `updateApprovalCode` 整体重写结构化数据。那条路径会连带跑一遍规范化（分支名、工时单位等），后台任务不该顺带改别的字段，所以只动这两格。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `WecomApprovalDirectory`（新增） | 拉通讯录，建 userid→姓名、部门 id→名称两张表；缓存与降级 | 管理员映射；落库 | 入：`Scope`；出：`Directory`（失败为空） | `WecomContactClient` |
| `WecomApprovalAccess.displayName` | 按顺序取名 | 缓存；落库 | 入：scope、prefix、id、fallback；出：显示名 | `SysConfigService`、`WecomApprovalDirectory` |
| `WecomApprovalSyncService` | 判断提出人或部门是否变化并写库；不回退；对账并触发需求回填；统计回填数 | 改详情摘要算法；存 userid | — | `WecomApprovalSyncMapper`、`IntakeMapper`、`IntakeService` |
| `WecomApprovalSyncMapper` | `findRefreshCandidates` 多一个条件；新增 `updateIdentity` | — | — | — |
| `IntakeService.backfillApprovalIdentity`（新增） | 把仍是「待核实」的两格改成新值，五处一起改并记历史 | 其他字段；非企微审批来源的需求 | 入：需求 id、提出人、部门；出：是否有改动 | `IntakeMapper`、`IntakeStructuredFieldMapper`、`IntakeHistoryMapper` |
| `IntakeMapper` | 新增按来源和占位值找需求的查询、只改两列、只改原文、按标签只改一行动态字段 | — | — | — |
| `WecomApprovalService` | 预览、收录、审批人下拉改用新的取名入口 | — | — | — |

## 3. 契约与数据模型

- API/事件提供方与消费者：没有新增或修改 HTTP 接口，路径、参数、响应结构都不变。`WecomApproval.SyncResult.message`（页面「同步状态」和手动同步接口的返回）在有回填时多一段文字，见下。
- 新增、修改或废弃的契约及权威文件路径：
  - 内部方法签名：`WecomApprovalAccess.displayName` 多一个 `Scope` 参数；`WecomApprovalContent.parse`、`stored`、`department` 多一个 `Scope` 参数；`WecomApprovalSyncService` 构造器多 `IntakeMapper`、`IntakeService` 两个依赖；新增 `IntakeService.backfillApprovalIdentity(Long, String, String)`。权威文件：`workhub-service/src/main/java/cn/aslight/workhub/service/intake/` 下的 `WecomApprovalAccess.java`、`WecomApprovalContent.java`、`WecomApprovalDirectory.java`、`WecomApprovalSyncService.java`、`WecomApprovalService.java`、`IntakeService.java`。
  - SQL：`workhub-dao/.../intake/WecomApprovalSyncMapper.java`（`findRefreshCandidates` 改条件，新增 `updateIdentity`）；`workhub-dao/.../intake/IntakeMapper.java`（新增 `findImportedAwaitingIdentity`、`updateApprovalIdentity`、`updateRawContent`，以及按标签只改一行动态字段的 `updateFieldValueByLabel`）。最后一条改的是动态字段表，放在 `IntakeMapper` 而不是动态字段 Mapper 里：那个接口在 `IntakeService`、`IntakeEnrichmentService` 里各有一处手写的空实现，往接口上加方法就得改它们，而回填用不到它们（实施时的调整，见 Tasks §5）。
- 请求、响应、字段语义、默认值/空值、错误码和状态：

  取名结果：

  | 情况 | 改动前 | 改动后 |
  | --- | --- | --- |
  | 有管理员映射 | 映射 | 映射，不变 |
  | 无映射，企微详情带 `applyer.name` | `applyer.name` | 通讯录里的姓名（目前接口实际不带，这一行现状不会出现） |
  | 无映射，userid 在通讯录里 | 「待核实」（审批人下拉里是 userid 本身） | 通讯录里的姓名 |
  | 无映射，userid 为空或不在通讯录里 | 「待核实」 | 「待核实」，不变 |

  同步表 `pm_intake_wecom_approval` 的写入：

  | 情况 | 改动前 | 改动后 |
  | --- | --- | --- |
  | 新行 | `insertApproval` | 不变 |
  | 详情摘要变了 | `updateApproval` | 不变；提出人、部门按新算法取，且不回退 |
  | 摘要没变，正文没同步完 | `fillContent` | 提出人或部门也变了时改用 `updateIdentity`（多写 `applicant_name`），否则不变 |
  | 摘要没变，正文已同步完，提出人或部门变了 | 只推进读取时间 | `updateIdentity`：写 `applicant_name`、`content_json`、`content_status`，推进 `detail_synced_at`；审批人不重写；计入「更新」 |
  | 摘要没变，正文解析失败 | 只推进读取时间 | 不变；等解析成功那一轮再一并写 |

  `SyncResult.message`：`新增 X，更新 Y，失败 Z` 后面，有回填时依次加 `；提出人或部门回填 N 张`、`；需求回填 M 条`，没有回填时不加，其余文字不变。

- 幂等、并发、重试和重复执行行为：需求回填只把「待核实」换成具体值，重复执行第二次比较相等、不写。同步任务靠状态表的租约保证同一时刻只有一个实例。通讯录缓存按凭据区分，换凭据后立即失效。
- 数据归属、关键约束、迁移及历史兼容：不改表，没有迁移。存量行靠「未解析的行每天重读」回填：380 张单每张一次详情调用，调用间隔至少 150 毫秒，一两分钟读完，在定时一轮的预算（6000 次、1800 秒）内；页面「立即同步」一轮最多 100 次调用，要分几轮。旧版本代码读到回填后的数据没有问题，都是普通的展示值。
- 关键业务数据的来源、口径与质量边界：提出人姓名、部门名称来自企微通讯录里应用可见范围内的成员和部门。成员包含已禁用、已退出的，人离开了名字仍然对。申请人和部门不在可见范围内、或应用没有通讯录查看权限时，保持「待核实」。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：没有 DDL。数据变更只有三处：`pm_intake_wecom_approval` 的 `applicant_name`、`content_json`；`pm_intake_record` 的 `proposer_name`、`department`、`structured_data_json`、`raw_content`；`pm_intake_structured_field` 的两行；外加 `pm_intake_history` 新增的行。都由程序在运行中写入，可重复执行。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：通讯录客户端沿用现有的，只读姓名和部门名称，不落库手机号、邮箱等资料。日志里不写姓名、密钥和请求地址。`backfillApprovalIdentity` 只有同步任务调用，没有接口入口；历史的操作人记 `wecom-sync`（与通讯录同步的做法一致）。测试用模拟的客户端和 H2，不碰真实通讯录。
- 性能、容量和时效：通讯录每 10 分钟最多拉两次（成员、部门各一次），不计入同步的调用预算（预算是给审批接口的）。审批人下拉里有人不在 WorkHub 建过号时会触发同一次缓存读取；缓存刚过期的那次请求多等两次企微调用（客户端超时 10 秒）。对账每轮多一次需求表查询，命中行数等于还没解析的已收录需求（现在 5 条）。
- 失败处理、降级与补偿：通讯录拉取的任何异常都转成空目录加一条告警（文案用客户端给的），10 分钟内不再试。审批单同步、预览、收录、审批人下拉都不因通讯录失败而报错。需求回填单条出错只记告警（带需求 ID 和审批编号），本轮继续，下一轮再试。
- 日志、监控、告警与审计：告警是 warn 日志，共三种：通讯录拉取失败（10 分钟最多一条）、需求回填失败（一条一个需求 ID）、审批详情里没有申请人 userid（一条一张单，带审批编号；排查 AC-10 时用它区分「没给 userid」和「通讯录里没有」）。审计是需求历史里新增的一条「回填提出人与部门」。同步状态消息里带回填的张数。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只发 `workhub-server`。没有数据库变更，`workhub-web` 不动，没有发布顺序要求。
- 灰度或开关：没有开关。降级是自带的：通讯录取不到就是现状。回滚就是回退版本。
- 数据备份与前后校验：回填改的都是能从企微重新算出来的展示值，原文两行和字段的旧值「待核实」记在历史里，不需要另外备份。部署后核对 AC-10。
- 回滚条件、步骤与不可逆部分：回退 `workhub-server` 版本即可。已经回填的数据留着，旧版本只是显示，不受影响。没有不可逆部分。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：迭代日志补记（Tasks §6）；工作台现状文档里关于企微审批导入、提出人取名、通讯录的描述，入库时顺带核对（本会话没有读取现状文档的工具）。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 由 §2 的「取名」「通讯录缓存」承接（AC-01、AC-05、AC-06）；目标 2 由「同步写库」「重读范围」「对账」「回填需求」承接（AC-02、AC-04、AC-07、AC-08），「不回退」承接 AC-03；目标 3 由 §4「失败处理、降级与补偿」承接（AC-05）。
- 明确非范围是否被保持：不改表、不碰通讯录同步和系统配置、不改前端、不跟随其他字段，见 Tasks 各任务的「明确不修改范围」。
- 待确认问题及影响：没有阻塞实施的问题。Proposal 里两项未核实的事（通讯录权限、`applyer.userid`）决定上线后的效果，按 AC-10 在部署后核对。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v1.0](proposal.md)、[Tasks v1.0](tasks.md)；没有接口新增，不另写契约文件；方案取舍写在 §2「没有采用的方案」里，不另写 ADR。
