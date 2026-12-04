-- task-1839: large harness bodies live in CP blob storage, not PostgreSQL.
--
-- content_text remains a bounded projection for FTS and quick reads.
--- raw_file_id points at the full body in files/blob_objects when the source
--- event exceeds its inline projection budget.

ALTER TABLE harness_events
    ADD COLUMN raw_file_id UUID;

ALTER TABLE harness_events
    ADD CONSTRAINT fk_harness_events_raw_file
        FOREIGN KEY (raw_file_id) REFERENCES files (id) ON DELETE SET NULL;

CREATE INDEX idx_harness_events_raw_file
    ON harness_events (raw_file_id)
    WHERE raw_file_id IS NOT NULL;

COMMENT ON COLUMN harness_events.raw_file_id IS
    'task-1839: full body in files/blob_objects; content_text is a bounded preview';
