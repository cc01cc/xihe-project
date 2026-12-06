-- task-1913: decision-guard profiles and the decision ledger.
--
-- The guard is the user's proxy, not the Leader's superior: it may answer ONLY low-risk,
-- reversible asks for a user who explicitly granted `DECIDE_ON_BEHALF @ user:<id>`, and every
-- delegated decision leaves a ledger row with its basis. The MVP has no released data, so there
-- is no backfill and no compatibility column here (D-1953).
--
-- Decision semantics are deliberately NOT `HookVerdict`: the ledger carries its own
-- outcome + on_behalf_of + confidence + reversible + basis_refs + reason vocabulary.

CREATE TABLE decision_guard_profiles (
    id                  UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id       UUID         NOT NULL,
    principal_id        UUID         NOT NULL,
    scope               VARCHAR(16)  NOT NULL,
    preferences_json    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    confidence          NUMERIC(3, 2) NOT NULL DEFAULT 0.00,
    delegate_action_class VARCHAR(64) NOT NULL DEFAULT 'read,write',
    grant_ref            VARCHAR(200),
    enabled             BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT fk_decision_guard_profiles_owner
        FOREIGN KEY (owner_user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_decision_guard_profiles_principal
        FOREIGN KEY (principal_id) REFERENCES agent_principals (id) ON DELETE CASCADE,
    CONSTRAINT ck_decision_guard_profiles_scope
        CHECK (scope IN ('personal')),
    CONSTRAINT ck_decision_guard_profiles_confidence
        CHECK (confidence >= 0 AND confidence <= 1),
    CONSTRAINT ck_decision_guard_profiles_preferences
        CHECK (jsonb_typeof(preferences_json) = 'object'),
    CONSTRAINT ck_decision_guard_profiles_delegate_action_class
        CHECK (char_length(btrim(delegate_action_class, E' \t\n\r\f\v')) BETWEEN 1 AND 64),
    CONSTRAINT ck_decision_guard_profiles_grant_ref
        CHECK (grant_ref IS NULL
            OR char_length(btrim(grant_ref, E' \t\n\r\f\v')) BETWEEN 1 AND 200)
);

COMMENT ON TABLE decision_guard_profiles IS
    'task-1913: per-user decision-guard profile. The profile belongs to the user; the executor principal may be replaced.';
COMMENT ON COLUMN decision_guard_profiles.owner_user_id IS
    'task-1913: the user whose decisions this guard may take (the "user:<id>" in DECIDE_ON_BEHALF).';
COMMENT ON COLUMN decision_guard_profiles.confidence IS
    'task-1913: observed guard confidence in [0,1]; the default 0.00 fails the ledger threshold until calibrated.';
COMMENT ON COLUMN decision_guard_profiles.enabled IS
    'task-1913: explicit switch; a missing or disabled profile can never answer for the user.';
COMMENT ON COLUMN decision_guard_profiles.delegate_action_class IS
    'task-1913: comma-separated action classes the user lets this guard decide; only read/write can ever be honoured.';
COMMENT ON COLUMN decision_guard_profiles.grant_ref IS
    'task-1913: the explicit grant this profile relies on (DECIDE_ON_BEHALF subscription id or an equivalent durable ref); NULL = no grant.';

-- One guard principal serves at most one user: a shared guard would make basis_refs ambiguous.
CREATE UNIQUE INDEX uq_decision_guard_profiles_user_principal
    ON decision_guard_profiles (owner_user_id, principal_id);

CREATE INDEX idx_decision_guard_profiles_principal_enabled
    ON decision_guard_profiles (principal_id, owner_user_id)
    WHERE enabled;

CREATE TABLE decision_ledger (
    id                  UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    principal_id        UUID         NOT NULL,
    on_behalf_of_user_id UUID        NOT NULL,
    subject_kind        VARCHAR(32)  NOT NULL,
    subject_id          VARCHAR(200) NOT NULL,
    outcome             VARCHAR(16)  NOT NULL,
    confidence          NUMERIC(3, 2) NOT NULL,
    reversible          BOOLEAN      NOT NULL,
    basis_refs          JSONB        NOT NULL DEFAULT '[]'::jsonb,
    reason              VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_decision_ledger_subject_kind
        CHECK (subject_kind IN ('approval', 'user_question')),
    CONSTRAINT ck_decision_ledger_subject_id
        CHECK (char_length(btrim(subject_id, E' \t\n\r\f\v')) BETWEEN 1 AND 200),
    CONSTRAINT ck_decision_ledger_outcome
        CHECK (outcome IN ('allow', 'deny', 'defer')),
    CONSTRAINT ck_decision_ledger_confidence
        CHECK (confidence >= 0 AND confidence <= 1),
    CONSTRAINT ck_decision_ledger_basis_refs
        CHECK (jsonb_typeof(basis_refs) = 'array'),
    CONSTRAINT ck_decision_ledger_reason
        CHECK (reason IS NULL
            OR char_length(btrim(reason, E' \t\n\r\f\v')) BETWEEN 1 AND 500)
);

COMMENT ON TABLE decision_ledger IS
    'task-1913: append-only audit of delegated decisions; every row names the represented user, the subject and its basis.';
COMMENT ON COLUMN decision_ledger.on_behalf_of_user_id IS
    'task-1913: the user the guard represented; never a client-supplied value.';
COMMENT ON COLUMN decision_ledger.basis_refs IS
    'task-1913: ordered basis references (grant, profile, policy) as a JSON array; never the raw ask body.';

CREATE INDEX idx_decision_ledger_on_behalf_user_created
    ON decision_ledger (on_behalf_of_user_id, created_at DESC, id DESC);

CREATE INDEX idx_decision_ledger_subject
    ON decision_ledger (subject_kind, subject_id, created_at DESC);
