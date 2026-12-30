# Tasks · 个人配置页签与数字员工 AI 密钥

[Proposal](proposal.md) · [Design](design.md) · [Tasks 与统一确认](tasks.md)

## 1. 元信息与统一确认

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 个人配置页签与数字员工 AI 密钥（REQ-d3447596-5267-4ddf-8f95-54f5cc801dca） |
| 所属项目或业务线 | 工作台（BL000000） |
| 涉及仓库与功能域 | `workhub-server`：数字员工定义、访问与工具准入、AI 密钥、执行与 CLI 中继、系统配置、菜单权限。`workhub-web`：数字员工创建、列表、配置与对话、系统配置页、MCP 页、轮次详情 |
| 版本与状态 | v1.8（2026-12-26 追加 T-10：验证读取返回内容里的错误，见 §12，已合入 main）。v1.7（2026-12-26 追加 T-09：已保存公共密钥的回显与验证，见 §11）。v1.6。2026-12-26 用户指示「数字员工也开发好吧」，按九项默认做法开发完成；同日用户给出六条调整（文案改「我的」、令牌入口、菜单平级、超过 5 个再排队、身份创建后不能改、模型可以切换），已全部改完并通过本地验证。T-08 的真实环境验证尚未执行。2026-12-26 合入 main。规格随代码归档在仓库 `docs/研发规范/SDD/归档`；工作台文档库尚未写入 |
| 代码基线 | `workhub-server` 分支 `fix/patrol-polish-8537152e`（`b415084b` 之后）；`workhub-web` 同名分支（`688b4d6` 之后）。2026-12-26 合入 main，不代表部署版本 |
| 研发分支 | 按用户要求在两个仓库原有的 `fix/patrol-polish-8537152e` 上继续开发，未切分支；2026-12-26 合入 main |
| 负责人 | 待确认 |
| 评审人 | 待确认 |
| 规格范围 | Proposal v1.6、Design v1.6、Tasks v1.6 |
| 当前结论 | 原有六项已由用户确认。九项待确认里 Q-4、Q-6、Q-8、Q-10、Q-13 五项已有用户结论并改完；Q-5、Q-7、Q-9、Q-12 四项仍按默认做法，待用户确认 |

### 已由用户确认

| 编号 | 选择 | 结论 |
| --- | --- | --- |
| Q-1 | 存量数字员工归为哪一类 | 全部是平台数字员工 |
| Q-3 | 平台数字员工是否对所有用户开放使用 | 本期开放 |
| Q-11 | 谁能创建与管理数字员工 | 任何人都能创建，并设置自己创建的员工，员工属于创建人。仅管理员能创建平台数字员工 |
| Q-14 | AI 密钥登记入口是否对所有人显示 | 是 |
| Q-16 | 对话内调整定时谁有权 | 创建人，与管理员 |
| Q-17 | 密钥怎么分 | 密钥跟人走。平台数字员工用公共 AI 密钥，其他员工用创建人登记的密钥 |

### 九项的做法与结果（2026-12-26）

对应 Design §7 的待确认表。「用户结论」一栏是用户看过首轮交付后给出的，没有结论的仍按文稿的默认做法。

| 编号 | 问题 | 默认做法 | 用户结论 | 实际结果 |
| --- | --- | --- | --- | --- |
| Q-4 | 原来的令牌入口怎么处理 | 移除并跳转到个人配置 | 删除原来的入口，移到「我的」菜单页面里配置 | 已做。MCP 管理页去掉「MCP 令牌」页签，也不留任何链接；没有资源查看权限的账号打开 `/system/mcp-resources` 时由路由守卫带到 `/personal`；侧边栏不再自动补 MCP 入口 |
| Q-5 | 公共 AI 密钥是否只作用于 ZCode 通道 | 是 | 已做。ZCode 通道：平台数字员工与没有可用个人密钥的私有员工用公共 AI 密钥，未填写时用服务器 ZCode 配置里的密钥。Codex 与 API 通道的默认密钥仍是接入配置里的 |
| Q-6 | 菜单怎么放 | 普通用户新增「个人配置」，管理员两项 | 文案换成「我的」；我的和系统管理平级（顶级菜单），系统配置只有管理员有，我的所有用户都有 | 已做。「我的」是独立页面 `/personal」，是与「系统管理」平级的顶级菜单，排在系统管理之后（用户随后补充「我的和系统管理平级」）。迁移把 `system:personal-config:view` 授予全部启用角色，菜单名「我的」。系统配置页保持原样 |
| Q-7 | 平台数字员工的工具与数据范围对使用者怎么算 | 沿用现有口径 | 已做，数据访问没有改动。带权限的外部操作仍要求发起人与归属人都持有权限 |
| Q-8 | 全员共用一个平台数字员工的排队 | 本期不改队列，页面提示 | 超过 5 个任务再排队 | 已做。同一员工最多同时执行 5 个轮次，配置 `workhub.agent.concurrent-runs-per-employee`。同一会话里的消息、带记忆的轮次之间、定时任务之间这三处仍然一次只跑一个。列表和对话页的提示改为「该数字员工对全员开放，所有人共用它的执行名额，同时进行的对话多了需要排队」 |
| Q-9 | 平台数字员工会话的可见范围 | 沿用现有规则 | 没有改动。发起人只看自己的会话，归属人与管理员看该员工的全部会话 |
| Q-10 | 平台数字员工改回私有员工后，其他人此前的会话怎么办 | 不保留入口，保存前提示 | 公共和私有不能来回切换，一开始创建就决定了身份 | 已做。身份创建后不能修改：保存时带了与现有类型不同的值一律拒绝，配置页没有改类型的入口，「更多设置」只在创建时对管理员显示 |
| Q-12 | 其他使用者在平台数字员工里能用哪些工具 | 只读与查询类 | 已做，清单见下。清单与调用校验共用同一个结果，调用未开放的工具返回固定文案，轮次不中断 |
| Q-13 | 其他使用者能否在平台数字员工的会话里切换模型与推理强度 | 不能 | 数字员工模型可以切换 | 已做。限制已去掉，任何使用者都能在自己的会话里切换模型与推理强度 |

Q-12 的工具清单（T-03 按能力目录逐项核对，目录共 47 个工具）：

- **对其他使用者开放，31 个。** 发现与规范 4 个：`list_mcp_targets`、`get_business_line_context`、`get_knowledge_context`、`read_workhub_guide`。工作台文档 2 个：`list_workhub_documents`、`read_workhub_document`。数据库只读 1 个：`run_readonly_query`。服务器只读 5 个：`get_service_status`、`read_service_logs`、`search_service_logs`、`list_server_directory`、`read_server_file`。业务日志 1 个：`search_business_logs`。代码仓库只读 3 个：`list_repository_files`、`read_repository_text_file`、`search_repository_text`。需求 4 个：`get_intake_detail`、`search_intakes`、`get_requirement_test_context`、`get_business_line_test_context`。禅道 5 个：`search_zentao_bugs`、`get_zentao_bug`、`get_zentao_story`、`get_zentao_task`、`get_zentao_execution`。Jenkins 4 个：`list_jenkins_jobs`、`get_jenkins_job`、`get_jenkins_build`、`get_jenkins_build_log`。数字员工内部只读 2 个：`list_issues`、`repository_blame`。
- **不对其他使用者开放，16 个。** 写类与对外动作 13 个：`update_schedule`、`memory_save`、`memory_delete`、`submit_report`、`report_test_case_results`、`run_business_monitor`、`submit_delivery`、`submit_deliverable`、`assign_subordinate_task`、`report_to_superior`、`create_issue`、`send_wecom_robot_markdown`、`sync_gitlab_group_repositories`。只读但读的是归属人的组织关系，3 个：`get_agent_organization`、`list_subordinate_reports`、`list_org_tasks`。
- 协作类工具（`list_inbox`、`list_team_members`、`review_collaboration_artifact` 等）不在这个清单里，沿用受控协作的授权规则，一律不对其他使用者开放。

Q-7 若要改成「工具按发起人本人的数据权限收紧」，或 Q-12 要放开个别写类工具，都是另一个需求的规模。

存量员工的创建人已两次查库核实（2026-12-25、2026-12-26）：工作台运行库里 12 个员工的 3 名创建人都持有 `agent:manage`，全部归为平台数字员工与「仅管理员可创建平台数字员工」一致。其中 9 个启用了定时，发布后它们在列表和对话页会显示排队提示。发布当天再核对一次。

## 2. 任务及依赖

| 任务 | 交付物 | 前置 | 并行条件 | 对应验收 | 状态 |
| --- | --- | --- | --- | --- | --- |
| T-01 数据与权限 | 迁移脚本：个人 AI 密钥表、员工类型列、轮次记录列、公共 AI 密钥条目、个人配置菜单权限 | 统一确认 | 无 | AC-02、AC-14 | 脚本完成；真实 MySQL 上的执行未验证 |
| T-02 数字员工类型 | 后端的保存校验与响应；前端的折叠区、复选框与列表标签 | T-01 | 与 T-04 并行 | AC-01、AC-02、AC-05 | 完成，单测与本地走查通过 |
| T-03 平台数字员工开放使用 | 两级访问判断、调用点归类、列表范围、执行中授权、调整定时的发起人判断、工具裁剪；前端折叠区可见性与队列提示；创建人管理自己员工的回归 | T-02 | 与 T-04、T-05 并行 | AC-03、AC-04、AC-06–AC-08、AC-18、AC-19 | 完成，单测通过；多账号真实走查未做 |
| T-04 个人 AI 密钥服务与接口 | `AiPersonalKeyService`、`AiKeyResolver`、接口、验证调用、影响清单、审计 | T-01 | 与 T-02、T-03 并行 | AC-10、AC-13 | 完成，单测通过 |
| T-05 密钥解析与三通道注入 | `AgentRunStore` 的解析与记录、ZCode 与 Codex 中继注入、API 通道覆盖、轮次详情字段、开关 | T-02、T-04 | 与 T-03 并行 | AC-09、AC-11–AC-13、AC-16、AC-17 | 完成，单测通过；真实 ZCode 与 AIServer 联调未做 |
| T-06 前端：系统配置页与个人配置 | 两个页签、权限判断、AI 配置卡片、菜单与路由守卫、轮次详情 | T-04、T-05 接口可用 | 与 T-03 并行，路由文件先于 T-07 修改 | AC-10、AC-14、AC-16 | 完成；内置浏览器对着本地假接口走查通过 |
| T-07 前端：令牌并入 | 个人配置里的令牌面板、两处旧入口处理、守卫调整 | T-06 | 路由文件在 T-06 之后修改 | AC-15 | 完成；走查与既有用例通过 |
| T-08 整体验证与交付记录 | 模拟上游回归、多账号走查、开关与回滚用例、文档更新 | T-02–T-07 | 汇合后同一版本验证 | AC-01–AC-20 | 部分完成：全量单测、本地走查、文档更新已做；真实环境验证待授权 |

执行顺序：T-01 → T-02 → T-03、T-04、T-05 → T-06 → T-07 → T-08。

共享文件的协调：

- 数据库只由 T-01 增加对象。
- `AgentDefinitionEntity`、`AgentMapper`、`AgentWorkbenchService` 先由 T-02 加类型字段与校验，再由 T-03 改列表范围与访问调用点。
- `AgentAccessService` 只由 T-03 修改。T-05 不动这个文件。
- `McpRuntimeService` 的工具裁剪只由 T-03 修改。
- `AgentRunStore`、`AgentCliIsolation`、`DefaultAiGatewayClient` 只由 T-05 修改。
- `src/router/index.ts` 先由 T-06 改 `/system-config` 的守卫，再由 T-07 改 `system-mcp-resources` 的判断。

## 3. 任务明细

### T-01：数据与权限

- **描述与目标：** 提供个人 AI 密钥表、员工类型列、轮次记录列、公共 AI 密钥条目与个人配置的菜单权限。
- **输入：** Design §3 数据与数据库脚本。
- **输出：** `V20261226_100000__personal_config_ai_key.sql`，可在新库和已有库上重复执行。
- **前置依赖：** 统一确认。
- **允许修改范围：** `workhub-bootstrap/src/main/resources/db/schema/mysql/` 下新增脚本。
- **明确不修改范围：** 已有迁移脚本；`sys_config_item` 的表结构。

验收条件：

- [ ] 新库全量迁移成功，五类对象各就到位。未验证，需要真实 MySQL。
- [ ] 在已有数字员工的库上执行，存量行的 `agent_type` 全部为 `PLATFORM`，重复执行不报错。未验证，需要真实 MySQL。
- [x] 系统配置页能看到「公共 AI 密钥」条目，类型为密文，值为空。页面对着假接口走查通过；条目本身要等迁移落库。
- [x] `system:personal-config:view` 出现一次，并已授予全部启用角色。脚本逻辑如此，落库后核对。

计划验证方式：本地 MySQL 先跑全量迁移，再用存量库备份跑增量迁移并重复执行一次。

状态及真实结果：脚本完成，真实 MySQL 上的执行未验证。

- 迁移脚本五部分都可重复执行：建 `ai_personal_key` 表；`pm_agent_definition` 加 `agent_type`（非空，默认 `PLATFORM`）；`pm_agent_run` 加 `ai_credential_json`；预置 `ai / publicApiKey`（类型 `SECRET`，留空）；预置 `system:personal-config:view` 并授予全部启用角色。
- 已验证：`PersonalConfigAiKeyMigrationParseTest` 用 Flyway 的 MySQL 解析器确认脚本可解析，`PREPARE / EXECUTE / DEALLOCATE` 语句顺序正确。
- 未验证的原因：本机没有 MySQL，Docker 未启动。`application-dev.yml` 指向的 `10.10.116.32/workhub` 就是工作台运行库，启动后端会直接把迁移跑到线上，未经授权没有执行。2026-12-26 只读查库，运行库尚无 `agent_type` 列，也没有 `ai_personal_key` 表。
- 需要用户决定：授权在运行库上执行，或提供一个本地 MySQL。

### T-02：数字员工类型

- **描述与目标：** 数字员工有 `PRIVATE` 与 `PLATFORM` 两类。管理员的表单折叠区里可以勾选为平台数字员工，列表有标签。
- **输入：** T-01 的列；`workhub-model/.../agent/AgentDefinitionEntity.java`、`AgentSaveRequest.java`、`AgentDefinitionResponse.java`、`workhub-dao/.../agent/AgentMapper.java`、`agent/AgentWorkbenchService.java`；`workhub-web/src/views/agent/AgentConfigForm.vue`、`AgentWorkbenchView.vue`。
- **输出：** 实体、请求与响应的新字段；保存校验；Mapper 列清单；表单折叠区与复选框；列表标签。
- **前置依赖：** T-01。
- **允许修改范围：** 上述文件及其单测。
- **明确不修改范围：** 执行路径；记忆边界哈希；`AgentConfiguration` 记录；访问判断，归 T-03。

验收条件：

- [x] 创建时不带类型，保存为 `PRIVATE`。
- [x] 非管理员提交类型为 `PLATFORM`，创建与修改都被拒绝。
- [x] 管理员创建时勾选，保存为 `PLATFORM`。管理员可以把私有员工改为 `PLATFORM`。
- [x] 身份创建后不能修改：两个方向的修改都被拒绝（用户 2026-12-26 确认，取代「可以改回私有员工」）。
- [x] 取值不是这两个之一时保存被拒绝。
- [x] 折叠区默认收起，点击下箭头展开，只对管理员显示。
- [x] 列表对 `PLATFORM` 显示「平台」标签。

计划验证方式：扩展 `AgentWorkbenchServiceTest`；前端用内置浏览器分别以管理员与普通账号走查。

状态及真实结果：完成，单测与本地走查通过。

- 后端由 `AgentWorkbenchServiceTest.employeeTypeDefaultsToPrivateAndOnlyManagersCanSetPlatform` 覆盖以上各条：创建不带类型即 `PRIVATE`，保存不带类型或原样回传都保持原值，非两值被拒绝，非管理员创建为 `PLATFORM` 被拒绝，创建后改类型两个方向都被拒绝。
- 响应多带一个 `scheduleEnabled`（是否有启用中的定时），供页面显示排队提示。
- 前端对着本地假接口走查：管理员创建平台数字员工时请求体带 `"employeeType":"PLATFORM"`；「更多设置」默认收起、只在创建时对管理员显示，已有员工的配置页没有这一块；列表显示「平台」标签；普通账号的创建抽屉没有「更多设置」。
- 非管理员创建、以及所有保存操作都不带类型，由后端决定或保持原值。

### T-03：平台数字员工开放使用

- **描述与目标：** 平台数字员工对所有人开放使用。访问判断拆成使用与管理两级，管理级的条件不变。对话内调整定时仅归属人与管理员。创建人对自己的员工做全部设置这条现状做回归。
- **输入：** T-02 的类型；`agent/AgentAccessService.java`；Design §2 的入口表与工具表；`workhub-dao/.../agent/AgentMapper.java`；`workhub-web/src/views/agent/AgentWorkbenchView.vue`。
- **输出：** 新增 `requireAgentUse`；原 `requireAgent` 改名为 `requireAgentManage`，条件不变；使用级调用点改为 `requireAgentUse`；`listAgents` 的查询条件；执行中授权；`update_schedule` 的发起人判断；员工工具清单与调用的裁剪；前端队列提示。
- **前置依赖：** T-02；Q-12、Q-13 的默认做法。
- **允许修改范围：** `AgentAccessService`；入口表列出的调用点所在文件；`AgentMapper.listAgents`；`AgentWorkbenchService`；`McpRuntimeService` 中员工调用工具的统一入口与清单；`AgentConversationService` 的模型校验；`AgentWorkbenchView.vue` 与对话页；相关单测。
- **明确不修改范围：** 创建接口的权限；管理级接口的放行条件；会话归属判断 `requireConversationAccess` 与 `requireTurnAccess`；记忆模式；队列与派发；工具本身的业务逻辑。

验收条件：

- [x] 创建人甲对自己创建的私有员工能保存配置、启停、删除、调整定时、管理记忆与组织关系。另一普通用户乙做这些操作均被拒绝。现状回归，单测覆盖保存、启停、删除、定时读写与调整。
- [x] 普通用户乙在列表里看到启用的平台数字员工，能进入、新建会话、发消息并收到回复。看不到甲的私有员工。列表与进入由单测覆盖；发消息并收到回复需要真实上游，未做。
- [x] 乙在同一员工上看不到别人的会话。归属人与管理员能看到全部会话。单测覆盖。
- [ ] 乙发起的轮次记忆模式为 `NONE`，轮次结束后该员工的记忆版本没有变化。沿用现有记忆规则，本次没有改动，也没有新增用例。
- [ ] 不持 `agent:task:operate` 的账号在平台数字员工上发消息被拒绝。沿用现有规则，没有改动。
- [x] 乙发起的轮次里，员工调用 `update_schedule` 被拒绝，员工的定时不变。归属人与管理员发起的轮次照常可用。
- [x] 乙发起的轮次里，工具清单不含调整定时、写类与对外动作类工具；直接调用这些工具返回无权操作的固定文案，轮次不中断。清单见 §1，与 Q-12 一致。
- [x] 乙在平台数字员工的会话里可以切换模型与推理强度（用户 2026-12-26 确认，取代原来的不能切换）。
- [x] 身份创建后不能修改，所以不存在「改为私有员工后其他人的会话怎么办」。甲的私有员工乙本来就进不去，单测覆盖。
- [x] 同一员工最多同时执行 5 个轮次：其他使用者的 5 个会话并行，第 6 个排队；同一会话、带记忆的轮次之间、定时任务之间各自串行。
- [x] 逐个核对入口表之外的 `requireAgent` 调用点，确认都属于管理级，清单见下。
- [x] 有定时任务的平台数字员工在列表和对话页显示队列提示。

计划验证方式：扩展 `AgentAccessServiceTest`、`AgentWorkbenchServiceTest` 与 `AgentChatBridgeService` 的单测；准备甲、乙、另一个普通用户、管理员四个测试账号，用本地模拟上游在浏览器里走查。真实环境验证另记。

状态及真实结果：完成，单测通过；多账号真实走查未做。

- **入口归类清单。** 使用级（平台数字员工对所有人开放）：`AgentConversationService` 的 7 处会话与消息入口、`AgentChatStreamService.authorizedRun`、`AgentOptionsService.modelOptions`、`AgentWorkbenchService` 的 `detail`、`enqueueScoped`（2 处）、`report`、`runDetail`、`cancel`、`requireAssignable`，以及交付物下载 `deliverableContent`。管理级（条件不变）：`AgentWorkbenchService` 的 `update`、`setEnabled`、`deleteAgent`、`schedule`、`setScheduleEnabled`、`updateSchedule`，`AgentConfigurationModelService`，`AgentMemoryStore`，`AgentOrganizationService`，`ImBindingService.requireAccessibleAgent`，`PatrolAccess.requireReport`。
- **调整定时。** `updateSchedule` 对非归属人、非管理员抛「无权调整该数字员工的定时」，不落库。
- **切换模型。** 不设限。首轮按 Q-13 的默认做法加过限制，用户 2026-12-26 确认「数字员工模型可以切换」后已去掉，任何使用者都能在自己的会话里切换模型与推理强度。
- **执行名额。** 用户 2026-12-26：「超过 5 个任务再排队」。领取轮次的查询由「员工已有执行中的轮次时其排队轮次不被领取」改为三件事：同一员工同时执行的轮次少于 `workhub.agent.concurrent-runs-per-employee`（默认 5）；同一会话没有执行中的轮次；带记忆的轮次（`PRIVATE` / `SCOPED`）之间、定时任务（会话来源 `SCHEDULE`）之间互斥。执行本身早就支持并行，改的只是这条查询。其他使用者在平台数字员工上的会话不带记忆，所以能并行；归属人自己的多个会话都带记忆，仍然一次只跑一个。
- **工具裁剪。** 新增 `PlatformAgentToolPolicy`，按轮次令牌找到轮次，员工是平台数字员工且发起人不是归属人、管理员时，只开放 §1 清单里的 31 个只读与查询类工具。直接调用未开放的工具返回固定文案，轮次不中断。清单与调用校验共用同一个结果，每次调用重新计算，轮次进行中发起人被收回 `agent:manage`，从下一次调用起生效。
- **列表。** `listAgents` 与 `countAgents` 的条件改为「归属人等于本人，或类型为 `PLATFORM` 且已启用」。
- **单测。** `AgentWorkbenchServiceTest` 的 `platformEmployeeIsOpenForUseWhileManagementStaysWithOwnerAndManagers`、`everyoneCanSwitchModelOnPlatformEmployees`、`upToFiveTurnsOfOneEmployeeRunTogetherAndTheRestQueue`、`theConcurrencyLimitIsConfigurable`、`turnsOfTheSameConversationStillRunOneAfterAnother`、`scheduledTurnsOfOneEmployeeDoNotOverlap`、`memoryTurnsRunWithOtherUsersTurnsButNotWithEachOther`；`PlatformAgentToolPolicyTest`；`McpRuntimeServiceImTurnTest.platformEmployeeTurnsOfOtherUsersAreReadOnly`。
- **与文稿的差别。** 组织关系三个只读工具读的是归属人的组织关系、下属报告与组织任务，没有对其他使用者开放；交付物下载按使用级处理。
- **集成测试暴露并修掉的问题。** 新类型轮次在工具调用校验里曾被当成平台任务轮次，取不到其策略时抛空指针，已改为只有平台任务轮次才走那一步授权。

### T-04：个人 AI 密钥服务与接口

- **描述与目标：** 个人 AI 密钥的读取、登记、替换、删除、验证与影响清单，以及 Design §3 的解析器。
- **输入：** T-01 的表；`ai/AiCredentialCryptoService.java`、`system/SysConfigService.java`、`ai/AiProviderConfigService.java` 的审计写法。
- **输出：** `AiPersonalKeyService`、`AiKeyResolver`、`AiPersonalKeyController`、请求与响应模型、Mapper、`AiPersonalKeyServiceTest`。
- **前置依赖：** T-01。
- **允许修改范围：** `workhub-service/.../service/ai/` 新增文件；`workhub-controller/.../controller/ai/` 新增文件；`workhub-model/.../model/ai/` 新增文件；`workhub-dao` 新增 Mapper。
- **明确不修改范围：** 接入配置接口；`SysConfigService` 的现有行为；系统配置页；`AgentAccessService`。

验收条件：

- [x] 登记后数据库只有密文与掩码，响应只有掩码。替换使版本加一。
- [x] 删除后密文与掩码清空，接口返回改回公共密钥的私有员工数。重新登记可复用同一行。
- [x] 读取接口只返回本人的私有员工清单，不含他人的员工。
- [x] 验证接口向模拟上游发出一次 `max_tokens=1` 的请求并返回其状态码，不落库，审计有记录且不含密钥。
- [x] 解析器按 Design §2 的规则表逐格返回来源，覆盖归属人账号停用、公共 AI 密钥未填写与被停用三种情况。
- [x] 开关关闭时，解析器不返回 `OWNER`，写接口返回 `AI_KEY_FEATURE_DISABLED`。

计划验证方式：`AiPersonalKeyServiceTest` 覆盖以上各条，Mapper 与审计用 Mockito 模拟。

状态及真实结果：完成，单测通过。

- 新增 `AiPersonalKeyStore` 承担读行、登记、替换、删除、判断归属人密钥是否可用、记最近使用时间，供 `AiPersonalKeyService` 与 `AiKeyResolver` 共用，避免两者互相依赖。
- 新增 `AiKeyVerifier`：以接入配置的默认模型向 AIServer 发一条最小请求。API 通道用接入配置的地址与协议；ZCode 通道读服务器 ZCode 个人配置里默认模型所在供应商的地址，与中继转发的目标一致；Codex 通道用接入配置的地址与 Responses 协议。2026-12-25 查库，运行库启用的接入配置都是 CLI 通道且没有 API 地址，所以 ZCode 通道走的是个人配置。
- 请求体严格读取：上限 8KB，不接受未知字段、重复键与尾随内容；校验失败固定文案「API Key 格式不正确，须为 1 到 512 个字符且不含空白」。
- 开关 `workhub.ai.personal-key.enabled` 默认关闭。关闭时登记、替换、验证都不可用，删除仍然可用。
- **与文稿的差别。** `AI_KEY_NOT_CONFIGURED` 用于「没有可用于验证密钥的接入配置」这一种情况；页面上「公共 AI 密钥尚未填写」只是一个说明，不带原因码。
- **单测。** `AiPersonalKeyServiceTest` 6 个（本地 `HttpServer` 模拟上游）、`AiKeyResolverTest` 4 个、`AiKeyVerifierTest` 3 个（含 ZCode 个人配置路径）、`AiPersonalKeyControllerTest` 4 个。

### T-05：密钥解析与三通道注入

- **描述与目标：** 执行开始时解析一次并记录，把密钥用于本轮中继或本次 HTTP 调用。
- **输入：** T-02 的员工类型、T-04 的解析器；`agent/AgentRunStore.java`、`agent/AgentCliIsolation.java`、`ai/DefaultAiGatewayClient.java`。
- **输出：** `AgentRunStore` 的解析与记录方法；三处注入；轮次事件；轮次详情的 `aiKey` 字段；开关判断。
- **前置依赖：** T-02、T-04。
- **允许修改范围：** `AgentRunStore`、`AgentCliIsolation`、`DefaultAiGatewayClient`、`AiAgentApiRequest`、`AgentRunDetailResponse` 及其单测。
- **明确不修改范围：** `AgentCliRelay` 的转发与校验规则；`AgentCliSandbox`、`WindowsZCodeSandbox`；`ZCodeCliClient`；服务器配置文件；`AgentAccessService`；`McpRuntimeService`。

验收条件：

- [x] ZCode 通道：平台数字员工与登记了密钥的私有员工各跑一轮，模拟上游收到的 `x-api-key` 与 `Authorization` 分别是公共 AI 密钥与个人 AI 密钥。`AgentCliIsolationTest.resolvedKeyBecomesTheUpstreamKeyUnlessTheSourceIsTheHostConfig` 记录中继收到的上游密钥。
- [x] 非归属人在平台数字员工上发起的轮次，用的是公共 AI 密钥，与发起人是否登记了个人 AI 密钥无关。解析器只看员工的类型与归属人。
- [x] Codex 通道：登记了密钥的私有员工使用个人 AI 密钥；未登记时与现状一致。`cliApiKey` 优先取覆盖密钥。与 ZCode 通道共用同一段取密钥的逻辑，没有单独的 Codex 用例。
- [x] API 通道：`executeAgentApi` 在来源为 `OWNER` 时使用个人 AI 密钥，其余与现状一致。`DefaultAiGatewayClientTest.agentApiUsesTheResolvedKeyWhenGivenAndTheProviderKeyOtherwise`。
- [x] 公共 AI 密钥未填写时，ZCode 通道沿用服务器 ZCode 配置里的密钥。来源为 `HOST` 时不覆盖，仍用接入配置里的密钥。
- [x] CLI 进程的环境变量、工位目录与 `turn/provider.json` 中没有真实密钥。解析出的密钥只交给中继在内存里持有，与原来接入配置密钥走的是同一条路，不写文件。
- [x] 删除个人 AI 密钥后，下一轮改用公共 AI 密钥；进行中的轮次跑到结束。（原文还有「或把员工改为平台数字员工后」，类型创建后不能修改，这一情形已不存在。）一轮只解析一次，解析结果在轮次结束时清掉。
- [x] 轮次详情返回来源与掩码，不含密钥。
- [x] 开关关闭时，三处注入均不生效。开关关闭时解析器不返回 `OWNER`，三处注入都拿不到覆盖密钥。由解析器单测覆盖，没有在三处注入点各写一个开关用例。

计划验证方式：扩展 `AgentCliIsolationTest`、`AgentRunStoreTest`、`DefaultAiGatewayClientTest`，上游用本地 `HttpServer` 记录请求头。真实 ZCode 与 AIServer 的联调另记，不以单测代替。

状态及真实结果：完成，单测通过；真实 ZCode 与 AIServer 联调未做。

- `AgentRunStore.aiCredential(runId)` 在一轮里第一次用到时解析一次，把来源、掩码与版本写进 `pm_agent_run.ai_credential_json`，并记一条 `AI_KEY_RESOLVED` 事件，负载只有 `{source, label, version}`。
- **与文稿的差别。** 文稿写的是入队时写 `created` 事件里的密钥来源；实际执行开始才解析，所以另记 `AI_KEY_RESOLVED` 事件，对话页的过程面板里显示为「确定本轮密钥」。
- **单测。** `AgentWorkbenchServiceTest.turnResolvesItsKeyOnceAndRecordsOnlyTheSource`、`AgentCliIsolationTest.resolvedKeyBecomesTheUpstreamKeyUnlessTheSourceIsTheHostConfig`、`DefaultAiGatewayClientTest.agentApiUsesTheResolvedKeyWhenGivenAndTheProviderKeyOtherwise`。
- 测试夹具补了两列：`AgentChatOnlySchema`、`AgentMemoryFixture`、`PatrolGradingIntegrationTest`。

### T-06：前端，系统配置页与个人配置

- **描述与目标：** 每个人能在「我的」页面里管理自己的 AI 密钥；轮次详情能看到密钥来源。「我的」是与「系统管理」平级的顶级菜单（用户 2026-12-26 确认，取代原来的「系统配置页两个页签」）。
- **输入：** T-04、T-05 的接口；`workhub-web/src/views/system/SystemConfigView.vue`、`src/router/index.ts`。
- **输出：** 「我的」独立页面（原计划是同一页面的两个页签与查询参数）；权限判断；AI 配置卡片；路由守卫；轮次详情字段。
- **前置依赖：** T-04、T-05 的接口可用。
- **允许修改范围：** `src/views/system/SystemConfigView.vue`、新增的个人配置与 AI 配置组件、`src/router/index.ts` 中 `/system-config` 的守卫、轮次详情组件、对应的接口文件。
- **明确不修改范围：** 系统配置页内的现有功能。

验收条件：

- [x] 没有系统参数权限的账号能打开「我的」，它是顶级菜单，不请求系统参数接口。
- [x] 管理员同时有「系统配置」与「我的」两个菜单，各是各的页面；系统配置页与原来一样，只多一条公共 AI 密钥填写位置的提示。
- [x] 登记与替换表单提交后清空输入，页面不显示明文。
- [x] 保存前显示将改用这把密钥的私有员工清单，删除前显示将改回公共密钥的清单。
- [x] 名下没有私有员工的账号看到「这把密钥暂不会被使用」的提示。
- [x] 开关关闭时 AI 配置卡片提示未启用。
- [x] 轮次详情显示密钥来源与掩码。

计划验证方式：内置浏览器分别用普通账号与管理员账号走查。

状态及真实结果：完成；内置浏览器对着本地假接口走查通过。

- 新增 `PersonalAiKeyCard.vue`（AI 配置）与 `src/api/personal-ai-key.ts`。
- 新增独立页面 `PersonalView.vue`，路由 `/personal`，标题与菜单名都是「我的」，里面是「AI 配置」与「MCP 令牌」两块。迁移里菜单权限的名称改为「我的」，路由 `/personal`，上级为空即顶级菜单，排序 60，排在系统管理之后。
- `SystemConfigView.vue` 恢复为改动前的样子，只给管理员多一条公共 AI 密钥填写位置的提示。`/system-config` 的守卫不变。
- 密钥来源随过程明细取回，显示在过程面板顶部「本轮密钥：…」。
- **走过的弯路。** 首轮按 Q-6 的默认做法做成「同一页面两个页签、菜单路径带查询串」，走查时发现并修掉了侧边栏菜单判重与已访问页面栏两处问题；用户确认「我的和系统配置平级」后改成独立页面，侧边栏与路由里为两个页签加的特殊处理全部去掉。
- **与文稿的差别。** 清单始终列名下全部私有员工并注明各自当前的密钥来源，功能开关关闭时能看到它们回落到了公共密钥；「你名下没有私有员工」只在名下确实没有私有员工时出现。
- **单测。** `tests/personal-config.test.mjs` 9 个、`tests/menu-tree.test.mjs` 改写（去掉 MCP 注入用例，新增「只有『我的』菜单的账号」用例）。

### T-07：前端，令牌并入

- **描述与目标：** 个人访问令牌只有一个入口，在「我的」页面里。原来的 MCP 入口删除（用户 2026-12-26 确认）。
- **输入：** T-06 的「我的」页面；`src/views/system/McpPersonalTokensPanel.vue`、`McpView.vue`、`McpResourceView.vue`、`src/router/index.ts`。
- **输出：** 「我的」页面里的「MCP 令牌」块；自助页跳转；管理页去掉令牌页签；守卫调整。
- **前置依赖：** T-06。
- **允许修改范围：** 上述前端文件与 `src/stores/mcpSession.ts`。
- **明确不修改范围：** 令牌的后端接口与面板内部逻辑。

验收条件：

- [ ] 「我的」页面里能完成创建、查看一次明文、吊销，配置教程可用。面板本身没有改动；假接口没有实现令牌的创建与吊销，未在页面上走这一段。
- [x] 无自助资格时显示现有的空状态。
- [x] 只有自助资格的账号访问 `/system/mcp-resources` 被带到「我的」。
- [x] 管理页不再有个人令牌页签，也不留任何链接。
- [x] 插件市场与一键接入里的令牌引导不受影响。前端没有这两个页签，没有可受影响的地方。

计划验证方式：回归 REQ-12f7aadf 的既有用例；内置浏览器走查。

状态及真实结果：完成；走查与既有用例通过。

- 「我的」页面里新增 `PersonalMcpTokensCard.vue`，复用 `McpPersonalTokenTab`。自助账号不再经过 MCP 页的守卫，本人令牌资格的查询改在这一块打开时做，每次打开都重新取。
- `McpView.vue` 只渲染管理页；`McpResourceView.vue` 去掉「MCP 令牌」页签，恢复为改动前的样子，没有任何通往令牌的入口。
- `mcpSession.ts` 没有改动。REQ-12f7aadf 的既有用例 `tests/mcp-personal-token.test.mjs` 全部通过。

### T-08：整体验证与交付记录

- **描述与目标：** 在同一版本上核对存量兼容、开放使用的边界、开关与回滚，并更新文档。
- **输入：** T-02 至 T-07。
- **输出：** 验证记录；现状、迭代日志、`mcp-server.md`、技术方案说明的更新。
- **前置依赖：** T-02–T-07。
- **允许修改范围：** 测试代码；`workhub-cache` 下的现状与迭代日志；`docs/研发规范/mcp-server.md`；`docs/业务线/BL000000-工作台/WorkHub数字员工技术方案说明.md`。
- **明确不修改范围：** 已确认的规格；运行环境配置。

验收条件：

- [ ] 升级前后，未做任何登记与配置的员工在模拟上游收到的鉴权头相同。需要起真实服务，未做。解析器单测表明公共密钥留空时来源为 `HOST`，不覆盖接入配置的密钥。
- [x] 升级后，普通用户能看到并使用全部存量员工，因为存量员工都是平台数字员工。发布前核对存量员工的创建人都是管理员。2026-12-26 查库：12 个员工、3 名创建人，全部持有 `agent:manage`。发布当天再核对一次。
- [x] 升级前后，创建人对自己员工的全部设置行为一致。`platformEmployeeIsOpenForUseWhileManagementStaysWithOwnerAndManagers` 回归。
- [ ] 开关从开到关，同一员工的密钥来源回到现状。解析器与密钥服务单测覆盖；起真实服务的来回切换未做。
- [x] 已不适用：类型创建后不能修改（用户 2026-12-26 第二批第 5 条），不存在「改为私有员工」。平台数字员工停用后对非归属人不可见，由列表查询条件覆盖。
- [ ] 全量日志检索合成密钥，只出现在模拟上游的请求记录里。没有起真实服务，未做全量检索。
- [x] 文档写明存量员工默认是平台数字员工、仅管理员可创建平台数字员工、平台数字员工对全员开放、密钥跟人走、公共 AI 密钥留空时的回落、`update_schedule` 的发起人限制。

计划验证方式：本地起服务配合模拟上游，用四个测试账号执行，结果与证据写入本节。真实环境验证需另行授权。

状态及真实结果：部分完成。

- **已完成。** 后端全量回归：服务层 2776 个用例只剩 1 个已知失败（`ImAgentClientTest.unreachableGatewayIsOneCategoryWhetherRefusedOrTimingOut`，本机系统 HTTP 代理返回 502 所致，与本需求无关），控制层 214 个、启动模块 125 个全部通过。前端 `node --test` 368 个用例通过，`vue-tsc` 无错误。内置浏览器以管理员与普通账号对着本地内存假接口走查了「我的」页面与「系统配置」页、AI 配置卡片的登记、验证、删除与开关关闭、员工创建（身份只在创建时选）、员工列表、对话页的排队提示、模型切换入口与「本轮密钥」、MCP 页不再有令牌入口、普通账号打开 MCP 页被带到「我的」。`mcp-server.md` 与数字员工技术方案说明已更新。
- **未完成，都需要真实数据库或真实上游。** 真实 MySQL 上的迁移（新库全量、已有库增量与重复执行）；四个测试账号配合模拟上游的端到端走查；开关来回切换；全量日志检索合成密钥；真实 ZCode 与 AIServer 的联调；同一员工同时跑 5 个轮次（每个轮次是一个 CLI 进程加一个中继端口，只在 H2 上验证了领取规则，没有在真实环境同时起过多个进程）。
- **现状与迭代日志** 以数据库为准，本会话只有只读工具，写入内容已备好，见交付说明。

## 4. 覆盖与评审

- **成功标准映射：** AC-01 对应 T-02、T-03、T-08；AC-02 对应 T-01、T-02、T-08；AC-03、AC-04、AC-06 至 AC-08、AC-18、AC-19 对应 T-03；AC-05 对应 T-02、T-03；AC-09、AC-11、AC-12 对应 T-05；AC-10 对应 T-04、T-06；AC-13 对应 T-04、T-05、T-08；AC-14 对应 T-01、T-06；AC-15 对应 T-07；AC-16 对应 T-05、T-06；AC-17 对应 T-04、T-05；AC-20 对应 T-08。
- **Design 的承接：** 数据模型与菜单权限由 T-01；数字员工类型与平台数字员工的创建权限由 T-02；两级访问、调整定时的发起人判断、工具裁剪与列表范围由 T-03；个人 AI 密钥接口与解析规则由 T-04；解析时机、注入点与轮次详情由 T-05；页签、菜单与路由由 T-06；令牌入口迁移由 T-07；回滚与文档由 T-08。
- **未覆盖项：** Q-7 若选择「工具按发起人本人的数据权限收紧」，须另立需求并逐个工具补授权判断。Q-8 若选择改队列，须另立需求。Q-12 若放开个别写类工具，在 T-03 内按 §1 的清单调整。若发布前出现非管理员创建的存量员工，其升级后也会成为平台数字员工。类型不能再修改，需要收回到本人使用时只能停用，或删除后重建为私有员工。
- **剩余风险。** 迁移脚本没有在真实 MySQL 上跑过；公共 AI 密钥与个人 AI 密钥都没有对着真实上游验证过；平台数字员工对全员开放后，非归属人的轮次可以读员工配置范围内的业务数据（Q-7 的默认做法），也能把模型切到更贵的档位（用户已确认可以切换，消耗按轮次记录里的发起人归因）；同一员工最多 5 个轮次并行，员工多时执行节点的进程数与端口数会成倍增加，没有全局上限。
- **事实核实与文档更新：** 2026-12-26 更新本文件、Design、`mcp-server.md`、数字员工技术方案说明；现状与迭代日志待写入数据库。
- **版本链接：** [Proposal v1.6](proposal.md) · [Design v1.6](design.md) · Tasks v1.6。
- **完整规格统一确认：** 范围与规格版本如上。Q-1、Q-3、Q-11、Q-14、Q-16、Q-17 已有用户结论，日期为 2026-12-25；用户 2026-12-26 指示按九项默认做法开始开发，并于同日对 Q-4、Q-6、Q-8、Q-10、Q-13 给出结论。Q-5、Q-7、Q-9、Q-12 仍待确认。同日用户指示「我的和系统管理平级，改完然后把代码推送main」。

## 11. T-09：已保存公共密钥的回显与验证（v1.7，2026-12-26）

- 来源：用户 2026-12-26 指示「配置好的回显下」（Design §11）。分支：`workhub-server`、`workhub-web` 各自的 `fix/public-key-verify-saved-d3447596`。
- 改动：
  - 后端：`AiPersonalKeyResponse` 新增 `publicKeyMask`；`AiPersonalKeyService.context` 读一次公共密钥并给出掩码，新增 `testPublicKey`，验证与审计抽成 `verifyAndAudit`；`AiPersonalKeyController` 新增 `POST /public-key/test`（方法级 `@PreAuthorize`）。
  - 前端：`personal-ai-key.ts` 新增 `publicKeyMask` 与 `testSavedPublicKey`；`PersonalAiKeyCard.vue` 的管理员区显示已保存密钥的掩码，「验证」在已保存时直接可用。
- 验证（2026-12-26 17:28）：`AiPersonalKeyServiceTest` 6 个（新增 1）、`AiPersonalKeyControllerTest` 5 个（新增 1）、`AiKeyResolverTest` 3 个，全部通过；前端 `node --test` 368 个通过，`vue-tsc --noEmit` 无错误。
- 状态：2026-12-26 需求发起人回复「合入」。`git fetch origin` 后两个仓库的 `main` 都与分支基线相同（`workhub-server` a6921a24、`workhub-web` ad26a35），没有前进。功能分支 `fix/public-key-verify-saved-d3447596`：`workhub-server` `da2dd1bd`、`workhub-web` `e85a338`。在主工作区用 `--no-ff` 合入并推送：`workhub-server` 合并提交 `c3afa0a8`（a6921a24..c3afa0a8），`workhub-web` 合并提交 `ec04233`（ad26a35..ec04233）。功能分支没有推送到远端。
- 没有做的：部署（本机开发后端需重启，前端开发服务刷新页面即可；Windows 服务器待其更新 `main`）；在真实上游验证已保存的公共密钥，留给合入生效后点「验证」核对。

## 12. T-10：验证读取返回内容里的错误，轮次失败带出上游说明（v1.8，2026-12-26）

- 来源：用户 2026-12-26「但是验证是成功的啊」（Design §12）。分支：`workhub-server` `fix/cli-turn-failure-detail`，只涉及后端。
- 改动：
  - `AiKeyVerifier`：`Verification` 新增 `upstreamError`，`ok()` 同时要求没有上游错误；新增 `upstreamError(body, apiKey)` 解析返回内容。
  - `AiPersonalKeyService.messageOf`：2xx 包着错误与非 2xx 的文案带上游错误。
  - `ZCodeChatConversation`：失败文案追加错误说明；`AgentChatExecutionService.logCliFailure` 带 `reason=`（提交 68ea3f68，已合入 main）。
- 验证（2026-12-26）：`AiKeyVerifierTest` 4 个（新增 1，覆盖 `error` 对象、顶层 `code`、仅 `type` 加 `message`、正常补全、`code=0`、非 JSON）、`AiPersonalKeyServiceTest` 7 个（新增 1）、`AiPersonalKeyControllerTest` 5 个、`ZCodeChatConversationTest` 19 个（扩展 1），全部通过。真实 AIServer 上的验证留给合入重启后在「我的」点「验证」核对。
- 全量回归（2026-12-26 18:01，分支上）：服务层 2784 个、1 个失败（`ImAgentClientTest.unreachableGatewayIsOneCategoryWhetherRefusedOrTimingOut`，本机代理返回 502，与本次改动无关）；控制层 215、MCP 125、启动模块 124，全部通过。
- 状态：2026-12-26 用户回复「合入」。`git fetch origin` 后 `main` 与分支基线相同（2217952d），没有前进。功能分支 `fix/cli-turn-failure-detail`：d07ebe04（轮次失败说明）、2dcdffd4（验证读取返回内容）、a1ec2e88（规格）。在主工作区用 `--no-ff` 合入并推送：合并提交 `05fd514a`（2217952d..05fd514a）。功能分支没有推送到远端。
- 没有做的：部署（本机开发后端需重启才有新逻辑；Windows 服务器待其更新 `main`）；在真实 AIServer 上用新逻辑点「验证」核对，留给重启后进行。
- 没有做的：验证请求不带推理参数，复现不了 1210 这类只在正式请求里出现的拒绝；是否让验证请求模拟 CLI 的参数，待用户决定。
