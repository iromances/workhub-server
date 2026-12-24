package cn.aslight.workhub.model.intake;

import java.time.LocalDate;

/**
 * 新建或重新提交需求单时填的内容（REQ-d4ba7da5，Design 3.2）。校验在服务里按需求类型做：
 * 研发需求的必填项是类型、名称、简介、子公司、业务线、开发负责人；数据提取/运维把简介换成需求描述，另可填是否属 ETC 业务。
 * 质量负责人、预估时间、预估工时、备注都是可选。
 */
public record IntakeRequestForm(String requirementType,
                                String title,
                                String summary,
                                String subsidiary,
                                String businessLineCode,
                                String devOwnerUserName,
                                String qualityOwnerUserName,
                                LocalDate expectedDate,
                                String estimatedEffort,
                                Boolean etcBusiness,
                                String remark) {
}
