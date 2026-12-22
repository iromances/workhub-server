# Tasks：业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31）

> SDD 流程的 Tasks 模板。任务来自本次 Design 和契约，可基于草案连续编写，完整规格统一确认后实施。状态不得凭 AI 自述改为“已完成”。

## 1. 元信息

- 需求名称与编码：业务线列表查询改为登录即可访问（REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31）
- 涉及仓库与功能域：`workhub-server`（`workhub-controller` 的 `ProjectController`）；`workhub-service`、`workhub-web` 不改
- 所属项目或业务线（适用时）：工作台（BL000000）
- Proposal 版本：v1.1
- Design/契约版本：v1.1（没有接口新增，只去掉一个查询接口的方法级权限）
- 研发分支：`workhub-server` 的 `fix/business-line-query-f5c2ebde`，2026-12-22 11:30 在独立工作树 `/Users/aslight/.zcode/worktrees/business-line-query-f5c2ebde/workhub-server` 里自 `main`（023fc316）创建
- 任务计划状态：v1.1 已于 2026-12-22 确认并实施（T-01、T-02 已执行，证据见各任务）；2026-12-22 需求发起人指示「合并到main并推送」，已提交、合入 `main` 并推送（事实见 §7）；未部署，规格与证据未入工作台文档库
- 负责人：ZCode（实施）
- 评审人：需求发起人

## 2. 任务总览与依赖

| 任务 | 交付物 | 前置任务 | 可并行条件 | 对应设计/验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 | 后端：去掉业务线列表查询的方法级权限；单测 | 统一确认 | — | Design §2、§3，AC-01、AC-02、AC-03 | 已实施，单测通过，待评审 |
| T-02 | 回归验证、改动范围核对、证据回填、迭代日志补记 | T-01 | — | AC-05、AC-06；AC-04 的核对安排 | 回归已执行，证据已回填，待评审 |

执行顺序：T-01 → T-02。只改控制器的一个主类、新增一个测试类，没有数据库对象或外部环境的写入。代码在独立工作树的 `fix/business-line-query-f5c2ebde` 上，已提交；合入与推送见 §7，部署按需求发起人的指示。

## 3. 任务明细

### T-01：去掉业务线列表查询的方法级权限

- 描述与目标：让没有业务线管理权限的登录用户也能查到业务线，各页面的下拉按页面自己的权限工作。
- 输入（设计章节、契约、已有代码/前置任务产物）：Design §2、§3；`ProjectController.java:63-70`；`SecurityConfig.java:61`。
- 输出（代码、测试、文档或其他可核实产物）：
  1. `ProjectController.listBusinessLines`：删除方法上的 `@PreAuthorize("hasAuthority('project:business-line:view') or hasAuthority('project:business-line:manage')")`，Javadoc 补一句说明为什么这个方法没有方法级权限；方法体不变。
  2. `ProjectService` 没有改动（v1.0 草案里的 `includeAccessConfigs` 参数随范围调整取消）。
  3. 新增 `workhub-controller/src/test/java/cn/aslight/workhub/controller/project/ProjectControllerTest.java`，4 个用例。
- 前置依赖：统一确认。
- 允许修改范围：上述主类与新增的测试类。
- 明确不修改范围：`ProjectController` 的其他方法与注解；`ProjectService`；`SecurityConfig`；权限码、迁移脚本与角色数据；`workhub-web`。

验收条件：

- [ ] 条件 1：`listBusinessLines` 上没有 `@PreAuthorize`。（AC-01、AC-03）
- [ ] 条件 2：`/business-lines` 的新增、修改、删除、同步涉及系统四个方法的注解与改动前逐字相同。（AC-03）
- [ ] 条件 3：`keyword` 原样交给服务层，分页结果不变；响应里带业务线的全部字段，含访问入口配置。（AC-01、AC-02）

计划验证方式（已执行，结果见下）：

- `mvn -o -q -pl workhub-controller -am test -Dtest='ProjectControllerTest' -Dsurefire.failIfNoSpecifiedTests=false`，随后 T-02 的全量回归。

状态及真实结果：已实施，单测通过，待评审（2026-12-22）。

- 产物：`ProjectController.java` 删掉 `@PreAuthorize` 一行、Javadoc 改一行（`git diff --stat`：1 个文件，1 行新增、2 行删除）；新增 `ProjectControllerTest.java`。
- 测试：`ProjectControllerTest` 4 项全部通过（11:32–11:33；surefire 报告 `Tests run: 4, Failures: 0, Errors: 0, Skipped: 0`；Maven 退出码 0）：
  - `listBusinessLines_requiresSignInOnly`：条件 1。
  - `businessLineWriteEndpointsKeepTheirPermissions`：条件 2。
  - `listBusinessLines_passesKeywordAndPages`、`listBusinessLines_returnsTheWholeBusinessLine`：条件 3。
- 「未登录仍是 401」没有单测：它由 `SecurityConfig.java:61` 的 `anyRequest().authenticated()` 保证，该文件没有改动；单测用的是独立装配的 MockMvc，不经过安全过滤器链，所以这一条只做了代码核对。

### T-02：回归验证、证据回填与迭代日志补记

- 描述与目标：在最终代码上跑全量回归，核对改动范围，把证据写回本文件。
- 输入：T-01 的产物；Proposal 的 AC-04、AC-05、AC-06。
- 输出：本文件的回归数字与证据；§6 的迭代日志补记。
- 前置依赖：T-01。
- 允许修改范围：本文件。
- 明确不修改范围：源码；`workhub-web`。

验收条件：

- [ ] 条件 1：`mvn -o test` BUILD SUCCESS，0 失败、0 错误。（AC-06）
- [ ] 条件 2：`workhub-service`、`workhub-web` 没有本需求产生的改动。（AC-05）
- [ ] 条件 3：AC-04 的页面核对在部署后由持有 `DEV` 类账号的人执行；本会话没有这类账号，也不使用他人账号登录，执行前在证据表里记为「未做」。

计划验证方式（已执行，结果见下）：

- 在工作树里执行 `mvn -o test`；工作树与 `workhub-web` 的 `git status --short`。

状态及真实结果：已执行，待评审（2026-12-22）。

- 全量回归：工作树里 `mvn -o test`，BUILD SUCCESS，用时 108 秒（Maven 报 01:47）。`workhub-mcp-server` 113、`workhub-service` 1972（跳过 19）、`workhub-controller` 117、`workhub-bootstrap` 102（跳过 50），合计 2304 项、0 失败、0 错误、69 项跳过。控制器模块比 2026-12-21 记录的 113 多 4 项，就是本次新增的用例。
- 与 2026-12-21 记录的出入（REQ-a4dda753 的 Tasks §7：MCP 模块 115、启动模块 103、合计 2303）：MCP 模块少 2 项、启动模块少 1 项。这两个模块的测试源码里没有按环境、文件或日期生成用例的测试（查过 `@TestFactory`、`@ParameterizedTest`、`@RepeatedTest`、`MethodSource`、`Files.walk`、`LocalDate.now`，都没有命中），本次改动也不涉及它们（MCP 模块在控制器之前构建，不依赖控制器）。差异的原因没有查清，也没有另跑一次不带本需求改动的基线；能确定的是这次回归 0 失败、0 错误。
- 改动范围（AC-05）：工作树 `git status` 只有 `ProjectController.java`（修改）和 `ProjectControllerTest.java`（新增），`workhub-service` 没有改动。`workhub-web` 实施方没有碰；它的检出里有 7 个未提交的改动文件（`docs/frontend-architecture.md`、`src/types/agent.ts`、`src/views/agent/AgentConfigForm.vue` 等），是需求发起人在 `feature/agent-generic-config-33693caf` 上的另一条需求，不是本需求的内容。
- AC-04（部署后页面核对）：未做。本会话没有 `DEV` 类账号，也不使用他人账号登录；后端没有部署。

**验收条件逐条**（勾选留给评审人）

| 验收 | 结果 | 证据 |
| --- | --- | --- |
| AC-01 | 通过（单测与代码核对）；页面核对未做 | `ProjectControllerTest.listBusinessLines_requiresSignInOnly`、`listBusinessLines_returnsTheWholeBusinessLine`；`git diff` 只有删掉注解和改 Javadoc |
| AC-02 | 通过（代码核对） | `git diff`：服务层与响应模型没有改动，有权限的账号走的是同一段代码 |
| AC-03 | 写接口注解通过；401 只做了代码核对 | `businessLineWriteEndpointsKeepTheirPermissions`；`SecurityConfig.java:61` 没有改动 |
| AC-04 | 未做 | 需要部署后用 `DEV` 类账号核对 |
| AC-05 | 通过 | 工作树的 `git status`；`workhub-web` 实施方没有改动 |
| AC-06 | 通过 | 上面的回归数字 |

## 4. 覆盖与评审

- Proposal 成功标准是否均映射至任务：AC-01、AC-02、AC-03 由 T-01 实施与验证；AC-05、AC-06 由 T-02；AC-04 需要部署后用受影响账号在页面上核对，由 T-02 记录。
- Design 接口/数据/非功能约束是否均有承接：调用门槛由 T-01；发布顺序、回滚与文档更新在 T-02 与 §6。
- 未覆盖项及原因：AC-04 在部署前无法执行；「未登录 401」没有单测（原因见 T-01）。
- 已生效事实的核实与目标项目系统设计、迭代日志及专项文档更新：T-02 产出；入库内容见 §6。
- 关联 Proposal、Design 与契约的版本链接：[Proposal v1.1](proposal.md)、[Design v1.1](design.md)。
- 完整规格统一确认的范围、规格版本、结论、确认人与日期：2026-12-22 需求发起人在会话里确认规格 v1.1，原话「不需要吧， 我说的是系统里的业务线下拉框里的数据。 正常从业务线菜单查询数据就好了」，即只去掉业务线列表查询的方法级权限、响应内容不裁剪。v1.0 草案里「访问入口配置只返回给有业务线权限的人」一项不做。

## 5. 并行改动与操作记录

- 2026-12-22 11:30 执行 `git worktree add -b fix/business-line-query-f5c2ebde /Users/aslight/.zcode/worktrees/business-line-query-f5c2ebde/workhub-server main`（自 `main` 023fc316，不带 `-f` 等参数），没有提交、推送。
- 主检出 `/Users/aslight/Documents/workspace/IDEAWorkspace/workhub-server` 停在 `feature/agent-generic-config-33693caf`，里面有未提交的改动（12 个已修改文件，另有 3 个未跟踪路径，属于另一条需求）。不是本需求的内容，实施方没有改动、暂存、回退或提交它们；本需求的代码只写在独立工作树里。
- 规格写在文档缓存 `workhub-cache/docs/BL000000-工作台/需求/REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31-业务线列表查询改为登录即可访问/`（该目录在 `.gitignore` 里，不进 Git）。按归档指引，需求合入 `main` 时把三份规格复制到 `docs/研发规范/SDD/归档/` 的同名目录并在 `README.md` 登记。
- 2026-12-22 11:06–11:25 经 WorkHub MCP 对工作台运行库做的只读操作：`describe_business_schema` 3 次、`run_readonly_query` 5 次（角色与权限、用户与角色、两个角色的授权时间、角色授权的操作日志）；`search_business_logs` 3 次（工作台业务线的范围只有支付服务，没有 WorkHub 自身的日志，其中 2 次因时间范围被拒）。没有任何写入、配置变更或部署。
- 规格先按 v1.0 起草（另含「访问入口配置只给有业务线权限的人」），11:30 前后在会话里出示，需求发起人当时没有作答；随后按需求发起人「没看懂，你要怎么改？」的要求改成两处改动的说明，需求发起人答复只做改动一。规格由 v1.0 改为 v1.1：Proposal、Design 去掉按调用人裁剪响应的内容，Tasks 的 T-01 缩小为只改控制器。v1.0 的内容没有实施过。
- 2026-12-22 11:32–11:36 在工作树里跑了三次 Maven（定向测试两次、全量回归一次），产物只写在工作树的 `target/` 和 `/tmp/blq-targeted.log`、`/tmp/blq-full.log`。

## 6. 现状与迭代日志补记（待入库）

入库内容（状态由需求发起人确定，这里不写「已完成」）：

- 2026-12-22｜REQ-f5c2ebde 业务线列表查询改为登录即可访问｜工作台（BL000000）｜分支 `fix/business-line-query-f5c2ebde`（`workhub-server`），已提交、合入 `main` 并推送（见 Tasks §7），未部署。
- 来历：需求发起人提出「好多页面的业务线下拉框查询好像都有问题， 蔡锐还有别人登录的时候都看不到，页面提示报错」。根因是下拉共用的 `GET /api/projects/business-lines`（也是「业务线」菜单页的查询）要求业务线管理的查看权限，而 DEV、运维查看员没有；运维查看员的权限是 2026-12-21 下午才授予的，所以之后才暴露。规格 v1.1 在会话里确认后实施。
- 内容：`GET /api/projects/business-lines` 去掉方法级权限，登录即可访问，返回内容不变（含访问入口配置）。业务线管理页的菜单权限与新增、修改、删除、同步涉及系统四个写接口的权限不变。
- 没有变的：服务层、响应结构、权限码、角色数据、前端代码。
- 验证：后端 `mvn -o test` 2304 项、0 失败、0 错误（新增 `ProjectControllerTest` 4 项）。
- 待办：部署后用 `DEV` 类账号核对服务监测、系统预警、需求清单的下拉；规格、证据与迭代日志入工作台文档库。

## 7. 提交与合入 main（2026-12-22）

2026-12-22 需求发起人看过实施汇报后指示「合并到main并推送」。

**合入前的核对。** `git fetch origin` 后本地 `main`、`origin/main` 都是 023fc316，与本分支的基线相同，`main` 在分支建立后没有前进；§3 T-02 的全量回归跑的就是这份代码，没有另跑。

**提交。** 功能分支 `fix/business-line-query-f5c2ebde`（基线 `main` 023fc316）：`f33cc28e`（`ProjectController.java` 与新增的 `ProjectControllerTest.java`，2 个文件）。

**合入与推送。**

- 主检出停在 `feature/agent-generic-config-33693caf` 且有未提交改动，所以 `main` 在临时工作树 `/Users/aslight/.zcode/worktrees/main-f5c2ebde/workhub-server` 里操作，没有动主检出。
- `main` 在分支建立后没有前进，合并后的文件树与分支相同（都是 `7b2c1e28` 的内容），合入前的回归就跑在这份代码上，所以没有另跑。在临时工作树用 `--no-ff` 合入 `main`，合并提交 `baa9313e`，合并信息「merge: 合入 业务线列表查询改为登录即可访问：查询去掉业务线管理权限与规格归档（REQ-f5c2ebde）」。2026-12-22 11:43 推送 `023fc316..baa9313e`（6 个文件），推送后本地 `main` 与 `origin/main` 一致。
- 这段补记本身所在的提交随后的合入与推送（`main`）不再另记。
- 功能分支没有推送到远端，与这个仓库以往的做法一致（远端只有 `main`）。

**归档。** 按本仓库归档指引的规则（需求合入 `main` 时复制到这里），把文档缓存里的三份规格复制到 `workhub-server` 的 `docs/研发规范/SDD/归档/REQ-f5c2ebde-a002-45c6-816b-87ce32d70b31-业务线列表查询改为登录即可访问/`，并在该目录的 `README.md` 登记，作为本分支上的提交 `7b2c1e28`（提交说明以「docs(sdd): 归档」开头）。

**没有做的。**

- 规格、证据与迭代日志入工作台文档库（数据库）：本会话的 WorkHub MCP 只有只读工具，没有写入入口；入库内容见 §6。
- 工作台现状文档：本会话没有读取文档的工具，没有核对。本次改动只涉及一个接口的调用门槛；现状文档里如果有业务线接口权限的描述，入库时需要顺带核对。
- 部署：没有部署。部署后用 `DEV` 类账号核对服务监测、系统预警、需求清单的下拉（AC-04）。
- 验收条件的勾选：留给需求发起人，逐条结果见 §3 T-02。
- `workhub-web`：没有改动，没有提交、推送。
