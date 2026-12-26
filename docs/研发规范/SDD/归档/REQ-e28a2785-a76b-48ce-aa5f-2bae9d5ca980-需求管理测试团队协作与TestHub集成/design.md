# Design：需求管理测试团队协作与 TestHub 集成（REQ-e28a2785-a76b-48ce-aa5f-2bae9d5ca980）

> SDD 流程的 Design。承接 Proposal v1.6，按本仓库模板起草。文中「默认做法」是用户没有逐条确认时采用的做法，改起来只动对应小节。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 需求管理测试团队协作与 TestHub 集成（REQ-e28a2785-a76b-48ce-aa5f-2bae9d5ca980） |
| 涉及仓库与功能域 | `workhub-server`：新增测试（test）与技能（skill）两个领域，分层放在 model / dao / service / controller；改动需求管理（阶段推进加测试门禁、需求详情加测试汇总）、迭代工单（新增来源「测试缺陷」和三个关联列）、权限、AI 场景配置、数字员工运行准备。`workhub-web`：需求详情抽屉新增「测试」页签；新增用例库、轮次详情、技能中心三个页面；AI 场景和数字员工的配置里加技能选择。TestHub 只作为一次性数据来源，不改它的代码 |
| 所属项目或业务线 | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.6（2026-12-25） |
| 状态 | 草案。用户 2026-12-25 指示「可以，开始开发吧」，规格未经逐条确认；待确认决策按推荐做法实施，见第 6 节。2026-12-25 两仓已按用户指示合入 `main` 并推送（未发布、迁移未执行）；实施与设计的差别见 tasks.md 第 5.3 节 |
| 当前事实核对环境、分支、时间 | 本机 Windows 开发机，只读核对 `workhub-server` main `c5f4e59`、`workhub-web` main `448bd0d`（2026-12-25）。实施分支两仓同名 `feature/REQ-e28a2785-test-collaboration`，工作树在 `D:\IDEAWorkspace\workhub-server-test-collaboration`、`D:\IDEAWorkspace\workhub-web-test-collaboration`。2026-12-25 已按用户指示合并推送；发布、重启要用户另行授权 |

## 1. 现状与证据

以下均为 2026-12-25 只读核对，路径相对仓库根，行号对应 main `c5f4e59`（前端为 `448bd0d`）。

- **当前流程、模块和代码位置**：
  - 需求阶段推进在 `workhub-service/src/main/java/cn/aslight/workhub/service/intake/IntakeService.java:1638-1695`（`advanceStage`）。写入顺序：`:1664` 存附件 → `:1679` `applyStructuredData` → `:1680-1681` 更新需求字段 → `:1687` 结构化字段 → `:1689` 记历史 → `:1692` 站内信 → `:1693` 后置自动化。「测试通过」的必填校验在 `:3219-3226`。
  - 阶段处理人校验 `:556-561`，实现在 `IntakeStageHandlerService.check`（`:221-240`）。
  - 阶段取值是中文串（`IntakeDemandStatusRules.java:12-26`）：已收录、待澄清、待处理、处理中、待评估、待排期、待设计、开发中、开发完成、测试中、待上线、待验收、已完成、终止关闭、已暂停。
  - 需求记录上已有的测试字段（`IntakeRecordEntity`）：`testOwnerUserName`、`plannedTestingStartDate`、`testingStartedDate`、`actualTestingCompletedDate`、`testingEstimatedEffort`、`actualTestingEffort`。
  - 提测审核已有后台服务 `IntakeSubmitTestReviewService.detail(intakeId)`；测试发版记录已有 `IntakeTestDeploymentService` 与前端 `IntakeTestDeploymentPanel.vue`。
  - 迭代工单：`IterationTicketService.createManual(request, operator)`（`:263-299`），来源是散落的字符串（`MANUAL`、`AGENT_CHAT`、`AGENT_PATROL`），状态八种（`IterationTicketStateRules.java:16-23`），严重程度 P0–P3，P3 受 `requireWritableLevel`（`:256-259`）限制。工单与需求没有关联列。
  - 业务线目录 `BusinessLineMapper.findAll(null)`；涉及系统目录 `ProjectInvolvedSystemMapper.findSelectableByBusinessLineCode(code)`；需求自己的涉及系统由 `IntakeService.summarizeInvolvedSystems`（`:2409-2431`）从研发任务草稿的 `workItems[].systemTags` 算出。
- **当前接口、数据及配置**：
  - 权限初始化写法见 `V20261223_160000__intake_request_workflow.sql:176-239`：`sys_permission`（DIRECTORY / MENU / BUTTON）、`sys_role`（`BUILT_IN`）、`sys_role_permission`，全部 `INSERT … SELECT … WHERE NOT EXISTS`。菜单随登录响应下发，前端 `src/layouts/menuTree.ts` 只显示已注册路由的菜单。
  - AI 场景配置在 `ai_use_case_config`，已有点测试相关的场景 `intake.submit-test.review`。
  - 站内信 `NotificationService.createSystemNotification(...)` 两个重载（`:45-54`、`:60-83`），`dedupeKey` 必填、底层 `insertIgnore`，`targetPath` 最长 255。
  - 附件存库表 `pm_attachment`，每个领域在 `AttachmentService` 里加自己的公开方法（例：`:279-295` 的需求单四个方法）；没有类型白名单和大小限制，限制由调用方加。
  - 需求变更历史 `IntakeService.recordHistory` 是私有方法；公开的只有 `IntakeHistoryMapper.insert`。
- **事实来源（路径、提交、环境或只读证据）**：仓库源码与迁移脚本；TestHub 的数据和页面见 `验证证据/20261221-TestHub现状摸底/现状核对.md`。
- **目标系统当前实现证据及本次重新核对结果**：
  - WorkHub 没有技能概念（代码与迁移里没有任何技能表或字段）。
  - 新表的建表惯例：`ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`，多数不写 COLLATE；最新的迁移开始显式写 `COLLATE=utf8mb4_0900_ai_ci`。
  - 共享开发库排序规则不统一（130 张 `utf8mb4_0900_ai_ci`、15 张 `utf8mb4_unicode_ci`，`pm_intake_record` 属于后者），新表的字符列和别的表的字符列直接等值比较会报 1267。
  - 单测惯例：JUnit 5 + Mockito，不连真实库；需要跑生产 SQL 的测试用 H2（`MODE=MySQL`）基座 `IntakeRequestWorkflowTestBase`，它的 `apply()`（`:210-227`）只会剥离不带 COLLATE 的表尾。
  - 前端：`src/api/*.ts` 一个模块一个文件，统一 `http.get<ApiResponse<T>>` 后取 `response.data.data`；路由在 `src/router/index.ts`，每条带 `meta.permission`；权限判断用 `authStore.hasPermission(code)`；需求详情抽屉六个页签都在 `src/views/intake/IntakeListView.vue`（7583 行），独立面板组件以 `intakeId` 为入参挂进去（例：`IntakeTestDeploymentPanel`，`:5638`）；测试是 `node --test tests/*.test.mjs`，纯逻辑模块用 `tests/load-ts-module.mjs` 加载；构建是 `vue-tsc` 类型检查加 `vite build`。
  - 依赖：`poi-ooxml` 已在 `workhub-service` 引入；对外 HTTP 已有现成客户端写法。
- **尚未核实的假设**：
  - 员工所用 CLI 在服务器上有没有浏览器工具（D12）。
  - 禅道 21.7.8 建缺陷的接口。
  - 测试同学现在的用例放在哪、最痛的是哪几条（D6、D7）。

## 2. 系统架构

- **总体方案和设计目标**：测试过程搬进需求管理，TestHub 退为一次性数据来源。后端新增两个领域：`test`（模块树、用例、测试点、评审、轮次、生成任务）与 `skill`（技能中心），包都是 `cn.aslight.workhub.{model,dao,service,controller}.{test,skill}`。对既有代码只做三类改动：需求阶段推进里加一处测试门禁；迭代工单加来源和关联列；附件服务加一组方法。目标是每一步都能查到「谁、什么时候、对哪条用例、做了什么」。
- **主要流程、数据流和状态流**：
  - 用例：`DRAFT`（草稿）→ `IN_REVIEW`（评审中）→ `REVIEWED`（已评审）；任一非废弃状态可转 `DEPRECATED`（废弃），废弃后不能再加入新轮次。
  - 测试点：`PENDING`（待确认）→ `CONFIRMED`（已确认，生成用例后带 `case_id`）或 `IGNORED`（忽略）；忽略和已确认都能改回待确认。
  - 评审：`OPEN`（进行中）→ `CLOSED`（已结束），不可逆。
  - 轮次：`OPEN`（进行中）→ `CLOSED`（已结束），关闭时生成报告，不可逆。轮次里每条用例的结果：`PENDING` → `PASS` / `FAIL` / `BLOCKED`（阻塞）/ `SKIPPED`（跳过）/ `ERROR`（执行出错），人工可改。
  - 生成任务（AI 出测试点、出用例）：`PENDING` → `RUNNING` → `SUCCESS` / `FAILED`；结果先停在任务里，人工确认后才落库。
  - 技能：每次保存产生一个新版本；`ENABLED`（启用）↔ `DISABLED`（停用）；私人技能可由作者转为公司技能。
  - 一次需求的完整数据流：需求 → 测试点（挂需求）→ 用例（入库、挂需求、归到某个节点）→ 评审 → 轮次（挑用例、指派、记结果）→ 缺陷（迭代工单）→ 报告 → 「测试通过」门禁。
- **前端页面、交互与后端规则边界**：
  - 前端负责：表单校验与提示、树与列表的展示和筛选、步骤表格的编辑、轮询、导出触发。
  - 后端负责：全部业务规则（状态流转、权限、编号生成、重复判断、导入解析、报告计算、门禁）。前端传什么状态值都由后端复核。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `test` 领域 · 模块树 | 业务线下按系统的模块树增改、移动、停用，从研发任务导入模块名 | 业务线与系统目录本身 | 入：业务线、系统、父模块、名称；出：树 | 业务线目录、需求的研发任务草稿 |
| `test` 领域 · 用例库 | 用例增改查、状态流转、修改记录、挂需求、Excel 导入导出、复用候选 | 用例的执行 | 入：用例字段、筛选、Excel；出：分页、Excel | 模块树、需求记录 |
| `test` 领域 · 测试点 | 挂在需求上的测试点增改、确认、覆盖统计 | 测试点的 AI 生成（由生成任务负责） | 入：需求编号、测试点字段；出：覆盖情况 | 需求记录、用例库 |
| `test` 领域 · 评审 | 发起评审、逐条结论、意见、结束评审并回写用例状态 | 缺陷 | 入：用例、评审人、结论；出：评审详情 | 用例库 |
| `test` 领域 · 轮次 | 建轮次、勾用例、指派、记结果、截图、关闭出报告、回归带入、按系统复用 | 员工运行本身 | 入：轮次字段、结果；出：轮次详情、报告 | 用例库、附件、迭代工单 |
| `test` 领域 · 门禁 | 「测试通过」前检查最近一轮和未关闭的严重缺陷 | 谁能点（已由 REQ-d4ba7da5 定） | 入：需求、理由；出：通过或拦截原因 | 轮次、迭代工单 |
| `test` 领域 · 自动执行 | 开关、把勾选的用例交给员工、接收并校验回写、出错归类 | 员工怎么执行 | 入：轮次；出：每条用例的结果和证据 | 技能中心、数字员工运行 |
| `test` 领域 · 生成任务与桥接 | 两个 AI 场景的后台执行与轮询；从 TestHub 或 Excel 一次性导入 | 模型本身的优劣 | 入：需求、技能；出：待确认的测试点或用例 | 技能中心、AI 网关、TestHub 接口 |
| `skill` 领域 | 技能增改查、版本、发布、停用、回退、复制、引用；运行时把技能交给模型或员工 | 技能内容的好坏 | 入：技能字段、引用；出：技能详情、给运行用的技能清单 | 无（被 `test` 领域依赖） |
| 既有 · 需求推进 | 调用门禁、记录带缺陷通过的理由 | 测试规则本身 | — | `test` 领域 |
| 既有 · 迭代工单 | 多一种来源和三个关联列，列表可按来源筛选 | 测试逻辑 | — | — |
| 既有 · 附件 | 多一组 `TEST_ROUND_CASE` 的存取方法 | 业务校验 | — | — |
| 前端 · 测试页签 | 显示测试汇总、测试点、关联用例、轮次概况，提供生成、复用、建轮次入口 | 规则判断 | — | 后端全部接口 |
| 前端 · 用例库、轮次、技能中心页 | 浏览与操作 | 规则判断 | — | 后端全部接口 |

## 3. 契约与数据模型

### 3.1 数据库

迁移脚本都放 `workhub-bootstrap/src/main/resources/db/schema/mysql`，按期拆成五个文件，执行顺序即文件名顺序。建表统一 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci`（与库里 130 张表一致）；公共列沿用现有惯例：`id BIGINT AUTO_INCREMENT`、`created_by VARCHAR(64) NOT NULL`、`created_at` / `updated_at DATETIME`（后者 `ON UPDATE`）、`version BIGINT NOT NULL DEFAULT 0`。无外键。

**排序规则约束**：新表之间、新表与旧表一律不按字符列等值连接。需求、轮次、用例、工单之间只用数字主键关联；业务线编码、系统名、账号只是带过来的字符串，只和参数比较。

**编号**：用例 `TC` + `yyyyMM` + 四位序号，评审 `TR` + 同样规则，各用一张按月计数的小表，取号顺序照抄需求单（`INSERT IGNORE` → `FOR UPDATE` → `UPDATE`）。

| 表 | 用途 | 关键列与约束 |
| --- | --- | --- |
| `pm_test_module` | 模块树 | `business_line_code`、`system_name`、`parent_id`（顶层为 0）、`module_name`、`path`（只含祖先，不含自己：顶层是 `/`，顶层节点 5 的下级是 `/5/`；取下级用「节点.path + 节点.id + /」作前缀）、`depth`（1–4）、`sort_order`、`status`（`ENABLED` / `DISABLED`） |
| `pm_test_case` | 用例库 | `case_no` 唯一；`business_line_code`、`system_name`（可空串）、`module_id`（0 表示不在模块树里）；三者决定归属：`module_id > 0` 是模块级，`module_id = 0` 且 `system_name` 非空是系统级，否则是业务线级；`title`（≤300）、`preconditions`、`steps_json`、`expected_result`、`data_requirements`、`priority`（P0–P3）、`case_type`、`status`、`source`、`origin`、`owner_user_name`（维护人）、`updated_by` |
| `pm_test_case_seq` / `pm_test_review_seq` | 按月计数 | `period CHAR(6)` 主键、`last_no` |
| `pm_test_case_link` | 用例挂需求 | `case_id`、`intake_id`、`link_type`（`NEW` 新写 / `REUSE` 复用）；`(case_id, intake_id)` 唯一 |
| `pm_test_case_history` | 用例修改记录 | `case_id`、`action_type`（`CREATE` / `UPDATE` / `STATUS` / `REVIEW` / `IMPORT`）、`change_summary`、`detail_json`（改了哪些字段、前后值）、`operator_user_name` |
| `pm_test_point` | 测试点 | `intake_id`、`title`、`description`、`module_name`（建议的模块）、`requirement_source`（需求出处）、`scene_type`（`NORMAL` / `ABNORMAL` / `BOUNDARY`）、`risk_level`（`HIGH` / `MEDIUM` / `LOW` / `UNKNOWN`）、`status`、`case_id`（可空）、`sort_order` |
| `pm_test_review` | 用例评审 | `review_no` 唯一、`title`、`status`、`reviewers_json`、`closed_by`、`closed_at` |
| `pm_test_review_item` | 评审里每人对每条用例的结论 | `review_id`、`case_id`、`reviewer_user_name`、`conclusion`（`PENDING` / `PASS` / `REJECT`）、`comment`、`reviewed_at`；`(review_id, case_id, reviewer_user_name)` 唯一 |
| `pm_test_review_comment` | 评审意见 | `review_id`、`case_id`（可空，空表示整场评审的意见）、`author_user_name`、`content`（≤2000） |
| `pm_test_round` | 测试轮次 | `intake_id`、`seq_no`、`title`、`round_type`（`SMOKE` 冒烟 / `FUNCTION` 功能 / `REGRESSION` 回归）、`environment_code`、`status`（`OPEN` / `CLOSED`）、`auto_execute_enabled TINYINT(1) NOT NULL DEFAULT 0`、`execute_agent_id`、`execute_status`（`RUNNING` / `COMPLETED` / `FAILED` / `CANCELLED`，空表示没启动过）、`execute_run_id`、`execute_summary`、`skill_ids_json`（这次执行临时加选的技能）、`report_json`、`waiver_reason`、`waived_by`、`waived_at`、`closed_by`、`closed_at`；`(intake_id, seq_no)` 唯一 |
| `pm_test_round_case` | 轮次里的用例与结果 | `round_id`、`case_id`、`intake_id`、`assignee_user_name`、`result`、`result_source`（`HUMAN` / `AGENT`）、`ai_reason`（AI 的判断理由，或执行出错的原因）、`agent_run_id`、`ticket_id`（提的缺陷工单）、`remark`、`tested_by`、`tested_at`；`(round_id, case_id)` 唯一 |
| `pm_test_generation_task` | AI 生成的后台任务 | `intake_id`、`task_type`（`TEST_POINT` / `CASE`）、`status`、`skill_ids_json`（发起时实际用到的技能）、`input_json`、`result_json`、`error_message`、`started_at`、`finished_at` |
| `pm_skill` | 技能 | `skill_code`（小写字母、数字、连字符，≤64，即目录名）、`name`、`description`（什么时候用）、`scope`（`COMPANY` / `PERSONAL`）、`owner_key`（公司技能为空串，私人技能为作者账号）、`status`、`current_version_id`、`current_version_no`、`source`（`MANUAL` / `TESTHUB` / `SKILL_MD`）、`source_origin`；`(scope, owner_key, skill_code)` 唯一 |
| `pm_skill_version` | 技能的每个版本 | `skill_id`、`version_no`、`body_md`（正文，不含文件头）、`body_hash`、`change_note`、`created_by`；`(skill_id, version_no)` 唯一 |
| `pm_skill_ref` | 谁引用了技能 | `skill_id`、`ref_type`（`AI_SCENE` / `AGENT`）、`ref_key`（场景编码或员工编码）；`(skill_id, ref_type, ref_key)` 唯一 |
| `pm_iteration_ticket`（改） | 多一种缺陷来源 | 新增可空列 `intake_id`、`test_round_id`、`test_case_id`、`zentao_bug_id`；`source_type` 多一个取值 `TEST_BUG` |

**技能文件的格式**：和 ZCode 的技能格式一致，一个目录加一份 `SKILL.md`。文件头（`name`、`description`）由平台按 `skill_code`、`name`、`description` 生成，`body_md` 是文件头以下的正文。所以写盘就是「文件头 + 正文」，在本机 ZCode 里也能直接用。用户粘贴一份带文件头的 `SKILL.md` 时，导入逻辑把文件头剥掉、取其中的名称和描述。

**迭代工单的改动**：`ALTER TABLE pm_iteration_ticket ADD COLUMN` 四个可空列，不幂等，靠 Flyway 历史，和现有做法一致。

### 3.2 权限

权限码与菜单一并写进迁移，写法照抄 `V20261223_160000:176-239`，并显式授给 `SUPER_ADMIN`、`SYSTEM_ADMIN`。

| 权限码 | 类型 | 含义 |
| --- | --- | --- |
| `test:case:view` | 菜单（挂在 `intake:view` 下，路由 `/demands/cases`） | 看用例库，也是看需求「测试」页签里用例和轮次的前提 |
| `test:case:edit` | 按钮 | 新建、修改用例，导入导出，挂需求 |
| `test:case:review` | 按钮 | 发起评审、给结论、结束评审 |
| `test:module:manage` | 按钮 | 模块树的新建、改名、移动、停用、导入 |
| `test:point:edit` | 按钮 | 测试点的增改、确认，发起 AI 生成 |
| `test:round:view` | 按钮 | 看轮次详情和报告 |
| `test:round:operate` | 按钮 | 建轮次、加用例、指派、记结果、传截图、提缺陷 |
| `test:round:close` | 按钮 | 关闭轮次 |
| `test:auto-execute` | 按钮 | 打开自动执行并启动 |
| `skill:view` | 菜单（顶层，路由 `/skills`） | 看公司技能和自己的私人技能 |
| `skill:edit` | 按钮 | 新建、修改自己的技能、发布为公司技能、复制 |
| `skill:manage` | 按钮 | 改和停用别人的公司技能、回退版本、维护 AI 场景和员工的技能引用 |

新增内置角色 `TESTER`（测试人员）：`intake:view`、`intake:record:view`、`intake:stage:operate`（测试负责人要点「测试通过」，现有的 `DEV` 角色缺这个码，见已知配置缺口）、`agent:view`、`agent:task:operate`（发起员工运行要它）、`demand:ticket:view`、`skill:view`、`skill:edit`，以及上表除 `skill:manage` 外的全部测试权限。

**其他登记点**（都不在权限表里）：会话来源多一个 `TEST_EXECUTE`（`AgentConversationEntity`）；平台工具多一个 `report_test_case_results`（`McpCapabilityCatalog`、`McpRuntimeService`）；AI 场景多两个（`AiUseCaseDefinitions` 和 `ai_use_case_config`）；配置项多一个 `test.autoExecute.enabled`（`sys_config_item`，默认 `true`）。

规则：
- 私人技能只有作者能看、能改；公司技能全员能看，只有作者和有 `skill:manage` 的人能改、能停用。
- 关闭轮次要 `test:round:close`；轮次一旦关闭，结果不能再改。
- 「测试通过」谁能点仍由 REQ-d4ba7da5 的阶段处理人决定，本需求只加门禁。

### 3.3 接口

统一前缀与返回包装沿用现状：`ApiResponse<T>`，分页 `PageResponse<T>`，校验失败抛 `IllegalArgumentException`（转 400），当前用户取 `authentication.getName()`。下表只列路径、方法和要点；字段语义见 3.4。

| 领域 | 方法与路径 | 要点 |
| --- | --- | --- |
| 模块树 | `GET /api/test/modules?businessLineCode=&systemName=` | 整棵树，带每个节点直接挂着的用例数 |
| | `POST /api/test/modules`；`PUT /api/test/modules/{id}`；`POST /api/test/modules/{id}/move`、`/disable`、`/enable` | 新建、改名、移动、停用、启用 |
| | `POST /api/test/modules/import-from-intake/{intakeId}` | 把需求研发任务里的模块名导入成各涉及系统的顶层模块；返回新建了哪些、已有哪些 |
| 用例 | `GET /api/test/cases` | 筛选：业务线、系统、模块（`includeChildren` 是否含下级）、关键字、优先级、类型、状态、需求编号；分页 |
| | `GET /api/test/cases/{id}`、`/history`、`/rounds` | 详情、修改记录、跑过哪些轮次 |
| | `POST /api/test/cases`；`PUT /api/test/cases/{id}`；`POST /api/test/cases/{id}/status` | 修改要带 `expectedVersion`，不一致返回 400 |
| | `POST /api/test/cases/{id}/links`；`DELETE /api/test/cases/{id}/links/{intakeId}`；`POST /api/test/cases/link-batch` | 挂需求、解除、批量挂（「按系统复用」勾选后调用） |
| | `GET /api/test/cases/leaf-counts?businessLineCode=` | 左树每个节点的数字：直接挂在该节点下的在用用例数 |
| | `GET /api/test/cases/export`、`/import-template`；`POST /api/test/cases/import` | 导出与导入都用表头名识别，兼容 TestHub 的 7 列 |
| | `GET /api/test/cases/reuse-candidates?intakeId=` | 按系统复用：需求涉及的每个系统下的模块和用例数 |
| 测试点 | `GET /api/test/points?intakeId=`；`POST /api/test/points`；`POST /api/test/points/{id}/status` | 查、手工加、确认或忽略 |
| | `GET /api/test/points/coverage?intakeId=` | 已确认的测试点里有多少已经有用例 |
| 评审 | `GET /api/test/reviews`、`POST /api/test/reviews`、`GET /api/test/reviews/{id}` | 列表、发起、详情 |
| | `POST /api/test/reviews/{id}/items/{caseId}/conclusion`、`/comments`、`/close` | 给结论、提意见、结束 |
| 轮次 | `GET /api/test/rounds?intakeId=`、`POST /api/test/rounds`、`GET /api/test/rounds/{id}` | 列表、新建（需求要到「开发完成」及以后）、详情 |
| | `POST /api/test/rounds/{id}/cases` | 加用例；类型是回归时可直接带上上一轮没通过的用例 |
| | `PUT /api/test/rounds/{id}/cases/{roundCaseId}/result` | 记结果、备注 |
| | `POST` / `GET` / `DELETE /api/test/rounds/{id}/cases/{roundCaseId}/evidence` | 截图证据，最多 6 张，单张 20MB |
| | `POST /api/test/rounds/{id}/cases/{roundCaseId}/defect` | 一键提缺陷 |
| | `GET /api/test/rounds/{id}/execution`、`POST /api/test/rounds/{id}/auto-execute` | 自动执行的进度、启动 |
| | `POST /api/test/rounds/{id}/close` | 关闭并出报告 |
| 需求测试汇总与选项 | `GET /api/test/intakes/{intakeId}/overview`、`GET /api/test/options`；门禁预检 `GET /api/test/intakes/{intakeId}/test-gate` | 「测试」页签的汇总；测试页面的下拉选项（启用的业务线和账号。测试角色没有权限调项目管理、系统管理里的同类接口，所以测试领域自己给一份）；门禁预检 |
| 阶段推进（改） | `IntakeStageActionRequest` 加 `testWaiverReason` | 「测试通过」被拦时填的理由 |
| 生成 | `POST /api/test/generations`、`GET /api/test/generations/{id}`、`POST /api/test/generations/{id}/confirm` | 发起、轮询、确认落库 |
| TestHub 桥接 | `POST /api/test/imports/testhub` | 一次性导入，凭据只在这次请求里用，不落库、不写日志 |
| 技能 | `GET /api/skills?scope=&keyword=`、`GET /api/skills/{id}`、`/versions`、`/refs`、`/export` | 列表、详情、版本、引用、下载 `SKILL.md` |
| | `POST /api/skills`；`PUT /api/skills/{id}`；`POST /api/skills/{id}/status`、`/publish`、`/copy`、`/rollback` | 新建、修改（带 `expectedVersion`）、停用启用、发布为公司技能、复制成私人技能、回退 |
| | `POST /api/skills/{id}/refs`；`DELETE /api/skills/{id}/refs/{refId}` | 维护引用（要 `skill:manage`） |

### 3.4 字段语义、默认值与规则

- **错误码约定**：仓库的异常处理只有 400、403、500 三种，没有 409。下文的「返回 400」是带明确中文提示的业务校验失败，包括版本冲突、重名、状态不允许；「403」是没有权限。模块树的「同父同名的启用节点唯一」在服务层校验（新建、改名、启用、移动前查重），没有建数据库唯一键，这样可以先停用再在原位置建同名模块。
- **用例**：
  - `steps_json` 是数组，每项 `{"no":1,"action":"…","expected":"…"}`；步骤号由后端按顺序重排；单步动作和预期各 ≤1000 字；页面提示「建议不超过七步」，不强制。
  - `priority` 必填，默认 `P1`；`case_type` 默认 `FUNCTION`；`status` 新建默认 `DRAFT`；`source` 手工为 `MANUAL`，导入为 `IMPORT`，AI 生成后确认为 `AI`；`owner_user_name` 默认创建人。
  - 修改时逐字段比较，只要有变化就写一条修改记录（`UPDATE`，`detail_json` 记字段名、前值、后值），`version` 加一。
  - `DRAFT` 和 `IN_REVIEW` 可改内容；`REVIEWED` 的用例改内容后退回 `DRAFT`；`DEPRECATED` 不能改。
  - 废弃的用例不能再加入轮次；已经在进行中的轮次里的不受影响。
- **归属**：三条路只走一条，后端按 `module_id`、`system_name` 是否为空判定，前端按用户选的节点填。选了模块时 `system_name` 取该模块的系统，不信任前端传值。
- **挂需求**：需求必须存在；重复挂返回 400。解除挂接不影响已有的轮次记录。
- **Excel 导入**：
  - 按表头名识别列，必须有「用例标题」「操作步骤」「预期结果」，其余列可缺。认 TestHub 的全部表头：优先级「低 / 中 / 高 / 紧急」或英文对应 P3 / P2 / P1 / P0，认不出来按 P1 并在结果里提示；测试类型「功能测试 / 集成测试 / API测试 / UI测试 / 性能测试 / 安全测试」或英文对应功能 / 接口 / 界面 / 性能 / 安全（集成测试归到功能）。
  - 「操作步骤」一行一步，写成步骤表格，每步的预期留空，整段「预期结果」放到整体预期。
  - 归属（业务线、系统、模块）由导入页面选，不写在 Excel 里，和 TestHub 的做法一致。TestHub 导出的「测试用例编号」「关联项目」「作者」「创建时间」不导入。
  - 返回：成功条数、失败条数、每条失败的行号和原因。成功的才落库，同一行内校验失败不影响其他行。
  - WorkHub 自己导出时多带「用例编号」「归属」「状态」「维护人」「关联需求」，这些列在导入时忽略（编号重新生成，避免和库里的冲突）。
- **测试点覆盖**：覆盖率 = `case_id` 非空的已确认测试点 ÷ 已确认测试点；没有已确认的测试点时显示「还没有测试点」，不显示 0%。
- **评审**：用例必须不是废弃状态；同一条用例在一场评审里只出现一次；评审人 1–10 个。结束时逐条判定：有人「有问题」就把用例退回 `DRAFT`，否则（含还没给结论的）转 `REVIEWED`，并各写一条修改记录。
- **轮次**：
  - 只能对「开发完成、测试中、待验收、待上线、已完成」的需求建轮次。
  - 同一条用例在一轮里只能出现一次。回归轮带入上一轮：取该需求上一轮结果不是 `PASS` 的用例（失败、阻塞、跳过、执行出错、未执行）。
  - 关闭时：还有 `PENDING` 的用例按「未执行」计入报告，不拦。关闭后生成 `report_json` 并写入轮次，内容见下。
  - 人工改员工写回的结果：`result_source` 变成 `HUMAN`，`ai_reason` 保留，修改记录进 `remark` 的追加。
- **报告**（`TestRoundReport`）：轮次序号、标题、类型、环境、起止时间；总数、通过、失败、阻塞、跳过、执行出错、未执行；通过率 = 通过 ÷（通过 + 失败），分母为 0 时为空（执行出错、阻塞、跳过、未执行都不进分母）；缺陷按严重程度的总数和未关闭数；失败明细、出错明细（带原因）；一段总结文字。
- **门禁**（`test-gate` 与 `advanceStage` 共用一个规则）：
  1. 没建过轮次：不卡。
  2. 最近一轮（`seq_no` 最大）没关闭：拦下，提示先结束这一轮。
  3. 本需求下有来源是测试缺陷、严重程度 P0 或 P1、状态不是「已关闭」的工单：拦下；填了理由（至少 5 个字）可以通过，理由记在最近一轮的 `waiver_reason`，并写一条需求修改历史。
  4. 通过。
- **一键提缺陷**：只有结果是失败或阻塞的用例能提；同一条轮次用例只能提一张。工单标题是「[测试缺陷] 用例标题」，业务线取需求的，环境取轮次的，系统取用例的，研发负责人和测试负责人取需求的，`dev_owner` 取需求的研发负责人，初始状态「待开发」，六个自动化开关都是关。P3 沿用工单现有的限制。
- **技能**：
  - `skill_code` 创建后不能改（它是目录名）；`name` ≤128，`description` ≤1024，`body_md` ≤200KB。
  - 公司技能同编码全局只能有一个；私人技能同一个人同编码只能有一个。转为公司技能时如果公司里已有同编码技能，返回 400 并提示改编码（做法：复制一份再发布）。
  - 每次保存正文都生成新版本；只改名称或描述不升版本号，但更新 `updated_at`。回退是把指定版本的正文复制成一个新版本，不是删掉后面的版本。
  - 停用后：AI 场景和员工运行都解析不到它；页面上「被谁引用」照常显示，便于排查。
  - 不做物理删除。

### 3.5 AI 生成与自动执行

本节依据的事实（2026-12-25 只读核对，路径见第 1 节的目录约定）：

- AI 场景调用没有工作目录：`AiGatewayRequest.withVariables(场景编码, 变量, null, …, 输出格式)` 后 `executeStructured`。变量必须在场景的白名单里，值不能是 null（可选内容传空串），模板占位符是 `${变量名}`。最接近的现成例子是提测审核 `IntakeSubmitTestReviewService.startReview` / `executeReview`（`:129-155`、`:256-295`）：先落一条 `PENDING`，再用 `workhubTaskExecutor` 异步执行，结果或异常都回写同一条记录。
- 新场景必须在代码里登记（`AiUseCaseDefinitions.java:64-82`），数据库里的配置在 `ai_use_case_config`（主键列 `use_case_code`，提示词校验和用 `SHA2(@tpl, 256)`）。
- 员工的一轮运行：`AgentConversationService.startPatrolTurn(agentId, source, sourceRef, title, content, requestedBy, scope)`（`:321`）在一个事务里建会话、写消息、把运行入队；发起人要有 `agent:task:operate`（`AgentWorkbenchService.java:316`）；消息上限 12000 字符；真正执行由 `AgentExecutionCoordinator.drain()` 领取，可立即调用它而不等 5 秒。新来源要登记在 `AgentConversationEntity` 并由 `isKnownSource` 放行。
- 每轮运行新建一个独立目录 `{根}/.agent-turns/{员工}/{随机}`（`AgentMemoryWorkspace` 构造器，`:28-54`），在里面写 `AGENTS.md` 等文件；启动 CLI 时环境里的用户目录指向 `{目录}/home`，工作目录是 `{目录}/work`；轮次结束整目录删除。对话轮次没有关掉 CLI 的技能功能。
- 运行到终态后有钩子 `AgentTurnHooks.afterTurn(runId)`（`:62-90`），在执行线程上直接调用、尽力执行；执行线程抛异常时不跑钩子，靠各钩子的 `reconcile()` 兜底。
- 平台工具是全局注册的，不按员工裁剪。新增工具要改三处：`McpCapabilityCatalog` 登记、`McpRuntimeService.registerAgentChatBridgeTools` 注册、一个处理类（仿 `AgentReportToolService`，用 `memory.requireTool` 取当前运行）。
- 员工的岗位是字典 `agentPosition`，其中已有 `TEST`（测试）；业务线范围在员工配置的 `scopes` 里。

**① 技能怎么交给模型或员工**

- AI 场景：每个引用技能的场景在白名单里加一个 `skills` 变量，提示词模板里留出 `${skills}`。发起时把该场景引用的、状态是启用的技能按「公司技能在前」拼成一段文本（每个技能带名称、描述、正文），放进 `skills` 变量。发起人临时加选的私人技能（只能选自己的）接在后面。没有任何可用技能时传空串，并在任务上记一句「本次没有用到技能」。
- 员工运行：在 `AgentMemoryWorkspace` 建好每轮目录之后，把员工绑定的、启用的技能写成 `SKILL.md`。写两处：工作目录 `{目录}/work/.zcode/skills/{技能编码}/SKILL.md` 和用户目录 `{目录}/home/.zcode/skills/{技能编码}/SKILL.md`，内容和文件头由 `skill_code`、`name`、`description`、`body_md` 生成。所有写入都走 `AgentMemoryFiles` 带路径校验的方法。技能清单由上层在创建这轮目录前解析好传进来，解析规则是「员工绑定的技能 + 这次运行来源指定的技能」。
- 没有验证的一点：员工所用 CLI 实际从哪个目录发现技能，仓库里没有先例，要在真实实例上实测一次；两处都写是为了不依赖其中一处。

**② 两个 AI 场景**

| 场景编码 | 名称 | 输入变量 | 输出 |
| --- | --- | --- | --- |
| `intake.test-point.generate` | 测试点提取 | `requirementTitle`、`requirementSummary`（需求正文和结构化字段）、`clarification`（澄清结论）、`workItems`（研发任务：模块、系统、涉及表和接口）、`involvedSystems`、`skills` | `clarifyQuestions[]`（澄清问题）、`hiddenRisks[]`（隐性风险）、`coverageSummary`（覆盖度摘要）、`testPoints[]`（`title`、`description`、`moduleName`、`requirementSource`、`sceneType`、`riskLevel`） |
| `intake.test-case.generate` | 用例编写 | 上面全部，再加 `testPoints`（已确认的测试点） | `cases[]`（`testPointRef` 对应的测试点、`title`、`moduleName`、`priority`、`caseType`、`preconditions`、`steps[]`（`action`、`expected`）、`expectedResult`、`dataRequirements`） |

- 两个场景都是 `MODEL_ONLY`（不需要工具），输出格式是代码里的 JSON 常量（仿提测审核的 `OUTPUT_SCHEMA`），数据库里 `json_schema_enabled = 1`。
- 提示词只写输入有哪些、输出什么格式；专业经验全在技能里。默认各绑定一个公司技能：测试点提取绑「需求分析与测试点提取」，用例编写绑「测试用例编写」。
- 场景可以由管理员改绑别的技能（技能中心的「引用」），停用的技能解析不到。

**③ 生成任务**

- 发起：`POST /api/test/generations`，入参是需求、任务类型（出测试点 / 出用例）、出用例时要用的测试点、临时加选的技能。同一需求同一类型已有未结束的任务时，直接返回那条，不重复发起。
- 执行：落一条 `PENDING`，在 `workhubTaskExecutor` 上异步执行；开始时把实际解析到的技能编码记进 `skill_ids_json`；模型输出解析成功记 `SUCCESS` 和 `result_json`，失败记 `FAILED` 和 `error_message`（截到 500 字）。任务本身不产生任何用例或测试点。
- 轮询：`GET /api/test/generations/{id}`，前端每 3 秒一次，到终态停。
- 确认：`POST /api/test/generations/{id}/confirm`，带上要采用的条目序号。
  - 出测试点的任务：选中的测试点落库，状态直接是「已确认」，同时写一条需求修改历史（「AI 生成测试点 N 条，确认 M 条」）。没选中的不落库，仍可在任务详情里看到。
  - 出用例的任务：选中的用例进用例库，状态 `DRAFT`、来源 `AI`，归属按用例里的模块名到需求涉及系统的模块树里找同名模块；找不到就归到确认时页面指定的节点。同时挂到需求（`NEW`），并把对应测试点的 `case_id` 填上。

**④ 自动执行**

- 开关：`pm_test_round.auto_execute_enabled` 默认 0。关着时建轮次、加用例、记结果、关闭都不产生任何员工运行。打开后要先选一个员工才能启动。
- 选员工：下拉默认只列启用的、岗位是「测试」的员工；只有一个可用时自动带出。全局配置项 `test.autoExecute.enabled`（`sys_config_item`，默认 `true`）关掉后，所有轮次的自动执行入口都不可用。
- 启动：`POST /api/test/rounds/{id}/auto-execute`。规则：
  1. 轮次必须是进行中，开关是开的，还没有正在跑的执行。
  2. 只交给她还没出结果的用例（`PENDING`），已经在跑的员工运行不重复交。
  3. 用 `startPatrolTurn` 发起一轮，来源是新增的 `TEST_EXECUTE`，`sourceRef` 是轮次编号，发起人是点启动的人（要有 `agent:task:operate`，已授给 `TESTER` 角色）。消息里写清：需求是什么、环境、每条用例的编号和步骤、结果只能是通过 / 失败 / 执行出错、怎么调用回写工具、做不了就回写执行出错并写明原因。技能正文不进消息（受 12000 字符限制），走 ① 的写文件。
  4. 轮次记下 `execute_status = RUNNING` 和运行编号；事务提交后立即调一次 `drain()`。
- 回写：新增平台工具 `report_test_case_results`，入参是一组 `{caseId, result, reason, evidencePath}`。v1.7：这个入参的 `minItems` 一度写成数组 `[1]`，上游模型因此拒收整条请求；现在所有工具注册时都由 `McpToolSchemas` 核对入参定义里关键字的取值类型，写错即注册失败（Tasks 5.7）。
  1. 只有本次运行的来源是 `TEST_EXECUTE` 时可用，其他会话调用直接拒绝。
  2. `caseId` 必须属于这次运行对应的轮次；`result` 只认 `PASS`、`FAIL`、`ERROR`、`SKIPPED`；一条用例本轮只能回写一次。
  3. 写入 `result`、`result_source = AGENT`、`ai_reason`、`agent_run_id`；`evidencePath` 给了就把工作目录里的图片存成这条轮次用例的截图证据。
  4. 人工之后可以改结果，改了 `result_source` 变成 `HUMAN`，`ai_reason` 留着。
- 执行出错（`ERROR`）：两种来源都回写这个结果，原因写进 `ai_reason`——环境或 AI 自身出了问题（模型不可用、接口连不上）；员工判断自己做不了（缺工具、缺测试数据、需要人确认）。不计入通过率，不生成缺陷，页面把它和失败分开展示，交回人工。
- 收口：在 `AgentTurnHooks.afterTurn` 里按来源 `TEST_EXECUTE` 分支处理。运行是 `COMPLETED`：还没回写的用例标成 `ERROR`，原因「员工运行结束但没有回写这条用例」；`FAILED` / `CANCELLED`：没回写的标成 `ERROR`，原因「员工运行异常结束」或「员工运行被取消」。轮次的 `execute_status` 跟着落成 `COMPLETED` / `FAILED` / `CANCELLED`，并写一句汇总。另有 `reconcile()`：执行状态还是 `RUNNING`、而运行已经是终态（或租约已失联）的轮次，按同样的规则补收口。
- 进度：`GET /api/test/rounds/{id}/execution` 返回执行状态、已回写条数、未回写条数；页面每 5 秒轮询一次，到终态停。结束时给启动人发一条站内信，直达轮次页。
- AI 判失败的不自动提缺陷：失败用例旁边有「提缺陷」按钮，由测试同学看过证据后一键提。
- 页面操作类的用例：员工没有浏览器工具时，由它判断做不了并回写成 `ERROR`。给员工补浏览器工具不在这次范围里（见第 6 节 D12）。

**⑤ TestHub 桥接（一次性导入）**

- `POST /api/test/imports/testhub`，入参：TestHub 地址、账号、密码、可选的项目过滤、归属（业务线、系统、模块）、要挂的需求、是否只预览。
- 后端用账号登录，读 AI 用例列表，逐条映射后登出；凭据只在这次请求的内存里用。
- 映射：`steps[]`（`step_number / action / expected`）原样进步骤表格；`data_requirements` 进测试数据要求；优先级「紧急 / 高 / 中 / 低」对应 P0–P3；类型「功能 / 接口」对应功能 / 接口；状态 `DRAFT`，来源 `IMPORT`，`origin` 记 `testhub:generated-case:{id}`；挂到指定的需求和归属节点。
- 去重按 `origin`：已经导入过的跳过并在结果里计数。返回成功数、跳过数、失败明细。TestHub 不在线时直接报错，不影响其他功能。

## 4. 非功能约束

- **安全与权限**：
  - 全部接口用 `@PreAuthorize` 按权限码控制；Service 里用 `permissions.requireActiveUser(operator)` 复核操作人。
  - 私人技能的可见性在 SQL 里按作者过滤，不靠前端。
  - TestHub 的账号密码只在一次桥接请求的内存里用，不落库、不写日志、不进异常信息。
  - AI 生成的内容和员工写回的理由都是不可信文本：入库前按长度截断，前端一律按纯文本渲染。
  - 自动执行沿用数字员工既有的隔离和只读工具边界，不新增任何有写权限的工具。
- **性能、容量和时效**：用例列表分页；模块树按业务线整棵取（量小）；轮次详情一次取齐；生成任务和自动执行都是后台执行，前端每 3–5 秒轮询一次。
- **失败处理、降级与补偿**：
  - AI 生成失败：任务记 `FAILED` 和错误信息，不产生任何数据。
  - 自动执行：员工运行异常退出时，轮次里还没回写的用例标成 `ERROR`，原因写「员工运行异常结束」；模型不可用、员工判断做不了，都归到 `ERROR` 并写明原因，不算失败、不生成缺陷。
  - TestHub 不在线：桥接导入直接报错，不影响其他功能。
- **日志、监控、告警与审计**：用例每次修改、评审结论、轮次结果、门禁放行理由、技能每个版本都有表记录；自动执行的启动和结束写一条运行记录。

## 5. 交付与回滚

- **影响系统和发布顺序**：先执行数据库迁移，再发后端，最后发前端。五期各有独立迁移，可以分期合并。
- **灰度或开关**：自动执行天然是灰度的（每轮一个开关，默认关）。全局另留一个配置项 `test.autoExecute.enabled`（`sys_config_item`，默认 `true`），出问题时关掉它，所有轮次的自动执行入口都不可用，人工执行不受影响。
- **数据备份与前后校验**：迁移只新增表和可空列，不动已有数据。迁移后核对：新表存在且排序规则正确、`TESTER` 角色和权限码已写入、四个公司技能的版本 1 存在。
- **回滚条件、步骤与不可逆部分**：代码回滚后，新表留着不影响旧代码；「测试缺陷」来源的工单在旧版工单列表里照常显示。不可逆的只有已产生的业务数据（用例、轮次、报告），回滚时不清。
- **生效并核实后需要更新的文档**：平台《现状》《迭代日志》的回填照现有做法（先备份再用工具直接改两行）。

## 6. 一致性与待确认

- **Proposal 每项目标的设计承接位置**：

| 验收条件 | 承接位置 | 任务 |
| --- | --- | --- |
| AC-01 测试负责人 | REQ-d4ba7da5 已交付，本需求只复核 | T-01 |
| AC-02 测试页签 | 3.3 需求测试汇总；前端测试页签 | T-02、T-10 |
| AC-03 用例库与模块树 | 3.1、3.4 用例与归属 | T-03 至 T-08 |
| AC-04 Excel 导入 | 3.4 Excel 导入 | T-05 |
| AC-05 评审 | 3.4 评审 | T-06、T-09 |
| AC-06 轮次 | 3.4 轮次 | T-15、T-16、T-20 |
| AC-07 提缺陷 | 3.4 一键提缺陷 | T-18 |
| AC-08 报告 | 3.4 报告 | T-16、T-20 |
| AC-09 门禁 | 3.4 门禁 | T-17 |
| AC-10 桥接导入 | 3.5 | T-23 |
| AC-11 两个 AI 场景 | 3.5 | T-21、T-22、T-24 |
| AC-12 测试角色 | 3.2 权限 | T-01、T-02 |
| AC-13 技能中心 | 3.1、3.4 技能 | T-11 至 T-13 |
| AC-14 自动执行开关 | 3.5 | T-19 |
| AC-15 执行出错 | 3.5 | T-19 |
| AC-16 按系统复用 | 3.3 复用候选 | T-05、T-10 |
| AC-17 四个技能 | 迁移里的初始数据 | T-11 |
| AC-18 用例要素与追溯 | 3.1、3.4 | T-05、T-07、T-16 |

- **明确非范围是否被保持**：不整体搬迁 TestHub、不做脚本生成和执行引擎、不做禅道用例同步、不做技能市场和审核、自动执行不做测试数据准备——都没有涉及。
- **用户没有回答的问题，按下面的默认做法做**：
  - D6、D7（用例现在放哪、最痛的是哪几条）：导入做成按表头名识别的通用 Excel 导入，TestHub 的 114 条可以直接导；上线后按实际反馈再调。
  - D9 用哪个员工执行：按推荐做法，建轮次时默认只列岗位是「测试」的启用的员工（岗位字典里已有 `TEST`），只有一个可用时自动带出，可以换。不新增「业务线 → 员工」的配置项。
  - D12 浏览器工具：这次只做平台侧，不在服务器上安装任何软件。员工没有浏览器工具时，页面类用例由它自己判断做不了，回写成「执行出错」并写明原因，交回人工——这正是「执行出错」要覆盖的情形。装浏览器工具要用户另行授权。
  - D3 禅道缺陷：这次不推禅道（接口没验证），缺陷只留在 WorkHub 的迭代工单里；`zentao_bug_id` 列先留空。
- **待确认问题及影响**：以上默认做法如果和实际不符，改动都局限在单个任务里。
