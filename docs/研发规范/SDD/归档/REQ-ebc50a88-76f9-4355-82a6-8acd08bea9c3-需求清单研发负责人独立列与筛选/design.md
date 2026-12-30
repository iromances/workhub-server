# Design：需求清单研发负责人独立列与筛选

[Proposal](proposal.md) · [Design](design.md) · [Tasks 与统一确认](tasks.md)

| 项目 | 内容 |
| --- | --- |
| 需求名称与编码 | 需求清单研发负责人独立列与筛选（REQ-ebc50a88-76f9-4355-82a6-8acd08bea9c3） |
| 对应 Proposal 版本 | v1.0 |
| 状态 | 草案，按需求方指示实施 |
| 当前事实核对环境、分支、时间 | 2026-12-25，`origin/main`：server `1e7b31c1`、web `a415348`，工作区源码核对 |

## 1. 现状与证据

- 列表查询链路：前端 `fetchIntakeRecords` → `GET /intake`（`IntakeController.list`，12 个 `@RequestParam`）→ `IntakeService.page(...)` 组装 `IntakeListQuery` → `IntakeMapper.count/findPage` 共用 `LIST_WHERE`。
- `LIST_WHERE` 现有条件按主表独立字段过滤，提出人用 `LOCATE(CAST(... AS BINARY))` 子串匹配（IntakeMapper.java:133）。
- `pm_intake_record.development_owner_user_name` 已是主表独立列；`IntakeSummaryResponse` 已返回 `developmentOwnerUserName`，前端行数据已带，无需新增返回字段。
- 前端筛选在 `IntakeListView.vue` 的 `filters`（238 行）与 `loadIntakeRecords`（505 行）；表格列在 4078 行起；查询控件宽度 160/180/240 混用。

## 2. 方案

- 后端：`IntakeListQuery` 在 `proposerName` 后增加 `developmentOwnerUserName` 组件；`LIST_WHERE` 增加同提出人一致的 `LOCATE` 子串条件（count/findPage 同时生效）；`IntakeService.page` 与 `IntakeController.list` 透传参数。
- 前端：
  - 列：「提出人」后加「研发负责人」列，渲染 `ownerDisplay(row)`：账号管理的研发负责人候选里按 `userName` 找 `displayName`，找不到或同名时显示账号本身；空显示 `-`。
  - 筛选：「提出人」后加「研发负责人」`el-select`（filterable、clearable），候选来自 `developmentDeveloperSelectOptions()`（账号管理），label 用 `formatDeveloperOption`（显示名（账号）），value 为账号。
  - 宽度：单值控件统一 180px；上线日期区间保持 260px。

| 模块 | 负责 | 不负责 |
| --- | --- | --- |
| `IntakeMapper` | SQL 条件 | 返回结构 |
| `IntakeService`/`IntakeController` | 参数透传与 trim | 权限（沿用 `intake:record:view`） |
| `IntakeListView.vue` | 列、下拉、宽度、显示名换算 | 候选来源（沿用账号管理接口） |

## 3. 契约与数据

- `GET /intake` 新增可选参数 `developmentOwnerUserName`（子串匹配 `development_owner_user_name`）；响应结构不变。旧客户端不传该参数，行为不变。
- 无数据库变更。

## 4. 非功能

- 权限沿用 `intake:record:view`；性能上子串匹配与提出人条件同级，列表已有分页。
- 大小写敏感与通配符字面化口径随现有 BINARY/LOCATE 写法保持。

## 5. 交付与回滚

- 后端先行（新参数可选，旧前端兼容），前端随后；回滚分别回退即可，无数据迁移。

## 6. 关键取值决策（需求方指示外的默认，可调）

1. 负责人筛选做成下拉（选账号、显示「显示名（账号）」），不做自由文本——负责人列存的是账号，下拉比猜账号可用。
2. 列显示显示名优先、账号兜底，与下拉口径一致；`-` 表示无负责人。
3. 单值控件统一 180px（原 240px 的需求名称也收窄）；日期区间保持 260px。
4. 状态列的阶段处理人小字不动。
