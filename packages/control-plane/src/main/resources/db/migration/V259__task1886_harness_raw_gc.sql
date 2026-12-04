-- task-1886: raw snapshot retention and GC metadata.

ALTER TABLE harness_raw_snapshots
    ADD COLUMN owner_user_id UUID,
    ADD COLUMN retain_until TIMESTAMPTZ NOT NULL DEFAULT (NOW() + INTERVAL '30 days'),
    ADD COLUMN deletion_state VARCHAR(16) NOT NULL DEFAULT 'retained',
    ADD COLUMN purged_at TIMESTAMPTZ;

ALTER TABLE harness_raw_snapshots
    ADD CONSTRAINT fk_raw_snapshots_owner
        FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_raw_snapshots_deletion_state
        CHECK (deletion_state IN ('retained', 'purged', 'blocked'));

CREATE INDEX idx_raw_snapshots_retention
    ON harness_raw_snapshots (workspace_id, retain_until)
    WHERE deletion_state = 'retained';

COMMENT ON COLUMN harness_raw_snapshots.retain_until IS
    'task-1886: earliest automatic cleanup time; force cleanup bypasses';
COMMENT ON COLUMN harness_raw_snapshots.deletion_state IS
    'task-1886: retained | purged | blocked';
