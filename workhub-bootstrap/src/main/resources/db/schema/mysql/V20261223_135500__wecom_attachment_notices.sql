-- 企微原单明确超限的附件只保存序号、展示文件名和原因。存量需求没有说明，保持 NULL。
ALTER TABLE `pm_intake_record`
  ADD COLUMN `wecom_attachment_notices_json` MEDIUMTEXT NULL COMMENT '企微审批收录时未下载的超限附件说明';
