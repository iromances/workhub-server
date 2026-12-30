# 预警回执 48 GiB 存量迁移和回退

适用 MySQL 8.0.13+ InnoDB。演练环境是 MySQL 8.4.1。本文是维护方案，尚未在业务库执行。SQL 位于 db/recovery，不会被 Flyway 自动执行。每个阶段需要单独核对结果，禁止整目录直接执行。长期只有一张回执表。

## 1. 发布和准入

- 首次发布的 Flyway 迁移只转换空表，包含旧记录时不做大表 DDL。应用读写复用原来的 11 列，切换前后均可运行。原表的行只追加。若存在其他改写或清理程序，先停止它们。所有实例升级后再切换。
- 冻结各实例的 OPS_ELK_ALERT_RECEIPT_CLEANUP 自动调度和手工清理，确认无在途任务。迁移前旧表运行常规维护会安全报未分区。原有逐条删除版本不可并行部署。OPS_ELK_ALERT_COLLECT 和 OPS_ELK_ALERT_RESUME 此时照常运行，巡检全程保留。
- 在专用维护连接确认 DATABASE()、版本、源表建表语句、所有列及索引、无外键或冲突触发器、源表单表独立表空间、innodb_file_per_table=1、ROW binlog、备份及可恢复性。确认 _next、_prior、wh_receipt_move_* 和 wh_receipt_mirror_ai 均不存在。确认调度账号具备本表 ALTER、DROP、INSERT、UPDATE、SELECT 及进度表行锁权限，连接池至少能同时提供维护和业务连接，所有写入同一主库，应用与数据库 UTC 时钟一致。跨主写入不适用单机命名锁。
- **先核容量**。原表约 48.81 GiB，历史样本的 7 天正文约 15.4 GiB。还要容纳延迟写入的整窗、保护窗口、索引、碎片、临时文件、双写及回填 binlog、撤回增量和迁移期间新增。不能把 15.4 GiB 当作所需总余量。按抽样后的实际页大小和清单估算，在测试环境量测放大比例。分别确认数据盘、临时目录及日志盘有余量，空间不足先扩容，严禁原地对非空旧表执行 PARTITION BY 或删除旧表文件。
- 记录基线。监测采集成功率与延迟、续读进度、巡检队列延迟、数据库 I/O、长事务、锁等待、剩余空间、binlog 与复制延迟。有采集失败、显著延迟、锁排队或空间告警时暂停回填。若由双写引起，撤销镜像并重新对账。

## 2. 影子表与增量

1. 依次执行 [01_shadow.sql](01_shadow.sql) 的建空表和初始化语句，核对 SHOW CREATE TABLE、partition_date 默认值、主键及唯一索引，日分区从 UTC 今天减七天覆盖至下个自然月最后一天，分区数等于 DATEDIFF(@receipt_last,@receipt_first)+1。首分区还接收更早的保护窗口。迁移跨月须提前为 _next 补足日期。不要在未分区的影子表上启用镜像。
2. [02_mirror.sql](02_mirror.sql) 记录原进度同结束时间的所有窗口，再给旧表安装 AFTER INSERT 触发器。新写入与影子页同一事务，任意一侧失败会回滚本页，巡检依赖的新事件也会延迟。确认安装后新页在两边同时可见且正文、页号、哈希一致。不要改写事件表或进度表。
3. 在固定维护连接执行 [03_batch.sql](03_batch.sql) 的初始化段，保存 @cutoff、@stop_id 两个固定值，然后手动触发维护任务参数 `manifest`。此模式兼容旧表，输出每范围 current、protected、conservative 和完成总数，不打印正文。@cutoff 不能晚于清单的 cutoffUtc。缺失完成标志、范围数不符或读失败时禁止按不完整清单缩减迁移范围。
4. 对每个范围把清单中的 current 及全部 protected 窗口加入 wh_receipt_move_keep。确认已覆盖最新完成、最近可核验和待续读窗口。只有完整核对且 conservative=false 才可把对应 protect_scope 改为 0。保守范围默认保留全部已完成窗口，未知范围保留全部页，需将这些额外数据计入容量。以下为绑定参数样例，禁止把示例占位值写入库。

```sql
INSERT INTO wh_receipt_move_keep(scope_id, window_id)
VALUES (:scope_id, :window_id)
ON DUPLICATE KEY UPDATE window_id=wh_receipt_move_keep.window_id;

UPDATE wh_receipt_move_scope SET protect_scope=0
WHERE scope_id=:verified_scope_id AND protect_scope=1;
```

## 3. 分批回填

- 使用已批准的批处理工具逐段循环执行 03_batch.sql。A 轮按源主键有序扫描元数据，每批 500 行，只要窗口内任一页的写入时间或结束时间在保留期内就选入整个窗口。B 轮重新从头读取，每批 20 行起步，按整窗清单补缺，逐批核对 11 列。只在上一批校验通过后保存游标和推进，批间建议先间隔 200 毫秒并按负载调整。禁止整表单事务。每轮末尾 @batch_end 为空即停止。
- UUID 主键没有时间顺序。@stop_id 仅用于限定扫描终点，新行无论主键位置均由镜像接收。连接断开时按原截止点和检查点恢复。断开过镜像或不能证明连续性时，重新建立镜像并重跑 A、B 两轮。读写冲突要复查两侧原始行，不允许覆盖影子表或用 INSERT IGNORE 掩盖差异。
- 切换前重跑 manifest 并补入新保护窗口，重新核对保留清单和已搬窗口。复核新表按 window_id 分组的 COUNT(*)、COUNT(DISTINCT page_number)、MIN/MAX(page_number)、COUNT(DISTINCT partition_date)、MIN/MAX(to_time) 及末页标志。页号重复、跨分区同窗、同窗结束时间不一致、原有完整链变坏均阻断切换。对已有异常链要求与旧表逐页完全一致。尤其核对当前窗口、同 to_time 续读前身和最新可核验链。不得用源表总行数等于新表总行数作为验收条件。
- 大规模比对放在停写之前，记录已核验的元数据和增量。切换时仅复核在途窗口及余下增量。影子表和原表均须另有备份，禁止把临时表当作唯一备份。

## 4. 短暂停写和原子切换

在低峰窗口，所有实例暂停 OPS_ELK_ALERT_COLLECT、OPS_ELK_ALERT_RESUME 和手工采集入口，等待已有采集事务提交和租约释放。巡检仍可处理已入库事件，新事件可能短暂延后。确保各范围没有写入者，核对新增页及续读位置。核验查询持有的长事务可能阻塞切表，锁等待超过 2 秒即停止，不杀业务会话。

```sql
SET SESSION lock_wait_timeout = 2;
DROP TRIGGER wh_receipt_mirror_ai;
RENAME TABLE ops_system_alert_collection_page TO ops_system_alert_collection_page_prior,
             ops_system_alert_collection_page_next TO ops_system_alert_collection_page;
```

两条 DDL 各自提交。若撤触发器后改名失败，原表仍为权威表，恢复写入前按下节处理镜像缺口。改名后先查分区边界及在途页，手动运行 `extend`、`preview`，再恢复两项采集。验证普通游标续读、PIT 失效重开、事件增量、巡检信号和核验哈希。回退观察期内仍关闭分区回收，不能让回收任务干扰回退对账。

## 5. 回退与释放空间

- **切换前**。源表权威。若双写影响采集，先在短锁等待下移除镜像触发器并确认采集恢复。再次上线先补镜像缺口，重新跑两轮并逐批比对。
- **已切换且尚未写入**。保持停写，确认原表仍在且无触发器，执行下面的一条反向改名。
- **已切换并有新增**。先暂停所有采集入口、等待在途提交。按新表复合主键 (id,partition_date) 分批比对 _prior，使用原 11 列清单将缺失页补回 _prior。按 id 和 (window_id,page_number) 双重核验，遇冲突停止，不覆盖。逐批比较全部字段和正文，确认所有当前窗口及进度对应的分页均已补齐后才能反向改名。绝不能回拨进度表或直接换回落后的旧表。
- **旧表已退役**。无法直接反向改名。使用验证过的备份与增量恢复到隔离库，按相同规则追平、校验和切换。

```sql
RENAME TABLE ops_system_alert_collection_page TO ops_system_alert_collection_page_next,
             ops_system_alert_collection_page_prior TO ops_system_alert_collection_page;
```

观察通过、备份可恢复、旧表无访问且另行批准后，再单独退役 _prior 和两张 wh_receipt_move_* 辅助表。只有此时旧独立表空间才能归还操作系统。比较文件系统可用空间、分区表文件总占用和日志增量记录净回收值。恢复 OPS_ELK_ALERT_RECEIPT_CLEANUP 自动调度，检查首次日常回收。确认没有遗留的临时触发器，再关闭维护连接。

## 6. 运行规则

默认每天调度器本地时间 03:17:30 运行，UTC 划分日期。正常跨月一次 ALTER 新增下一个完整自然月的日分区。补建失败则终止回收，及时告警并重试 extend，分区耗尽会导致写入失败。监测覆盖终点，少于 7 天必须处理。回收只处理完整过期日，每轮最多三个分区，常态为 7 至 8 天加保护数据。待续读分区、无法证明安全的历史链会延期，需排查积压。应用写入只使用固定窗口结束时间，外部直接写历史分区不受进度行锁保护，禁止与维护并行。除了本任务，其他表结构操作也须避开维护窗口。
