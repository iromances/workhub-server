ALTER TABLE pm_collab_change ADD COLUMN before_summary VARCHAR(500);
CREATE INDEX idx_finding_occurrence ON pm_collab_finding_link(occurrence_hash,verified,created_at);
