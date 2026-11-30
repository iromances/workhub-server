CREATE TABLE pm_workhub_document (
    path_key CHAR(64) CHARACTER SET ascii PRIMARY KEY,
    relative_path TEXT NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
    body LONGBLOB NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 跨实例串行更新输入版本、正式文档及共用索引。
CREATE TABLE pm_workhub_document_lock (id INT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO pm_workhub_document_lock (id) VALUES (1);
