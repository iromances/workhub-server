-- REQ-e28a2785：需求管理测试团队协作与 TestHub 集成 —— AI 生成任务与两个 AI 场景。
-- 1. pm_test_generation_task：AI 出测试点、出用例的任务。任务本身不产生任何测试点或用例，人在页面上勾选确认后才落库。
-- 2. pm_test_case.origin 加索引：TestHub 桥接导入按来源编号去重。加索引不幂等，靠 Flyway 历史只执行一次。
-- 3. 两个 AI 场景 intake.test-point.generate、intake.test-case.generate：提示词只写输入和输出格式，专业经验在技能里（${skills}）；
--    各默认绑定一个公司技能（技能中心里可以改绑）。建表可重复执行；场景配置和技能引用用 NOT EXISTS 防重，重跑不改版本。
CREATE TABLE IF NOT EXISTS `pm_test_generation_task` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `intake_id` BIGINT NOT NULL,
  `task_type` VARCHAR(16) NOT NULL COMMENT 'TEST_POINT 出测试点 / TEST_CASE 出用例',
  `status` VARCHAR(16) NOT NULL COMMENT 'PENDING / RUNNING / SUCCESS / FAILED',
  `input_json` MEDIUMTEXT NULL COMMENT '发起时的输入：用了哪些测试点、找不到模块时的兜底归属',
  `skill_ids_json` VARCHAR(1000) NULL COMMENT '这次实际解析到的技能',
  `result_json` MEDIUMTEXT NULL COMMENT '模型输出',
  `error_message` VARCHAR(500) NULL,
  `confirmed_count` INT NULL COMMENT '确认采用了几条；空表示还没确认',
  `confirmed_by` VARCHAR(64) NULL,
  `confirmed_at` DATETIME NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  KEY `idx_test_generation_intake` (`intake_id`, `task_type`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE `pm_test_case` ADD INDEX `idx_test_case_origin` (`origin`);

-- intake.test-point.generate 测试点提取
SET @tpl := '你是 WorkHub 的测试点提取助手。请仅依据下面给出的需求材料提取测试点，输出必须符合 JSON Schema，不要输出 JSON 以外的内容。

你没有读取文件、执行命令或查看代码仓库的工具，不要尝试这些动作，也不要输出过程描述。材料里没有的信息不要猜；说不清、会影响测试的写进 clarifyQuestions。

怎么提取、覆盖哪些维度、写到什么粒度，以「测试技能」里的要求为准；技能为空时按通用的软件测试方法提取，不要编造需求里没有的功能。

输出说明：
- clarifyQuestions：建议向需求方澄清的问题，每条一句话；没有就给空数组。
- hiddenRisks：需求没写、但测试必须覆盖的风险（异常、边界、权限、数据、兼容等）。
- coverageSummary：一段话，说明这批测试点覆盖了什么、没覆盖什么。
- testPoints：测试点。title 一句话说清验证什么，一条只验证一个检查点；description 说明怎么验；moduleName 建议归属的模块，没有依据就给 null；requirementSource 需求出处（例如某章节），没有就给 null；sceneType 只能是 NORMAL、ABNORMAL、BOUNDARY；riskLevel 只能是 HIGH、MEDIUM、LOW。

需求标题：
${requirementTitle}

需求内容：
${requirementSummary}

澄清结论：
${clarification}

研发任务（模块、系统、涉及的表和接口）：
${workItems}

涉及的系统：
${involvedSystems}

测试技能：
${skills}';
INSERT INTO `ai_use_case_config` (
    `use_case_code`, `use_case_name`, `domain`, `description`, `provider_config_id`,
    `timeout_seconds`, `json_schema_enabled`, `schema_classpath`,
    `prompt_template`, `prompt_variables_desc`, `prompt_version`, `prompt_checksum`, `enabled`, `remark`
)
SELECT
    'intake.test-point.generate',
    '测试点提取',
    'INTAKE',
    '按需求和技能提取测试点：澄清问题、隐性风险、覆盖度摘要和测试点清单；确认后才落库',
    provider.`id`,
    120,
    1,
    NULL,
    @tpl,
    '[{"name":"requirementTitle","description":"需求标题"},{"name":"requirementSummary","description":"需求正文和结构化字段"},{"name":"clarification","description":"澄清结论"},{"name":"workItems","description":"研发任务：模块、系统、涉及的表和接口"},{"name":"involvedSystems","description":"涉及的系统"},{"name":"skills","description":"技能中心里本场景引用的技能，加上发起人临时加选的"}]',
    1,
    SHA2(@tpl, 256),
    1,
    'REQ-e28a2785 测试点提取；专业经验在技能里，提示词只写输入和输出格式'
FROM (SELECT `id` FROM `ai_provider_config` WHERE `enabled` = 1 ORDER BY `id` ASC LIMIT 1) provider
WHERE NOT EXISTS (SELECT 1 FROM `ai_use_case_config` existing WHERE existing.`use_case_code` = 'intake.test-point.generate');

-- intake.test-case.generate 用例编写
SET @tpl := '你是 WorkHub 的用例编写助手。请仅依据下面给出的需求和已确认的测试点编写测试用例，输出必须符合 JSON Schema，不要输出 JSON 以外的内容。

你没有读取文件、执行命令或查看代码仓库的工具，不要尝试这些动作，也不要输出过程描述。材料里没有的信息不要猜，也不要编造需求里没有的功能。

怎么写步骤、预期写到什么程度、优先级怎么定，以「测试技能」里的要求为准；技能为空时按通用的用例编写规范来写。

输出说明：
- cases：用例。testPointRef 填它对应的测试点编号（「已确认的测试点」里每条前面的数字），一个测试点可以对应多条用例；title 一句话说清验证什么；moduleName 建议归属的模块，没有依据就给 null；priority 只能是 P0、P1、P2、P3；caseType 只能是 FUNCTION、API、UI、PERFORMANCE、SECURITY；preconditions 前置条件；steps 每步有 action（做什么）和 expected（看到什么）；expectedResult 整条用例的预期结果；dataRequirements 需要的测试数据。
- clarifyQuestions、hiddenRisks、coverageSummary 的含义和测试点提取场景一样；这里只在有新发现时填写，没有就给空数组或 null。

需求标题：
${requirementTitle}

需求内容：
${requirementSummary}

澄清结论：
${clarification}

研发任务（模块、系统、涉及的表和接口）：
${workItems}

涉及的系统：
${involvedSystems}

已确认的测试点：
${testPoints}

测试技能：
${skills}';
INSERT INTO `ai_use_case_config` (
    `use_case_code`, `use_case_name`, `domain`, `description`, `provider_config_id`,
    `timeout_seconds`, `json_schema_enabled`, `schema_classpath`,
    `prompt_template`, `prompt_variables_desc`, `prompt_version`, `prompt_checksum`, `enabled`, `remark`
)
SELECT
    'intake.test-case.generate',
    '用例编写',
    'INTAKE',
    '按需求和已确认的测试点编写用例：分步、预期、数据要求；确认后才进用例库',
    provider.`id`,
    180,
    1,
    NULL,
    @tpl,
    '[{"name":"requirementTitle","description":"需求标题"},{"name":"requirementSummary","description":"需求正文和结构化字段"},{"name":"clarification","description":"澄清结论"},{"name":"workItems","description":"研发任务：模块、系统、涉及的表和接口"},{"name":"involvedSystems","description":"涉及的系统"},{"name":"testPoints","description":"已确认的测试点，每条前面有编号"},{"name":"skills","description":"技能中心里本场景引用的技能，加上发起人临时加选的"}]',
    1,
    SHA2(@tpl, 256),
    1,
    'REQ-e28a2785 用例编写；专业经验在技能里，提示词只写输入和输出格式'
FROM (SELECT `id` FROM `ai_provider_config` WHERE `enabled` = 1 ORDER BY `id` ASC LIMIT 1) provider
WHERE NOT EXISTS (SELECT 1 FROM `ai_use_case_config` existing WHERE existing.`use_case_code` = 'intake.test-case.generate');

-- 两个场景默认绑定的公司技能（V20261225_010200 迁入）；管理员可以在技能中心改绑
INSERT INTO `pm_skill_ref` (`skill_id`, `ref_type`, `ref_key`, `created_by`)
SELECT s.`id`, 'AI_SCENE', 'intake.test-point.generate', 'flyway-test-generation'
FROM `pm_skill` s
WHERE s.`skill_code` = 'requirement-analysis-and-test-points' AND s.`scope` = 'COMPANY'
  AND NOT EXISTS (
    SELECT 1 FROM `pm_skill_ref` r WHERE r.`skill_id` = s.`id` AND r.`ref_type` = 'AI_SCENE' AND r.`ref_key` = 'intake.test-point.generate'
  );

INSERT INTO `pm_skill_ref` (`skill_id`, `ref_type`, `ref_key`, `created_by`)
SELECT s.`id`, 'AI_SCENE', 'intake.test-case.generate', 'flyway-test-generation'
FROM `pm_skill` s
WHERE s.`skill_code` = 'test-case-writing' AND s.`scope` = 'COMPANY'
  AND NOT EXISTS (
    SELECT 1 FROM `pm_skill_ref` r WHERE r.`skill_id` = s.`id` AND r.`ref_type` = 'AI_SCENE' AND r.`ref_key` = 'intake.test-case.generate'
  );
