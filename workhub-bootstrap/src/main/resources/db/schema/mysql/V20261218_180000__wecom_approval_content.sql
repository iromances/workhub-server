-- REQ-47e72fa4 v1.2：企微审批同步表保存单据正文，MCP 读需求回退时可以直接读到未收录单据的内容
-- 给 pm_intake_wecom_approval 加一列 content_json：同步任务读企微详情后解析保存的 JSON，
-- 含提单部门、表单字段、审批意见、流程备注和附件文件名；不含素材标识、企业标识、应用密钥和附件文件内容。
-- 存量行为 NULL，由同步任务的状态跟进每天补读一次直到补上，不需要回填脚本。

ALTER TABLE `pm_intake_wecom_approval`
  ADD COLUMN `content_json` MEDIUMTEXT NULL;
