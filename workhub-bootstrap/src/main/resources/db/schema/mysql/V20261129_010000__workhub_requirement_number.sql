CREATE TABLE pm_workhub_requirement_number (
    intake_id BIGINT PRIMARY KEY,
    requirement_code VARCHAR(64) NOT NULL UNIQUE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
