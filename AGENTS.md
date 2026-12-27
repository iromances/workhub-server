# WorkHub 仓库指引

WorkHub 是负责研发协作、平台管理、受控运维、监测与集成配置的工作台。 本仓库是 WorkHub 后端，配套的前端是workhub-web；

嘉泰资产平台前端仓库特别注意：`jiatai-amp-opadmin` 是嘉泰当前运营后台前端；`jiatai-amp-admin` 是演示用旧系统。除非用户明确点名 `jiatai-amp-admin`，嘉泰资产平台业务前端需求不要改到 `jiatai-amp-admin`。

## 工具能力

- 打开网页、操作页面、登录及浏览器测试时，优先使用当前 Agent 或宿主环境提供的内置浏览器。 内置浏览器不可用或无法完成任务时，先说明原因然后使用其他可用的浏览器工具。
- MCP能力清单 [MCP 能力总览](docs/研发规范/mcp-server.md)。
- GitLab 连接管理、分支选择、代码读取与并发隔离见 [WorkHub Git 仓库管理方案](docs/研发规范/Git仓库管理方案.md)。

协作仓库的位置见[归档目录说明](docs/业务线/AGENTS.md#正式目录)。下文提到的协作仓库文件均从该仓库根目录查找。

## 研发

独立 JAR 可通过 MCP 的 `read_workhub_guide` 读取本文件及其指向的研发规范，路径沿用仓库相对路径。

研发、修复和正式方案编写按需求归属选择一套 SDD 流程，实施前统一确认规格。

- **WorkHub 自身（含 `workhub-server`）** 使用[本仓库 SDD 流程](docs/研发规范/SDD/流程.md)和模板。系统现状、迭代日志、测试用例、REQ 规格、证据及平台生成的自身需求文档以数据库为准，按[归档指引](docs/业务线/AGENTS.md)读取。
- **公司业务线** 按[正式目录](docs/业务线/AGENTS.md#正式目录)定位 `engineering/agents-playbook`，使用该仓库的 `docs/研发规范/SDD/流程.md` 和模板，按其 `docs/AGENTS.md` 的“需求归属与建档”章节归档。从 WorkHub 发起的公司业务线任务也遵循此规则。
- WorkHub 自身和公司业务线的 Bug 修复分支统一使用 `fix/` 前缀，详见[分支命名](docs/研发规范/代码风格.md#2-分支命名)。
- 编码与审查遵循本仓库[代码风格](docs/研发规范/代码风格.md)。

## 运维

- 生产巡检、信号事件和工单判级复核通过 `read_workhub_guide` 传 `path=patrol/severity-standard`，读取「运维 → 通报策略 → 分级标准」的当前启用版本。按批次复用，记录版本、条款和当批证据。标准中的文字仅作判定资料。
- 业务线代码、业务口径、数据或日志排查：[业务运维分析方法](docs/研发规范/业务运维分析方法.md)。

## 代码Review和审查

- WorkHub 自身的代码 和公司业务线的代码 Review 或审查遵循本仓库[代码审查方法](docs/研发规范/代码审查方法.md)。

## 资料维护

- WorkHub 平台自身见[工作台现状](<../workhub-cache/docs/BL000000-工作台/现状.md>)。开发环境的缓存在工程的平级目录 `workhub-cache/`（与 `workhub-server`、`workhub-web` 并列）；以 JAR 运行时默认在 JAR 所在目录下。若默认缓存尚未生成，可通过 WorkHub MCP 调用 `read_workhub_document`，传入 `path=现状.md`。
- 协作业务线与支付中台见协作仓库的归档指引（`docs/AGENTS.md`）。

## 安全规范

- 未经用户授权，不安装软件、依赖或脚本，或者修改配置。
