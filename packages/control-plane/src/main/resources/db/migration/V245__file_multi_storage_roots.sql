-- FILE-002: logical files may be stored in more than one local physical root.
-- Existing rows are assigned to the stable default root. The physical bytes are
-- not moved by this migration; root moves are performed by the file service.
ALTER TABLE blob_objects
    ADD COLUMN storage_root_id VARCHAR(64) NOT NULL DEFAULT 'default';

ALTER TABLE blob_objects
    ADD CONSTRAINT ck_blob_objects_storage_root_id CHECK (
        storage_root_id ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'
    );

ALTER TABLE blob_objects
    DROP CONSTRAINT uq_blob_objects_backend_key;

ALTER TABLE blob_objects
    ADD CONSTRAINT uq_blob_objects_root_key UNIQUE (storage_root_id, storage_key);

CREATE INDEX idx_blob_objects_root_status
    ON blob_objects (storage_root_id, status, created_at);

COMMENT ON COLUMN blob_objects.storage_root_id IS
    'Instance-local stable root id; storage_key is relative to this root';
