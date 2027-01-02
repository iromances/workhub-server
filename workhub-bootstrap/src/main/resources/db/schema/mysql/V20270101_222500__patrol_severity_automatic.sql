-- REQ-8537152e v1.19。只在最新标准上追加一版，不改动条款、启停、已有编号和历史版本。
-- 目标为级别、条款编号或 VERIFY。已停用的目标在判级时转待核实。初值来自生产标准的非任务风险边界。
INSERT INTO ops_patrol_severity_standard (revision, content_json, created_by, created_at)
SELECT revision + 1, JSON_MERGE_PATCH(content_json, '{"automatic":{
  "windowMinutes":1440,
  "computedOnly":["P0-01","P0-02","P0-05","P0-06","P0-15","P1-04","P1-07","P1-10","P2-07"],
  "imminent":"P0-15",
  "improvement":"P3",
  "facts":{
    "CORE_OUTAGE_NO_ALTERNATIVE":"P0-02",
    "REPEATED_DEBIT_ONGOING":"P0-03",
    "IRREVERSIBLE_DATA_LOSS":"P0-05",
    "LARGE_LEAK_ONGOING":"P0-06",
    "FUND_LOSS":"P1",
    "ACCOUNTING_ERROR":"P1-04",
    "SENSITIVE_LEAK":"P0-06",
    "REDUNDANCY_LOST":"P1-07",
    "RECOVERY_POINT_EXCEEDED":"P1-07"
  },
  "impacts":{
    "CATASTROPHIC":{"actual":"P0-01","due":"P0-15","soon":"P1-10","later":"P2-07",
      "likelihood":{"EXTREME":"P1-10","HIGH":"P1-10","MEDIUM":"P1-10","LOW":"P2-07"}},
    "SEVERE":{"actual":"P1","due":"P1-10","soon":"P1-10","later":"P2-07",
      "likelihood":{"EXTREME":"P1-10","HIGH":"P1-10","MEDIUM":"P2-07","LOW":"P2-07"}},
    "MODERATE":{"actual":"P2","due":"P2-07","soon":"P2-07","later":"P2-07",
      "likelihood":{"EXTREME":"P2-07","HIGH":"P2-07","MEDIUM":"P2-07","LOW":"P3"}},
    "MINOR":{"actual":"P3","due":"P2-07","soon":"P2-07","later":"P3",
      "likelihood":{"EXTREME":"P2-07","HIGH":"P3","MEDIUM":"P3","LOW":"P3"}}
  }
}}'), 'system', CURRENT_TIMESTAMP(3)
FROM ops_patrol_severity_standard
ORDER BY revision DESC LIMIT 1;
