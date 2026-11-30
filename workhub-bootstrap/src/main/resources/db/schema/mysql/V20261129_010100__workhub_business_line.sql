-- 仅重编号已确认为工作台的记录。目录迁移由启动时的文档事务接续。
DELIMITER //
CREATE PROCEDURE workhub_rename_platform_line()
migration: BEGIN
    DECLARE finished BOOLEAN DEFAULT FALSE;
    DECLARE target_table VARCHAR(64);
    DECLARE line_tables CURSOR FOR
        SELECT c.table_name FROM information_schema.columns c
        JOIN information_schema.tables t USING (table_schema, table_name)
        WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE'
          AND c.column_name = 'business_line_code'
          AND c.table_name REGEXP '^(pm|ops|sys|pay|mcp|func)_[a-z0-9_]+$'
        ORDER BY c.table_name;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET finished = TRUE;
    DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;

    IF NOT EXISTS (SELECT 1 FROM pm_business_line WHERE business_line_code = 'BL000012' AND business_line_name = '工作台') THEN
        LEAVE migration;
    END IF;
    IF EXISTS (SELECT 1 FROM pm_business_line WHERE business_line_code = 'BL000000') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'WorkHub business line BL000000 already exists';
    END IF;
    START TRANSACTION;
    OPEN line_tables;
    update_tables: LOOP
        FETCH line_tables INTO target_table;
        IF finished THEN LEAVE update_tables; END IF;
        SET @rename_line = CONCAT('UPDATE `', target_table, '` SET business_line_code = ''BL000000'' WHERE business_line_code = ''BL000012''');
        PREPARE change_line FROM @rename_line;
        EXECUTE change_line;
        DEALLOCATE PREPARE change_line;
    END LOOP;
    CLOSE line_tables;
    -- 存量任务配置与新建任务使用同一授权编码，不改写历史运行快照。
    UPDATE pm_agent_definition SET configuration_json =
        REGEXP_REPLACE(configuration_json, '"businessLineCode"[[:space:]]*:[[:space:]]*"BL000012"', '"businessLineCode":"BL000000"')
        WHERE configuration_json LIKE '%BL000012%';
    UPDATE pm_agent_task SET specification_json =
        REGEXP_REPLACE(specification_json, '"businessLineCode"[[:space:]]*:[[:space:]]*"BL000012"', '"businessLineCode":"BL000000"')
        WHERE specification_json LIKE '%BL000012%';
    COMMIT;
END//
DELIMITER ;
CALL workhub_rename_platform_line();
DROP PROCEDURE workhub_rename_platform_line;
