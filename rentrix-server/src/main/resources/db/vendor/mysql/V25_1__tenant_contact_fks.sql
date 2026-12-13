-- =============================================================================
-- MySQL only (D-10): MySQL parses but ignores the column-level REFERENCES of
-- V25's ALTER TABLE ... ADD COLUMN, so the link_refused_by FK is added here.
-- =============================================================================
ALTER TABLE tenancies ADD CONSTRAINT fk_tenancies_link_refused_by FOREIGN KEY (link_refused_by) REFERENCES users (id);
