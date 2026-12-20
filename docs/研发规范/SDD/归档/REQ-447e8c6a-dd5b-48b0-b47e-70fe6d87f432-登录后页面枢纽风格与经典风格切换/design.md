# Design：登录后页面枢纽风格与经典风格切换（REQ-447e8c6a-dd5b-48b0-b47e-70fe6d87f432）

> SDD 流程的 Design 模板。以本次 Proposal 和已核实的环境与分支事实为输入，可基于 Proposal 草案连续起草，随完整规格在实施前统一确认。

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 沿用 Proposal 的固定名称与编码：`登录后页面枢纽风格与经典风格切换（REQ-447e8c6a-dd5b-48b0-b47e-70fe6d87f432）` |
| 涉及仓库与功能域 | 沿用 Proposal。`workhub-web`：风格逻辑（`src/uiStyle.ts`、`src/stores/uiStyle.ts`）、接入（`index.html`、`src/main.ts`、`src/router/index.ts`）、枢纽样式（`src/styles/hub/`）、外壳（`src/layouts/AppLayout.vue`）、工作台与需求清单两页、测试与前端文档。`workhub-server` 不改代码 |
| 所属项目或业务线 | `工作台（BL000000）` |
| 对应 Proposal 版本 | v1.0 |
| 状态 | v1.0 已确认（需求发起人指示按此实施）。实施中有 7 处细化，都记在 §7，不改变目标与范围 |
| 当前事实核对环境、分支、时间 | 2026-12-20。前端 `/Users/aslight/IDEAWorkspace/workhub-web`，`main@54165aa`，工作区干净。已装依赖：Element Plus 2.13.6、Vue 3.5.31、Vite 6.4.1、Pinia 3.0.4、vue-router 4.6.4、TypeScript 5.9.3、vue-tsc 2.2.12。Node 22.22.0（`/opt/homebrew/bin/node`）下 `node --test tests/*.test.mjs` 186 项通过、0 失败；默认的 Node 是 18.20.8。设计稿 `原型/WorkHub登录后页面-设计稿.html`，SHA-256 `456edf64a783d3a1dccda5308a5a809656c594deea815947ed0afeec9cfad46f` |

## 1. 现状与证据

- 当前流程、模块和代码位置：
  1. 启动。`src/main.ts:1-18`：先引入 `element-plus/dist/index.css`（1）和 `./assets/main.css`（2），再装 Pinia（14）、路由（15）、Element Plus（16），挂载 `#app`（18）。`src/App.vue` 只有 `<router-view />`。`index.html:1-13`：`<html lang="zh-CN">` 没有类或数据属性，唯一的脚本是模块脚本。
  2. 路由。`src/router/index.ts:34-37`：布局路由 `/` 挂 `AppLayout.vue`，其余页面都是它的子路由。布局之外只有 `/login`、`/login/wecom`、`/oauth/authorize`、`/mcp/approvals/:approvalNo`（8-32）。
  3. 外壳。`src/layouts/AppLayout.vue`（803 行）。脚本 1-305；模板 307-482；样式 484-803。
     - 模板：根 `el-container.layout-shell`（308）。侧栏 `el-aside.layout-aside`（250px，309-326），里面是 `.brand-box`（310-316，含 `.brand-badge`、`.brand-title`、`.brand-subtitle`）和 `el-menu.menu-panel`（318-325，菜单项由递归组件 `AppMenuItem` 渲染）。顶栏 `el-header.layout-header`（329-379），里面是页签 `nav.navigation-tabs`（330-350，每项 `.navigation-tab` 含 `.navigation-tab-label` 和 `.navigation-tab-close`，只剩一个时不渲染关闭键）和右侧 `.header-actions`（351-378：通知按钮是 `el-tooltip` 包 `el-badge` 包 `el-button circle plain`，352-358；用户下拉 `el-dropdown` 的触发器是 `button.user-menu-trigger`，359-377）。主区 `el-main.layout-main`（381-387，`router-view` 加 `KeepAlive`）。站内信 `el-drawer`（420px，390-423，列表项 `.notification-item`、未读加 `.is-unread`）、个人信息 `el-dialog`（420px，425-462）、修改密码 `el-dialog`（420px，464-480）都写在外壳里，没有 `append-to-body`。
     - 样式：`<style scoped>`，颜色全部写死，没有变量。侧栏是青绿渐变（489-495），菜单项 56px 圆角块（535-565），顶栏半透明加模糊（567-576），页签是带边框的胶囊（743-802）。唯一的 `!important` 在 559（子菜单项的左内边距）。
  4. 全局样式。`src/assets/main.css`（52 行）：`:root` 的字体和前景色，`body` 的渐变底色和最小宽度 1280，全局类 `.page-card`（18px 圆角、阴影）、`.page-header`、`.page-desc`。没有 CSS 变量，没有 `!important`。`.page-card` 在 31 个文件里用到。
  5. Element Plus 主题。整包引入，变量默认声明在 `:root`。全仓库没有全局的 `--el-*` 覆盖；局部覆盖只在 `src/views/auth/LoginView.vue:300-307、422-429、562、595-600` 和 `src/views/project/ProjectListView.vue:1007`。源码里有 163 处 `var(--el-…)`（`--el-text-color-secondary` 65 处、`--el-color-primary` 17 处、`--el-border-color` 14 处等），全局覆盖会传到这些地方。没有暗色模式，没有 sass。
  6. 持久化与状态。`src/stores/auth.ts` 是唯一的 Pinia store（setup 写法）。登录态存在 `localStorage` 的 8 个键里（`workhub_token`、`workhub_user_name` 等，16-23 行），键名约定是 `workhub_` 前缀加下划线。没有公共的存储工具。
  7. 页面样式总量。`src` 下 72 个 `.vue`，63 个带 `<style scoped>`（共 64 块），都是普通 CSS；`.vue` 和 `.css` 里写死的颜色 689 处。`!important` 共 8 处（`AppLayout.vue` 1 处、`IntakeListView.vue` 6 处、`AiConfigView.vue` 1 处）。
  8. 工作台。`src/views/dashboard/DashboardView.vue`（434 行）。脚本 1-114：`loadDashboard`（35-54）失败时 `ElMessage.error('加载工作台数据失败')`（46）。模板 116-214：`.page-header`（说明 `.page-desc` 在 120，主动作「生成报告截图」122-129）；`.metric-card-row`（带 `v-loading`，132-144），每张卡是 `.page-card.metric-card.metric-card--{idle|developing|testing|release|paused}`，里面是 `.metric-label`、`.metric-value`、`.metric-note`、`.metric-statuses`；「需求统计」卡（146-181）是 `.section-header`（`h3`、说明、`el-radio-group.stats-filter`）加 `el-table border stripe`；「阶段性实施基线」卡（183-212）是 `el-timeline`，标签 `.stage-tag.stage-tag--*` 和 `.stage-tag--status`，空态 `el-empty`。样式 216-434：卡片是渐变底（249-292），标签是填色（384-418），`.metric-statuses` 是 11px（315-319）。
  9. 需求清单。`src/views/intake/IntakeListView.vue`（7511 行）：脚本 1-3844，模板 3846-6137，样式 6139-7511。列表部分：根 `.page-card.table-card`（3847）里依次是筛选表单 `el-form.inline.filter-form`（3848-3929）、`el-table.intake-table`（3931-4151，带 `v-loading`，有未完成待办的需求行加类 `intake-table-row--active-todo`，3601-3603）、`.pagination-wrap` 里的 `el-pagination`（4153-4169）。其后是详情抽屉和十多个弹窗（4169 起），它们和页面里其余交互不在本需求的版面范围内。`loadIntakeRecords`（450-474）失败时 `ElMessage.error('加载需求管理列表失败')`（468）。
- 当前接口、数据及配置：不涉及接口变更。前端环境变量只有 `VITE_API_BASE_URL=/api`；开发代理目标取 `VITE_PROXY_TARGET`，默认 `http://127.0.0.1:8080`（`vite.config.ts:6,44-57`）。
- 事实来源（路径、提交、环境或只读证据）：以上行号是 2026-12-20 在 `main@54165aa` 上读取的；Element Plus 的渲染结构读自 `node_modules/element-plus/es/components/menu/src/`（2.13.6）：`el-menu-item` 渲染成 `li.el-menu-item`，非折叠时内容直接放在 `li` 里；`el-sub-menu` 渲染成 `li.el-sub-menu`，里面是 `div.el-sub-menu__title` 和带折叠过渡的 `ul.el-menu.el-menu--inline`。
- 目标系统当前实现证据及本次重新核对结果：基线测试 186 项通过（Node 22.22.0）。设计稿的审计结果：枢纽在 1440、1280 下必修 0；经典的 8 项必修都来自现有页面。
- 尚未核实的假设（实施后回填）：
  1. ~~`el-menu-item` 的左内边距写在行内样式上。~~ 已核实，不是行内样式：Element Plus 的规则 `.el-menu--vertical:not(.el-menu--collapse):not(.el-menu--popup-container) .el-menu-item` 用 `calc()` 按层级算左内边距，特指度是 0,4,0，比加了前缀的枢纽规则还高。所以枢纽盖它要 `!important`（见 §2.2 第 2 点）。
  2. ~~`index.html` 里的普通内联脚本在 `vite build` 之后原样保留、先于应用脚本执行。~~ 已核实：构建出的 `dist/index.html` 里这段脚本原样在 `<head>` 内、排在模块脚本之前；浏览器里在外壳页面的应用挂载之前就读到了 `data-style`。
  3. 需求清单与文档库里是否有同名需求没有查库（本会话没有 WorkHub MCP），只核对了本地缓存目录。实施结束时仍未查库。

## 2. 系统架构

- 总体方案和设计目标：
  1. 同一份页面结构，两套皮肤。经典就是现有的规则，一条不改。枢纽是追加的样式规则，全部挂在 `<html data-style="hub">` 之下，集中放在 `src/styles/hub/`。
  2. 风格是浏览器级的偏好，存在 `localStorage`，默认枢纽。
  3. `data-style` 只在登录后的外壳路由下存在。登录页、企微回调页、MCP 授权页不带这个属性，两种选择下都不受影响。
  4. 模板只在样式做不到的地方加东西：切换控件，以及枢纽下才渲染的少量元素。枢纽专有的元素一律 `v-if="isHub"`，经典下不渲染。
  5. 其余页面靠 Element Plus 的 CSS 变量和全局类（`.page-card` 等）跟随枢纽，不逐页改。
- 主要流程、数据流和状态流：
  1. 首次打开外壳页面。`index.html` 里的内联脚本在页面绘制前读 `localStorage`，给 `<html>` 设 `data-style`：存的是 `classic` 就设 `classic`，其余情况（没存、值不合法、读不到存储）设 `hub`。独立页面的路径不设。
  2. 应用启动后。`main.ts` 给路由器登记 `afterEach`：进入的路由带 `meta.shell`（布局路由及其子路由）时，按 store 里的偏好设 `data-style`；离开时移除。
  3. 点击切换。store 更新偏好、写存储、把值应用到 `<html>`（当时在外壳里才会生效）。
  4. 多标签页。另一个标签页改了选择，`storage` 事件把新值同步过来，同样只在该标签页处于外壳路由时应用。
  5. 退出登录。清除登录态的 8 个键，不清除风格偏好。
- 前端页面、交互与后端规则边界：没有后端改动。两种皮肤下调用的接口和数据处理完全相同。

| 模块/系统 | 负责 | 不负责 | 输入/输出 | 依赖 |
| --- | --- | --- | --- | --- |
| `src/uiStyle.ts` | 取值类型、存储键、合法值归一、读写存储、应用到 `<html>`、路由同步的登记。纯逻辑，不依赖组件 | 状态共享 | `Storage`、路由器、`document.documentElement` | vue-router 的类型 |
| `src/stores/uiStyle.ts` | Pinia store：当前偏好、是否枢纽、切换、按路由应用、多标签页同步 | 页面渲染、样式规则 | `uiStyle.ts` | vue、pinia |
| `index.html` 内联脚本 | 绘制前设 `data-style` | 其他任何事 | `localStorage`、`location.pathname` | 与 `uiStyle.ts` 约定同一个键、同一组合法值、同一组独立页面路径 |
| `src/styles/hub/*.css` | 枢纽的全部样式规则 | 经典样式 | `<html data-style="hub">` | Element Plus 的类名和变量名 |
| `AppLayout.vue` | 切换控件；外壳里枢纽专有的元素 | 皮肤规则本身 | store | — |
| `DashboardView.vue`、`IntakeListView.vue` | 枢纽专有的元素和状态分支（错误面板、重试、无结果提示） | 皮肤规则本身 | store | — |

- 2.1 接入约定
  1. `index.html`：在 `<head>` 里、模块脚本之前加一段普通 `<script>`，内容见 §3.3。读存储抛错时按 `hub` 处理。
  2. `src/router/index.ts:34-37`：布局路由加 `meta: { shell: true }`。路由的其他内容不动。
  3. `src/main.ts`：在 `./assets/main.css` 之后引入 `./styles/hub/index.css`；装好 Pinia 之后、`app.use(router)` 之前登记路由同步（路由器接管初始地址时就要触发一次）。
  4. store 在 `AppLayout.vue` 里用 `useUiStyleStore()` 取；页面里同样。`isHub` 是计算属性，模板里只用它判断，不直接读 `document`。

- 2.2 样式覆盖约定
  1. 枢纽规则一律以 `html[data-style='hub']` 开头。同一条选择器加上这个前缀，特指度比对应的 scoped 规则高一级，不需要 `!important`。
  2. 盖不住 Element Plus 里特指度很高或写死了取值的规则时才用 `!important`，并写清原因。枢纽里实际只有两处：菜单项与子菜单标题的左内边距（`shell.css`），用户下拉菜单小箭头的边线颜色（`shell.css`）。经典的 `AppLayout.vue:559` 照旧。
  3. Element Plus 的配色、圆角、字体优先用它自己的 CSS 变量覆盖，变量声明在 `html[data-style='hub']` 上，所以传送到 `body` 下的浮层（下拉菜单、消息提示、日期选择面板）也拿得到。Element Plus 写死颜色的地方改不了变量，只能用选择器盖；目前只有下拉框的聚焦边线（`.el-select__wrapper.is-focused` 用的是 `--el-color-primary`）。
  4. 页面里写死的颜色不改。要让它们跟随枢纽的地方，在枢纽样式里用选择器覆盖。
  5. 样式文件按范围拆分，由 `index.css` 按固定顺序引入：`base.css`（令牌、Element Plus 变量、页面底色、全局类、滚动条、加载遮罩）→ `shell.css`（侧栏、顶栏、页签、切换控件、铃铛、用户按钮、传送到 `body` 的用户下拉菜单）→ `overlays.css`（站内信抽屉、两个弹窗、消息提示）→ `dashboard.css` → `intake-list.css`。
  6. 动效 150ms、`cubic-bezier(0.2, 0, 0, 1)`，与登录页一致。`prefers-reduced-motion: reduce` 时把时长降到 0.01ms。
  7. 枢纽规则里不使用 Element Plus 内部实现细节以外的新 CSS 特性（不依赖 `:has()`、容器查询、`color-mix()`）。

- 2.3 枢纽皮肤的内容（以设计稿为准）
  1. 基础：页面底色 `#f3f6f5`（纯色，去掉现有的渐变）；`.page-card` 白底、1px 细边、12px 圆角、无阴影；`.page-header`、`.page-desc` 的文字颜色；Element Plus 组件的配色、8px 圆角、墨色焦点环。
  2. 侧栏：深色底 `#0f1a18`。品牌区改为字标（登录页的枢纽刻度标记加「WORKHUB」），去掉经典里的徽章块。菜单画成航线图：一条竖向主干，目录和页面各是一个节点，当前页的节点和连线亮青色，文字变白。子菜单的展开收起沿用 Element Plus 自带的过渡。
  3. 顶栏：与页面同色，底边一条细线。页签改为下划线式：当前页墨色下划线，关闭键常驻（只剩一个页签时不出）。右侧依次是切换控件、铃铛（线框图标，未读数是红色角标）、用户按钮（36px 胶囊，带首字头像）。
  4. 切换控件：「风格」加两个选项「经典」「枢纽」，选中的用墨色底。两种皮肤下都在铃铛左边。
  5. 浮层：站内信抽屉白底、左侧细边，未读条目不再整卡变色，只在标题前加一个红点，边框与已读条目相同；两个弹窗 440px、12px 圆角；消息提示改用墨色文字加类型色图标。
  6. 工作台：页标题「工作台」加一句说明；指标卡改为白底细边，左上角一个状态色的空心圆点，卡片底部一条按数值长短的比例线，状态说明行 12px；分段单选选中态墨色；统计表去掉竖线；时间线的节点与阶段标签同色，标签一律空心描边。
  7. 需求清单：页标题「需求清单」；筛选区的输入框和下拉 8px 圆角；表格表头灰字、行间细线、无竖线，有待办的需求行整行淡琥珀色底并在最左加一道 2px 的琥珀色竖线；状态标签空心描边；分页当前页墨色；「详情」青色，「操作」和复制图标墨色。

- 2.4 随皮肤变化的行为
  1. 工作台、需求清单加载失败。枢纽：页内错误面板，写明「工作台数据加载失败」或「需求清单加载失败」，带「重试」，不弹消息提示；工作台上一次加载的结果留在面板下方，需求清单保留筛选条件并收起表格与分页。经典：维持现在的 `ElMessage.error` 提示，不做别的。
     - 实施细化：工作台还没拿到过数据时（首次加载中，或首次加载就失败），下方的「需求统计」「阶段性实施基线」两块不显示，免得在错误面板下面出现「暂无数据」；首次加载失败时连指标区一起收起，页面上只有错误面板。错误面板留到重新拿到数据才收起，点「重试」后按钮是加载态，成功后面板消失。
  2. 加载中（实施细化）。枢纽：转圈下方多一行「加载中…」（Element Plus 的 `element-loading-text`），工作台首次加载时指标区留出 220px 高度让转圈居中。经典：不传这行文字，和现在一样只有转圈。
  3. 需求清单筛选无结果。枢纽：表格上方一行提示「没有符合当前筛选条件的需求」和「清空筛选」按钮（点了把筛选条件清空、页码回到 1 并重新加载）；没有设任何筛选条件时不出这行提示。经典：没有这一行。
  4. 修改密码、个人信息表单校验。枢纽：出错的字段下方就地提示（`role="alert"`），焦点移到第一个出错字段。修改密码的三条规则与经典的三条消息提示一一对应：旧密码必填、新密码必填且至少 8 位、两次输入的新密码一致（新密码为空时不提示「不一致」，和经典相同）。经典：维持现在的消息提示。
  5. 其余交互两种皮肤相同。

## 3. 契约与数据模型

- API/事件提供方与消费者：没有接口或事件变更。
- 新增、修改或废弃的契约及权威文件路径：只有本地的约定，权威文件是 `src/uiStyle.ts`、`index.html`、`src/styles/hub/base.css`。
- 3.1 本地存储。键 `workhub_ui_style`，值是字符串 `hub` 或 `classic`。读取时：只有 `classic` 返回经典，其余一律枢纽。写入失败（浏览器禁用存储）时本次仍生效，刷新后回到默认值。
- 3.2 `<html>` 上的属性。`data-style`，值为 `hub` 或 `classic`。布局路由及其子路由下一定存在；独立页面（`/login`、`/login/wecom`、`/oauth/authorize`、`/mcp/approvals/…`）下一定不存在。枢纽的每一条样式规则都以 `html[data-style='hub']` 为前缀，所以属性不在时页面按经典显示。
- 3.3 内联脚本（`index.html`，与 `src/uiStyle.ts` 里的常量保持一致，由测试核对）。

  ```html
  <script>
    ;(function () {
      var style = 'hub'
      try {
        if (/^\/(login(\/|$)|oauth\/authorize(\/|$)|mcp\/approvals\/)/.test(location.pathname)) return
        if (localStorage.getItem('workhub_ui_style') === 'classic') style = 'classic'
      } catch (e) {}
      document.documentElement.setAttribute('data-style', style)
    })()
  </script>
  ```

  独立页面的正则与 `src/uiStyle.ts` 的 `STANDALONE_PATH_PATTERN` 是同一份来源（测试核对）：`login` 和 `oauth\/authorize` 后面要求紧跟 `/` 或结尾，避免把 `/loginx` 这类外壳路由误判成独立页面；`mcp\/approvals\/` 因为后面一定带审批编号，要求紧跟 `/`。新增独立页面时两处一起改。

- 3.4 设计令牌（枢纽，声明在 `html[data-style='hub']`）

  | 用途 | 变量 | 值 |
  | --- | --- | --- |
  | 强调色 | `--wh-accent`、`--wh-accent-bright` | `#0f766e`、`#2dd4bf` |
  | 页面 | `--wh-canvas-bg`、`--wh-canvas-text` | `#f3f6f5`、`#13201d` |
  | 卡片 | `--wh-surface`、`--wh-card-line`、`--wh-card-radius` | `#ffffff`、`rgba(19,32,29,.12)`、`12px` |
  | 文字 | `--wh-text-1`、`--wh-text-2`、`--wh-text-3` | `#13201d`、`#2a3a36`、`#566662` |
  | 控件 | `--wh-ctl-line`、`--wh-ctl-radius` | `rgba(20,37,33,.42)`、`8px` |
  | 表格 | `--wh-grid-line`、`--wh-th-text`、`--wh-row-hover` | `rgba(19,32,29,.10)`、`#566662`、`#f3f6f5` |
  | 侧栏 | `--wh-stage`、`--wh-stage-fg`、`--wh-stage-line` | `#0f1a18`、`#edf3f1`、`rgba(237,243,241,.12)` |
  | 状态（文字与描边同色，底透明） | `--wh-tone-idle`、`-dev`、`-test`、`-rel`、`-pause`、`-warn` | `#475569`、`#1d4ed8`、`#0f766e`、`#c2410c`、`#6d28d9`、`#8a4b00` |
  | 优先级 | `--wh-prio-high`、`-mid`、`-low` | `#f56c6c`、`#e6a23c`、`#909399` |
  | 待办行 | `--wh-todo-bg`、`--wh-todo-bar`、`--wh-todo-text` | `rgba(245,158,11,.08)`、`#f59e0b`、`#9a5b00` |
  | 危险与角标 | `--wh-danger` | `#b42318` |
  | 字体与动效 | `--wh-font-display`、`--wh-dur`、`--wh-ease` | 登录页的标题字体栈、`150ms`、`cubic-bezier(0.2,0,0,1)` |

- 3.5 Element Plus 变量覆盖（枢纽，声明在 `html[data-style='hub']`）

  | 变量 | 值 | 说明 |
  | --- | --- | --- |
  | `--el-color-primary` | `#0f766e` | 主动作、链接 |
  | `--el-color-primary-light-3/5/7/8/9` | `#579f9a`、`#87bbb7`、`#b7d6d4`、`#cfe4e2`、`#e7f1f0` | 按 Element Plus 的规则与白色混合 |
  | `--el-color-primary-dark-2` | `#0c5e58` | 按下与悬停 |
  | `--el-text-color-primary`、`-regular`、`-secondary`、`-placeholder` | `#13201d`、`#2a3a36`、`#566662`、`#566662` | 文字层级 |
  | `--el-border-color`、`-light`、`-lighter`、`-extra-light` | `rgba(19,32,29,.28)` 起，逐级变淡 | 边线 |
  | `--el-fill-color-light`、`-lighter`、`-blank`、`--el-bg-color-page` | `#f3f6f5`、`#fafcfb`、`#ffffff`、`#f3f6f5` | 填充与底色 |
  | `--el-border-radius-base`、`-small` | `8px`、`6px` | 输入框、按钮、标签 |
  | `--el-box-shadow-light` | `0 16px 40px rgba(19,32,29,.12), 0 2px 8px rgba(19,32,29,.06)` | 下拉、弹窗 |
  | `--el-dialog-border-radius` | `12px` | 弹窗 |
  | `--el-mask-color` | `rgba(255,255,255,.84)` | 加载遮罩 |

  成功、警告、信息三个语义色不改，沿用 Element Plus 的默认值。危险色改成 `--wh-danger`（`#b42318`）及其 `light-3/5/7/8/9`、`dark-2`，校验出错的边线和文字、未读红点、危险按钮用同一个红（实施细化，原来写的是四个语义色都不改；Element Plus 默认的危险色 `#f56c6c` 在枢纽的白底细边里偏粉，和令牌对不上）。实现时以 2.13.6 实际用到的变量为准，上面是必须覆盖的部分。

- 幂等、并发、重试和重复执行行为：切换是幂等的；存储事件和路由切换可能连续触发，后到的值生效。
- 数据归属、关键约束、迁移及历史兼容：偏好归属浏览器，不随账号迁移。老用户没有存储值，升级后默认进入枢纽。
- 关键业务数据的来源、口径与质量边界：不涉及。
- 数据库变更：无。

## 4. 非功能约束

- 安全与权限、授权边界和测试数据处理：没有权限变化。内联脚本只读一个固定的键，读不到时用默认值，不抛错。页面验证用本机模拟接口和虚构数据，不连真实后端，不用真实账号。
- 性能、容量和时效：枢纽样式是纯 CSS 追加，切换只改一个属性，不重新加载资源。内联脚本在构建产物里是 651 字节（含注释），在绘制前执行。构建后的入口 CSS 从 612 B 变成 30,093 B，增量 29.4 KB（未压缩），在预估的 40 KB 以内。
- 失败处理、降级与补偿：存储不可用时内存里生效，刷新后回到默认的枢纽。`data-style` 缺失时页面按经典显示，这是天然的降级。枢纽下某个页面显示有问题时，用户可以自己切回经典。
- 日志、监控、告警与审计：不涉及。

## 5. 交付与回滚

- 影响系统和前后端/数据库发布顺序：只发前端。没有数据库变更，没有发布顺序依赖。
- 灰度或开关：用户级的切换控件就是回退路径，不做系统级开关。
- 数据备份与前后校验：无数据变更。发布后在浏览器里确认 `<html>` 带 `data-style`、顶栏出现切换控件。
- 回滚条件、步骤与不可逆部分：重新发布上一个前端构建即可，没有不可逆的部分。已经选了经典的浏览器不受回滚影响。
- 生效并核实后需要更新的文档：`docs/frontend-architecture.md` 新增一节（T-07）；工作台现状与迭代日志的补记内容写在 Tasks §6，入库待办。

## 6. 一致性与待确认

- Proposal 每项目标的设计承接位置：目标 1（默认枢纽）→ §2 流程 1、2 与 §3.1；目标 2（可切换、记住）→ `src/stores/uiStyle.ts`、§2.3 第 4 点；目标 3（不丢状态）→ §2 总体方案第 1、4 点，切换只改属性。
- 明确非范围是否被保持：登录页等独立页面不带 `data-style`（§3.2）；后端不改；页面自写样式不改（§2.2 第 4 点）。
- 待确认问题及影响：Q1（其余页面的跟随程度）与 Q2（偏好存哪里）见 Proposal §2.5，按建议项起草。选备选时先改规格再实施。
- 契约、ADR 及 Tasks 的关联链接：[Proposal](proposal.md) v1.0、[Tasks](tasks.md) v1.0；没有独立的契约文件和 ADR（两套皮肤并存、枢纽只追加不改经典，这个决定直接写在 §2）。

## 7. 实施中的细化（2026-12-20）

都不改变目标、范围和验收标准；第 1 到 6 项在正文相应位置已经改成实施后的说法，第 7 项只记在这里。

1. 独立页面的正则收紧（§3.3）：`login`、`oauth\/authorize` 后面要求紧跟 `/` 或结尾。
2. 站内信未读的呈现（§2.3 第 5 点）：只在标题前加红点，整卡不变色、边框不变。
3. 菜单左内边距与下拉小箭头要用 `!important`（§2.2 第 2 点、§1 假设 1）。
4. 工作台首次加载与首次失败的呈现（§2.4 第 1 点）：下方两块等内容到了再出现，首次失败时只有错误面板；错误面板留到重新拿到数据才收起。规格原来只写了「上一次的结果留在面板下方」，没有覆盖第一次就失败的情形，实现出来错误面板下面跟着「暂无数据」，自相矛盾。
5. 危险色改为令牌里的红（§3.5）。
6. 加载中加「加载中…」一行字（§2.4 第 2 点）：设计稿的加载态在枢纽下有这行字，规格漏了。
7. 键盘焦点环补齐两处：分页的页码和翻页键在枢纽下用 2px 墨色环（和页面里其它控件一致，Element Plus 默认是 1px 主色）；下拉框聚焦的边线改成墨色（Element Plus 写死了主色，输入框和日期框已经是墨色）。弹窗里定位「第一个出错输入框」的 ref 挂在 `el-form` 上：`el-dialog` 的根节点是一个 Teleport，从它的 `$el` 上拿不到元素，第一版挂在弹窗上时焦点没有移过去，验证时发现后改掉。
