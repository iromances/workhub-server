-- 向已存在的工作台正式规格追加本轮确认记录，升级前正文按摘要留存。
CREATE TEMPORARY TABLE workhub_layout_notes (path TEXT NOT NULL, addition TEXT NOT NULL);
INSERT INTO workhub_layout_notes (path, addition) VALUES
('docs/业务线/BL000012-工作台/现状.md', '

## 2026-11-29 业务线目录与内置规范

工作台编码为 `BL000000`。所有 GitLab 检出位于 `workhub-cache/repos/<组>/<子组>/<项目>`。需求附件导出到 `workhub-cache/docs/<业务线编码>-<名称>/需求/<需求编号>-<名称>/原始材料/`。工作台生成并持久保存缺失的需求编号，沿用已有编号。工作台正式文档从数据库恢复，协作业务线正式文档在 agents-playbook。需求用例与验证证据随需求归档，模块回归用例按模块存放。独立 JAR 内置 AGENTS.md 和研发规范。
'),
('docs/业务线/BL000012-工作台/迭代日志.md', '

## 2026-11-29 业务线目录与内置规范

已确认并实现业务线目录统一、工作台编码迁移、缺号自动编号及规范随包读取。部署升级时迁移正式文档路径并重建本机缓存。验证覆盖数据库路径与字节、重复导出和 JAR 资源。部署状态以具体实例为准。
'),
('docs/业务线/BL000012-工作台/需求迭代/REQ-03bc3394-b120-4e0c-9124-acf929d7ad90-Windows原生运行与跨平台JAR部署/proposal.md', '

## 2026-11-29 业务线目录与内置规范

本轮范围为 workhub-server 的配置、代码、归档指引及部署验证。业务线统一使用“业务线/需求/编号-名称”，工作台使用 BL000000。所有 GitLab 仓库保留命名空间。仅部署 JAR 也能读取 WorkHub 研发规范。
'),
('docs/业务线/BL000012-工作台/需求迭代/REQ-03bc3394-b120-4e0c-9124-acf929d7ad90-Windows原生运行与跨平台JAR部署/design.md', '

## 2026-11-29 业务线目录与内置规范

材料、工作台文档和 GitLab 检出分别定位到需求的原始材料目录、workhub-cache/docs 和 workhub-cache/repos。缺号使用持久化 REQ-UUIDv4。升级按旧逻辑路径和内容摘要迁移文档，复用已有编号，携带归属标记的旧材料按需求复制。数据库和原文件用于恢复。需求级用例与执行证据随需求，模块级用例按模块保留。
'),
('docs/业务线/BL000012-工作台/需求迭代/REQ-03bc3394-b120-4e0c-9124-acf929d7ad90-Windows原生运行与跨平台JAR部署/tasks.md', '

## 2026-11-29 业务线目录与内置规范

用户于 2026-11-29 确认本轮规格。实施范围包括统一目录、材料导出、历史编码和归档路径迁移、包内规范及 MCP 读取。验收项目包括隔离 MySQL 编码升级、缺号持久化、历史文档完整性和 JAR 读取。保留原材料和归档字节用于复核。
');
START TRANSACTION;
INSERT INTO pm_workhub_document (path_key, relative_path, content_sha256, body)
SELECT SHA2(previous_path, 256), previous_path, content_sha256, body FROM (
    SELECT CONCAT(LEFT(n.path, CHAR_LENGTH(n.path) - CHAR_LENGTH(SUBSTRING_INDEX(n.path, '/', -1))),
                  '历史版本/', d.content_sha256, '/', SUBSTRING_INDEX(n.path, '/', -1)) AS previous_path,
           d.content_sha256, d.body
    FROM workhub_layout_notes n JOIN pm_workhub_document d ON d.path_key = SHA2(n.path, 256)
    WHERE LOCATE('## 2026-11-29 业务线目录与内置规范', CONVERT(d.body USING utf8mb4)) = 0
) originals
ON DUPLICATE KEY UPDATE path_key = pm_workhub_document.path_key;

UPDATE pm_workhub_document d JOIN workhub_layout_notes n ON d.path_key = SHA2(n.path, 256)
SET d.content_sha256 = SHA2(CONCAT(REPLACE(REPLACE(CONVERT(d.body USING utf8mb4), '](需求迭代/REQ-', '](需求/REQ-'), '](<需求迭代/REQ-', '](<需求/REQ-'), n.addition), 256),
    d.body = CONCAT(REPLACE(REPLACE(CONVERT(d.body USING utf8mb4), '](需求迭代/REQ-', '](需求/REQ-'), '](<需求迭代/REQ-', '](<需求/REQ-'), n.addition)
WHERE LOCATE('## 2026-11-29 业务线目录与内置规范', CONVERT(d.body USING utf8mb4)) = 0;
COMMIT;
DROP TEMPORARY TABLE workhub_layout_notes;
