# Tasks：数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码（沿用 Proposal 的固定编码，格式 `需求名称（需求编码）`）：数字员工岗位删除后端、前端、移动开发（REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d）
- 涉及仓库与功能域：`workhub-server`（`workhub-bootstrap` 的迁移脚本、`workhub-service` 的迁移单测）；`workhub-web` 不改
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.0
- Design/契约版本：v1.0（没有接口变更）
- 研发分支：`workhub-server` 的 `feature/agent-position-dict-d19d2973`，自 `main`（63f85432）创建
- 任务计划状态：v1.0 已于 2026-12-22 确认并实施（T-01、T-02 已执行，证据见各任务；回归有 1 项与本需求无关的既有失败，见 T-02）；已提交、合入 `main` 并推送（事实见 §7）；迁移未执行
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 迁移脚本与迁移单测 | 统一确认 | — | Design §3，AC-01、AC-02、AC-03 | 已实施，单测通过，待评审 |
| T-02 | 回归验证、执行前后核对、证据回填、迭代日志补记 | T-01 | — | Design §5，AC-05、AC-06；AC-01、AC-04 的核对安排 | 回归已执行，证据已回填，待评审 |

执行顺序：T-01 → T-02。只新增一个迁移脚本和一个测试类，不改主代码。对运行库的写入只有一条：迁移在应用启动时由 Flyway 执行的那条 `UPDATE`；本会话不启动应用，不手动执行迁移。

## 3. 任务明细

### T-01：软删三条岗位的迁移与单测

- 描述与目标：`agentPosition` 字典里的「后端开发」「前端开发」「移动开发」软删，「全栈开发」保留。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design §3 的脚本；`AgentGenericEmployeeMigrationTest`（H2 上执行迁移文本、`dict` 表建表语句的写法）。
- 输出（代码、测试、文档或其他可核实产物）：
  1. `workhub-bootstrap/src/main/resources/db/schema/mysql/V20261222_120000__agent_position_remove_dev_split.sql`，内容与 Design §3 一致。
  2. `workhub-service/src/test/java/cn/aslight/workhub/service/agent/AgentPositionDictionaryMigrationTest.java`。
- 前置依赖：统一确认。
- 允许修改范围：上述两个新文件。
- 明确不修改范围：已应用的迁移脚本；Java 主代码；`workhub-web`；其他单测。

验收条件：

- [ ] 条件 1：迁移执行后，`agentPosition` 的在用项是 19 条种子里的其余 19 条加使用者自己加的条目，顺序不变；开发类只剩 `FULL_STACK`。（AC-01）
- [ ] 条件 2：`BACKEND`、`FRONTEND`、`MOBILE` 三条 `is_delete=1`、`delete_time` 非空、`delete_by='flyway-agent-position'`；行数不变；别的字典类型里的同码、使用者自己删过的条目都不受影响。（AC-02）
- [ ] 条件 3：再执行一次，任何一行都不变。（AC-03）
- [ ] 条件 4：脚本里没有 `DELETE FROM`、`DROP`、`TRUNCATE`、`ALTER TABLE`、`CREATE TABLE`。

计划验证方式（已执行，结果见下）：

- `mvn -o -q -pl workhub-service -am test -Dtest='AgentPositionDictionaryMigrationTest' -Dsurefire.failIfNoSpecifiedTests=false`，随后 T-02 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-22）。

- 产物：新增 `V20261222_120000__agent_position_remove_dev_split.sql`（一条 `UPDATE`，与 Design §3 逐字一致）和 `AgentPositionDictionaryMigrationTest.java`，没有修改任何已有文件（`git status --short` 只有这两个未跟踪文件）。
- 测试：`AgentPositionDictionaryMigrationTest` 3 项全部通过（17:40；surefire 报告 `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`；Maven 退出码 0）：
  - `removesOnlyTheThreeDevelopmentPositionsAndKeepsFullStack`：条件 1、2、4——在用项从 23 条（22 条种子加使用者加的 1 条）变为 20 条，顺序不变；开发类只剩 `FULL_STACK`；三条 `is_delete=1`、`delete_time` 非空、`delete_by='flyway-agent-position'`；`FULL_STACK` 与别的字典类型里的 `BACKEND` 不受影响；行数不变；脚本里没有改表或物理删除的语句。
  - `repeatingTheMigrationChangesNothing`：条件 3——执行两次后整表快照（类型、编码、删除标记、删除人、删除时间）与第一次执行后相同。
  - `keepsTheDeletionTheUserMadeThemselves`：条件 2 的边界——使用者迁移前自己删过 `BACKEND`（`delete_by='admin'`）时，迁移保留原标记，只软删仍在用的 `FRONTEND`、`MOBILE`。
- 剩余风险：迁移在真实 MySQL 上的执行要等应用启动；H2 单测覆盖的是语句逻辑，不是 MySQL 方言（脚本只有标准 `UPDATE`，没有方言）。

### T-02：回归验证、执行前后核对、证据回填与迭代日志补记

- 描述与目标：在最终代码上跑全量回归，记录迁移执行前后的核对办法与结果，把证据写回本文件。
- 输入：T-01 的产物；Proposal 的 AC-04、AC-05、AC-06；Design §5。
- 输出：本文件的回归数字与证据；§6 的迭代日志补记。
- 前置依赖：T-01。
- 允许修改范围：本文件。
- 明确不修改范围：源码；`workhub-web`。

验收条件：

- [ ] 条件 1：`mvn -o test` BUILD SUCCESS，0 失败、0 错误。（AC-06）
- [ ] 条件 2：`workhub-web` 没有本需求产生的改动；`workhub-server` 的改动只有 T-01 的两个文件与归档文档。（AC-06）
- [ ] 条件 3：AC-05 在迁移执行后核对。本会话不启动应用，迁移何时执行取决于需求发起人；执行前在证据表里记为「未做」，并给出核对 SQL。（AC-05）

计划验证方式（已执行，结果见下）：

- 在分支上执行 `mvn -o test`；`git status --short`；执行后的只读查询（Design §5）。

状态及真实结果：回归已执行，证据已回填，待评审（2026-12-22）。

- 全量回归跑了两次（仓库根目录，`mvn -o test`）：
  - 第一次（17:40–17:42，用时 92 秒，退出码 1）：`workhub-service` 有 1 项失败，Maven 随即跳过了 `workhub-controller`、`workhub-job`、`workhub-bootstrap`，这三个模块没有跑到。
  - 第二次（17:43–17:45，用时 96 秒，加 `-Dmaven.test.failure.ignore=true`，退出码 0）：全部模块都执行。`workhub-mcp-server` 115、`workhub-service` 2026（跳过 19）、`workhub-controller` 123、`workhub-bootstrap` 103（跳过 50），合计 2367 项、1 失败、0 错误、69 项跳过。
- 唯一的失败与本需求无关，是 `main`（63f85432）上已有的：`AgentConfigurationTest.writtenConfigurationHasExactlyTheSixComponents`（`AgentConfigurationTest.java:39`）期望写出的配置是六个组件，实际多出 `"reasoningLevel":null`。`AgentConfiguration` 最后一次改动是 `9dc537aa`（REQ-33693caf v2.3，加推理强度），这条测试最后一次改动是 `f24aacbf`（v2.0），没有跟着更新。本需求没有改任何 Java 主代码或其他测试（`git status --short` 只有 T-01 的两个新文件），这两个类与 `main` 逐字相同；没有在 `main` 上另跑一次基线。按本需求的范围不改这条测试，已向需求发起人报告。
- 改动范围（条件 2）：`workhub-server` 的 `git status --short` 只有 T-01 的两个未跟踪文件；`workhub-web` 实施方没有碰（它的主检出在 `main` 760f551）。
- AC-05（迁移执行后核对）：未做。本会话没有启动应用，迁移没有执行。执行后按 Design §5 核对：`agentPosition` 在用 19 条、三条 `delete_by='flyway-agent-position'`、总数仍 22；`SELECT COUNT(*) FROM pm_agent_definition WHERE JSON_UNQUOTE(JSON_EXTRACT(configuration_json, '$.position')) IN ('BACKEND', 'FRONTEND', 'MOBILE')` 为 0。

**验收条件逐条**（勾选留给评审人）

| 验收 | 结果 | 证据 |
| --- | --- | --- |
| AC-01 | 字典侧通过；接口侧未做 | `removesOnlyTheThreeDevelopmentPositionsAndKeepsFullStack`；`positions()` 按字典在用项返回，没有改动。接口的实际返回要等应用启动后在页面或 `GET /api/agents/options` 上核对 |
| AC-02 | 通过 | 同上；`keepsTheDeletionTheUserMadeThemselves` |
| AC-03 | 通过 | `repeatingTheMigrationChangesNothing` |
| AC-04 | 通过（现有单测，本次未改） | `AgentWorkbenchServiceTest.unknownPositionIsRejectedAndBlankPositionSkipsTheDictionary` 在本次回归里通过 |
| AC-05 | 未做 | 需要迁移执行后核对 |
| AC-06 | 没有通过：回归有 1 项失败，与本需求无关 | 见上；`workhub-web` 没有改动 |

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01（字典侧）、AC-02、AC-03 由 T-01；AC-05、AC-06 由 T-02；AC-01 的接口侧与 AC-04 由现有代码保证——`positions()` 按字典在用项返回、校验在 `AgentWorkbenchServiceTest:202-208` 有单测，本次没有改动这两处。
- Design 接口/数据/非功能约束是否均有承接：迁移脚本与可重复性由 T-01；执行前后核对、回滚与文档更新由 T-02 与 §6。
- 未覆盖项及原因：迁移在真实 MySQL 上的执行与接口的实际返回要等应用启动后才能核对（本会话不启动应用）。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-02 产出；入库内容见 §6。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.0](proposal.md)、[Design v1.0](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-22 需求发起人在会话里确认规格 v1.0（看过三份规格的摘要后选择「确认，按规格实施」），范围即 Proposal v1.0：新增迁移软删三条岗位字典，员工数据、主代码、前端不改；并选择按新需求编号建档，不作为 REQ-33693caf 的补充版本。

## 5. 并行改动与操作记录

- 2026-12-22 17:00–17:35 只读核对：本地代码检索（`grep`）、`git log`/`git branch`/`git worktree list`；经 WorkHub MCP 对运行库 `bl000012-prod-db-10-10-116-32-3306` 的只读操作：`list_mcp_targets` 1 次、`describe_business_schema` 1 次、`run_readonly_query` 5 次（其中 1 次因 `pm_agent_definition` 没有 `is_delete` 列报错，改写后重查）；`search_intakes` 1 次（关键字「岗位」，无结果）。没有任何写入、配置变更、启动或部署。
- 规格写在文档缓存 `workhub-cache/docs/BL000000-工作台/需求/REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d-数字员工岗位删除后端、前端、移动开发/`（该目录在 `.gitignore` 里，不进 Git）。按归档指引，需求合入 `main` 时把三份规格复制到 `docs/研发规范/SDD/归档/` 的同名目录并在 `README.md` 登记。
- 主检出停在 `main`（63f85432），工作区干净，没有其他未提交的改动。其他需求的工作树（`~/.zcode/worktrees/` 下 6 个）与本需求没有文件交集。
- 2026-12-22 17:38 `git fetch origin` 后 `main`=`origin/main`=63f85432，在主检出执行 `git switch -c feature/agent-position-dict-d19d2973`（自 `main` 创建，不带 `-f` 等参数）。没有提交、推送。
- 2026-12-22 17:39–17:45 在主检出跑了三次 Maven（定向测试一次、全量回归两次），产物只写在各模块的 `target/` 和 `/tmp/apd-targeted.log`、`/tmp/apd-full.log`、`/tmp/apd-full2.log`。没有启动应用，迁移没有执行。
- 2026-12-22 18:59 需求发起人指示「合并推送到main」。提交 `18f80f89`（`feat(agent): 数字员工岗位删除后端、前端、移动开发，只保留全栈开发（REQ-d19d2973）`，T-01 的两个文件，164 行新增）。`git fetch origin` 后 `main`=`origin/main`=63f85432，与本分支的基线相同，`main` 在分支建立后没有前进；T-02 的回归跑的就是这份代码，没有另跑。

## 6. 现状与迭代日志补记（待入库）

入库内容（状态由需求发起人确定，这里不写「已完成」）：

- 2026-12-22｜REQ-d19d2973 数字员工岗位删除后端、前端、移动开发｜工作台（BL000000）｜分支 `feature/agent-position-dict-d19d2973`（`workhub-server`），已实施、自验完成，已提交、合入 `main` 并推送（事实见 Tasks §7），迁移未执行。
- 来历：需求发起人提出「删除岗位里的后端开发，前端开发，移动开发，保留全栈开发」。REQ-33693caf（同日合入）把岗位作为可选字段加回时恢复了 22 条岗位字典，本次在其基础上下线三条。
- 内容：迁移 `V20261222_120000` 软删字典 `agentPosition` 的 `BACKEND`、`FRONTEND`、`MOBILE`，`FULL_STACK` 全栈开发保留；主代码、接口、前端不变。
- 没有变的：员工配置里的 `position`（起草时没有员工选用这三个岗位）、其余 19 条岗位、已应用的迁移。
- 验证：后端 `mvn -o test` 2367 项、0 错误、69 项跳过、1 项失败（`AgentConfigurationTest.writtenConfigurationHasExactlyTheSixComponents`，`main` 上已有的失败，来自 REQ-33693caf v2.3，与本需求无关）；新增 `AgentPositionDictionaryMigrationTest` 3 项通过。
- 待办：迁移执行后核对（在用 19 条、没有员工的岗位是被删编码）；规格、证据与迭代日志入工作台文档库。
- 对既有核对项的影响：REQ-33693caf 部署后核对里的「`agentPosition` 字典 22 条在用」改为 19 条。

## 7. 提交与合入 main（2026-12-22）

2026-12-22 18:59 需求发起人看过实施汇报后指示「合并推送到main」。

**合入前的核对。** `git fetch origin` 之后本地 `main`、`origin/main` 都是 63f85432，与本分支的基线相同，`main` 在分支建立后没有前进；T-02 的全量回归跑的就是这份代码，没有另跑。工作区干净，`git diff --check` 没有空白问题。

**提交。** 功能分支 `feature/agent-position-dict-d19d2973`（基线 `main` 63f85432）：

- `18f80f89`「feat(agent): 数字员工岗位删除后端、前端、移动开发，只保留全栈开发（REQ-d19d2973）」，2 个文件（迁移脚本与迁移单测），164 行新增。
- `f20a2694`「docs(sdd): 归档 数字员工岗位删除后端、前端、移动开发 的规格与验证记录（REQ-d19d2973）」，4 个文件（3 份归档规格、归档索引 `README.md`）。

**合入与推送。** 在主检出用 `--no-ff` 合入 `main`，合并提交 `72c3a8c5`，合并信息「merge: 合入 数字员工岗位删除后端、前端、移动开发：软删后端、前端、移动开发三条岗位字典、规格归档（REQ-d19d2973）」。2026-12-22 19:00 推送 `63f85432..72c3a8c5`（6 个文件），推送后本地 `main` 与 `origin/main` 一致。

**归档。** 按本仓库归档指引的规则（需求合入 `main` 时复制到这里），把文档缓存里的三份规格复制到 `docs/研发规范/SDD/归档/REQ-d19d2973-67e1-4054-b0be-a7bc932dd37d-数字员工岗位删除后端、前端、移动开发/`，并在该目录的 `README.md` 登记（`f20a2694`）。

**没有做的。**

- 迁移执行与部署：没有启动应用，没有部署。迁移在包含 `72c3a8c5` 的构建第一次启动时由 Flyway 执行；执行后按 Design §5 核对（AC-01 的接口侧、AC-05）。
- 回归里的既有失败：`AgentConfigurationTest.writtenConfigurationHasExactlyTheSixComponents`（来自 REQ-33693caf v2.3 的 `9dc537aa`）没有修，不在本需求的范围里；已向需求发起人报告，是否另行处理由需求发起人决定。
- 规格、证据与迭代日志入工作台文档库（数据库）：本会话的 WorkHub MCP 只有只读工具，没有写入入口；入库内容见 §6。
- 工作台现状文档：本会话没有读取文档的工具，没有核对。现状文档里如果有「22 条岗位」的描述，入库时需要更新为 19 条。
- `workhub-web`：没有改动，没有提交、推送。
- 功能分支没有推送到远端，与这个仓库以往的做法一致（远端只有 `main`）。
- 这段补记本身所在提交随后的合入与推送（`main`）不再另记。
