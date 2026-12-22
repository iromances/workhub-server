# 数字员工数据库脱敏与受限视图

适用范围为 WorkHub 数字员工经平台 MCP 调用的 `run_readonly_query` 和数据库发现。需求编号为 `REQ-dce4da93-c877-48b5-afce-18c080749178`。本文说明代码能力，启用范围以运行实例和数据库授权为准。

## 如何判断拿到的是什么数据

查看 `list_mcp_targets` 的 `databaseTargets[].maskingStage` 和实际查询返回的 `masking.stage`。只看 `dataMasked` 无法判断原文是否离开数据库。

| 返回阶段 | JDBC 首次获取的值 | 交给模型的结果 |
| --- | --- | --- |
| `APPLICATION` | 普通只读连接可能取得原值 | 按来源列与标签识别，强制检查 JSON、备注、凭据、常见个人信息及附加规则 |
| `DATABASE_VIEW` | 专用账号仅查询审核后的视图。SQL 再检查个人展示列的掩码格式，异常值返回 `NULL` | 继续执行同一套应用脱敏。完整报文、备注、密文和摘要不在视图里 |

两种路径都保留 `result.columns`、`rows`、`truncatedByRows`、`truncatedByBytes` 和 `dataMasked`。`sql` 固定为 `[已隐藏]`。`masking.policyVersion` 提供策略版本，`masking.hiddenCells` 只统计已交付行中整格隐藏的数量，不含部分打码、JSON 内部字段或数据库已返回的空值。

掩码会保留部分可识别字符，不能用来认定客户相同。此功能不修改业务库中的存量明文、加密方案或传输配置，也不自动处理用户输入、历史对话、日志检索或附件。普通内部服务、外部 OAuth/PAT、审批回查及运维批量查询沿用原有通道。

## 身份与执行边界

1. CLI 启动时获得与员工、运行编号及本次工具令牌绑定的签名凭据。平台验证唯一 `turn`、CLI 绑定、运行状态、取消标记和租约。CLI 子进程沿用同一轮次限制。未接入 MCP 的 API 对话不增加数据库权限。
2. 仅接受 `readonly`，原有行数、字节数与超时仍生效。执行前和交付前都复核当前员工授权、业务线、环境、目标及强制规则。普通账号跨多个业务线共享时，员工须获准访问目标的全部归属范围。受限连接只对应映射中的一个业务线与环境。
3. 外部治理的强制脱敏开关不控制本通道。服务端附加正则只可加强遮蔽。无法加载或编译时拒绝查询。查询审计记录逻辑目标、轮次摘要、阶段、规则版本、计数、耗时和结果码。只有受限查询记录重建后参数化语句的指纹。禁止记录 SQL 原文、参数值、结果或驱动异常。
4. 旧共享凭据带 `turn` 的数据库查询和字典读取会被拒绝。上线前先排空旧 CLI 进程，确认员工工位未另配内部共享凭据。旧凭据若可能被留存，由管理员轮换。各实例须同步更新签发与校验密钥、映射及资源目录，避免旧实例继续提供旧路径。

## 报文、备注与保费分期字段

| 类别 | 处理方式 |
| --- | --- |
| JSON 对象、数组、数字及转义 JSON | 保留受控状态、错误码、计数和金额等诊断信息。个人字段按类别打码，秘密整体隐藏，未知文本默认隐藏。报文内的键名也要检查 |
| 备注、附言、错误描述、失败原因 | `remark`、`memo`、`fail_msg`、`error_desc` 等整格隐藏。普通文本内匹配到的手机号、长号码、邮箱及凭据继续处理 |
| 处理预算 | 单格累计 64 KiB、16 层、最多 3 次 JSON 解码、4,096 个节点。解析失败、重复键、无法识别的二进制和超限隐藏整格。按最终 UTF-8 字节数截掉完整行 |
| 保费分期 | 对照 `scf-order`、`scf-payment`、`scf-saps` 的 `@SensitiveField`、实体、DDL、`DataEncryptionJobHandler` 和相关展示字段。支持姓名、手机号、证件号、银行卡四类，覆盖经办人、法人、联系人、账户名、付款人及新旧手机号。蛇形、驼峰和大小写变体统一识别 |
| 加密衍生列 | `*_cipher`、`*_digest`、`*Hash` 和凭据整值隐藏。`*_masked` 仍按原始类别校验，不调用解密服务。上线前需与业务线当前加密字典复核差异 |

普通只读 SQL 无法为任意表达式、未知字段、编码数据及无标签自然语言提供完整的来源保证。要求敏感原文不离库的目标应当使用受限视图。新增加密字段应同步更新 `AgentSensitiveFields`、`AgentQueryMaskerTest` 和对应的数据库投影。

## 受限目标怎么接入

按目标逐个接入时，给原有逻辑目标的 `featureTags` 增加 `agent-masked-view`，并提供同名的服务端映射。两侧只配一侧会停查。未打标签且无映射的目标默认使用 `APPLICATION`。要让所有员工查询都只走视图，将 `require-views` 设为 `true`，此时可省略标签，缺映射的目标一律拒查。

下面是保费分期绑卡测试目标的配置示例。目标名称和账号供演示。配置在服务启动时绑定，密码通过部署端的环境变量提供。示例未写入运行配置。

```yaml
workhub:
  mcp:
    agent-database:
      require-views: false
      sources:
        - target-key: premium-payment-test
          business-line-code: BL000001
          environment-code: TEST
          username: wh_agent_reader
          password-env: WORKHUB_AGENT_DB_PREMIUM_PAYMENT_TEST
          policy:
            schema: agent_safe
            version: payment-v1
            views:
              - name: v_card_binding_v1
                columns: [serial_no, acct_name_masked, phone_masked, id_no_masked, card_no_masked]
                filters: [serial_no]
                order-by: [serial_no]
```

- 复用原目标的主机、端口、隧道及 `readonly` 限额。查询账号必须独立。密码变量名仅接受 `WORKHUB_AGENT_DB_` 前缀及大写字母、数字、下划线。员工数据查询使用短连接，不复用普通 JDBC 会话。
- 同一目标只能映射一次。策略和字段名严格校验，配置绑定错误可能阻止新实例启动。发布时先验证新实例再切流。受限目标缺密码、与普通账号同名、范围不符、视图失效、同名基表或授权撤销时均停止查询，不尝试普通账户。
- 视图字典取自批准清单，不读取基表结构或普通缓存。可见清单不证明视图在线。真正执行时会检查 `information_schema.TABLES` 中的对象类型，再由数据库校验权限。普通员工字典不取表列注释及枚举选项，缓存与普通 MCP 调用隔离。

## DBA 发布和验收

[保费分期视图样例](scf-views-v1.sql)提供进件客户、绑卡、客户订单和签署流程四个独立区段。各项目的 schema 和历史字段版本存在差异。按实际实例逐段核实源列、数据类型、掩码格式和流水号可见范围。业务库负责人按所属项目流程发布，WorkHub 不会自动执行 DDL。

仅以绑卡区段为例，先准备专用的、不可交互登录的定义账号，以及仅从受信来源连入的查询账号。下文以本机连接为例。核对全局权限、继承角色、例程权限及已有对象授权。定义账号只需源列读取权限，查询账号只需批准视图的读取权限。

```sql
GRANT SELECT (serial_no, acct_name_masked, phone_masked, id_no_masked, card_no_masked)
ON scf_self_payment.card_binding TO 'wh_mask_definer'@'localhost';

-- 由有权的发布人执行 scf-views-v1.sql 中的绑卡区段，再单独授权。
GRANT SELECT ON agent_safe.v_card_binding_v1 TO 'wh_agent_reader'@'localhost';
SHOW GRANTS FOR 'wh_agent_reader'@'localhost';
```

视图使用显式列和 `SQL SECURITY DEFINER`。定义者权限及执行者权限的关系见 [MySQL 视图文档](https://dev.mysql.com/doc/refman/8.4/en/create-view.html)。个人字段只取已验证的展示列，缺失或不合法时返回 `NULL`。签署流程只取固定状态和报文存在标志。需要 JSON 错误分类时，由业务方提供已批准的枚举，视图中用固定 `CASE` 输出常量，未知项返回 `OTHER`。不得放行完整报文、动态路径或原始错误文本。

1. 在隔离 MySQL 中用合成数据准备正常值、掩码列误填明文、空值、异常报文和未知状态。以专用查询账号直接用 JDBC 查看结果，确认只有批准列和掩码，基表查询被数据库拒绝。检查视图定义、授权、行范围和执行计划。
2. 使用同一目标分别检查发现、字典和查询。两个 MCP 协议的员工结果均应为 `DATABASE_VIEW`。对比原始 JDBC、最终 MCP 载荷与审计，样本原文命中应为零。核验规则变更、撤权、租约过期、视图消失和字节截断。
3. 变更时先停受影响目标的员工访问，保留强制标签或全局强制开关，切换到已验收的版本后再恢复。故障时保持拒查，撤回旧视图读取授权并排空连接。不得同时移除标签与映射导致回到 `APPLICATION`。清理废弃视图前核对其他依赖，普通运维账号保持不变。

### 本机隔离 MySQL 的只读验收用例

`AgentViewMySqlTest` 默认跳过。仅供本机隔离夹具使用，地址固定为 `127.0.0.1`。夹具管理员在 `scf_self_payment.card_binding` 预置下表两个虚构样本，创建绑卡区段视图，并按上方最小授权示例只给 `wh_mask_fixture_reader` 授该视图的读取权限。此账号不得用于业务库。

| serial_no | acct_name_masked | phone_masked | id_no_masked | card_no_masked |
| --- | --- | --- | --- | --- |
| `WH-FIXTURE-1` | `刘**` | `138****5678` | `110101********1234` | `622202******8888` |
| `WH-FIXTURE-2` | `刘三` | `13812345678` | `110101199001011234` | `6222021234568888` |

通过环境变量 `WORKHUB_AGENT_DB_FIXTURE` 提供一次性测试密码。以本机隔离端口 13306 为例，在仓库根执行 `mvn -o -pl workhub-mcp-server -Dtest=AgentViewMySqlTest -Dworkhub.test.agentMysqlPort=13306 test`。用例检查对象是视图，查询基表时得到明确的[表或列访问拒绝](https://dev.mysql.com/doc/mysql-errors/8.4/en/server-error-reference.html#error_er_tableaccess_denied_error)，直接查询视图和执行 WorkHub 生成的 SQL 都只取得受控值，第二行四个展示字段均为空。用例不建库、不写入数据，不替代对完整账号授权的人工复核。

## 受限 SQL 示例

先用 `describe_business_schema` 指定 `tables` 查看 `filterable` 与 `sortable`。支持单个视图、显式列或 `COUNT(*)`、至多 16 个用 `AND` 连接的比较、单列排序和 `LIMIT`。条件值由服务端绑定。个人展示列只供投影。通配列、联表、子查询、任意函数、自由别名、跨库及多语句均拒绝。

```sql
SELECT serial_no, phone_masked
FROM agent_safe.v_card_binding_v1
WHERE serial_no = 'DEMO-001'
LIMIT 10
```

服务端依据清单重建 SQL。对上述手机号列，数据库真正执行的投影含以下校验，误填的未掩码手机号不会送到 JDBC。

```sql
SELECT `serial_no`,
       CASE WHEN `phone_masked` REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$'
            THEN `phone_masked` END AS `phone_masked`
FROM `agent_safe`.`v_card_binding_v1`
WHERE `serial_no` = ?
LIMIT 10
```

认证失败沿用 HTTP 401。工具错误码包括 `AGENT_ACCESS_DENIED`、`MASKED_SOURCE_REQUIRED`、`QUERY_NOT_ALLOWED`、`QUERY_FAILED` 和 `MASKING_FAILED`。失败不表示业务查无记录。
