# Proposal：数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d）

> SDD 流程的 Proposal 模板，作为 Design 的需求边界；可与 Design、Tasks 连续起草，随完整规格在实施前统一确认。AI 不得自行填写“已批准”。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d） |
| 涉及仓库与功能域 | `workhub-server`：`workhub-bootstrap`（新增一条 Flyway 迁移，软删岗位字典 `agentPosition` 的三条）、`workhub-service`（新增迁移单测）、SDD 归档。`workhub-web` 不改代码 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 版本 | v1.0 |
| 状态 | v1.0 已于 2026-12-22 确认并实施，自验完成（回归有 1 项与本需求无关的既有失败，见 Tasks §3 T-02），待需求发起人评审（确认记录见 Tasks §4）；已提交、合入 `main` 并推送（事实见 Tasks §7），迁移未执行 |
| 目标系统 | WorkHub 运行库（`dict` 表软删三行）。开发与生产共用同一运行库，迁移在应用启动时由 Flyway 执行 |
| 原始需求来源及版本 | 2026-12-22 需求发起人在会话中提出：「删除岗位里的后端开发，前端开发，移动开发，保留全栈开发」。v1.0 按原话起草，没有追加内容。它是 REQ-33693caf（数字员工配置简化为通用员工，同日合入 `main`，岗位作为可选字段加回）的后续变更：该需求 AC-06 与部署后核对项里的「22 条岗位」自本次起为 19 条 |
| 研发分支 | `workhub-server` 的 `feature/agent-position-dict-d19d2973`，自 `main`（63f85432）创建。主检出当前停在 `main` 且工作区干净，在主检出上做 |
| 负责人 | ZCode（实施） |
| 评审人 | 需求发起人 |

## 1. Why：背景与问题

- 当前问题及证据（2026-12-22 17:00–17:30 只读核对，本地代码与运行库）：
  1. 岗位是字典 `agentPosition`。前端下拉的选项来自 `GET /api/agents/options` 的 `positions`，后端按字典的在用项、`sort_order` 排序返回（`AgentOptionsService.java:86-89`）。前端没有写死任何岗位编码或名称：在 `workhub-web` 的 `main`（760f551）检索 `FULL_STACK|BACKEND|FRONTEND|MOBILE|agentPosition|全栈开发|后端开发|前端开发|移动开发`，`src` 里只命中 `src/types/agent.ts` 的两处类型注释。
  2. 三条的来历：`V20261116_170000__agent_position.sql:6-9` 种子 22 条岗位，其中开发类四条——`FULL_STACK` 全栈开发（10）、`BACKEND` 后端开发（20）、`FRONTEND` 前端开发（30）、`MOBILE` 移动开发（40）。REQ-e9ff9caf 把 22 条整体软删（`V20261202_100000__agent_description.sql:24-30`），REQ-33693caf 又整体恢复（`V20261222_100000__agent_generic_employee.sql:5-11`）。
  3. 运行库现状（WorkHub MCP 只读查询 `bl000012-prod-db-10-10-116-32-3306`）：`flyway_schema_history` 里 `20261222.100000`、`20261222.110000` 已于 2026-12-22 15:20（北京时间）执行成功；22 条岗位全部在用（`is_delete=0`，`delete_by` 为空）。所以已应用的迁移不能改，只能新增一条。
  4. 没有员工选用这三个岗位：10 个员工的岗位分布是 运维 7、全栈开发 2、未设置 1，全部启用；343 条运行快照（`pm_agent_run`）里 332 条没有 `position` 键、11 条为 null，没有一条带这三个编码。
  5. 代码里没有按这三个编码分支的逻辑：`BACKEND`、`FRONTEND`、`MOBILE` 作为字典编码在 `*.java`、`*.sql`、`*.xml`、`*.yml` 里只出现在上面的种子里；现有单测用的是 `OPS`、`TEST`。
- 受影响用户/角色：创建和配置数字员工的用户（岗位下拉少三个选项）。
- 不解决的后果：开发类岗位并列四个选项，与需求发起人要的「只留全栈开发」不符。

## 2. What：目标与范围

### 本期目标

1. 岗位下拉里不再有「后端开发」「前端开发」「移动开发」；「全栈开发」保留，其余 18 条岗位与顺序不变。
2. 这三个编码不能再保存为岗位（沿用现有校验，不新增代码）。

### 本期交付范围

1. `workhub-server`：新增迁移 `V20261222_120000__agent_position_remove_dev_split.sql`（软删三条）；新增迁移单测；需求合入 `main` 时的 SDD 归档。
2. Tasks 记录证据与迭代日志补记。

### 明确不做

1. 不改员工数据：`pm_agent_definition` 与 `pm_agent_run` 配置里的 `position` 不动（依据上面第 4 点，没有员工选用这三个岗位）。
2. 不改已应用的迁移文件：`V20261116_170000`、`V20261202_100000`、`V20261222_100000` 原样保留。
3. 不改 Java 主代码、接口契约、提示词模板；`workhub-web` 不改代码、不发版。
4. 不改其余 19 条岗位的内容与排序，不改字典管理功能。
5. 不做「被删岗位的员工迁移到全栈开发」：现在没有这样的员工；迁移执行前如果出现，处理办法见 Design §6。

### 约束与依赖

- 依赖的代码和文档：`DictService.query` 只查在用项（REQ-33693caf Design 记录的约束）；保存校验 `requirePositionIfPresent`（`AgentWorkbenchService.java:484-489`）；工位指引的岗位说明段 `positionSection`（`AgentWorkspaceService.java:157-165`，查不到字典项时用编码）；迁移单测的既有写法（`AgentGenericEmployeeMigrationTest`：H2 `MODE=MySQL` 上直接执行迁移文本）。
- 业务/合规约束：下线字典用软删并留 `delete_by` 标记，与 REQ-e9ff9caf 下线岗位字典时的做法一致。
- 既有系统/接口/数据约束：开发与生产共用同一运行库，迁移在应用启动时由 Flyway 执行（沿用 REQ-33693caf 记录的事实；今天 15:20 两条 `V20261222_*` 迁移落库与之一致）。包含本迁移的构建第一次启动时就对运行库生效，没有单独的「部署数据库」这一步。`dict` 有唯一键 `uk_dict_type_code(dict_type, enum_code)` 和索引 `idx_dict_type(dict_type, is_delete, sort_order)`（`V1__init.sql:766-775`）。
- 外部依赖与前置条件：无。

## 3. Done：成功标准

| 编号 | 可观察的验收条件 | 核对方式 | 来源/确认人 |
| --- | --- | --- | --- |
| AC-01 | 迁移执行后，`GET /api/agents/options` 的 `positions` 是 19 条：含「全栈开发」，不含「后端开发」「前端开发」「移动开发」；其余 18 条与顺序不变 | 迁移单测（字典侧）；执行后只读查询核对 | 需求发起人，待确认 |
| AC-02 | `dict` 里这三条 `is_delete=1`、`delete_time` 非空、`delete_by='flyway-agent-position'`；`agentPosition` 的行数不变（不物理删除）；别的字典类型里同名的 `enum_code` 不受影响；使用者自己删过的条目保留原删除标记 | 迁移单测 | 同上 |
| AC-03 | 再次执行不报错、不改变任何一行 | 迁移单测 | 同上 |
| AC-04 | 填这三个编码之一保存员工，后端返回「岗位不存在或已停用，请重新选择」 | 现有校验与单测 `AgentWorkbenchServiceTest.unknownPositionIsRejectedAndBlankPositionSkipsTheDictionary`，本次不新增 | 同上 |
| AC-05 | 执行后没有在用员工的岗位是这三个编码之一 | 执行后只读查询核对 | 同上 |
| AC-06 | 回归：`mvn -o test` 没有失败；`workhub-web` 没有本需求产生的改动 | 命令退出码与输出；`git status` | 同上 |

应覆盖主流程、关键边界和失败场景；涉及性能、金额、时效等指标时给出可核实口径与数值，不能写“尽量快”“基本正确”。
