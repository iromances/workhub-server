# WorkHub 业务线归档指引

上级：[仓库指引](../../AGENTS.md)。WorkHub 平台和协作业务线按下列目录分别归档；WorkHub 自身使用本仓库的研发规范与模板，公司业务线使用协作仓库的 agents-playbook 指引（`AGENTS.md`）及其研发规范与模板。

## 正式目录

协作仓库按以下顺序定位：先取环境变量 `WORKHUB_PLAYBOOK_PATH` 指定的仓库绝对路径，再取系统配置 `knowledge.project/playbookPath`，均未配置时使用 `<仓库根>/engineering/agents-playbook/`。仓库根由 `WORKHUB_REPOSITORIES_ROOT` 指定：开发环境（`dev`）默认在工程的平级目录下，即 `workhub-server/` 的上级目录里的 `workhub-cache/repos/`；以 JAR 运行时默认是 JAR 所在目录下的 `workhub-cache/repos/`。下文写作 `workhub-cache/…` 的路径都相对于当前环境的缓存根。下列协作仓库文件路径均相对于该仓库根目录。

- 业务线归档分两处，均按 `{业务线编码}-{业务线名称}/` 组织：
  - WorkHub 平台（BL000000）的系统现状、迭代日志、测试用例和 REQ 目录全套资料归档在数据库。所有 AGENTS.md 与研发规范由 Git 管理。
  - 各协作业务线与支付中台的归档已迁至独立仓库 `agents-playbook`（远端 `engineering/agents-playbook.git`），业务线材料在该仓库 `docs/业务线/{业务线编码}-{业务线名称}/`，支付中台在 `docs/支付中台/`；需求按其文档指引（`docs/AGENTS.md`）建档。
- 文档工具使用相对于 `BL000000-工作台/` 的路径，如 `现状.md`。可调用 `list_workhub_documents` 枚举路径，再用 `read_workhub_document` 按路径读取。新实例缺少缓存时由数据库恢复。默认缓存位于 `workhub-cache/docs/BL000000-工作台/`。
- 工作台归档内：
  - 业务线现状：`现状.md`。
  - 研发进展：`迭代日志.md`。
  - 历史需求：`需求/`，含 SDD（Proposal、Design、Tasks）、验证证据与已确认研发评估。
- 运行时对 BL000000 生成的原始材料、已确认评估和 SDD 文档以数据库为准。读取时从 `workhub.paths.documents`（默认 `workhub-cache/docs/`）下的 `BL000000-工作台/` 取对应版本，缓存可由数据库恢复。该目录内使用 `需求/{需求编号}-{需求名称}/`；其余业务线在 `agents-playbook` 对应业务线目录下使用 `需求/{审批编号}-{需求名称}/`。评估前的各轮输入版本保存在同一需求目录的 `原始材料/`：`source.md` 为最近一轮，`历史版本/{版本ID}/` 为不可变版本（需求原文与附件清单），输入未变化时复用上一版本。
- 附件导出到 `workhub-cache/docs/{业务线编码}-{名称}/需求/{需求编号}-{需求名称}/原始材料/`。工作台缺少编号时生成并持久保存 `REQ-{UUIDv4}`。
- 单个需求的用例和执行结果分别放在需求下的 `测试用例/` 和 `验证证据/`。可跨需求使用的用例归入业务线下的 `模块回归用例/{模块名}/`。
- 已确认自动评估索引：WorkHub 平台为 `workhub-cache/docs/index.md`（确认后自动生成）；其余业务线为 agents-playbook 仓库 `docs/业务线/index.md`。
- 需求原件与附件以数据库为准。AI 先用 `get_intake_detail` 查附件 ID，再用 `get_intake_attachment` 读正文或 ZIP 清单和成员。需要原始字节且已获授权时，按[需求附件读取与原件下载](../研发规范/mcp-server.md#需求附件读取与原件下载)调用 `download_intake_attachment`。仓库内只保存需求原文版本和附件清单（附件 ID、大小、SHA-256），不保存附件文件。2026-11-25 前的原始材料位于本仓库 `docs/requirement-sources/`，该目录已下线，历史可按 git 历史定位。
- 审批编号对应的需求尚未录入需求清单时，`get_intake_detail`（传 `approvalCode`）、`search_intakes`、`get_requirement_test_context` 会回退给出企微审批同步记录（概要、表单正文与附件列表，`source=WECOM_APPROVAL`）。正文含提单部门、表单字段、审批意见、流程备注和附件列表；已入库的附件（`status=SYNCED`）不必先收录，按[需求附件读取与原件下载](../研发规范/mcp-server.md#需求附件读取与原件下载)传 `approvalCode` 读取或下载，没同步成功的附件带原因说明。同步记录里没有就是没有，不实时读企微。口径见[需求读取与企微审批回退](../研发规范/mcp-server.md#需求读取与企微审批回退)。
- 自动分析、澄清回复与过程调整只保留数据库中的历次分析记录和需求历史，不写入 `docs/notes.md` 或知识库 `notes.md`；未确认草稿不生成文件，确认后才发布 `研发评估.md`。
- 具体业务代码仍在经核实的业务线仓库维护；WorkHub 平台源码即本仓库。

## 归属与历史

- 建档前按编码和名称核对唯一正式目录，沿用既有需求编码、审批、历史版本和证据；不得在知识库重建副本。agents-playbook 仓库已有建档的业务线按其需求归属与建档规则（`docs/AGENTS.md` 的“需求归属与建档”章节）执行。
- 跨 WorkHub 前后端的需求复用对应归档目录，规格注明各仓库范围；不因迁移重置已确认状态。
- `历史版本/`、原始附件和快照按原字节保留；其中旧路径表示记录当时位置，可按 git 历史定位。历史指引快照不作为现行指令。2026-11-17 前各协作业务线材料位于本仓库 `docs/业务线/`，已按 git 历史定位迁出。
- WorkHub 自身的 Proposal、Design、Tasks 与 ADR 采用[本仓库 SDD 流程](../研发规范/SDD/流程.md)，模板路径中的归档位置以本页为准；公司业务线采用 agents-playbook SDD 流程（`docs/研发规范/SDD/流程.md`）及其模板，按该仓库文档指引维护唯一正式需求目录。
