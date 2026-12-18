-- REQ-47e72fa4 v1.3：企微审批同步表记录正文与附件的同步状态，附件文件本身存 pm_attachment（业务类型 WECOM_APPROVAL_ATTACHMENT）。
-- 新增 content_status：0 待补读（还没按当前口径读过正文与附件），1 已同步，2 正文解析失败，
-- 3 有附件未同步成功（满 1 小时后重试），4 有附件重试后仍未同步（不再自动重试）。
-- 存量行（含 v1.2 只存了附件文件名的行）取默认值 0，由同步任务立即补读，不需要回填脚本。

ALTER TABLE `pm_intake_wecom_approval`
  ADD COLUMN `content_status` INT NOT NULL DEFAULT 0;
