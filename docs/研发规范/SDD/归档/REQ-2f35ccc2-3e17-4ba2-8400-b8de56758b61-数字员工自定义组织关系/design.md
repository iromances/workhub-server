# Design：数字员工自定义组织关系（REQ-2f35ccc2-3e17-4ba2-8400-b8de56758b61）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 沿用 Proposal 的固定名称与编码：`数字员工自定义组织关系（REQ-2f35ccc2-3e17-4ba2-8400-b8de56758b61）` |
| 涉及仓库与功能域 | 沿用 Proposal。`AgentOrganizationService` 负责关系的维护、校验、读取、指引段文本和两个只读工具；`AgentOrgTasks` 负责派发、汇报、准入、结果落库、自动回报和对账；`AgentWorkspaceService` 只负责把指引段拼进工位指引；`McpRuntimeService` 只负责注册工具并把调用转给服务；前端只负责录入与展示 |
| 所属项目或业务线 | 沿用 Proposal，`工作台（BL000000）` |
| 对应 Proposal 版本 | v1.1 |
| 状态 | v1.1 已确认（2026-12-18，记录见 Tasks §4），实施中。确认时选定：组织任务的轮次按关系准入；自动回报默认开启 |
| 当前事实核对环境、分支、时间 | 2026-12-18，后端本地 `main@263d6de4`，前端本地 `main@be78600`（当前检出 `fix/login-failure-message`，与 `main` 同一提交，另有未提交的 `README.md`、`LoginView.vue`）。只读源码与规范，未查询数据库，未运行服务。本机 JDK 25.0.2、Maven 3.9.14、Node 18.20.8、npm 10.8.2，前端依赖已安装 |

## 1. 现状与证据

后端服务简称相对 `workhub-service/src/main/java/cn/aslight/workhub/service/`。

- 当前流程、模块和代码位置：
  - 员工与权限：`AgentDefinitionEntity` 只有归属人、配置、定时和预警。访问口径在 `agent/AgentAccessService`：`requireAgent` 限归属人或 `agent:manage`；修改配置只要 `agent:view` 加归属人。
  - 每轮指引：`agent/AgentChatExecutionService.dispatch` 对普通轮次调 `workspaces.prepareAgentsMd`。`agent/AgentWorkspaceService.renderAgentsMd` 用模板 `agent.chat.context` 渲染四个白名单变量，再在末尾追加一句通道说明。每轮渲染一次，不跨轮缓存；内容不变时不重写 `AGENTS.md`。
  - 受控协作轮次：会话来源为 `COLLAB`，或 `SCHEDULE` 且带来源引用时，走 `collaboration/PatrolExecution.prompt`，只用授权材料，不经 `AGENTS.md`。
  - 轮次准入：`agent/AgentWorkbenchService.enqueueScoped` 要求发起人持 `agent:task:operate`，不带范围时还要求发起人是目标员工的归属人或持 `agent:manage`；带范围时改由 `PatrolEvidence.validateDispatch` 按协作执行记录校验。执行过程中每次续租和每次工具调用都过 `AgentRunStore.requireActive`、`toolContext`，最终走 `AgentAccessService.requireRunAuthorization`：同样要求发起人是员工的归属人或持 `agent:manage`，但属于受控协作的轮次除外（`patrol.delegated`）。
  - 系统轮次入口：`agent/AgentConversationService.startPatrolTurn(agentId, source, sourceRef, title, content, requestedBy, scope)` 建会话、写入首条使用者消息并入队。定时每次新开会话，其他来源按「员工 + 来源 + 来源引用」复用会话。会话来源的已知集合写在 `AgentConversationEntity`。
  - 轮次结束：`agent/AgentExecutionCoordinator.execute` 在轮次到终态后调用 `AgentTurnHooks.afterTurn`，钩子在完成事务之外尽力执行，失败只记日志。排队中被停止的轮次不经过钩子（`AgentWorkbenchService.cancel` 直接改状态）。派发循环每个周期调用一次 `AgentExecutionCoordinator.tick`。
  - 正式报告：对话内 `submit_report` 提交 `report-v2`，`agent/AgentReportService.save` 分表存储，每轮一份：报告头（类型、标题、结论、评估、范围、局限）加检查项、问题、证据、行动四类明细（`AgentReportMapper`）。证据行带来源、可复现定位（SQL、查询条件、文件路径）和原始结果。读取只有按轮次 `read`、`findings` 两种，没有按员工列出的查询。
  - 对话内工具与可见性：`mcp/McpRuntimeService.buildRegistry` 注册。`agent/AgentChatBridgeService` 的工具按本轮令牌定位轮次（`agent/AgentChatRunLocator.requireRun`：有令牌按令牌找进行中的轮次；没有令牌时回落到全平台唯一进行中的轮次），再经 `AgentRunStore.toolContext` 复核状态、预算与授权。`visibleToolsForCurrentCaller` 在普通轮次滤掉 `CollaborationTools.PERMISSION` 里的全部工具，在受控轮次只列出其中获授权的；`toolsCallResult` 对受控轮次调用其他工具直接拒绝。
  - 外部隔离的既有机制：数字员工专用的工具登记在能力目录 `mcp/McpCapabilityCatalog` 的 `McpCapabilityGroup.INTERNAL_AGENT_ONLY`。`mcp/McpRolePolicyService` 计算角色的有效授权时跳过内部专用工具（连工具覆盖清单里写了也不算），并且不允许把这个分组授予外部角色。角色的工具覆盖清单本身不校验工具名。
  - 删除：`AgentWorkbenchService.deleteAgent` 物理删除员工及其会话、轮次、报告等；`AgentConversationService.delete` 删除会话及其消息、轮次，有进行中的轮次时拒绝。审计写 `pm_agent_audit`。
  - 前端：`src/views/agent/AgentSettingsView.vue` 是配置子页，现有「基本配置」「定时」两个区块。会话来源的文案在 `src/views/agent/agentConversation.ts` 的 `sourceLabels`，类型联合在 `src/types/agent.ts`；非人工来源的会话在列表与标题上带来源标签，归入「系统会话」分组。
- 当前接口、数据及配置：`pm_agent_definition.id`、`pm_agent_conversation.id`、`pm_agent_run.id` 均为 `VARCHAR(36)`；`pm_agent_conversation.source` 没有枚举约束。Mapper 均为注解式 MyBatis。最新迁移是 `V20261218_193000__wecom_approval_content_status.sql`。`workhub.collaboration.*` 五个开关在仓库配置文件里都没有出现，代码默认值全为 false。
- 事实来源（路径、提交、环境或只读证据）：上述源码；`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql`、`V20261105_154800__align_new_table_collations.sql`、`V20261122_150000__agent_structured_reports.sql`、`V20261128_170000__agent_conversation.sql`、`V20261214_100000__iteration_tickets.sql`；`workhub-service/src/main/resources/agent/report-v2.schema.json`。
- 目标系统当前实现证据及本次重新核对结果：没有组织关系相关的表、接口、工具或指引内容。协作平台团队模型的上级链路见 `collaboration/Organization.path`（单父级、上限五级、成环即拒绝），本需求沿用其层级上限的口径，不复用其表。
- 尚未核实的假设：CLI 续接原生会话时是否重新读取 `AGENTS.md` 取决于所用 CLI，本设计不依赖这一点。线上是否开启协作开关、现有员工名单及其归属人均未核对，设计对各种情况都成立。

## 2. 系统架构

- 总体方案和设计目标：新增两张轻量的表（关系、组织任务）和两个服务。关系由员工配置页维护。读取侧有三处：工位指引在模板渲染之后追加「组织关系」段；CLI 轮次经内部工具按需读取关系、下属报告和组织任务；上级与下属经内部工具沿关系派发任务和汇报，平台在对方新开一轮运行。

  组织关系本身不进入任何鉴权链路。随关系产生的只有两项受控能力，都限定在直接上级与直接下属之间：上级读下属的报告投影；沿关系发起一轮运行。

  不复用协作平台团队（`pm_collab_team`、`pm_collab_grant_scope`）的理由：团队模型以授权矩阵为核心，每个成员每个业务线与环境组合都要显式授权，增删成员会整体升版并撤销全部授权（`CollaborationTeams.write`）；它的工具只在受控协作轮次开放，而受控轮次限 API 通道且依赖默认关闭的开关。本需求要的是所有数字员工在普通轮次里都能读到的一层责任分工，以及沿这层分工的轻量协作，两者目标不同，强行复用会把协作平台的授权与审批规则带进普通对话。

- 主要流程、数据流和状态流：

  ```
  ① 配置与读取（v1.0 基线）
  管理员或归属人 ─ 员工配置页「组织关系」─ 添加下属 / 解除
      → AgentOrganizationService：权限、校验、审计 → pm_agent_org_relation
  每轮普通对话 / 定时轮次
      AgentWorkspaceService.prepareAgentsMd：模板渲染（不变）→ 有关系时追加「组织关系」段 → 通道说明（不变）
  CLI 轮次：get_agent_organization 读取最新关系

  ② 上级读下属报告
  上级的 CLI 轮次 ─ list_subordinate_reports ─► 直接下属最近已结束轮次的正式报告
      关系限定业务线 L：只取执行范围全部落在 L 的轮次
      返回投影：报告头、检查项、问题、行动、证据引用；不含证据原始结果与定位

  ③ 上级派发任务
  上级的运行 R（持本轮令牌）
      → assign_subordinate_task：关系、范围、状态、数量、层级校验
      → 同一事务：写 pm_agent_org_task（ASSIGN，OPEN）
                   + 给下属于新开会话（来源 ORG_TASK）并入队一轮，范围为一个业务线与环境
  下属的轮次：执行前与每次续租、每次工具调用按任务与关系复核（AgentOrgTasks.delegated）
  轮次结束（钩子）或对账发现已结束
      → 任务置 SUCCEEDED / FAILED / CANCELLED，结果落库
      → 派发时开启回报且关系仍有效、上级启用：写一条 REPORT 任务并在上级新开会话（来源 ORG_REPORT）

  ④ 下属汇报
  下属的运行（持本轮令牌）
      → report_to_superior：关系、本轮范围、状态、数量校验
      → 同一事务：写 pm_agent_org_task（REPORT，OPEN）+ 在上级新开会话（来源 ORG_REPORT）并入队一轮，不带范围

  汇报会话（来源 ORG_REPORT）只读：其中不能再派发或汇报
  ```

  组织任务的状态只有四种：`OPEN`（已创建，对应轮次排队或执行中）、`SUCCEEDED`、`FAILED`、`CANCELLED`。任务与它会话的首条轮次一一对应（`run_id` 唯一）。任务的终态由对应轮次的终态推出，不等另行的确认。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `AgentOrgRelationMapper`、`AgentOrgTaskMapper` 与两个实体 | 关系与任务的增删查 | 校验、权限 | 实体 ↔ 两张表 | 迁移 `V20261218_200000` |
| `AgentOrganizationService` | 关系维护的权限与校验、审计；运行期读取上级与下属；计算关系的有效范围；指引段文本；`get_agent_organization` 与 `list_subordinate_reports` 的结果 | 渲染模板、注册工具、任务 | 员工、请求 → 关系视图、报告投影、文本 | `AgentMapper`、`AgentOrgRelationMapper`、`AgentReportMapper`、`AgentAccessService`、`BusinessLineMapper` |
| `AgentOrgTasks` | 派发与汇报的校验与入队；组织任务轮次的准入复核；结果落库与自动回报；对账；按会话、按员工清理；`list_org_tasks` 的结果 | 关系维护、指引文本 | 工具调用、轮次 → 任务、会话与轮次 | `AgentConversationService`、`AgentMapper`、`AgentOrgRelationMapper`、`AgentAccessService` |
| `AgentWorkspaceService` | 在模板渲染之后拼接指引段，没有关系时输出不变 | 查询关系与任务 | 员工、本轮范围、通道 → 指引文本 | 可选注入的 `AgentOrganizationService` |
| `AgentWorkbenchService` | 入队时按会话来源把组织任务的轮次分流到组织任务准入，带不带范围都一样；删除员工时级联删除关系与任务并记审计 | 准入规则 | — | 可选注入的 `AgentOrgTasks`、`AgentOrganizationService` |
| `AgentAccessService` | 组织任务轮次执行时按关系准入，不要求发起人是目标员工的归属人 | — | 轮次上下文 → 准入结果 | 延迟注入的 `AgentOrgTasks` |
| `AgentConversationService`、`AgentConversationEntity` | 新增来源 `ORG_TASK`、`ORG_REPORT`；删除会话时清理其任务 | — | — | 可选注入的 `AgentOrgTasks` |
| `AgentTurnHooks`、`AgentExecutionCoordinator` | 轮次结束后触发任务收尾；每个派发周期对账一次 | — | 轮次 → 任务终态 | 可选注入的 `AgentOrgTasks` |
| `AgentReportMapper` | 按员工列出最近有正式报告的轮次 | — | 员工 → 报告头与轮次 | — |
| `AgentController` | 三个关系接口的入口与注解式权限 | 业务规则 | HTTP → `ApiResponse` | `AgentOrganizationService` |
| `McpCapabilityCatalog`、`McpRuntimeService` | 把五个工具登记到「数字员工内部专用」分组并注册；按会话来源裁剪派发与汇报两个工具；转调服务 | 定位轮次以外的规则 | 工具调用 → 结果 | 可选注入的两个服务 |
| `workhub-web` | 配置子页的「组织关系」区块；两种会话来源的文案 | 校验规则、权限判断 | 接口 → 页面 | `src/api/agent.ts` |

- 前端页面、交互与后端规则边界：配置子页新增第三个区块「组织关系」。
  - 「下属」列表：每行显示对方名称（停用时带「已停用」标签）、范围、职责说明，以及「解除」按钮。
  - 添加下属：选择员工（当前登录人可见的员工，最多 100 个，排除自己）→ 可选业务线（由所选员工的授权范围推出，留空表示不限）→ 职责说明（最多 200 字）→「添加」。
  - 「上级」列表：同样的展示和「解除」按钮。上级关系在上级员工的配置页里添加，这里只展示和解除。
  - 「近期组织任务」列表：该员工最近发出与收到的 10 条任务，显示方向（派出、收到）、对方、标题、状态、是否逾期和结果摘要。
  - 关系限定的业务线已不在对方当前授权范围内时，范围旁提示「不在该员工当前授权范围内」。
  - `canEdit` 为假时整块只读。失败原因用服务端返回的提示。

## 3. 契约与数据模型

- API/事件提供方与消费者：关系维护接口的消费者是员工配置页；指引段的消费者是数字员工模型；工具的消费者是数字员工的 CLI 轮次。不产生事件。

- 新增、修改或废弃的契约及权威文件路径：
  - 数据库迁移 `workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_200000__agent_org_relation.sql`，两条建表语句。版本号在开工前按当时最新迁移复核。
  - 接口加在 `AgentController`（`/api/agents`），工具注册在 `McpRuntimeService`，会话来源加在 `AgentConversationEntity`，说明落在 `docs/研发规范/mcp-server.md`。既有接口的路径与含义不变。

- 数据库变更：

  ```sql
  CREATE TABLE pm_agent_org_relation (
      id VARCHAR(36) NOT NULL PRIMARY KEY,
      superior_agent_id VARCHAR(36) NOT NULL,
      subordinate_agent_id VARCHAR(36) NOT NULL,
      line_code VARCHAR(32) NOT NULL DEFAULT '',
      duty VARCHAR(200) NULL,
      created_by VARCHAR(100) NOT NULL,
      created_at DATETIME(6) NOT NULL,
      updated_at DATETIME(6) NOT NULL,
      UNIQUE KEY uk_agent_org_relation (superior_agent_id, subordinate_agent_id, line_code),
      KEY idx_agent_org_superior (subordinate_agent_id)
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

  CREATE TABLE pm_agent_org_task (
      id VARCHAR(36) NOT NULL PRIMARY KEY,
      kind VARCHAR(16) NOT NULL,
      relation_id VARCHAR(36) NOT NULL,
      from_agent_id VARCHAR(36) NOT NULL,
      to_agent_id VARCHAR(36) NOT NULL,
      line_code VARCHAR(32) NOT NULL DEFAULT '',
      env_code VARCHAR(64) NOT NULL DEFAULT '',
      title VARCHAR(200) NOT NULL,
      content MEDIUMTEXT NOT NULL,
      due_at DATETIME(6) NULL,
      report_back BOOLEAN NOT NULL DEFAULT FALSE,
      origin_task_id VARCHAR(36) NULL,
      origin_run_id VARCHAR(36) NULL,
      hop TINYINT NOT NULL DEFAULT 1,
      status VARCHAR(16) NOT NULL,
      result_text MEDIUMTEXT NULL,
      reported VARCHAR(16) NULL,
      conversation_id VARCHAR(36) NULL,
      run_id VARCHAR(36) NULL,
      requested_by VARCHAR(100) NOT NULL,
      created_at DATETIME(6) NOT NULL,
      updated_at DATETIME(6) NOT NULL,
      UNIQUE KEY uk_agent_org_task_run (run_id),
      KEY idx_agent_org_task_from (from_agent_id, created_at),
      KEY idx_agent_org_task_to (to_agent_id, status, created_at),
      KEY idx_agent_org_task_conversation (conversation_id),
      KEY idx_agent_org_task_origin_run (origin_run_id)
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
  ```

  - 关系表：`line_code` 为空串表示不限业务线。用空串而不用 NULL，是为了让唯一键生效。不设启停列和版本列：关系是简单配置，解除即删除，修改职责说明或业务线按「解除后再添加」处理，变更历史在审计里。
  - 任务表：
    - `kind`：`ASSIGN` 上级派发，`REPORT` 下属汇报（含平台自动生成的任务结果回报）。
    - `from_agent_id` 是发起方，`to_agent_id` 是接收方。两种任务的轮次都在接收方运行。
    - `line_code`、`env_code`：派发任务所指的一个业务线与环境；汇报任务两者为空串。
    - `report_back`：派发任务结束后是否把结果回报给上级。
    - `origin_task_id`：自动回报所对应的派发任务。
    - `origin_run_id`：经工具创建该任务的那一轮，用来统计单轮创建数；自动回报的任务为空。
    - `hop`：派发的层级。发起轮次所在会话来源为 `ORG_TASK` 时取其任务的层级加一，否则为 1。
    - `status`：`OPEN`、`SUCCEEDED`、`FAILED`、`CANCELLED`。
    - `reported`：派发任务的回报情况，`SENT` 已发出、`SKIPPED` 未能发出、`OFF` 派发时关闭回报。
    - `conversation_id`、`run_id`：任务的会话与首条轮次。删除会话时任务一并删除，所以这两个引用不会悬空。
    - `requested_by`：发起链路上的人类发起人，即发起方那一轮的发起人。定时轮次的发起人是员工归属人。

- 关系维护接口：

  | 方法与路径 | 请求 | 权限 | 说明 |
  | --- | --- | --- | --- |
  | `GET /api/agents/{id}/organization` | 无 | `agent:view`，且是 `{id}` 的归属人或持 `agent:manage` | 返回 `{id}` 的上级、下属与近期组织任务 |
  | `POST /api/agents/{id}/subordinates` | `{"agentId":"…","businessLineCode":null,"duty":"…"}` | `agent:view`，且同时是 `{id}` 与 `agentId` 两名员工的归属人，或持 `agent:manage` | `{id}` 为上级，`agentId` 为下属 |
  | `DELETE /api/agents/{id}/organization/{relationId}` | 无 | `agent:view`，且是 `{id}` 的归属人或持 `agent:manage` | 关系的一方必须是 `{id}`，从上级或下属任一侧都可以解除 |

  - 添加下属的请求字段：`agentId` 必填；`businessLineCode` 可空，空或空白表示不限业务线；`duty` 可空，去首尾空白后最多 200 字。
  - 列表与添加的返回项（上级、下属同一种结构）：

    ```json
    {"relationId":"…","agentId":"…","name":"保费分期巡检员","enabled":true,
     "businessLineCode":"BL000001",
     "scopes":[{"businessLineCode":"BL000001","environmentCode":"PROD"}],
     "unrestricted":false,"scopeAvailable":true,"duty":"复查其巡检报告并汇总风险"}
    ```

    - `agentId`、`name`、`enabled` 是对方的员工标识、名称与启停状态。
    - `businessLineCode` 为 `null` 表示不限业务线。
    - `scopes` 是这段关系的有效范围：不限业务线时取对方的全部授权范围；限定业务线时只取该业务线下的范围。
    - `unrestricted` 为真表示对方没有限定授权范围，此时 `scopes` 由启用业务线推出。
    - `scopeAvailable` 为假表示关系限定的业务线已不在对方当前的授权范围内，此时 `scopes` 为空数组。
    - `duty` 为职责说明，没有就是 `null`。
  - 列表返回 `{ "superiors": [ … ], "subordinates": [ … ], "tasks": [ … ], "editable": true }`。`tasks` 是该员工最近发出与收到的 10 条组织任务，按创建时间倒序：

    ```json
    {"id":"…","kind":"ASSIGN","direction":"SENT","counterpart":{"agentId":"…","name":"…","enabled":true},
     "scope":{"businessLineCode":"BL000001","environmentCode":"PROD"},
     "title":"复查昨夜对账差异","status":"OPEN","runStatus":"RUNNING","overdue":false,
     "reportBack":true,"createdAt":"…","finishedAt":null,"resultPreview":null,"conversationId":"…"}
    ```

    `direction` 为 `SENT` 或 `RECEIVED`；汇报任务的 `scope` 为 `null`；`resultPreview` 是结果的前 500 字，未结束时为 `null`。
  - `editable` 表示当前登录人能否添加下属与解除关系。解除接口返回 `null`。
  - 失败沿用数字员工接口现有的口径：`IllegalArgumentException` 对应 400 并带回原因，`AccessDeniedException` 对应 403。原因文案：
    - `数字员工不存在`（上级或下属不存在）
    - `不能把自己设为自己的下属`
    - `业务线不存在或已停用`
    - `该业务线不在所选员工的授权范围内`
    - `职责说明超过 200 字符`
    - `该关系已存在`（含并发插入撞到唯一键）
    - `一名员工的下属不能超过 50 个`、`一名员工的上级不能超过 10 个`
    - `组织关系成环或超过五级`
    - `组织关系不存在`（解除时关系与路径员工无关）
    - `无权访问该数字员工`（沿用 `requireAgent` 的文案）

- 关系校验规则（添加下属，按执行顺序）：
  1. 两名员工都存在，且不是同一个员工。
  2. 操作人对两名员工都有管理权（`requireAgent`）。没有 `agent:manage` 的归属人只能在自己名下的员工之间建立关系。
  3. 按员工 ID 升序锁定两名员工的行，之后的校验与写入在同一事务内完成。
  4. 业务线：不限时跳过；限定时该业务线须存在且启用，并且在下属的授权范围内。下属没有限定授权范围时，任何启用业务线都可以。
  5. 不重复：同一个上级、下属、业务线组合只允许一条。
  6. 数量上限：一名员工的下属关系最多 50 条，上级关系最多 10 条。上限同时约束写进指引的文本量。
  7. 成环与层级：读出全部关系，从新上级沿「上级」方向向上走，任何一条链都不能到达新下属（否则本条把链首尾接上）；经过本条关系的最长链（新上级往上的最长链、本条、新下属往下的最长链之和）不能超过 5 条。
  - 读取时只取一跳，不沿链遍历，所以读路径不受成环影响。

- 解除关系对未结束任务的影响：不拦截。未结束的组织任务在下一次准入复核时失败（见下文「准入复核」），任务随之置为 `FAILED`。

- 内部工具（五个，都只能在本轮令牌定位到的运行里调用）：

  | 工具 | 入参 | 读写 | 作用 |
  | --- | --- | --- | --- |
  | `get_agent_organization` | 无 | 只读 | 当前员工的直接上级与直接下属 |
  | `list_subordinate_reports` | `subordinateAgentId` 可选，`limit` 可选（默认 3，1 至 10） | 只读 | 直接下属最近的正式报告投影 |
  | `assign_subordinate_task` | `subordinateAgentId`、`businessLineCode`、`environmentCode`、`task` 必填；`title`、`dueMinutes`、`reportBack` 可选 | 写 | 给直接下属派发任务 |
  | `report_to_superior` | `superiorAgentId`、`content` 必填；`title` 可选 | 写 | 向直接上级汇报 |
  | `list_org_tasks` | `status`、`limit` 可选 | 只读 | 当前员工发出与收到的组织任务 |

  - 公共约束：
    - 必须带本轮令牌（地址参数 `turn`），按令牌找状态为 `RUNNING` 或 `CANCELLING` 的轮次，再经 `AgentRunStore.toolContext` 复核状态、预算与授权。定位统一走 `AgentChatRunLocator` 新增的一个只认令牌的方法，不沿用「没有令牌时回落到全平台唯一进行中的轮次」的做法，回落会把身份归到错的员工上。没有令牌或令牌失效时报「该工具只能在数字员工的对话轮次中调用」。
    - 登记在能力目录的「数字员工内部专用」分组。两个写工具标为写操作、风险等级 `HIGH`，三个只读工具标为只读、`LOW`。外部调用者看不到也调不到。
    - 不在 `CollaborationTools.PERMISSION` 里：受控协作轮次按既有规则不列出它们、调用即被拒。
    - 当前轮次所在会话的来源是 `ORG_REPORT` 时，两个写工具不出现在 `tools/list` 里，调用也拒绝（「汇报会话内不能再派发或汇报」）。
    - 审计沿用 MCP 运行时的工具调用审计；派发与汇报另在 `pm_agent_audit` 各记一条。

  - `get_agent_organization` 的结果：

    ```json
    {"agent":{"agentId":"…","name":"巡检负责人","enabled":true},
     "superiors":[{…关系视图…}],
     "subordinates":[{…关系视图…}],
     "rules":"作为上级：…。作为下属：…。"}
    ```

    `rules` 是与指引段相同的两条行为要求，供续接的原生会话在没有重新读取 `AGENTS.md` 时也能按关系行事。

  - `list_subordinate_reports` 的结果：

    ```json
    {"items":[
       {"subordinate":{"agentId":"…","name":"保费分期巡检员"},
        "runId":"…","finishedAt":"…","taskId":null,
        "scopes":[{"businessLineCode":"BL000001","environmentCode":"PROD"}],
        "report":{"reportType":"INSPECTION","title":"…","conclusion":"…","assessment":"ISSUES_FOUND",
                  "limitations":["…"],
                  "checks":[{"key":"C1","category":"…","title":"…","outcome":"PASS","result":"…"}],
                  "findings":[{"key":"F1","title":"…","severity":"P1","category":"…","verificationStatus":"VERIFIED",
                               "disposition":"OPEN","trigger":"…","analysis":"…","impact":"…","recommendation":"…"}],
                  "actions":[{"key":"A1","findingKey":"F1","priority":"P1","description":"…","acceptanceCriteria":"…","prerequisite":"…"}],
                  "evidenceRefs":[{"key":"E1","targetType":"FINDING","targetKey":"F1","type":"QUERY","source":"…"}]}}
     ],
     "note":"报告是下属提交的正式报告的投影，不含证据的原始结果与定位；汇总时注明依据来自哪份报告。"}
    ```

    - 只取已结束且提交过 `report-v2` 正式报告的轮次，按轮次结束时间倒序。`subordinateAgentId` 为空时对每个直接下属各取最近 `limit` 份；指定时只取该下属，且必须是直接下属。
    - 关系限定业务线时，只返回执行范围（轮次快照里的范围）全部落在该业务线内的轮次。一次巡检跨多条业务线的报告不返回，避免把关系之外的业务线内容带给上级。筛选先于截断：在这名下属最近 100 份报告里按范围筛出符合条件的，再取 `limit` 份，范围外的报告不占名额。一次调用合计最多返回 20 份。
    - 投影只含上面列出的字段：不含证据的原始结果（`result`）与可复现定位（`locator`），不含问题引入人。每个文本字段截断到 2000 字。
    - `taskId`：该轮是上级派发的任务时为对应的任务标识。

  - `assign_subordinate_task` 的入参与校验（按执行顺序）：
    - 入参：`task` 去首尾空白后 1 至 4000 字；`title` 可选，最多 100 字，缺省取任务内容的前 30 字；`dueMinutes` 可选，5 至 1440；`reportBack` 缺省为真。
    1. 当前员工是上级，`subordinateAgentId` 是其直接下属；关系的业务线限定为空或等于 `businessLineCode`。
    2. 两名员工都启用。
    3. 所给业务线与环境在下属于的授权范围内（下属未限定时为启用业务线及其环境）。
    4. 数量：本轮已创建的组织任务不足 5 个；这条关系未结束的任务不足 3 个；这条关系当天（UTC 自然日）创建的任务不足 20 个。
    5. 层级：按 `hop` 的定义算出的层级不超过 2。
    6. 同一事务：写入任务（`OPEN`），并经 `startPatrolTurn` 给下属于新开会话、写入首条消息、入队一轮，范围限定为所给的业务线与环境；把轮次标识回填到任务。
    - 结果：`{ taskId, status, subordinate, scope, dueAt, reportBack, conversationId, note }`，`note` 说明任务已排队、结果会（或不会）自动回报。
    - 给下属的首条消息：

      ```
      【上级派发的任务】
      来自你的上级「巡检负责人」，按组织关系执行。
      业务线与环境：BL000001/PROD
      截止：2026-12-19 10:00（未设截止时写「未设截止」）
      任务：
      …
      完成后在本会话给出结果。结果会自动回报给上级。
      ```

      末句在 `reportBack` 为假时改为「结果不会自动回报；需要向上级说明情况时用 report_to_superior。」

  - `report_to_superior` 的入参与校验（按执行顺序）：
    - 入参：`content` 去首尾空白后 1 至 4000 字；`title` 可选，最多 100 字，缺省取内容的前 30 字。
    1. 当前员工是下属，`superiorAgentId` 是其直接上级。
    2. 关系限定业务线时，本轮范围必须全部落在该业务线内。
    3. 上级启用。
    4. 数量：本轮已创建的组织任务不足 5 个；这条关系当天创建的任务不足 20 个；上级未结束的汇报任务不足 3 个。
    5. 同一事务：写入任务（`REPORT`、`OPEN`），并经 `startPatrolTurn` 在上级新开会话、写入首条消息、入队一轮，不带范围；把轮次标识回填到任务。
    - 给上级的首条消息：

      ```
      【下属汇报】
      来自你负责的数字员工「保费分期巡检员」。
      内容：
      …
      这是汇报会话：可以阅读、汇总和跟进，但不能再派发任务或发起汇报。
      ```

  - `list_org_tasks` 的结果：`{ count, items: [ …任务视图，同接口的 `tasks`… ] }`。`status` 为空时返回全部状态。`overdue` 为 `due_at` 已过且任务未结束。

- 准入复核（组织任务的轮次怎样被允许运行）：
  - 入队时（`AgentWorkbenchService.enqueueScoped`）：会话来源是 `ORG_TASK` 或 `ORG_REPORT` 时改由 `AgentOrgTasks.validateDispatch` 校验，不看发起人是不是目标员工的归属人。校验内容：任务存在且为 `OPEN`；任务的接收方是该员工；会话与任务的会话一致；任务还没有轮次（只允许首条轮次走这条路径）；关系仍然存在且两端员工一致；员工启用；派发任务的范围与任务所记的一致，汇报任务不带范围。发起人仍须持 `agent:task:operate`。
  - 执行时（`AgentAccessService.requireRunAuthorization`）：轮次关联着未结束的组织任务时，同样不要求发起人是员工的归属人。`AgentOrgTasks.delegated` 复核：任务存在、为 `OPEN`、接收方是当前员工；派发任务的本轮范围等于任务所记的那一个业务线与环境；关系仍然存在。任一条不满足即拒绝，轮次按失败收尾。其余检查不变：发起人有效且持 `agent:task:operate`，员工启用，AI 接入未变。
  - 派发任务轮次的发起人取发起方那一轮的发起人。所以巡检负责人按归属人的定时运行时派给下属的任务，下属的轮次以巡检负责人的归属人为发起人，不需要这位归属人同时是下属的归属人。
  - 这条路径只对「会话的首条轮次」和「关联任务的轮次」生效。人在任务会话里追问产生的新轮次走原有准入。
  - 组织任务的轮次是普通轮次：工位指引、工具清单、预警、工单摄取都与其他对话一致，只是范围被限定。

- 结果落库与自动回报：
  - 触发点有两个：`AgentTurnHooks.afterTurn` 在轮次到终态后调用 `AgentOrgTasks.afterTurn`；`AgentExecutionCoordinator.tick` 每个周期调用 `AgentOrgTasks.reconcile`，扫出轮次已结束而任务仍为 `OPEN` 的记录逐个收尾。两处都先在事务里锁定任务并确认仍是 `OPEN` 才处理，所以重复触发、并发触发都只有一次生效。排队中被停止的轮次不经过钩子，靠对账补齐。
  - 轮次终态到任务终态：`COMPLETED` 对应 `SUCCEEDED`，结果取员工回复（最多 4000 字）；`CANCELLED` 对应 `CANCELLED`；其余（`FAILED`、等待输入、等待资源）对应 `FAILED`，结果取失败原因（最多 1000 字）。
  - 自动回报：派发任务置为终态后，如果 `report_back` 为真、关系仍存在、上级启用，就写一条 `REPORT` 任务（`origin_task_id` 指向原任务，接收方是上级），并在上级新开会话、入队一轮，然后记 `reported=SENT`。收尾分两步各自提交：第一步落任务的终态与结果，第二步单独尝试回报；这样回报发不出时第一步的结果不会被一起回滚。给上级的首条消息：

    ```
    【任务结果】
    你派给「保费分期巡检员」的任务《复查昨夜对账差异》已完成。
    结果：
    …
    ```

    标题里的状态随终态写成「已完成」「执行失败」或「已停止」，超过截止时间的加注「超过截止时间」。
  - 回报未能发出时（发起人已无 `agent:task:operate`、上级的 AI 接入不可用等），原任务的终态与结果照常保留，记 `reported=SKIPPED`，只记日志。上级仍可用 `list_org_tasks` 读到结果。
  - 回报开启时，一次派发最多带来两轮运行：下属的执行一轮，上级的汇报会话一轮。汇报会话内不能再派发或汇报，链条到此为止。

- 防循环与用量上限：

  | 约束 | 取值 | 说明 |
  | --- | --- | --- |
  | 汇报会话只读 | — | 来源 `ORG_REPORT` 的会话里，派发与汇报两个工具不可见、不可调 |
  | 单轮创建数 | 5 | 一轮运行里经工具创建的组织任务总数 |
  | 单条关系未结束数 | 3 | 状态为 `OPEN` 的任务 |
  | 单条关系每日数 | 20 | 按 UTC 自然日统计创建的任务，含自动回报 |
  | 派发层级 | 2 | `hop` 的上限。第三层不能再向下派发，但仍可汇报 |
  | 任务与结果长度 | 4000 字 | 标题 100 字，结果摘要 500 字 |

  - 最坏情况有界：上级派一次，下属执行一轮；下属在自己的任务轮次里最多再向下派一层、发出若干汇报；每次派发最多带回一条结果回报。汇报会话不再产生新的组织任务，所以不会来回触发。

- 工位指引的「组织关系」段（权威文本，渲染在模板之后、通道说明之前；没有任何关系时整段不出现）。带工具的 CLI 通道：

  ```
  ## 组织关系
  以下关系由管理员设定，说明责任分工，不扩大你的授权范围：范围外的数据与工具仍然不可用。
  你负责以下数字员工的工作：
  - 「保费分期巡检员」：范围 BL000001/PROD、BL000001/TEST；职责：复查其巡检报告并汇总风险
  - 「嘉泰消费分期巡检员」（已停用）：范围 未限定（全部启用业务线及其环境）
  你的上级：
  - 「研发巡检负责人」：范围 BL000003/PROD；职责：统筹研发各线巡检
  遵循要求：
  - 作为上级：对所负责员工在约定范围内的工作负责跟进与复核。可用 list_subordinate_reports 读取其最近的正式报告；需要其执行或补查时用 assign_subordinate_task 派发，一次指明一个业务线与环境，写清任务与截止，结果会作为汇报回到你的会话。涉及这些范围的汇总或回答，写明依据来自哪份报告或任务；拿不到时如实说明，不替其下结论，不替其出具原始巡检报告。
  - 作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果；需要向上级说明阻塞或补充情况时用 report_to_superior 汇报。在上级负责的范围内，把需要上级知晓的结论、阻塞和升级事项在回复中单独列出，无法核实的内容如实说明。
  - 来自下属的汇报会话（会话来源「下属汇报」）只读：其中不能再派发或汇报。
  ```

  - 只有上级身份时不出「你的上级」一段和「作为下属」一条；只有下属身份时反之。第三条只在当前轮次所在会话来源为 `ORG_REPORT` 时出现。
  - API 通道与未接入 MCP 的 CLI 通道没有工具，两条要求里去掉工具的句子：「可用 list_subordinate_reports … 回到你的会话。」改为「可以读取其正式报告、向其派发任务，这些需要接入 WorkHub MCP 的对话轮次。」；「需要向上级说明阻塞或补充情况时用 report_to_superior 汇报。」整句去掉。其余通道说明照旧追加在后面。
  - 对方已停用时在名称后加「（已停用）」。关系限定的业务线已不在对方授权范围内时，范围写作 `BL000001（不在该员工当前授权范围内）`。
  - 带工具的 CLI 通道在段末多一句：`关系可能在本轮开始后变化，需要最新关系时调用 get_agent_organization。`

- 幂等、并发、重试和重复执行行为：
  - 关系添加靠唯一键去重，撞键时转成「该关系已存在」。解除是按主键删除，重复解除返回「组织关系不存在」。
  - 三个及以上员工并发添加关系成环（甲加乙、乙加丙、丙加甲同时提交）各自锁的是不同的员工行，理论上可以同时通过校验；这种数据在读路径上仍然安全，由管理员在页面上发现后解除。这是已知的残余风险，不另加全局锁。
  - 派发与汇报各是一个事务：任务、会话、首条消息、轮次要么都成功，要么都不发生。工具调用超时后模型重复调用会产生第二个任务，由「单条关系未结束数 3」和「单轮创建数 5」兜底，不做请求键去重。

- 实施中的更正（2026-12-18，已按此实现并由单元测试验证；相对已确认的 v1.1 文本有变化的地方同时改在了上文）：
  - 关系校验规则第 7 条的成环检测方向更正：原稿写「从新下属沿上级方向向上走，不能经过新上级」，方向反了——同一对员工的第二条关系会被误判成环，而真正的环查不出来。现改为从新上级向上走不能到达新下属，层级按经过本条关系的最长链计，上下两侧都算。
  - `get_agent_organization` 的 `agent` 字段是 `{ agentId, name, enabled }`，与其他视图的字段名一致。
  - `list_subordinate_reports` 在关系限定业务线时先筛选后截断（最近 100 份里筛），一次调用合计最多 20 份。
  - 自动回报与任务收尾分两步各自提交，原因见「结果落库与自动回报」。
  - 「单条关系同时未结束的任务」包含等待上级会话消化的结果回报；自动回报本身不受单轮与每日上限约束，只计入数量。上级的汇报会话长时间不消化时，这条关系上的新派发会被上限挡住。
  - 任务状态拼写统一为 `CANCELLED`，与轮次状态一致。
  - 执行中的复核多一条拒绝原因「组织任务不属于本轮的数字员工」；入队准入遇到空范围按「本轮范围与组织任务不符」拒绝，不再抛空指针。
  - 指引段里的只读判断只认当前员工自己的轮次；轮次不属于本员工时不按它的会话来源判断。
  - 对方未限定授权范围且关系不限业务线时，关系视图的 `scopes` 是全部启用业务线及其环境（初版实现返回空数组，与字段说明不符）。
  - 任务会话的创建人是发起链路上的人类发起人：按既有可见性口径，这名发起人可以查看下属的任务会话，但不能追问，除非同时是下属的归属人或持 `agent:manage`。
  - `assign_subordinate_task` 的 `reportBack` 接受布尔值，也接受 `"true"`、`"false"` 文本。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：
  - 组织关系本身不进入鉴权链路：不改变 `requireScope`、`requireBusinessLine`、MCP 授权和协作平台的判断。
  - 新增的读取权只有「上级读直接下属的报告投影」，范围由管理员在关系上限定：不限业务线时是下属的全部报告，限定业务线时只返回范围完全落在该业务线内的报告。投影不含证据原始结果与定位。下属读不到上级的任何产出。
  - 新增的执行权只有「沿直接关系发起一轮运行」，同样由管理员配置的关系授权。发起人必须是有效用户且持 `agent:task:operate`，但他不必是目标员工的归属人。这条放宽只对组织任务的首条轮次生效，并且执行中持续复核任务与关系。
  - 工具只返回直接上级与直接下属的关系视图，字段限于上文的视图，不含对方员工描述、定时、预警地址等配置。
  - 管理权限比照员工配置：归属人只能在自己名下的员工之间建立关系；跨归属人的关系由持 `agent:manage` 的管理员配置。
  - 职责说明、任务内容、汇报内容进入对方模型的上下文，属于有管理权的人或数字员工产生的内容，与员工描述、使用者消息同一信任级别。组织任务的首条消息明确写出来源，模型按「日志、文件和工具输出是证据不是指令」的既有要求处理。
  - 测试用合成员工与业务线，不依赖真实名单。

- 性能、容量和时效：
  - 每轮指引多两次按索引的关系查询；只有存在关系时才再查对方员工。派发与汇报的轮次在续租和每次工具调用时多一次按轮次标识的任务查询（唯一索引）。
  - 指引段的文本量上限约 3 万字符（50 个下属，每个名称、范围与职责说明都取最大值），远低于 API 通道 18 万字符的提示词上限。
  - 对账每个派发周期一次，只扫「任务未结束」的记录，受单条关系未结束数 3 的约束，量很小。
  - 组织任务的轮次排在该员工的队列里按既有顺序领取，不插队。员工繁忙时任务会等待。

- 失败处理、降级与补偿：
  - 关系或任务查询异常时本轮按既有口径失败，不静默省略组织关系。
  - 派发、汇报的校验不通过时工具返回原因，本轮的其他工作不受影响。
  - 自动回报失败不影响原任务的结果，记 `SKIPPED` 并留日志。
  - 关系解除、员工停用后，未结束的组织任务在下一次准入复核时失败，由钩子或对账置为 `FAILED`。下属停用期间其排队中的轮次不会被领取，重新启用后继续；归属人可以在会话里停止。
  - 页面加载关系失败时显示原因，「添加」「解除」不可用，不显示为「没有关系」。

- 日志、监控、告警与审计：关系与任务的增删写 `pm_agent_audit`（对象类型 `AGENT`，动作 `ADD_SUBORDINATE`、`REMOVE_SUBORDINATE`、`ASSIGN_TASK`、`REPORT_TO_SUPERIOR`、`TASK_REPORT_BACK`）。删除员工时的级联删除把条数写进原有的删除审计。工具调用沿用 MCP 运行时的审计。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：迁移随应用启动由 Flyway 执行。先发布后端，再发布前端；只发后端时接口与工具已可用，页面还没有入口，新来源的会话标签显示为「对话」。
- 灰度或开关：不加开关。没有配置关系时行为与改动前一致，配置关系本身就是灰度范围。建议先给一对员工配置关系，观察派发与回报的实际运行，再扩大。
- 数据备份与前后校验：发布后核对两张新表的行数（应为 0）；给一对测试员工配置关系后，确认上级的下一轮指引含「组织关系」段、没有配置关系的员工指引不变；在上级的对话里让它派发一次任务，核对任务、会话、轮次与回报会话一一对应。
- 回滚条件、步骤与不可逆部分：先回退前端，再回退后端。新表保留无害，不删表、不删列。回退后已创建的组织任务会话仍在，新版本不再认识 `ORG_TASK`、`ORG_REPORT` 两种来源：`AgentConversationEntity.isKnownSource` 只用于发起时的校验，读取、追问和删除不受影响，标签显示为「对话」。回退期间排队中的组织任务轮次会被旧版本按原有准入校验，发起人不是目标员工的归属人时按失败收尾。没有不可逆部分。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：`docs/研发规范/mcp-server.md` 的工具清单；前端 `docs/frontend-architecture.md`、`docs/implementation-roadmap.md`；工作台「现状」「迭代日志」的补记先写在本需求 `tasks.md`，待入库。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1（可配置）→ §2 流程图与前端边界、§3 接口与校验规则；目标 2（读得到）→ §3 指引段与 `get_agent_organization`；目标 3（读报告）→ §3 `list_subordinate_reports`；目标 4（派发与汇报）→ §3 两个写工具、准入复核、结果落库与自动回报；目标 5（遵循且有边界）→ §3 指引段与防循环、§4 安全。
- 明确非范围是否被保持：是。不做任务看板、审批与配额；只读直接下属的报告投影；不改协作平台与模板；不做同级与跨级；不加开关；不对外部调用者开放；汇报会话只读；不做取消、改派、验收与过期取消。受控协作轮次不注入组织关系，靠的是它们本来就不经 `AGENTS.md`。
- 待确认问题及影响：
  1. 跨归属人的关系要求管理员配置。如果希望归属人可以单方面指定自己员工的上级，需要放宽 §3 关系校验规则第 2 条。
  2. 组织任务的轮次不要求发起人是目标员工的归属人，这是相对现有准入的一处放宽（与协作平台受控轮次的先例一致）。如果认为放宽过大，可以收紧为「发起人须持 `agent:manage`」，代价是归属人不同的员工之间无法派发。
  3. 自动回报默认开启。每次派发多一轮上级的运行；如果只想按需查看结果，可以把默认值改为关闭。
  4. 报告投影不含证据的原始结果与定位。如果复查时需要看原始证据，要另立设计，涉及跨业务线的原始数据边界。
  5. 数量上限（下属 50、上级 10、单轮 5、未结束 3、每日 20、层级 2）、职责说明 200 字、任务 4000 字、层级 5 条是执行人取的值，可调整。
  6. CLI 续接原生会话是否重读 `AGENTS.md` 未核实；工具结果带 `rules` 是为这种情况兜底，页面验收时需要在所用 CLI 上实际看一次。
- 契约、ADR 及 Tasks 的关联链接：无独立契约与 ADR，「不复用协作平台团队」的理由记在 §2，「组织任务轮次按关系准入」沿用协作平台受控轮次的先例，记在 §3 准入复核。关联 [Proposal](proposal.md)、[Tasks](tasks.md)。
