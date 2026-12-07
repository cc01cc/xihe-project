-- task-1912: durable, revertible records of guard-surface advice that was APPLIED.
--
-- WHY THIS TABLE EXISTS
--   The card splits the guard into two outcomes: advice (always) and apply (only with an explicit
--   grant). Advice is settled on the delivery row; apply is a product fact that must be readable
--   after the delivery is long gone and must be reversible without rewriting history. A delivery
--   result_ref is capped at 200 characters and is a settlement token, not an audit document, so it
--   cannot carry before/after. This table is that document: exactly one row per applied delivery,
--   carrying the surface, the before/after documents, the grant provenance and the revert mark.
--
-- WHY ONE ROW PER DELIVERY (AND NOT PER RUN)
--   A run assembles once, but several advisors may subscribe to the same assembled event. Each
--   delivery is one advisor's independent decision with its own grant check, so the delivery id is
--   the natural identity and the unique constraint is what makes a replay of the same delivery
--   idempotent (the settlement path already guarantees one attempt).
--
-- WHY REVERT IS A MARK AND NOT A DELETE
--   The card requires a revertible apply path. Deleting the row would erase who applied what and
--   make "was this reverted" unanswerable after the fact. status + reverted_at keep both facts;
--   readers filter on status = 'applied' for the effective set.
--
-- NARROWING-ONLY IS ENFORCED IN CODE, NOT HERE
--   The before/after relationship (subset for tools/skills, untouched budget limit for context) is
--   decided by GuardSurfaceNarrowing in the same module as the writer. A CHECK cannot express
--   "after is a subset of before" over jsonb without a second, drifting copy of that rule.
--
-- Reversible: DROP TABLE guard_surface_applications.

CREATE TABLE guard_surface_applications (
    id                   UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id         UUID         NOT NULL,
    run_id               UUID         NOT NULL,
    session_id           UUID         NOT NULL,
    delivery_id          UUID         NOT NULL,
    guard_principal_id   UUID         NOT NULL,
    advisor_kind         VARCHAR(64)  NOT NULL,
    surface              VARCHAR(16)  NOT NULL,
    event_type           VARCHAR(64)  NOT NULL,
    grant_refs           JSONB        NOT NULL DEFAULT '[]'::jsonb,
    before_doc           JSONB        NOT NULL,
    after_doc            JSONB        NOT NULL,
    status               VARCHAR(16)  NOT NULL DEFAULT 'applied',
    reason               VARCHAR(200),
    applied_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    reverted_at          TIMESTAMPTZ,
    CONSTRAINT fk_guard_surface_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_guard_surface_run
        FOREIGN KEY (run_id) REFERENCES chat_runs (id) ON DELETE CASCADE,
    CONSTRAINT fk_guard_surface_session
        FOREIGN KEY (session_id) REFERENCES sessions (id) ON DELETE CASCADE,
    CONSTRAINT fk_guard_surface_delivery
        FOREIGN KEY (delivery_id) REFERENCES trigger_deliveries (id) ON DELETE CASCADE,
    CONSTRAINT fk_guard_surface_principal
        FOREIGN KEY (guard_principal_id) REFERENCES agent_principals (id) ON DELETE CASCADE,
    CONSTRAINT uq_guard_surface_delivery UNIQUE (delivery_id),
    CONSTRAINT ck_guard_surface_kind
        CHECK (surface IN ('context', 'tool', 'skill')),
    CONSTRAINT ck_guard_surface_event
        CHECK (event_type IN (
            'run.context.assembled',
            'tool.surface.assembled',
            'skill.surface.assembled'
        )),
    CONSTRAINT ck_guard_surface_status
        CHECK (status IN ('applied', 'reverted')),
    CONSTRAINT ck_guard_surface_reverted
        CHECK ((status = 'reverted') = (reverted_at IS NOT NULL)),
    CONSTRAINT ck_guard_surface_before
        CHECK (jsonb_typeof(before_doc) = 'object'),
    CONSTRAINT ck_guard_surface_after
        CHECK (jsonb_typeof(after_doc) = 'object'),
    CONSTRAINT ck_guard_surface_grant_refs
        CHECK (jsonb_typeof(grant_refs) = 'array')
);

COMMENT ON TABLE guard_surface_applications IS
    'task-1912: one revertible record per applied guard-surface advice delivery; before/after plus grant provenance, never surface bodies.';
COMMENT ON COLUMN guard_surface_applications.grant_refs IS
    'task-1912: the org-unit bindings that supplied the configure grant, as bounded identifiers.';
COMMENT ON COLUMN guard_surface_applications.before_doc IS
    'task-1912: the assembled surface fact before the applied narrowing (tools/skills/context budget).';

CREATE INDEX idx_guard_surface_run
    ON guard_surface_applications (run_id, applied_at DESC, id DESC);

CREATE INDEX idx_guard_surface_session_applied
    ON guard_surface_applications (session_id, applied_at DESC)
    WHERE status = 'applied';
