-- 保费分期 MySQL 8 视图样例。仅供目标库负责人审核，不纳入 WorkHub 启动迁移。
-- 四个区段可独立交付。按实例核对源 schema、已落地列、账号及 host。
-- 定义账号需预建、禁止登录并只读列出的源列。查询账号只授逐个已批准视图的 SELECT。
-- 视图须按版本新增，不在原表或普通运维账号上做任何变更。

-- 订单。进件编号须经目标方批准后开放。
CREATE DEFINER = 'wh_mask_definer'@'localhost' SQL SECURITY DEFINER VIEW agent_safe.v_application_customer_v1 AS
SELECT application_no,
       CASE WHEN name_masked REGEXP '^[一-龥A-Za-z][*]{1,32}$'
            THEN CONCAT(LEFT(name_masked, 1), '**') END AS name_masked,
       CASE WHEN mobile_masked REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$' AND CHAR_LENGTH(mobile_masked) = 11
            THEN CONCAT(LEFT(mobile_masked, 3), '****', RIGHT(mobile_masked, 4)) END AS mobile_masked,
       CASE WHEN id_card_no_masked REGEXP '^[0-9]{3,6}[*]{4,14}[0-9]{3}[0-9Xx]$'
            THEN CONCAT(LEFT(id_card_no_masked, 3), '***********', RIGHT(id_card_no_masked, 4)) END AS id_card_no_masked,
       CASE WHEN company_contact_masked REGEXP '^[一-龥A-Za-z][*]{1,32}$'
            THEN CONCAT(LEFT(company_contact_masked, 1), '**') END AS company_contact_masked,
       CASE WHEN company_contact_mobile_masked REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$' AND CHAR_LENGTH(company_contact_mobile_masked) = 11
            THEN CONCAT(LEFT(company_contact_mobile_masked, 3), '****', RIGHT(company_contact_mobile_masked, 4)) END AS company_contact_mobile_masked,
       CASE WHEN company_legal_name_masked REGEXP '^[一-龥A-Za-z][*]{1,32}$'
            THEN CONCAT(LEFT(company_legal_name_masked, 1), '**') END AS company_legal_name_masked,
       CASE WHEN company_legal_cert_no_masked REGEXP '^[0-9]{3,6}[*]{4,14}[0-9]{3}[0-9Xx]$'
            THEN CONCAT(LEFT(company_legal_cert_no_masked, 3), '***********', RIGHT(company_legal_cert_no_masked, 4)) END AS company_legal_cert_no_masked,
       CASE WHEN company_legal_mobile_masked REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$' AND CHAR_LENGTH(company_legal_mobile_masked) = 11
            THEN CONCAT(LEFT(company_legal_mobile_masked, 3), '****', RIGHT(company_legal_mobile_masked, 4)) END AS company_legal_mobile_masked
FROM scf_self_order.application_customer;

-- 绑卡。不得使用明文、密文或摘要补缺。
CREATE DEFINER = 'wh_mask_definer'@'localhost' SQL SECURITY DEFINER VIEW agent_safe.v_card_binding_v1 AS
SELECT serial_no,
       CASE WHEN acct_name_masked REGEXP '^[一-龥A-Za-z][*]{1,32}$'
            THEN CONCAT(LEFT(acct_name_masked, 1), '**') END AS acct_name_masked,
       CASE WHEN phone_masked REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$' AND CHAR_LENGTH(phone_masked) = 11
            THEN CONCAT(LEFT(phone_masked, 3), '****', RIGHT(phone_masked, 4)) END AS phone_masked,
       CASE WHEN id_no_masked REGEXP '^[0-9]{3,6}[*]{4,14}[0-9]{3}[0-9Xx]$'
            THEN CONCAT(LEFT(id_no_masked, 3), '***********', RIGHT(id_no_masked, 4)) END AS id_no_masked,
       CASE WHEN card_no_masked REGEXP '^[0-9]{0,6}[*]{4,15}[0-9]{4}$'
            THEN CONCAT('************', RIGHT(card_no_masked, 4)) END AS card_no_masked
FROM scf_self_payment.card_binding;

-- 客户订单。金额和日期须经目标方审核，摘要、原始错误信息与自由备注均不返回。
CREATE DEFINER = 'wh_mask_definer'@'localhost' SQL SECURITY DEFINER VIEW agent_safe.v_customer_order_v1 AS
SELECT order_no, trans_amount, order_time,
       CASE WHEN customer_name_masked REGEXP '^[一-龥A-Za-z][*]{1,32}$'
            THEN CONCAT(LEFT(customer_name_masked, 1), '**') END AS customer_name_masked
FROM scf_self_saps.customer_order;

-- 签署流程。仅按固定枚举返回诊断状态和报文是否存在，未知状态不回显，报文内容一律不离库。
CREATE DEFINER = 'wh_mask_definer'@'localhost' SQL SECURITY DEFINER VIEW agent_safe.v_contract_process_record_v1 AS
SELECT contract_process_id,
       CASE step WHEN 'start' THEN 'start' WHEN 'callback' THEN 'callback' ELSE 'OTHER' END AS step,
       CASE deal_status WHEN 'SUCCESS' THEN 'SUCCESS' WHEN 'FAIL' THEN 'FAIL'
            WHEN 'PROCESSING' THEN 'PROCESSING' WHEN 'NO_PROCESS' THEN 'NO_PROCESS' ELSE 'OTHER' END AS deal_status,
       CASE WHEN req_json IS NULL OR CHAR_LENGTH(req_json) = 0 THEN 0 ELSE 1 END AS request_present,
       CASE WHEN resp_json IS NULL OR CHAR_LENGTH(resp_json) = 0 THEN 0 ELSE 1 END AS response_present
FROM scf_self_order.contract_process_record;
