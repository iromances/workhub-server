# Design：需求清单筛选区改版与办公附件预览

[Proposal](proposal.md) · [Design](design.md) · [Tasks 与统一确认](tasks.md)

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 需求清单筛选区改版与办公附件预览（REQ-ce377ad4-1bf7-43bd-a031-d4a18ad7508a） |
| 对应 Proposal 版本 | v1.1 |
| 状态 | 已确认：需求方 2026-12-31 确认 §6 决策 1 = E、决策 2 = A，其余默认取值未提出异议 |
| 当前事实核对环境、分支、时间 | 2026-12-31，web `origin/main` `154c101`、server `origin/main` `f6565bbd`（本地工作区 `4e60f3ee`），工作区源码核对 |

## 1. 现状与证据

- 筛选区：`IntakeListView.vue` 的 `filters`（240 行）、`refreshList`（595 行，组装 `fetchIntakeRecords` 参数）、模板 4093–4217 行、样式 6584–6655 行；枢纽风格覆盖在 `src/styles/hub/intake-list.css`（标签无对齐覆盖，只改颜色字重）。
- 条件区：`searchConditions` 数组 + `searchConditionFieldOrder`（businessLine / requirementType / demandStatus），`addSearchCondition` 追加「第几组」；标签行 `activeConditionTags` 已按 `filters[field]` 非空生成，× 走 `removeSearchConditionByField` → `handleSearch()`。
- 后端：`GET /intake` 已接收 `developmentOwnerUserName`（`IntakeController.list` → `IntakeService.page` → `IntakeMapper.LIST_WHERE` 139–141 行），为 `LOCATE` 子串匹配（REQ-ebc50a88 AC-03 当时的口径）。当前 web 没有调用方传这个参数（`tests/intake-list-owner.test.mjs` 断言）。
- 负责人候选：`developmentDeveloperSelectOptions()`（账号管理 `/system/developer-options`），label 用 `formatDeveloperOption`（显示名（账号）），value 为账号；登录人账号是 `authStore.userName`。
- 预览：`previewAttachment` 仅在 `item.previewable` 为真时可用；后端 `AttachmentService.isPreviewable` 只认图片与 PDF。前端 `downloadAttachment` 以鉴权请求取 Blob 后 `URL.createObjectURL`，弹窗按 `previewKind` 分 image / pdf，其余显示「当前文件暂不支持预览」。
- 依赖：`package.json` 运行时依赖只有 axios、element-plus、pinia、vue、vue-router；没有任何文档解析库。

## 2. 方案

### 2.1 研发负责人筛选（AC-01、02、03）

- `filters` 增加 `developmentOwnerUserName`，初值为 `authStore.userName`；`refreshList` 透传（去首尾空格，空则不传）。
- 模板：「关键词」之后加 `<el-form-item label="研发负责人">`，`el-select` 可搜索、可清空，宽 200px；选项与录入弹窗的负责人下拉同源。
- `clearFilters`（枢纽风格「没有符合条件的需求 → 清空筛选」）一并清空；`hasActiveFilters` 基于 `filters` 全量，自动覆盖。
- 关键词框提示语改为「需求编号、提出人或需求名称」；后端关键词匹配范围不动。
- 后端（决策 2 = A）：`LIST_WHERE` 的负责人条件改为 `CAST(development_owner_user_name AS BINARY) = CAST(#{query.developmentOwnerUserName} AS BINARY)`，与状态、类型等单值条件同写法；`IntakeServiceListFilterTest` 的子串用例改为精确命中/未命中用例。Controller、Service 签名不变。在 `workhub-server` 的独立 git worktree 上基于 `origin/main` 修改，不动当前 `fix/mcp-external-mask-jwt-fullname` 分支的未提交改动。

### 2.2 标签右对齐（AC-04）

- `el-form` 的 `label-position="left"` 改为 `"right"`；`label-width="88px"` 不变（「研发负责人」5 字约 72px + 12px 间距 < 88px）。

### 2.3 条件区单行选择器（AC-05、06）

- 不再维护「组」数组：一个字段是否生效由 `filters[field]` 是否有值直接决定。新增 `pickerField`（选择器当前字段）。
- 展开条件区：`pickerField` 取第一个未生效字段；三个字段都已生效时选择器不显示，显示「三个条件都已添加」。
- 字段下拉只列未生效字段（已生效的需先 × 标签再重选，避免同一字段两处取值）。
- 选定取值（`@change` 且非空）：条件立即生效、标签出现并 `handleSearch()`，`pickerField` 切到下一个未生效字段。
- 删除：`searchConditionLabels`、`availableConditionFields`、`addSearchCondition`、`removeSearchCondition`、`.search-join` 及其枢纽样式；`changeConditionField` 改为直接设置 `pickerField`。
- 保留：`activeConditionTags`、`removeSearchConditionByField`、`resetSearchConditions`、`el-collapse-transition` 展开动画。

### 2.4 附件预览扩展（AC-07～10）

新增纯逻辑模块 `src/views/intake/attachmentPreview.ts`（无第三方运行时依赖，可用 `loadTsModule` 直接单测）：

- `attachmentPreviewKind(fileName, contentType)` 统一判定预览类型，按 content type 或扩展名，写法与现有 `isImagePreview` / `isPdfPreview` 一致：

  | 返回 | 类型 | 渲染 | 依赖 |
  | --- | --- | --- | --- |
  | `image` / `pdf` | 现有口径不变 | 现有 `<img>` / `<iframe>` | — |
  | `docx` / `xlsx` / `pptx` | OOXML content type 或 `.docx` `.xlsx` `.pptx` | `@vue-office/*` 组件，传 `ArrayBuffer`，放在 `overflow: auto; max-height: 72vh` 容器 | 懒加载 |
  | `markdown` | `text/markdown` 或 `.md` `.markdown` | `marked` 转 HTML → `dompurify` 消毒 → `v-html` | 懒加载 |
  | `html` | `text/html` 或 `.html` `.htm` | `<iframe sandbox="" srcdoc>`：不执行脚本、独立源，内容前注入 CSP `default-src 'none'; style-src 'unsafe-inline'; img-src data:` 禁外链 | — |
  | `text` | `text/*` 及 `.txt` `.log` `.json` `.xml` `.yml` `.yaml` `.properties` `.ini` `.conf` `.cfg` `.sql` `.sh` `.bat` `.py` `.js` `.ts` `.java` `.go` `.rs` `.c` `.cpp` `.h` `.css` `.scss` `.vue` 等 | `<pre>` 文本视图；UTF-8 解码出现替换符时回退 GBK；JSON 解析成功则美化 | — |
  | `csv` | `text/csv` 或 `.csv` | 解析成表格（处理引号、转义、换行） | — |
  | `audio` / `video` | `audio/*` `video/*` 或常见扩展名 | `<audio controls>` / `<video controls>` | — |

- `.doc` `.xls` `.ppt` `.docm` `.xlsm` `.pptm` 不纳入：旧版格式浏览器无法解析，含宏格式不渲染。
- `canPreviewAttachment(item)`：`attachmentPreviewKind(...) !== ''`（图片与 PDF 也走同一判定，后端 `previewable` 不再是唯一入口；两者口径一致）。
- 「预览」按钮的 `v-if` 与 `previewAttachment` 的守卫改用 `canPreviewAttachment`。
- `showPreviewItem`：保留下载得到的 Blob 与对象 URL；办公/Markdown 组件在打开弹窗前用 `import()` 取到（`shallowRef` 持有），加载失败走统一的 `ElMessage.error`，弹窗显示「当前文件暂不支持预览」占位，下载不受影响。
- 关闭弹窗时释放对象 URL 与保留的 Blob 引用（沿用 `closePreview`）。
- 依赖（决策 1 = E，需求方 2026-12-31 授权安装）：`@vue-office/docx` 1.6.3、`@vue-office/excel` 1.7.14、`@vue-office/pptx` 1.0.1（均 MIT）、`marked` 18.4.5（MIT）、`dompurify` 3.5.3（MPL-2.0 OR Apache-2.0）。peer 仅 Vue 2/3。

| 模块 | 负责 | 不负责 |
| --- | --- | --- |
| `IntakeListView.vue` 筛选区 | 负责人下拉与默认值、标签对齐、单行选择器、标签增删与查询 | 负责人候选来源（沿用账号管理接口） |
| `IntakeListView.vue` 预览 | 懒加载、弹窗布局、失败提示 | 文件下载与鉴权（沿用 `/attachments/{id}/download`） |
| `attachmentPreview.ts` | 纯逻辑：类型判定、文本解码、JSON 美化、CSV 解析、HTML 沙箱文档拼装 | Office/Markdown 渲染（交给懒加载组件） |
| `IntakeMapper`（server） | 负责人条件精确匹配 | 参数透传（不变） |

## 3. 契约与数据

- `GET /intake` 参数集不变；`developmentOwnerUserName` 的语义由子串匹配改为精确匹配（决策 2 = A 时），只影响传该参数的调用方，目前只有本期前端。
- 附件下载接口不变：响应头 `Content-Disposition: attachment` 不影响以 Blob 方式预览。
- 无数据库变更。

## 4. 非功能

- 首屏体积：办公与 Markdown 预览库通过动态 import 独立分块，首次打开对应预览时才下载。`@vue-office/excel` 解包约 13.5 MB、`@vue-office/pptx` 约 9.3 MB、`@vue-office/docx` 约 1.2 MB、`marked` 约 0.9 MB、`dompurify` 约 0.8 MB（npm registry 2026-12-31），浏览器端以构建产物为准。
- 安全：文件只在浏览器内存中解析，不经第三方服务。附件是任意员工上传的内容：Markdown 渲染前必须经 `dompurify` 消毒（脚本、事件属性、`javascript:` 链接一律去掉）；HTML 附件只在无 `allow-scripts` 的沙箱 iframe 中显示并注入禁外链 CSP；文本类一律按纯文本显示不解析。含宏格式（`.docm` `.xlsm` `.pptm`）不渲染。
- 大文件：附件单文件上限 20MB，Blob 方式整文件下载与现有 PDF 预览一致。
- 权限：沿用 `intake:record:view` 与附件下载鉴权。

## 5. 交付与回滚

- 前端为主；后端精确匹配可独立先行（旧前端不传该参数，行为不变）。两侧分别回退即可，无数据迁移。
- 新增依赖须需求方授权后再安装，并一并提交 `package-lock.json`。

## 6. 关键取值决策（需求方 2026-12-31 确认）

1. 预览范围与依赖：**E. 全做 + pptx**（需求方选择）。原选项：A. docx + xlsx；B. 再加 pptx；C. 本期不做。需求方追问 md、html 等常见类型后扩展为 E：docx、xlsx、pptx、md、html、文本类、CSV、音视频，共 5 个依赖，已授权安装。
2. 负责人精确匹配：**A. 后端改为精确匹配，本次一并做，独立 worktree**（需求方选择）。原选项 B. 只做前端另排，未选。
3. 选择器选定取值后立即查询（与标签 × 的即时查询一致）：默认取值，需求方未提出异议。
4. 已生效字段不在字段下拉里出现，需先 × 再重选：默认取值，需求方未提出异议。
5. 负责人下拉宽 200px；标签宽度 88px 不变：默认取值，需求方未提出异议。
6. 旧版 `.doc` / `.xls` / `.ppt` 浏览器端无法解析，仍只下载；`.pptx` 已纳入决策 1。
