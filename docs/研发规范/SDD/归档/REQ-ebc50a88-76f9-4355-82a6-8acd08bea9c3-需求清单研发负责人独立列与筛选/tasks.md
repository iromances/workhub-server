# Tasks：需求清单研发负责人独立列与筛选

[Proposal](proposal.md) · [Design](design.md) · [Tasks 与统一确认](tasks.md)

## 1. 元信息

- 需求名称与编码：REQ-ebc50a88-76f9-4355-82a6-8acd08bea9c3
- 涉及仓库与功能域：`workhub-server` 需求列表查询；`workhub-web` 需求清单页
- 研发分支：`fix/intake-list-owner-column-ebc50a88`（两仓库，基于各自 `origin/main`）
- Proposal/Design 版本：v1.0
- 任务计划状态：需求方 2026-12-25 口述三项并要求在 main 上继续修改；Design §6 的默认取值随实施说明回执，可再调

## 2. 任务

| 任务 | 交付物 | 对应验收 | 状态 |
| --- | --- | --- | --- |
| T-01 | 后端查询条件（Query/Service/Controller/Mapper） | AC-02、03、05 | 已完成 |
| T-02 | 前端列、筛选、宽度 | AC-01、02、04 | 已完成 |
| T-03 | 后端测试（Service 透传 + Mapper H2 组合过滤） | AC-03、05 | 已完成 |
| T-04 | 前端测试（源码断言列与筛选、宽度统一） | AC-01、04 | 已完成 |
| T-05 | 全量回归、构建、归档与合入 main | — | 已完成 |

## 3. 验证方式（计划）

- 后端：`mvn -pl workhub-service -am test -Dtest='IntakeServiceListFilterTest,IntakeMapperPaginationTest'`。
- 前端：`node --test tests/*.test.mjs` 全量、`vue-tsc`、`vite build`。
- 页面联调待部署后进行。

## 4. 覆盖与确认

- AC-01→T-02/T-04；AC-02→T-01/T-02；AC-03→T-01/T-03；AC-04→T-02/T-04；AC-05→T-03 回归。
- 完整规格确认：需求方口述即为范围确认；实施结果与证据见下方验证记录。

## 5. 验证记录（2026-12-25 实施完成）

交付分支 `fix/intake-list-owner-column-ebc50a88`（两仓库同名，基于各自 origin/main）。后端 feat 与 docs、前端 feat 各一枚提交，合入 main 时为 merge 提交。

| 任务 | 结果 |
| --- | --- |
| T-01 后端查询条件 | 完成。`IntakeListQuery` 在提出人后增加 `developmentOwnerUserName`；`LIST_WHERE` 子串匹配（与提出人同口径）；Controller/Service 透传 |
| T-02 前端 | 完成。提出人后新增「研发负责人」列（显示名优先，空显示 `-`）；「研发负责人」下拉筛选（账号管理候选，显示名（账号））；单值控件统一 180px |
| T-03 后端测试 | `mvn -pl workhub-service -am test -Dtest='IntakeServiceListFilterTest,IntakeMapperPaginationTest,IntakeServiceTest,IntakeStageHandlerIntegrationTest'`：86 项通过（13/9/55/9），0 失败。含负责人命中、未命中、不传条件行为不变 |
| T-04 前端测试 | 新增 `tests/intake-list-owner.test.mjs` 3 项（列位置与显示、筛选与提交参数、宽度统一）；全量 `node --test tests/*.test.mjs` 348 项通过 |
| T-05 构建 | `vue-tsc`、`tsc`、`vite build` 通过 |

未执行项与剩余风险：浏览器页面联调待部署后进行；显示名换算依赖账号管理的研发负责人候选列表，负责人不在候选里时列显示账号本身。

### 现状与迭代记录草案

2026-12-25，需求清单在「提出人」后新增「研发负责人」列；查询表单新增「研发负责人」下拉（后端 `GET /intake` 新增可选参数 `developmentOwnerUserName`，按主表 `development_owner_user_name` 子串匹配）；查询单值控件宽度统一 180px。需求状态列的阶段处理人小字保留。前后端完成本地开发与测试，页面联调待部署后进行。
