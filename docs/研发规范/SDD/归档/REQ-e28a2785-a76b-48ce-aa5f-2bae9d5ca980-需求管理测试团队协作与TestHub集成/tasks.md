# Tasks：需求管理测试团队协作与 TestHub 集成（REQ-e28a2785-a76b-48ce-aa5f-2bae9d5ca980）

> SDD 流程的 Tasks。任务来自 Design 草案和 Proposal v1.6。状态不凭自述改为「已完成」，实际执行后再填证据。

## 1. 元信息

- 需求名称与编码：需求管理测试团队协作与 TestHub 集成（REQ-e28a2785-a76b-48ce-aa5f-2bae9d5ca980）
- 涉及仓库与功能域：`workhub-server`（新增 test、skill 领域；改需求推进、迭代工单、附件、AI 场景、数字员工运行）、`workhub-web`（需求详情抽屉、用例库、轮次详情、技能中心）
- 所属项目或业务线：工作台（BL000000）
- Proposal 版本：v1.6（2026-12-25）
- Design/契约版本：草案 v0.1（2026-12-25）
- 研发分支：两仓同名 `feature/REQ-e28a2785-test-collaboration`（后端从 `c5f4e59`、前端从 `448bd0d` 拉出），工作树 `D:\IDEAWorkspace\workhub-server-test-collaboration`、`D:\IDEAWorkspace\workhub-web-test-collaboration`
- 任务计划状态：用户 2026-12-25 指示开始开发，规格未经逐条确认；当天 T-01 至 T-24 开发完成，单测、回归与构建通过；同日用户指示「都合并到main然后推送」，两仓已合入 `main` 并推送，合并后在合并结果上复跑通过。未发布，迁移未在任何库上执行；真实实例上的验证待发布后做。经过见第 5 节。
- 负责人：shihao（AI 辅助实施）
- 评审人：待确认

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 测试权限码与 `TESTER` 角色迁移 | 无 | 无 | 3.2 / AC-01、AC-12 | 开发完成，单测通过 |
| T-02 | 需求测试汇总接口 | T-01 | 无 | 3.3 / AC-02 | 开发完成，单测通过 |
| T-03 | 用例库、模块树、评审、测试点的建表与权限迁移 | 无 | 无 | 3.1、3.2 / AC-03、AC-12 | 开发完成，单测通过 |
| T-04 | 后端模块树 | T-03 | 无 | 3.3、3.4 / AC-03 | 开发完成，单测通过 |
| T-05 | 后端用例库 | T-03、T-04 | T-06、T-07 可并行 | 3.3、3.4 / AC-03、AC-04、AC-16、AC-18 | 开发完成，单测通过 |
| T-06 | 后端用例评审 | T-03 | 与 T-04、T-05、T-07 并行 | 3.4 / AC-05 | 开发完成，单测通过 |
| T-07 | 后端测试点与覆盖 | T-03 | 与 T-04 至 T-06 并行 | 3.4 / AC-18 | 开发完成，单测通过 |
| T-08 | 前端用例库页 | T-04、T-05 | 无 | 2 / AC-03、AC-04 | 开发完成，构建与单测通过 |
| T-09 | 前端评审 | T-06 | T-08 之后 | 2 / AC-05 | 开发完成，构建与单测通过 |
| T-10 | 前端「测试」页签 | T-02、T-05、T-07 | T-08 之后 | 2 / AC-02、AC-16、AC-18 | 开发完成，构建与单测通过 |
| T-11 | 技能中心的建表、权限与初始技能迁移 | 无 | 无 | 3.1、3.2 / AC-13、AC-17 | 开发完成，单测通过 |
| T-12 | 后端技能中心 | T-11 | 与 P2 并行（受内存限制，实际串行） | 3.3、3.4 / AC-13 | 开发完成，单测通过 |
| T-13 | 前端技能中心页 | T-12 | 无 | 2 / AC-13 | 开发完成，构建与单测通过 |
| T-14 | 运行时把技能交给模型和员工 | T-12 | 无 | 3.5 ① / AC-13 | 开发完成，单测通过 |
| T-15 | 轮次、工单关联列、会话来源、工具登记、配置项迁移 | T-03 | 无 | 3.1、3.2 / AC-06、AC-07 | 开发完成，单测通过 |
| T-16 | 后端轮次 | T-15、T-05 | T-18 可并行 | 3.4 / AC-06、AC-08 | 开发完成，单测通过 |
| T-17 | 「测试通过」门禁 | T-16 | 无 | 3.4 / AC-09 | 开发完成，单测通过 |
| T-18 | 一键提缺陷 | T-15、T-16 | 无 | 3.4 / AC-07 | 开发完成，单测通过 |
| T-19 | 自动执行 | T-14、T-16 | 无 | 3.5 ④ / AC-14、AC-15 | 开发完成，单测通过 |
| T-20 | 前端轮次详情页 | T-16、T-17 | T-18、T-19 之后 | 2 / AC-06、AC-08、AC-09 | 开发完成，构建与单测通过 |
| T-21 | 生成任务表与两个 AI 场景 | T-03、T-11 | 无 | 3.5 ② / AC-11 | 开发完成，单测通过 |
| T-22 | 后端生成任务 | T-21、T-14、T-07 | 无 | 3.5 ③ / AC-11 | 开发完成，单测通过 |
| T-23 | TestHub 桥接导入 | T-05 | 无 | 3.5 ⑤ / AC-10 | 开发完成，单测通过 |
| T-24 | 前端生成入口与桥接导入 | T-10、T-22、T-23 | 无 | 2、3.5 / AC-10、AC-11 | 开发完成，构建与单测通过 |

执行顺序：T-01 → T-02 → T-03 → T-04 → T-05 → T-06 → T-07 → T-08 → T-09 → T-10（P1、P2 完成）→ T-11 → T-12 → T-13 → T-14（P0 完成）→ T-15 → T-16 → T-17 → T-18 → T-19 → T-20（P3 完成）→ T-21 → T-22 → T-23 → T-24（P4 完成）。无环。本机内存只够一次跑一个代理或一次构建，表里「可并行」的任务实际也串行做。

共享文件的写入协调（都在本分支内，按任务先后改，后一个任务改之前先看前一个任务的改动）：

- `IntakeService.java`、`IntakeStageActionRequest.java`：只有 T-17 改。
- `AttachmentService.java`：只有 T-16 改（加一组方法）。
- `IntakeListView.vue`：只有 T-10 改（加一行页签和一个 import）。
- `src/router/index.ts`：T-08、T-13、T-20 各加自己的路由，互不相邻。
- `AiUseCaseDefinitions.java`：T-14、T-21 各加各的。
- `AgentConversationEntity.java`、`AgentTurnHooks.java`、`AgentMemoryWorkspace.java`、`McpRuntimeService.java`、`McpCapabilityCatalog.java`：T-14 改 `AgentMemoryWorkspace`；T-19 改其余四个。

## 3. 任务明细

### T-01：测试权限码与 TESTER 角色

- 描述与目标：新增测试相关权限码和内置角色 `TESTER`，让测试同学有身份。
- 输入：Design 3.2；权限初始化写法 `V20261223_160000__intake_request_workflow.sql:176-239`。
- 输出：迁移 `V20261225_010000__test_collaboration_entry.sql`；迁移解析测试。
- 前置依赖：无。
- 允许修改范围：新增一个迁移文件；`workhub-service` 下新增一个测试类。
- 明确不修改范围：不改任何已有迁移、实体和页面。
- 验收条件：
  - [ ] 迁移在 H2 上能执行；重复执行不报错、不产生重复行。
  - [ ] `TESTER` 角色含 `intake:stage:operate` 和 `agent:task:operate`；`SUPER_ADMIN`、`SYSTEM_ADMIN` 拿到全部新权限码。
  - [ ] 边界：在已有同名权限码或角色的库上执行，不会覆盖已有的名称和排序。
- 计划验证方式（尚未执行）：迁移解析测试（仿 `IterationTicketMigrationTest`）；在开发库应用后查 `sys_role_permission` 核对（应用迁移要用户同意）。
- 状态及真实结果：开发完成。TestCollaborationEntryMigrationTest 2 个用例通过（H2 上可执行，重复执行不产生重复行）。迁移没有在任何库上执行，应用到开发库要用户同意。

### T-02：需求测试汇总接口

- 描述与目标：`GET /api/test/intakes/{intakeId}/overview` 一次返回「测试」页签要的测试信息；`GET /api/test/options` 给测试页面的下拉选项。
- 输入：Design 3.3、AC-02；`IntakeRecordEntity` 的测试字段、`IntakeSubmitTestReviewService.detail`、测试发版服务。
- 输出：`TestOverviewService`、`TestOverviewResponse`；`IntakeController` 加一个方法；单测。
- 前置依赖：T-01。
- 允许修改范围：`service/test`、`model/test` 新文件；`IntakeController` 加一个方法。
- 明确不修改范围：不改 `IntakeService`、不改需求详情的既有返回。
- 验收条件：
  - [ ] 返回测试负责人、计划与实际提测日期、测试预估与实际工时、提测审核结论、测试发版记录、需求当前阶段。
  - [ ] 边界：需求不存在返回 400；提测审核和发版记录为空时对应字段是空值或空数组，不报错。
- 计划验证方式（尚未执行）：Mockito 单测；用登录态直调接口核对一次字段。
- 状态及真实结果：开发完成。TestOverviewServiceTest 2 个用例通过。「用登录态直调接口核对字段」没做：不能对共享开发库起实例，等发布后在真实实例上看。

### T-03：用例库、模块树、评审、测试点的建表与权限

- 描述与目标：建 9 张表、2 张计数表，加测试权限码。
- 输入：Design 3.1、3.2。
- 输出：迁移 `V20261225_010100__test_case_library.sql`；迁移解析测试。
- 前置依赖：无。
- 允许修改范围：新增迁移与测试。
- 明确不修改范围：已有表除加权限行外不动。
- 验收条件：
  - [ ] H2 上可执行；表尾带 `COLLATE` 也能被测试基座处理（基座放本任务自己的测试目录里，不改 `IntakeRequestWorkflowTestBase`）。
  - [ ] `auto` 默认值、唯一键、`steps_json` 用 `MEDIUMTEXT` 都和 Design 3.1 一致。
- 计划验证方式（尚未执行）：迁移解析测试。
- 状态及真实结果：开发完成。TestCaseLibraryMigrationTest 1 个用例通过。另加 TestDomainMappersOnH2Test：用这批迁移在 H2 上建表，把用例、模块、测试点、评审、轮次、生成任务共 14 个映射的 SQL 真跑一遍（6 个用例）。服务层单测用 Mockito 替掉了 Mapper，SQL 本身的错测不出来；这里查出并修掉 5 处 `SELECT` 和列名粘连的缺陷（Java 文本块会去掉行尾空格）：用例库列表 `findPage`、用例按编号批量取 `findByIds`、评审列表 `findPage`、按模块名找归属 `findEnabledByNameInSystems`、技能按编号取 `findEnabledByIds`。其中评审列表第一遍没修对（列清单是单行字符串，另一头又粘成了 `updated_atFROM`），也是这个测试抓到后修好的。

### T-04：后端模块树

- 描述与目标：模块树的查、建、改名、移动、停用、启用、从研发任务导入。
- 输入：Design 3.3、3.4。
- 输出：`TestModuleEntity`、`TestModuleMapper`、`TestModuleService`、`TestModuleController`、请求与响应 record；单测。
- 前置依赖：T-03。
- 明确不修改范围：业务线与系统目录。
- 验收条件：
  - [ ] 最多四层：第五层返回 400；同父同名返回 400。
  - [ ] 移动后 `path`、`depth` 连同下级一起更新；移到自己的下级下面被拒绝。
  - [ ] 有启用用例的模块不能停用，只能先把用例移走。
  - [ ] 从研发任务导入：已存在的同名顶层模块跳过，不重复建。
- 计划验证方式（尚未执行）：Mockito 单测覆盖上述边界。
- 状态及真实结果：开发完成。TestModuleServiceTest 9 个用例通过；模块树的 SQL 在 H2 上真跑通过（同层同名、层级深的优先、移动后路径和层级连同下级一起变）。

### T-05：后端用例库

- 描述与目标：用例增改查、状态流转、修改记录、挂需求、Excel 导入导出、按系统复用候选。
- 输入：Design 3.3、3.4；TestHub 模板的 7 个表头（证据文件第 8 节）。
- 输出：`TestCaseEntity` 等实体、Mapper、`TestCaseService`、`TestCaseExcelService`、`TestCaseController`、`TestReuseService`；单测。
- 前置依赖：T-03、T-04。
- 明确不修改范围：不改 `IntakeService`；只读需求的研发任务草稿。
- 验收条件：
  - [ ] 新建生成 `TC` + 年月 + 四位序号；修改版本不一致返回 400；有变化才写修改记录。
  - [ ] 归属三选一按规则判定；选了模块时系统取模块的。
  - [ ] 用 TestHub 的 114 条导出文件导入，全部成功；抽查步骤表格、优先级、类型映射正确；同一条导入两次会生成两条（导入不做去重，TestHub 桥接才去重）。
  - [ ] 导入一行缺「操作步骤」：这一行失败并带行号，其他行照常。
  - [ ] 按系统复用：需求涉及两个系统时返回两组；`includeChildren=false` 只算直接挂在模块下的。
- 计划验证方式（尚未执行）：Mockito 单测 + H2 跑生产 SQL；用 POI 在测试里生成工作簿导入。
- 状态及真实结果：开发完成。TestCaseServiceTest 8 个、TestCaseExcelServiceTest 4 个（测试里用 POI 生成的工作簿，按 TestHub 模板的表头）通过；用例查询的 SQL 在 H2 上真跑通过。「用 TestHub 的 114 条导出文件导入」没做：手里只有空的导入模板，没有那份导出文件。

### T-06：后端用例评审

- 描述与目标：发起、给结论、提意见、结束评审并回写用例状态。
- 输入：Design 3.4。
- 输出：评审三张表的实体、Mapper、`TestReviewService`、`TestReviewController`；单测。
- 前置依赖：T-03。
- 验收条件：
  - [ ] 废弃的用例不能进评审；评审人 1–10 个。
  - [ ] 只有评审人本人能给结论；非评审人给结论返回 403。
  - [ ] 结束时：有人「有问题」的用例退回 `DRAFT`，其余转 `REVIEWED`，各写一条修改记录。
  - [ ] 边界：已结束的评审再给结论返回 400。
- 计划验证方式（尚未执行）：Mockito 单测。
- 状态及真实结果：开发完成。TestReviewServiceTest 5 个用例通过；评审的 SQL（含「每场评审已给完结论的用例数」）在 H2 上真跑通过。

### T-07：后端测试点与覆盖

- 描述与目标：挂在需求上的测试点的查、手工加、确认、忽略、改回，以及覆盖率。
- 输入：Design 3.4。
- 输出：`TestPointEntity`、Mapper、`TestPointService`、`TestPointController`；单测。
- 前置依赖：T-03。
- 验收条件：
  - [ ] 覆盖率口径：已确认且有用例的 ÷ 已确认的；没有已确认的返回空值。
  - [ ] 边界：需求不存在返回 400。
- 计划验证方式（尚未执行）：Mockito 单测。
- 状态及真实结果：开发完成。TestPointServiceTest 5 个用例通过；测试点的 SQL 在 H2 上真跑通过。

### T-08：前端用例库页

- 描述与目标：`/demands/cases`，左边「业务线 → 系统 → 模块树」，右边用例列表。
- 输入：Design 2；后端 T-04、T-05 的接口。
- 输出：`src/api/test.ts`、`src/types/test.ts`、`src/views/test/TestCaseLibraryView.vue`、`TestCaseEditDialog.vue`、纯逻辑模块 `src/views/test/caseLibrary.ts`；`tests/test-case-library.test.mjs`；路由一行。
- 前置依赖：T-04、T-05。
- 明确不修改范围：`IntakeListView.vue`（由 T-10 改）。
- 验收条件：
  - [ ] 树上点业务线、系统、模块三种节点，列表分别只显示直接挂在该节点下的用例；勾「含下级」后包含下级。
  - [ ] 用例编辑是分步表格（增删行、上下移），整体预期和测试数据要求单独填。
  - [ ] 能导入 Excel、导出当前筛选；导入后显示成功与失败条数。
  - [ ] `vue-tsc` 与 `vite build` 通过；`node --test` 通过。
- 计划验证方式（尚未执行）：`node --test tests/*.test.mjs`、`npm run build`；页面走查要等发布后在真实实例上看。
- 状态及真实结果：开发完成。`node --test tests/*.test.mjs` 341 个全过，`npm run build`（vue-tsc + vite build）通过。第一次构建报 5 处类型错（一个导入来源写错、一处漏判空、两处类型标注、复用对话框「已勾几处」把布尔值和数字相加），已修。页面走查要等发布后在真实实例上看。

### T-09：前端评审

- 描述与目标：用例库页里的「评审」页签：发起、逐条结论、意见、结束。
- 输入：T-06 的接口。
- 输出：`TestReviewPanel.vue`、`TestReviewDetailDialog.vue`、纯逻辑模块。
- 前置依赖：T-06；放在 T-08 之后做。
- 验收条件：
  - [ ] 发起时勾用例、选评审人；详情里逐条给「通过 / 有问题」并能写意见。
  - [ ] 没给完结论也能结束，结束前有确认提示。
  - [ ] 构建与单测通过。
- 计划验证方式（尚未执行）：同 T-08。
- 状态及真实结果：开发完成。构建与单测同 T-08。页面走查待发布后做。

### T-10：前端「测试」页签

- 描述与目标：需求详情抽屉第七个页签「测试」。
- 输入：T-02、T-05、T-07 的接口；独立面板挂法（`IntakeTestDeploymentPanel`）。
- 输出：`src/views/intake/IntakeTestPanel.vue` 及子组件；`IntakeListView.vue` 加一行页签和一个 import。
- 前置依赖：T-02、T-05、T-07；放在 T-08 之后做。
- 明确不修改范围：`IntakeListView.vue` 除新增页签和 import 外一行不改。
- 验收条件：
  - [ ] 显示 Design 列出的全部测试信息；没有权限码 `test:case:view` 时页签不出现。
  - [ ] 测试点区：显示覆盖率，能手工加、确认、忽略。
  - [ ] 关联用例区：列出新写和复用的用例，能跳用例库。
  - [ ] 按系统复用：列出涉及系统的模块和用例数，能只勾某个模块。
  - [ ] 大文件的 diff 只有页签和 import 两处。
- 计划验证方式（尚未执行）：`git diff --stat` 看大文件改动行数；构建与单测。
- 状态及真实结果：开发完成。构建与单测同 T-08。`IntakeListView.vue` 的改动有三处：import 两行、「测试」页签一块、「测试通过」前先问测试门禁（属 T-17）。页面走查待发布后做。

### T-11：技能中心的建表、权限与初始技能

- 描述与目标：三张表、权限码、四个公司技能的初始数据。
- 输入：Design 3.1、3.2；TestHub 导出的两个技能和两个提示词（`%TEMP%\testhub-assets-f8DLEl`）。
- 输出：迁移 `V20261225_010200__skill_center.sql`；迁移解析测试。
- 验收条件：
  - [ ] 四个技能各有一个版本 1，内容与原文一致：两个技能直接搬，两个提示词改写成技能（文件头的「什么时候用」取原提示词的角色定位一句话，正文是原提示词）。
  - [ ] 边界：重复执行不产生重复技能和版本。
- 计划验证方式（尚未执行）：迁移解析测试；用脚本比对字数和首尾段落（AC-17）。
- 状态及真实结果：开发完成。SkillCenterMigrationTest 2 个用例通过；四个技能的种子与 TestHub 导出的原文逐字节比对一致（2026-12-25）。技能种子用 MySQL 的用户变量写法（`SET @skill_body := …`），H2 不认，所以测试只执行种子之前的部分，种子按文本比对。

### T-12：后端技能中心

- 描述与目标：技能增改查、版本、发布为公司技能、停用启用、复制、回退、引用、导入导出。
- 输入：Design 3.3、3.4。
- 输出：`skill` 领域的实体、Mapper、`SkillService`、`SkillResolveService`、`SkillController`；单测。
- 前置依赖：T-11。
- 验收条件：
  - [ ] 普通账号（只有 `skill:edit`）能发布公司技能；私人技能对非作者不可见。
  - [ ] 非作者、无 `skill:manage` 改别人的公司技能返回 403。
  - [ ] 每次改正文升一个版本；回退生成新版本；只改名称不升版本。
  - [ ] 边界：私人技能转公司时编码已被占用返回 400；粘贴带文件头的 `SKILL.md` 能正确剥掉文件头。
- 计划验证方式（尚未执行）：Mockito 单测。
- 状态及真实结果：开发完成。SkillServiceTest 15 个、SkillMapperOnH2Test 3 个通过。SkillMapperOnH2Test 原先报错，查出 `findEnabledByIds` 的 `SELECT` 粘连缺陷，已修；并改成按传入顺序返回（轮次里记的技能顺序就是当时交给员工的顺序）。

### T-13：前端技能中心页

- 描述与目标：`/skills` 技能中心：列表（公司 / 我的）、新建与编辑、版本与回退、发布、复制、引用。
- 输入：T-12 的接口。
- 输出：`src/api/skill.ts`、`src/types/skill.ts`、`src/views/skill/SkillCenterView.vue` 及子组件；纯逻辑模块 `skillForm.ts`；单测；路由一行。
- 前置依赖：T-12。
- 验收条件：
  - [ ] 两个页签「公司技能」「我的私人技能」；卡片上显示作者和被谁引用。
  - [ ] 编辑器里改正文保存后版本加一，能看到版本历史并回退。
  - [ ] 构建与单测通过。
- 计划验证方式（尚未执行）：构建与单测。
- 状态及真实结果：开发完成。构建与单测同 T-08（新写 skill-form 单测）。页面走查待发布后做。

### T-14：运行时把技能交给模型和员工

- 描述与目标：AI 场景拼 `skills` 变量；员工运行目录里写 `SKILL.md`。
- 输入：Design 3.5 ①；`AgentMemoryWorkspace`、`AiUseCaseDefinitions`。
- 输出：`SkillPromptService`（给场景拼技能）；`AgentMemoryWorkspace` 及其上游的技能清单通道；单测。
- 前置依赖：T-12。
- 明确不修改范围：不改 `prepareChat` 的环境变量处理；不改 `agent.chat.context` 提示词。
- 验收条件：
  - [ ] 场景引用的技能停用后，`skills` 变量里没有它；没有任何技能时是空串而不是 null。
  - [ ] 员工没有绑定技能时，运行目录里不出现 `.zcode` 目录。
  - [ ] 单测：给 `AgentMemoryWorkspace` 两个技能，断言两处 `SKILL.md` 都写出且文件头的 `name` 等于技能编码。
- 计划验证方式（尚未执行）：Mockito 与临时目录单测。「员工所用 CLI 实际从哪个目录发现技能」要在真实实例上实测，本任务只保证文件写对位置。
- 状态及真实结果：开发完成。SkillPromptServiceTest 2 个、SkillResolveServiceTest 7 个通过；AgentMemoryRuntimeTest 里「有技能才写 SKILL.md、两处都写、文件头 name 等于技能编码」的用例通过。AgentMemoryRuntimeTest 另有 1 个报错、1 个跳过是环境基线（Windows 没有建符号链接的权限，主分支 2026-12-24 的基线同样报）。「员工所用 CLI 实际从哪个目录发现技能」没在真实实例上实测。

### T-15：轮次、工单关联列、会话来源、工具登记、配置项

- 描述与目标：轮次两张表；迭代工单加来源与四个可空列；会话来源 `TEST_EXECUTE`；工具 `report_test_case_results` 登记；配置项 `test.autoExecute.enabled`；轮次权限码。
- 输入：Design 3.1、3.2、3.5。
- 输出：迁移 `V20261225_010300__test_rounds.sql`；`AgentConversationEntity` 加常量；`McpCapabilityCatalog` 加一行；`IterationTicketEntity` 加字段；迁移解析测试。
- 前置依赖：T-03。
- 验收条件：
  - [ ] 迁移在 H2 上可执行（`ALTER TABLE ADD COLUMN` 只能执行一次，测试里只跑一遍）。
  - [ ] 工单列表按来源筛选时能筛出 `TEST_BUG`。
- 计划验证方式（尚未执行）：迁移解析测试；工单服务的现有单测仍通过。
- 状态及真实结果：开发完成。TestRoundMigrationTest 1 个用例通过；IterationTicketServiceTest 23 个用例通过（含按来源筛出 TEST_BUG、缺陷带来源并关联回需求、轮次、用例）。工单实体和通用 INSERT 没动，用单独的 UPDATE 记来源。

### T-16：后端轮次

- 描述与目标：建轮次、加用例、回归带入、记结果、截图、关闭出报告。
- 输入：Design 3.3、3.4。
- 输出：`TestRoundEntity`、`TestRoundCaseEntity`、Mapper、`TestRoundService`、`TestRoundReportBuilder`、`TestRoundController`；`AttachmentService` 加四个方法；单测。
- 前置依赖：T-15、T-05。
- 明确不修改范围：`AttachmentService` 只加方法不改既有方法。
- 验收条件：
  - [ ] 需求没到「开发完成」建轮次返回 400；同一用例加两次返回 400。
  - [ ] 回归轮带入上一轮不是「通过」的用例。
  - [ ] 关闭后不能再改结果；报告里通过率不含执行出错、阻塞、跳过、未执行，分母为 0 时为空。
  - [ ] 截图最多 6 张、单张不超过 20MB，超出返回 400。
- 计划验证方式（尚未执行）：Mockito 单测（报告计算单独成类，用表驱动测试）。
- 状态及真实结果：开发完成。TestRoundServiceTest 6 个、TestRoundReportBuilderTest 3 个通过；轮次和轮次用例的 SQL 在 H2 上真跑通过（改开关、启动、收口、关闭都带版本号或状态条件）。报告汇总里多了「阻塞 N 条」。

### T-17：「测试通过」门禁

- 描述与目标：`advanceStage` 的「测试通过」分支加测试门禁。
- 输入：Design 3.4 门禁；插入点 `IntakeService.java:1661` 之后。
- 输出：`TestRoundGateService`；`IntakeStageActionRequest` 加 `testWaiverReason`；`IntakeService` 加一处调用；`GET /api/test/intakes/{intakeId}/test-gate`；单测。
- 前置依赖：T-16。
- 明确不修改范围：`IntakeService` 只加一处调用和一个可选依赖的注入。
- 验收条件：
  - [ ] 没建过轮次的需求照旧能点。
  - [ ] 最近一轮没关闭被拦；有未关闭的 P0/P1 测试缺陷被拦，提示里列出工单号。
  - [ ] 填理由后通过，理由记在最近一轮，并有一条需求修改历史。
  - [ ] 边界：门禁在任何写入之前，被拦时需求字段和附件都没有变化。
- 计划验证方式（尚未执行）：Mockito 单测；`IntakeService` 现有单测仍通过。
- 状态及真实结果：开发完成。TestRoundGateServiceTest 5 个、IntakePassTestingGateTest 4 个通过。门禁放在必填项校验之后、任何写入之前（缺必填项时先报必填项，IntakePassTestingGateTest 有一条专门测这个顺序）。IntakeService 用叠层构造器接入，旧构造器不接门禁。前端填理由的对话框原先校验写错（合格时返回空串，Element Plus 2.11 把任何字符串都当成不通过），已改成返回 true。

### T-18：一键提缺陷

- 描述与目标：失败或阻塞的轮次用例一键生成来源是 `TEST_BUG` 的迭代工单。
- 输入：Design 3.4 一键提缺陷；`IterationTicketService.createManual`。
- 输出：`TestDefectService`；接口；单测。
- 前置依赖：T-15、T-16。
- 验收条件：
  - [ ] 工单带需求、轮次、用例三个编号，指派给研发负责人，测试负责人是操作人，六个自动化开关都是关。
  - [ ] 边界：通过的用例提缺陷返回 400；同一条提两次返回 400。
- 计划验证方式（尚未执行）：Mockito 单测。
- 状态及真实结果：开发完成。TestDefectServiceTest 5 个用例通过。严重程度映射：P0→P0、P1→P1、其余 P2。

### T-19：自动执行

- 描述与目标：开关、启动员工运行、回写工具、收口、进度、站内信。
- 输入：Design 3.5 ④。
- 输出：`TestAutoExecuteService`、`AgentTestCaseResultToolService`、`AgentTurnHooks` 加分支与 `reconcile`、`McpRuntimeService` 注册工具；单测。
- 前置依赖：T-14、T-16。
- 验收条件：
  - [ ] 开关关着：建轮次、加用例、关闭都不产生运行（Mockito 验证没有调用入队）。
  - [ ] 启动后只交 `PENDING` 的用例；启动两次返回 400。
  - [ ] 回写工具：不是 `TEST_EXECUTE` 会话调用被拒绝；`caseId` 不属于本轮被拒绝；`result` 不在四种之内被拒绝。
  - [ ] 收口：`COMPLETED`、`FAILED`、`CANCELLED` 三种终态下，没回写的用例都标 `ERROR` 且原因不同。
  - [ ] `reconcile` 能补收口「执行中」但运行已终态的轮次。
- 计划验证方式（尚未执行）：Mockito 单测。真实员工运行要等发布后在真实实例上做（AC-14 的端到端部分）。
- 状态及真实结果：开发完成。TestAutoExecuteServiceTest 13 个、AgentTestCaseResultToolServiceTest 4 个、TestExecuteSettlementTest 6 个、AgentTurnHooksTest 14 个通过。与设计的差别：① 用 `startSystemTurn`（范围为空）启动员工运行，带范围的非平台来源会被 `PatrolEvidence` 拒；② 对账挂在 `AgentExecutionCoordinator.tick()` 里，没有单独的 reconcile 钩子；③ 能启动的员工要同时满足岗位是测试、员工负责人是本人或有 `agent:manage`、范围覆盖这个需求、接入可用，操作人还要有 `agent:task:operate` 和 `test:auto-execute`，页面会提示缺哪一条；④ 员工运行停在「等输入 / 等资源」时按失败收口；⑤ `TEST_EXECUTE` 的轮次不进巡检报告的建单和通知；⑥ 回写工具加了事务。真实员工运行没做。

### T-20：前端轮次详情页

- 描述与目标：`/demands/test-rounds/:id`：用例与结果、指派、截图、提缺陷、自动执行开关与进度、报告。
- 输入：T-16 至 T-19 的接口。
- 输出：`src/views/test/TestRoundView.vue` 及子组件、纯逻辑模块 `roundReport.ts`；单测；路由一行。
- 前置依赖：T-16、T-17；放在 T-18、T-19 之后做。
- 验收条件：
  - [ ] 自动执行开关默认关；打开后才出现员工选择和启动按钮。
  - [ ] 执行出错和失败分开展示；出错的用例没有「提缺陷」按钮。
  - [ ] 轮询在到终态后停止。
  - [ ] 构建与单测通过。
- 计划验证方式（尚未执行）：构建与单测。
- 状态及真实结果：开发完成。构建与单测同 T-08（新写 test-round 单测）。页面走查待发布后做。

### T-21：生成任务表与两个 AI 场景

- 描述与目标：`pm_test_generation_task` 建表；两个场景登记与配置。
- 输入：Design 3.5 ②；场景 INSERT 写法（`V20261105_203000:154-179`）。
- 输出：迁移 `V20261225_010400__test_ai_generation.sql`；`AiUseCaseDefinitions` 加两个场景和变量白名单；两个输出格式的 JSON 常量。
- 前置依赖：T-03、T-11。
- 验收条件：
  - [ ] 提示词里只有输入说明和输出格式，不含测试经验；有 `${skills}` 占位。
  - [ ] 校验和与模板一致；重复执行版本不变。
- 计划验证方式（尚未执行）：迁移解析测试；`AiUseCaseDefinitions` 现有单测仍通过。
- 状态及真实结果：开发完成。TestGenerationMigrationTest 1 个、PromptTemplateMigrationConsistencyTest 5 个通过（两个新场景的模板占位与变量白名单一致）。迁移里的 `SET @tpl :=` 是 MySQL 写法、H2 不认，测试把模板换成字面量再执行。

### T-22：后端生成任务

- 描述与目标：发起、异步执行、轮询、确认落库。
- 输入：Design 3.5 ③；提测审核的异步写法。
- 输出：`TestGenerationTaskEntity`、Mapper、`TestGenerationService`；接口；单测。
- 前置依赖：T-21、T-14、T-07。
- 验收条件：
  - [ ] 同一需求同一类型有未结束任务时不重复发起。
  - [ ] 模型失败时任务 `FAILED`，不产生测试点或用例。
  - [ ] 确认出测试点：选中的落库为已确认并写需求历史；确认出用例：落库为 `DRAFT`、来源 `AI`、挂需求、回填测试点。
  - [ ] 边界：确认的序号越界返回 400；任务没成功就确认返回 400。
- 计划验证方式（尚未执行）：Mockito 单测（AI 网关打桩）。真实模型生成要等发布后做（AC-11）。
- 状态及真实结果：开发完成。TestGenerationServiceTest 9 个用例通过。与设计的差别：① 接口按两个权限任一放行，服务里按任务类型再卡一次（出用例必须有「维护用例」，出测试点必须有「维护测试点」），堵住只有测试点权限的人借「出用例」往用例库写；② 一个测试点被多条用例引用时只连第一条；③ 确认时按勾选的条数记「确认了几条」，不合格被剔除的条目也计入；④ AI 场景没配置好或接入不可用时，失败原因给一句固定文案，不写成「模型输出格式不对」。真实模型生成没做。

### T-23：TestHub 桥接导入

- 描述与目标：一次性从 TestHub 拉 AI 用例。
- 输入：Design 3.5 ⑤；TestHub 接口（证据文件第 4 节：`/api/auth/login/`、`/api/ai-all-in-one/generated-cases/`）。
- 输出：`TestHubBridgeService`、请求与结果 record、接口；单测（HTTP 打桩）。
- 前置依赖：T-05。
- 验收条件：
  - [ ] 分步结构保留、状态 `DRAFT`、挂到需求。
  - [ ] 按 `origin` 去重：第二次导入全部跳过。
  - [ ] 边界：登录失败返回 400 且不带任何凭据信息；异常信息里不出现密码。
- 计划验证方式（尚未执行）：Mockito 单测；真实 TestHub 导入要用户提供账号后做（AC-10）。
- 状态及真实结果：开发完成。TestHubClientTest 5 个、TestHubImportServiceTest 4 个通过。类名与任务里写的不同：拆成 TestHubClient（只读客户端）和 TestHubImportService（导入）。2026-12-25 用只读方式核对了真实 TestHub（登录、读 AI 用例列表，没有触发任何写操作）：91 条，一页读得完；`priority` 是 high / medium / low、`test_type` 是 functional / api，都能对上；`data_requirements` 是对象数组，原先按字符串读会全部丢掉，已改成拼成每行一条。项目过滤只认数字编号。真实导入没做。

### T-24：前端生成入口与桥接导入

- 描述与目标：「测试」页签里的「AI 生成测试点」「生成用例」「从 TestHub 导入」。
- 输入：T-22、T-23 的接口。
- 输出：`IntakeTestPanel.vue` 的生成区、`TestGenerationDialog.vue`、`TestHubImportDialog.vue`、纯逻辑模块。
- 前置依赖：T-10、T-22、T-23。
- 验收条件：
  - [ ] 发起后显示进度，每 3 秒轮询，到终态停。
  - [ ] 结果可勾选后再确认；没确认不进库。
  - [ ] 构建与单测通过。
- 计划验证方式（尚未执行）：构建与单测。
- 状态及真实结果：开发完成。构建与单测同 T-08（新写 test-generation 单测 7 个）。入口在「测试」页签：测试点区的「AI 生成测试点」、关联用例区的「按测试点生成用例」「从 TestHub 导入」。页面走查待发布后做。

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01 至 AC-18 全部有承接任务，见 Design 第 6 节的映射表。
- Design 接口/数据/非功能约束是否均有承接：3.1 的每张表、3.3 的每组接口都有任务；3.5 的①在 T-14、②在 T-21、③在 T-22、④在 T-19、⑤在 T-23；第 4 节的配置项与安全约束随对应任务落实。
- 未覆盖项及原因：
  - 给员工补浏览器工具（Proposal P3 括号里的一项）没有任务：要在服务器上装软件，用户没有授权，见 Design 第 6 节 D12。
  - 缺陷推禅道没有任务：接口未验证（D3），`zentao_bug_id` 列先留空。
  - 所有「在真实实例上看」的验证（页面走查、真实模型生成、真实员工执行、真实 TestHub 导入）都要等发布之后，合并、推送、重启要用户另行授权。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：平台《现状》《迭代日志》在发布生效后按现有做法回填，现在不动。
- 关联 Proposal、Design 与契约的版本链接：Proposal v1.6、Design 草案 v0.1，同目录。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：**未经逐条确认**。用户 shihao 于 2026-12-25 指示「可以，开始开发吧」，待确认决策按 Design 第 6 节的默认做法实施。

## 5. 实施与验证记录（2026-12-25）

### 5.1 状态

- 两仓同名分支 `feature/REQ-e28a2785-test-collaboration`，各自在独立工作树里；主工作区没动。
- 2026-12-25 用户指示「都合并到main然后推送」后，两仓已在功能分支提交、合入最新 `main` 并推送到远端 `main`。未发布；五个迁移（`V20261225_010000` 至 `010400`）仍没有在任何库上执行过。两个主目录的本地 `main` 按发布惯例没有拉取，发布时再拉。
- 当天用户取消了「协调会话统一验收合并」的做法，合并、推送、发布、重启由用户决定。

### 5.2 实际跑过的验证

| 验证 | 结果 |
| --- | --- |
| 后端：本需求的 37 个测试类（第 16 轮，最终代码） | 340 个用例。`AgentMemoryRuntimeTest` 有 1 个报错、1 个跳过是环境基线（Windows 没有建符号链接的权限，主分支 2026-12-24 的基线文件同样报），其余全部通过 |
| 后端：受这次改动影响的 31 个已有测试类回归（与上面同一次运行） | 399 个用例，396 个通过。`DefaultAiGatewayClientTest` 3 个失败是环境基线（主分支基线文件里失败的是同样 3 个用例） |
| 前端：`node --test tests/*.test.mjs` | 341 个全部通过 |
| 前端：`npm run build`（vue-tsc + vite build） | 通过 |
| TestHub 真实接口只读核对 | 登录、读 AI 用例列表，没有触发任何写操作；91 条的字段形状和取值分布已核对。没有做真实导入 |

合并时补做的验证（2026-12-25，两仓都已合入最新 `main` 之后）：

| 验证 | 结果 |
| --- | --- |
| 后端：复跑上面的 68 个测试类，另加 main 带进来、和这次合并改到同一批代码的 3 个 Agent 接入测试类 | 71 个测试类 753 个用例，749 个通过；失败的仍只有两个环境基线类里同样的 4 个用例 |
| 后端：全工程 9 个模块全部编译（含测试代码），并跑 controller 模块全部 40 个测试类和 bootstrap 的 `BeanConstructorWiringTest`、`SecurityConfigTest` | 编译通过；200 + 9 个用例全部通过。`BeanConstructorWiringTest` 按类路径扫全部 Spring Bean，确认没有「多个构造函数却没标注入」的 Bean。这一项是之前漏掉的：只要测试集里带着两个基线类，Maven 就在 service 模块失败后跳过 controller、job、bootstrap，所以新加的 8 个控制器所在的模块此前没有跑过测试 |
| 迁移用 Flyway 自带的 MySQL 解析器切分 | 五个迁移分别切成 5、10、22、9、8 条语句，切分位置都对。只是解析，没有在 MySQL 上执行 |
| 前端：复跑 `node --test tests/*.test.mjs` | 343 个全部通过（比合并前多的 2 个来自 main） |
| 前端：复跑 `npm run build` | 通过 |

没跑、没验证的：

- Spring 启动、接口映射有没有冲突：仓库里没有启动上下文的测试，又不能对共享开发库起实例。`BeanConstructorWiringTest` 只覆盖构造函数的选择，不等于应用能起来。
- 迁移在真实 MySQL 上执行：只在 H2 上执行过。H2 不认 MySQL 的会话变量写法（`SET @x := '…'`），技能种子的迁移在测试里只执行种子之前的部分、种子按文本比对；两个提示词的迁移在测试里把模板换成字面量再执行。
- 页面走查、真实模型生成、真实数字员工运行、真实 TestHub 导入、用 TestHub 的 114 条导出文件导入、员工所用 CLI 从哪个目录发现技能。

### 5.3 与 Design 的差别

1. 自动执行用 `startSystemTurn`（范围为空）启动数字员工运行：带范围的非平台来源会被 `PatrolEvidence` 拒。
2. 对账（收口）挂在 `AgentExecutionCoordinator.tick()` 里，没有单独的 reconcile 钩子。
3. 能启动自动执行的人要同时满足：岗位是测试、是这名数字员工的负责人或有 `agent:manage`、范围覆盖这个需求、接入可用；操作人还要有 `agent:task:operate` 和 `test:auto-execute`。页面上会提示缺哪一条。
4. 数字员工运行停在「等输入 / 等资源」时按失败收口。
5. `TEST_EXECUTE` 的轮次不进巡检报告的建单和通知；回写工具加了事务。
6. 缺陷严重程度映射：P0→P0、P1→P1、其余 P2。工单实体和通用 INSERT 没动，用单独的 UPDATE 记来源。
7. 「测试通过」门禁放在必填项校验之后、任何写入之前；`IntakeService` 用叠层构造器接入，旧构造器不接门禁。
8. 轮次报告汇总里多了「阻塞 N 条」。
9. 一个测试点被多条 AI 生成的用例引用时只连第一条；确认时按勾选的条数记「确认了几条」，不合格被剔除的条目也计入。
10. 生成接口按两个权限任一放行后，服务里按任务类型再卡一次（出用例必须有「维护用例」，出测试点必须有「维护测试点」）。
11. AI 场景没配置好或接入不可用时，生成任务的失败原因给一句固定文案。
12. TestHub 桥接拆成 `TestHubClient`（只读客户端）和 `TestHubImportService`（导入），没有叫 `TestHubBridgeService`；项目过滤只认数字编号；`data_requirements` 是对象数组，拼成每行一条。
13. `IntakeListView.vue` 的改动有三处：import 两行、「测试」页签一块、「测试通过」前先问测试门禁。
14. 技能按编号取（`findEnabledByIds`）按传入顺序返回。

### 5.4 验收条目状态

「单测层面通过」指有自动化测试覆盖，「页面未走查」指没在真实实例上看过。

| 验收条目 | 状态 | 说明 |
| --- | --- | --- |
| AC-01 测试负责人 | 本需求未新增验证 | 沿用 REQ-d4ba7da5 已交付的功能 |
| AC-02 测试页签 | 单测层面通过，页面未走查 | 后端 TestOverviewServiceTest；前端构建通过 |
| AC-03 用例库与模块树 | 单测层面通过，页面未走查 | 含 SQL 在 H2 上真跑 |
| AC-04 Excel 导入 | 单测层面通过 | 用测试里生成的工作簿；TestHub 的 114 条导出文件没试 |
| AC-05 评审 | 单测层面通过，页面未走查 | |
| AC-06 轮次 | 单测层面通过，页面未走查 | |
| AC-07 提缺陷 | 单测层面通过 | |
| AC-08 报告 | 单测层面通过 | |
| AC-09 门禁 | 单测层面通过，页面未走查 | 填理由对话框的校验写错过，已修 |
| AC-10 桥接导入 | 单测层面通过，真实导入未做 | 真实接口的字段形状已只读核对 |
| AC-11 两个 AI 场景 | 迁移与任务服务单测通过，真实模型生成未做 | |
| AC-12 测试角色 | 迁移单测通过，开发库未应用 | |
| AC-13 技能中心 | 单测层面通过，页面未走查 | |
| AC-14 自动执行开关 | 单测层面通过，真实数字员工运行未做 | |
| AC-15 执行出错 | 单测层面通过 | |
| AC-16 按系统复用 | 单测层面通过 | |
| AC-17 四个技能 | 通过 | 种子与 TestHub 导出逐字节比对一致 |
| AC-18 用例要素与追溯 | 单测层面通过 | |

### 5.5 过程说明

- 开发中靠测试抓到并修掉的真问题：5 处 SQL 把 `SELECT` 和列名粘在一起（Java 文本块会去掉行尾空格；其中用例库主列表不修的话页面一打开就报错）、只有测试点权限的人可以借「出用例」往用例库写、TestHub 的测试数据要求按字符串读会全部丢掉、「测试通过」填理由的对话框永远确认不了（Element Plus 把任何字符串都当成校验不通过）、复用对话框「已勾几处」的运算优先级写错。
- 第 1 至 6 轮后端测试没有走共享构建锁（当时没看到这条规矩），第 7 轮起都走锁。
- 迁移版本号起初写成 `V20261225_10xxxx`，后来改成 `V20261225_01xxxx`；没有在任何库上执行过，不存在已应用的旧编号。
- 2026-12-25 08:00 前后 ZCode 运行时崩溃过一次，会话中断了几个小时，恢复后接着做完。

### 5.6 合并记录（2026-12-25）

- 提交：后端功能分支 `45de3c1`，合入远端 `main`（`4dda428`，已含 Agent 接入改名和 MCP 令牌两个需求）的合并提交 `20596e0`；前端功能分支 `7dfb474`、合并提交 `d05371e`、订正提交 `f3e55f6`。合入 `main` 的合并提交以 git 历史为准。
- 冲突两处，都在后端：`AgentConversationEntity`、`AgentTurnHooks`。main 把会话来源 `IM_TASK` 改名成 `AGENT_TASK`，这次需求在旁边加了 `TEST_EXECUTE`，两边都保留。另外三个两边都改过的文件（`McpCapabilityCatalog`、`McpRuntimeService`、`AgentTurnHooksTest`）自动合并。前端自动合并。
- 合并自查改掉一处误改：前端路由里旧地址 `agent-issues` 本来跳「工单中心」，写技能中心路由时被误改成跳「巡检中心」，已改回。
- 合并时顺带核过、没有问题的：迁移版本号没有和别人撞；新增的 12 个权限码在别的迁移里没出现过；迁移里的 `${…}` 不受 Flyway 占位符替换影响（应用配置里是关着的）；五个迁移只有一处反斜杠（技能正文里的 `\n`，SQL 里写成 `\\n`，存库后还原）；新写的 SQL 没有跨表字符列比较，不会撞上开发库排序规则不一致的问题。
- 过程上的教训：测试集里带着环境基线类时，Maven 在 service 模块一失败就把后面的模块整块跳过，容易误以为全工程都验证过。要另外跑一次全工程编译，或者加 `-Dmaven.test.failure.ignore=true` 再逐行看失败。

### 5.7 缺陷修复记录（2026-12-26，v1.7）

- 现象：2026-12-25 11:55 起，带平台工具的数字员工轮次（对话、定时巡检、信号核实）在第一条模型请求上失败，对外是「CLI 协议执行失败」，CLI 转述上游错误码 1210。库里此后「CLI 协议执行失败」90 轮、「CLI 未返回有效协议结果」19 轮都是这个现象（抽查 2 轮并回放确认）。期间怀疑过公共 AI 密钥，换了一把，结果相同。
- 定位：
  1. 服务端日志（REQ-d3447596 v1.8 的诊断）与 CLI 自己的模型 I/O 记录（轮次目录 `storage/cli/rollout/model-io-*.jsonl`）给出上游原话 `[1210][API 调用参数有误，请检查文档。]`。
  2. 把这一条真实请求原样回放给 AIServer：公共 AI 密钥与本机 ZCode 配置里的密钥都返回 1210，排除密钥因素。
  3. 逐项裁剪：去掉 `tools` 就通过；69 个工具逐个单独带，只有 `mcp__workhub_task__report_test_case_results` 触发。
  4. 把它的 `minItems` 从 `[1]` 改成 `1`，原样请求两把密钥都返回 200。
- 原因：`McpRuntimeService` 拼这个入参时写的是 `list.putArray("minItems").add(1)`，序列化成 `"minItems":[1]`。入参定义随 `tools/list` 原样进入每一条模型请求，上游校验到不合法的 Schema 就拒收整条请求。平台这边没有报错。单测没有覆盖：`McpRuntimeServiceTest.everyTool_shouldDeclareAnnotations…` 没有装测试结果、组织关系、组织任务三个服务，这个工具不在检查范围里；5.2 里的真实上游联调也没有执行。
- 改动（分支 `fix/mcp-tool-schema-min-items-e28a2785`）：
  - `McpRuntimeService`：`list.put("minItems", 1)`。
  - `McpToolSchemas`（`workhub-mcp-server` 新增）：核对入参定义里 JSON Schema 关键字的取值类型——数值类关键字必须是数字，`type` 是类型名或类型名数组，`required` 是字符串数组，`enum` 是非空数组，`items`、`properties`、`oneOf` 等嵌套部分递归检查。`McpToolRegistry.register` 注册时调用，不合法即抛 `IllegalArgumentException`，消息带工具名和出错位置。
  - 测试：`McpToolRegistryTest` 新增 2 个（错误的写法被拦下；注册表自己拼的入参能通过）。`McpRuntimeServiceTest` 新增 1 个：装上全部可选服务后逐个核对入参定义，并断言 `minItems` 是数字 1。把那一行临时改回错误写法时这个用例失败，其余 78 个通过。
- 验证（2026-12-26）：定向 6 个测试类通过——`McpToolRegistryTest` 8、`McpRuntimeServiceTest` 79、`McpRuntimeServiceImTurnTest` 15、`AgentTestCaseResultToolServiceTest` 4、`PlatformAgentToolPolicyTest` 2、`McpOpenPlatformIntegrationTest` 17。真实上游：修正后的入参定义回放通过（公共密钥与本机密钥各一条，均 HTTP 200 正常补全）。全量回归（19:00，分支上）：服务层 2784 个、1 个失败（`ImAgentClientTest.unreachableGatewayIsOneCategoryWhetherRefusedOrTimingOut`，本机代理返回 502，与本次改动无关）；控制层 215、MCP 127（新增 2）、启动模块 124，全部通过。真实轮次见下面的状态行。
- 状态：2026-12-26 用户回复「合入吧，停掉进程」。`git fetch origin` 后 `main` 与分支基线相同（8b12f3a0），没有前进。功能分支 `fix/mcp-tool-schema-min-items-e28a2785` 的提交 `caf7193d`，在主工作区用 `--no-ff` 合入并推送：合并提交 `5a4e2cd6`（8b12f3a0..5a4e2cd6）。功能分支没有推送到远端。本机开发后端已按用户指示停掉，重启后在页面「重发」核对真实轮次，结果见下一行。
- 真实轮次验证（2026-12-26 19:12）：本机开发后端从合入后的 `main` 重启（进程 98303，启动于 19:11:16，修复里新增的类已编译进去）。用户在同一会话里重发「hi」（「质量工程师」，模型 glm-5.4、推理强度「极高」），轮次正常完成并给出回复：中继汇总 `model=1 mcp=4 failures=0 elapsedMs=18892`，日志里没有 CLI 失败记录。对比修复前同一会话的两轮（18:12、18:41）都是约 15 秒后「CLI 协议执行失败」。只验证了这一轮；定时巡检与信号核实的轮次没有逐个核对。
- 影响：合入并重启后带平台工具的轮次恢复；公共 AI 密钥不需要更换。REQ-d3447596 v1.8 的诊断改动保留，下次同类问题日志里直接有上游原话。
