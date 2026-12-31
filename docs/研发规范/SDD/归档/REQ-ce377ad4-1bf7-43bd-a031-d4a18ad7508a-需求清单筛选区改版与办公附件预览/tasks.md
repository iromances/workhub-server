# Tasks：需求清单筛选区改版与办公附件预览

[Proposal](proposal.md) · [Design](design.md) · [Tasks 与统一确认](tasks.md)

## 1. 元信息

- 需求名称与编码：REQ-ce377ad4-1bf7-43bd-a031-d4a18ad7508a
- 涉及仓库与功能域：`workhub-web` 需求清单页（筛选区、附件预览，新增 5 个依赖）；`workhub-server` 需求列表查询（负责人条件精确匹配）
- 研发分支：web `feat/intake-list-filter-office-preview-ce377ad4`（基于 `origin/main` `154c101`）；server `feat/intake-list-owner-exact-match-ce377ad4`（独立 git worktree `../workhub-server-ce377ad4`，基于 `origin/main` `f6565bbd`）
- Proposal/Design 版本：v1.1
- 任务计划状态：2026-12-31 需求方确认后合入 main 并推送（两侧均为 merge 提交）；未部署

## 2. 任务

| 任务 | 交付物 | 对应验收 | 状态 |
| --- | --- | --- | --- |
| T-01 | 负责人下拉、默认登录人、参数透传、提示语、清空筛选 | AC-01、02 | 已完成 |
| T-02 | 标签右对齐 | AC-04 | 已完成 |
| T-03 | 条件区单行选择器、样式与枢纽样式清理 | AC-05、06 | 已完成 |
| T-04 | `attachmentPreview.ts`、`attachmentPreviewRender.ts`、预览弹窗分支与样式、失败提示 | AC-07、09、10 | 已完成 |
| T-05 | 安装 5 个依赖并修正 `vite.config.ts` 分块，核对构建产物 | AC-08 | 已完成 |
| T-06 | 后端负责人条件精确匹配与 H2 测试 | AC-03 | 已完成 |
| T-07 | 前端测试：改写 `tests/intake-list-owner.test.mjs`，新增 `tests/attachment-preview.test.mjs` | AC-01、04～07、10 | 已完成 |
| T-08 | 自动化测试、构建、内置浏览器验证 | 全部 | 已完成（未执行项见 §5） |
| T-09 | 迭代日志与现状记录、方案归档到 `workhub-server/docs/研发规范/SDD/归档/` | — | 已完成 |

## 3. 验证方式（计划）

- 前端：`node --test tests/*.test.mjs` 全量；`npm run build`（vue-tsc + tsc + vite build）；构建后核对 `dist` 中办公与 Markdown 预览库为独立 chunk，不进首屏。
- 后端：`mvn -pl workhub-service -am test -Dtest='IntakeServiceListFilterTest,IntakeMapperPaginationTest'`（在独立 worktree 中执行）。
- 页面：本地没有运行中的后端，改用内置浏览器 + 临时 harness：预览链路用真实样例直接挂载两个新模块；筛选区用 mock 接口挂载真实的 `IntakeListView.vue`。harness 与 dev server 验证后已删除、关闭。

## 4. 覆盖与确认

- AC-01→T-01/T-07；AC-02→T-01；AC-03→T-06；AC-04→T-02/T-07；AC-05、06→T-03/T-07；AC-07、09、10→T-04/T-07；AC-08→T-05。
- 完整规格确认：需求方 2026-12-31 确认。决策 1 = E（预览全做 + pptx，授权安装 `@vue-office/docx`、`@vue-office/excel`、`@vue-office/pptx`、`marked`、`dompurify`）；决策 2 = A（后端精确匹配在独立 worktree 一并做）。决策 3～6 为默认取值，需求方未提出异议。

## 5. 验证记录（2026-12-31 实施完成）

### 5.1 自动化

| 项 | 结果 |
| --- | --- |
| 前端单测 | `node --test tests/*.test.mjs`：473 项通过，0 失败。其中 `tests/intake-list-owner.test.mjs` 10 项（筛选区与条件区源码断言，按新交互改写 6 项、新增 2 项），`tests/attachment-preview.test.mjs` 6 项（类型判定 31 组、UTF-8/BOM/GBK/UTF-16 解码、JSON 美化与截断、CSV 解析、沙箱 HTML 的 CSP 注入、接入方式断言） |
| 前端类型与构建 | `vue-tsc --noEmit` 通过；`npm run build` 通过 |
| 后端单测 | worktree 内 `mvn -pl workhub-service -am test -Dtest='IntakeServiceListFilterTest,IntakeMapperPaginationTest'`：25 项通过（11 + 14），BUILD SUCCESS。新增 `shouldMatchDevelopmentOwnerByExactAccountInsteadOfSubstring`：`liwei` 只命中 `liwei`，不带出 `liwei2`；大小写敏感；不传条件行为不变 |
| 依赖审计 | `npm audit` 15 项告警全部来自既有依赖（axios、vite、vue、lodash-es 等），5 个新依赖无告警 |

### 5.2 构建产物分块（AC-08）

`vite.config.ts` 的 `manualChunks` 原本把所有未归类的 `node_modules` 并入首屏加载的 `vendor` 块，首次构建时预览库全部进了首屏（`vendor` 3.7 MB）。修正为 5 个库各自成块后：`preview-docx` 174 KB、`preview-excel` 1,683 KB、`preview-pptx` 1,348 KB、`preview-marked` 77 KB、`preview-dompurify` 35 KB（另有 docx/excel 两个 CSS 块），`index.html` 直接引用的仍只有 `index`、`vendor`、`vendor-axios`、`vendor-element-icons`、`vendor-element-plus`、`vendor-vue`；预览块只由 `IntakeListView` 块动态引用。构建时有一条 `Circular chunk: vendor -> vendor-vue -> vendor` 警告，用合入前的原配置重新构建同样出现，属既有问题（`@vue/*` 子包与 `vue` 包的分组），本需求未处理。

### 5.3 内置浏览器验证

**预览渲染链路**（真实样例，直接挂载 `attachmentPreview.ts` 与 `attachmentPreviewRender.ts`，模板分支与样式从视图摘出）：

| 样例 | 结果 |
| --- | --- |
| `sample.docx`（手工生成的最小 OOXML） | 标题、加粗/斜体、表格、正文正常 |
| `智能柜业务要素表.xlsx`（仓库真实文件） | 9 个页签、表头底色、高亮格、合并单元格、表情符号全部保留，组件填满 72vh 容器 |
| `sample.pptx`（手工生成，2 页） | 两页都渲染，组件内部可滚动 |
| `sample.md`（含 `<script>`、`onerror`、`javascript:` 链接、`<iframe>`、外链图片） | 标题/列表/表格/代码块正常；消毒后 HTML 中 `<script>`、`onerror`、`javascript:`、`<iframe>`、外链 `src` 全部不存在；正常链接带 `target=_blank rel=noopener noreferrer`；页面未收到任何脚本执行信号 |
| `sample.html`（含脚本与外链图片） | `sandbox=""` 下标题与内联样式正常显示，无脚本执行信号；对照：不加 sandbox 时脚本也被注入的 CSP 拦下；去掉 sandbox 与 CSP 的真对照脚本能执行并触发信号，证明探测器有效。CSP 下外链图片 `naturalWidth` 为 0 |
| `sample.csv` | 表格渲染正确：表头、引号内逗号、转义双引号、空行跳过 |
| `sample.txt` / `sample-gbk.txt` / `sample.json` / `sample.log` | UTF-8 正常；GBK 文件按替换符回退后中文正确；JSON 缩进美化 |

**筛选区**（mock 接口挂载真实 `IntakeListView.vue`，枢纽风格）：

| 项 | 结果 |
| --- | --- |
| 标签右对齐 | 三个标签 `justify-content: flex-end`，标签右缘与控件左缘重合（113/113、525/525、837/837） |
| 负责人默认登录人 | 下拉显示「石浩（shihao）」，首次请求带 `developmentOwnerUserName: shihao` |
| 单行选择器 | 点「搜索」只出现一行「业务线 / 请选择业务线」，没有第一组、第二组、并且、添加条件、删除 |
| 选定即生效 | 选「物流平台」后上方出现标签「业务线：物流平台（BL000006）」，选择器同一行切到「需求类型」，请求立即带 `businessLine`；再选需求类型、需求状态各触发一次叠加请求，三个标签按选定顺序排列 |
| 用尽提示 | 三个字段都用上后选择器替换为「业务线、需求类型、需求状态都已添加，点标签上的 × 去掉后可以重选」 |
| 标签 × 与重置 | × 掉标签后立即重新查询且不再带该条件；「重置」清空条件区并重新查询，研发负责人保留 |
| 负责人清空 | 清除后下拉显示占位「全部研发负责人」。清空即查询（`@change="handleSearch"`）由源码断言覆盖；内置浏览器里清除图标需要真实 hover 才渲染，模拟事件未能在交互上复现这一步 |

### 5.4 未执行项与剩余风险

- 未在真实后端（登录、部署环境）上整页联调；筛选区与预览的集成点（预览按钮加载态、弹窗在真实页面中的位置）只有类型检查与源码断言覆盖。
- 音频、视频预览用原生 `<audio>`/`<video>`，没有样例，未在浏览器里验证；`.mov` 能否播放取决于浏览器解码器。
- pptx 只用手工生成的最小文件验证，真实 PPT 的版式、图表保真度未验证；`.doc`/`.xls`/`.ppt` 仍只能下载。
- 内置浏览器在本机有 `requestAnimationFrame` 不触发、输入事件延迟派发的现象，交互验证中出现过一次状态被延后的点击重置；真实浏览器未见此问题，但说明内置浏览器的交互结果只能作为辅助证据。
- 两侧改动已于 2026-12-31 合入 main 并推送（web 分支 `feat/intake-list-filter-office-preview-ce377ad4`、server 分支 `feat/intake-list-owner-exact-match-ce377ad4`，均为 merge 提交）；未部署。server 侧用的独立 worktree 合入后已移除。
- 录入弹窗里的企微审批附件（`WecomApprovalFiles.vue`）仍是图片 + PDF 预览，不在本期范围。

### 现状与迭代记录草案

2026-12-31，需求清单筛选区改版：「关键词」右侧新增「研发负责人」可搜索下拉，默认登录人、清空看全部、选完即查；标签改右对齐；点「搜索」后的条件区改为单行选择器，选定取值即成为上方标签并立即查询，不再出现第二组。需求清单附件预览扩展到 docx、xlsx、pptx、md（消毒）、html（无脚本沙箱 + CSP）、文本类、CSV、音视频，旧版 Office 格式仍只下载；预览库按需加载不进首屏。后端 `GET /intake` 的 `developmentOwnerUserName` 改为按账号精确匹配。前后端已合入 main，未部署。
