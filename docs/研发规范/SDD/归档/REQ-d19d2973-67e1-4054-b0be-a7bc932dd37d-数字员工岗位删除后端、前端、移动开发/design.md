# Design：数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d） |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-server` 的 `workhub-bootstrap` 放迁移脚本，`workhub-service` 放迁移单测；`workhub-web` 不改 |
| 所属项目或业务线（适用时） | 工作台（BL000000） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已于 2026-12-22 确认并按此实施（确认记录见 Tasks §4） |
| 当前事实核对环境、分支、时间 | 2026-12-22 17:00–17:35（北京时间）。`workhub-server` 主检出 `/Users/aslight/IDEAWorkspace/workhub-server`，`main`=`origin/main`=63f85432，工作区干净；`workhub-web` 主检出 `main`=760f551，只检索了 `src`。运行库经 WorkHub MCP 只读查询 |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  - 选项：打开创建抽屉或配置页 → `GET /api/agents/options` → `AgentOptionsService.positions()`（`AgentOptionsService.java:86-89`）按字典 `agentPosition` 的在用项、`sort_order` 排序返回 → 前端下拉。
  - 保存：`AgentWorkbenchService` 在 `:481` 调 `requirePositionIfPresent`（`:484-489`），填了岗位但字典里查不到在用项时抛「岗位不存在或已停用，请重新选择」。
  - 工位指引：`AgentWorkspaceService.positionSection`（`:157-165`）用编码查字典取名称，查不到时用编码。
- 当前接口、数据及配置：
  - `dict` 表：唯一键 `uk_dict_type_code(dict_type, enum_code)`，软删字段 `is_delete`、`delete_time`、`delete_by`（`V1__init.sql:766-775`）。
  - `agentPosition` 22 条全部在用。开发类四条的编码与排序：`FULL_STACK` 10、`BACKEND` 20、`FRONTEND` 30、`MOBILE` 40。
  - Flyway：`spring.flyway.validate-on-migrate: true`，脚本位置 `classpath:db/schema/mysql`（`application.yml:18-26`）。
- 事实来源（路径、提交、环境或只读证据）：Proposal §1 第 1–5 点；`flyway_schema_history` 的 `20261202.100000`、`20261222.100000`、`20261222.110000` 三行；`pm_agent_definition` 与 `pm_agent_run` 按 `$.position` 分组的计数。
- 目标系统当前实现证据及本次重新核对结果：三个编码在代码里没有任何引用点，前端没有写死岗位；所以只改数据就能达到目标，不需要改主代码。
- 尚未核实的假设：「开发与生产共用同一运行库、迁移在应用启动时执行」沿用 REQ-33693caf 的记录，本次没有另查部署配置；今天 15:20 两条迁移落库与它一致。

## 2. 系统架构

- 总体方案和设计目标：只改数据。新增一条 Flyway 迁移，把三条岗位软删。主代码零改动，接口契约不变，选项接口和保存校验按现有逻辑自然得到结果。
- 主要流程、数据流和状态流：不变。变化只在字典数据：三条由在用变为软删，删除标记 `flyway-agent-position`。
- 前端页面、交互与后端规则边界：前端不改；已打开的创建抽屉或配置页要重新打开才会取到新的选项列表。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| 迁移脚本 `V20261222_120000__agent_position_remove_dev_split.sql`（新增） | 软删 `agentPosition` 的 `BACKEND`、`FRONTEND`、`MOBILE` 三条在用的行 | 其他岗位；员工配置；表结构 | — → `dict` 三行 | Flyway |
| `AgentOptionsService.positions()`（不改） | 返回在用岗位 | 维护字典内容 | 字典 → 19 条岗位 | `DictService` |
| `AgentWorkbenchService.requirePositionIfPresent`（不改） | 保存时校验岗位在用 | — | 岗位编码 → 通过或报错 | `DictService` |
| `AgentWorkspaceService.positionSection`（不改） | 组装岗位说明段 | — | 员工配置、字典 → 文本 | `DictService` |

## 3. 契约与数据模型

- API/事件提供方与消费者：`GET /api/agents/options`（后端提供，`workhub-web` 的创建抽屉、配置页、员工列表消费）。
- 新增、修改或废弃的契约及权威文件路径：没有新增或废弃。`AgentOptionsResponse.positions` 的条数由 22 变为 19，结构不变（`workhub-model/.../agent/AgentOptionsResponse.java`）。
- 请求、响应、字段语义、默认值/空值、错误码和状态：保存时填这三个编码之一，返回 `HTTP 400`「岗位不存在或已停用，请重新选择」，是现有行为（`AgentWorkbenchServiceTest:202-208`）。
- 幂等、并发、重试和重复执行行为：迁移的 `WHERE` 带 `is_delete = 0`，重复执行不命中任何行；Flyway 本身每个版本只执行一次。
- 数据归属、关键约束、迁移及历史兼容：岗位数据归字典管理；软删保留行，历史快照与审计里的编码仍能对应到字典行。
- 关键业务数据的来源、口径与质量边界：岗位名称以字典为准；被删的三条不再出现在选项里。
- 数据库变更的脚本落点、执行方式、顺序、可重复性和回滚：
  - 落点：`workhub-bootstrap/src/main/resources/db/schema/mysql/V20261222_120000__agent_position_remove_dev_split.sql`。版本号 `20261222_120000` 在所有本地与远端分支上都没有占用（`git log --all -- '…/V20261222_1[2-9]*'` 无结果）。
  - 执行方式：应用启动时由 Flyway 执行，接在 `20261222.110000` 之后（运行库里是第 163 个版本）。
  - 脚本：

    ```sql
    -- REQ-d19d2973：数字员工岗位删除「后端开发」「前端开发」「移动开发」，开发类只保留「全栈开发」。
    -- 三条来自 V20261116_170000 的种子，由 V20261222_100000 恢复；两个迁移在运行库已应用（checksum 不可变），故新建迁移软删。
    -- 只动这三条在用的行，使用者自己增删的其他岗位不碰；条件带 is_delete = 0，可重复执行。
    -- 员工定义与运行快照里的 position 不改：起草时运行库里没有员工选用这三个岗位。
    -- 回滚：UPDATE dict SET is_delete = 0, delete_time = NULL, delete_by = NULL
    --       WHERE dict_type = 'agentPosition' AND enum_code IN ('BACKEND', 'FRONTEND', 'MOBILE') AND delete_by = 'flyway-agent-position';
    UPDATE dict
    SET is_delete = 1,
        delete_time = CURRENT_TIMESTAMP,
        delete_by = 'flyway-agent-position'
    WHERE dict_type = 'agentPosition'
      AND enum_code IN ('BACKEND', 'FRONTEND', 'MOBILE')
      AND is_delete = 0;
    ```

  - 删除标记不用 `flyway-agent-description`：那是 REQ-e9ff9caf 的标记，`V20261222_100000` 按「被它软删的」决定恢复哪些行；用同一个标记会让将来的核对分不清两次下线。
  - 回滚：按注释里的反向 `UPDATE` 恢复，只恢复本次迁移删掉的行。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：迁移不经接口，不涉及权限。单测用内存 H2，不用运行库数据。
- 性能、容量和时效：更新 3 行，走 `uk_dict_type_code`；应用启动多一条语句。
- 失败处理、降级与补偿：单条语句，失败时应用启动失败（Flyway 行为），不会出现部分生效。
- 日志、监控、告警与审计：Flyway 在 `flyway_schema_history` 记一条；`delete_by` 标记可追溯是谁下线的。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只有后端。前端不发版。迁移随包含它的构建第一次启动执行；因为运行库共用，很可能是本地第一次启动时。
- 灰度或开关：无。
- 数据备份与前后校验（只读查询，目标 `bl000012-prod-db-10-10-116-32-3306`）：
  - 执行前：`SELECT enum_code, is_delete, delete_by FROM dict WHERE dict_type = 'agentPosition' ORDER BY sort_order` 应为 22 条在用；`SELECT COUNT(*) FROM pm_agent_definition WHERE JSON_UNQUOTE(JSON_EXTRACT(configuration_json, '$.position')) IN ('BACKEND', 'FRONTEND', 'MOBILE')` 应为 0。
  - 执行后：19 条在用；三条 `is_delete=1`、`delete_by='flyway-agent-position'`；`SELECT COUNT(*) FROM dict WHERE dict_type = 'agentPosition'` 仍为 22；上面员工表的计数仍为 0。
- 回滚条件、步骤与不可逆部分：岗位下拉或保存异常时执行 §3 的反向 `UPDATE`。没有不可逆部分。代码回退到不含本迁移的版本时，Flyway 校验（`validate-on-migrate: true`）会遇到已应用但本地不存在的迁移，与仓库里其他迁移回退时的情形相同；本需求主代码没有改动，不需要回退代码。
- 生效并核实后需要更新的目标项目系统设计、迭代日志、需求及专项文档内容与证据：REQ-33693caf 的部署后核对项「`agentPosition` 字典 22 条在用」自本需求起按 19 条核对（归档规格不改，以本需求为准）；工作台现状文档里如有「22 条岗位」的描述一并更新。入库内容见 Tasks §6。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1 → §3 的迁移；目标 2 → 现有校验（§3 错误码一条）。
- 明确非范围是否被保持：员工配置、已应用迁移、主代码、前端、其余岗位都不在脚本的 `WHERE` 命中范围内；单测对「别的字典类型里同名的编码」和「使用者自己删过的条目」各有一条断言。
- 待确认问题及影响：
  - 迁移执行前如果有员工选了这三个岗位之一（现在没有）：迁移后员工列表的「岗位」列显示编码，工位指引的岗位说明段用编码，编辑该员工并保存会被校验拦下，改成其他岗位后恢复。不在迁移里自动改成「全栈开发」，因为没有这样的员工，也未经需求发起人确认这种映射。执行后核对发现计数不为 0 时，由需求发起人在页面上改。
- 契约、ADR 及 Tasks 的关联链接：[Proposal v1.0](proposal.md)、[Tasks v1.0](tasks.md)。没有 ADR。
