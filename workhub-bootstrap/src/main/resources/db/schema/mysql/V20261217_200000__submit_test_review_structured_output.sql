-- REQ-2c66af44 T-13：intake.submit-test.review（提测 AI 审核）在 CLI 通道一直不可用——
-- ① 场景关闭了结构化输出（json_schema_enabled = 0），网关不传输出 schema，模型自由作答，调用方按 JSON 解析必然失败；
-- ② 提示词要求「基于代码差异」却不给真实差异、也不让读仓库，模型转去尝试查看工作目录，结论变成过程描述。
-- 这里打开结构化输出，并把审核方式明确为「只依据给定材料，不读文件、不执行命令」。可重复执行。
UPDATE ai_use_case_config
SET json_schema_enabled = 1
WHERE use_case_code = 'intake.submit-test.review'
  AND is_delete = 0
  AND json_schema_enabled = 0;

-- intake.submit-test.review v3
SET @tpl := '你是 WorkHub 的提测审核助手。
当前需求准备提交测试。请仅依据下面给出的材料做提测前审核，输出必须符合 JSON Schema。

审核方式：你没有读取文件、执行命令或查看代码仓库的工具，不要尝试这些动作，也不要输出过程描述。材料不足以判断时，在 findings 里如实写明缺少哪项证据并据此定级；「改动差异摘要」是提交方登记的交付信息，不是真实 diff。

审核要求：
1. findings 逐条列出发现的缺陷或风险：title=问题标题、severity=HIGH/MEDIUM/LOW、description=问题描述与位置、evidence=依据（文件/提交/验证记录）。没有缺陷时返回空数组，不要为了凑数制造问题。
2. conclusion=PASS 表示可以提测；存在 HIGH 或 MEDIUM 缺陷时 conclusion=FAIL；仅 LOW 时 conclusion=PASS_WITH_NOTES。
3. summary 概括审核结论与依据。只输出事实，不猜测未提供的信息。

研发分支：
${developmentBranch}

改动差异摘要：
${diffSummary}

验证证据：
${verificationEvidence}

需求信息：
${intakeInfo}

任务拆解：
${workItems}';
UPDATE ai_use_case_config
SET prompt_template = @tpl,
    prompt_checksum = SHA2(@tpl, 256),
    prompt_version = prompt_version + 1,
    modify_time = CURRENT_TIMESTAMP,
    modify_by = 'flyway-submit-test-review'
WHERE use_case_code = 'intake.submit-test.review'
  AND is_delete = 0
  AND (prompt_checksum IS NULL OR prompt_checksum <> SHA2(@tpl, 256));
