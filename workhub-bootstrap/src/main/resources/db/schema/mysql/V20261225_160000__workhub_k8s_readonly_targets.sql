-- REQ-78c9b901 v1.1：K8s 只读诊断的集群与目标。只建表，不写数据，不授予任何角色新权限。
-- 集群保存 API 入口与只读身份；目标把一个命名空间里登记的工作负载绑定到业务线和环境。
CREATE TABLE `mcp_k8s_cluster` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `name` VARCHAR(128) NOT NULL,
  `api_base_url` VARCHAR(512) NOT NULL,
  `ca_cert_pem` TEXT NULL,
  `token_encrypted` TEXT NOT NULL,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `remark` VARCHAR(255) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mcp_k8s_cluster_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `mcp_k8s_target` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `target_key` VARCHAR(128) NOT NULL,
  `cluster_id` BIGINT NOT NULL,
  `name` VARCHAR(128) NOT NULL,
  `environment_code` VARCHAR(64) NOT NULL,
  `namespace` VARCHAR(128) NOT NULL,
  `workloads_json` TEXT NULL,
  `profiles_json` TEXT NULL,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `remark` VARCHAR(255) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mcp_k8s_target_key` (`target_key`),
  KEY `idx_mcp_k8s_target_cluster_namespace` (`cluster_id`, `namespace`),
  KEY `idx_mcp_k8s_target_environment` (`environment_code`, `enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `mcp_k8s_target_business_line` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `target_id` BIGINT NOT NULL,
  `business_line_code` VARCHAR(128) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mcp_k8s_target_business_line` (`target_id`, `business_line_code`),
  KEY `idx_mcp_k8s_target_business_line_code` (`business_line_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
