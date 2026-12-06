CREATE TABLE agent_user_data_consents (
    id                  UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    target_user_id      UUID         NOT NULL,
    agent_principal_id  UUID         NOT NULL,
    resource_type       VARCHAR(40)  NOT NULL
        CHECK (resource_type IN ('memory', 'calendar_event', 'scratchpad_note')),
    resource_id         VARCHAR(200) NOT NULL
        CHECK (char_length(btrim(resource_id, E' \t\n\r\f\v')) BETWEEN 1 AND 200),
    granted_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at          TIMESTAMPTZ  NOT NULL,
    revoked_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT fk_agent_user_data_consents_target
        FOREIGN KEY (target_user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_agent_user_data_consents_agent
        FOREIGN KEY (agent_principal_id) REFERENCES agent_principals (id) ON DELETE CASCADE,
    CONSTRAINT ck_agent_user_data_consents_expiry
        CHECK (expires_at > granted_at),
    CONSTRAINT ck_agent_user_data_consents_revoked
        CHECK (revoked_at IS NULL OR revoked_at >= granted_at)
);

CREATE UNIQUE INDEX uq_agent_user_data_consents_active_resource
    ON agent_user_data_consents
       (target_user_id, agent_principal_id, resource_type, resource_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_agent_user_data_consents_user_agent_granted
    ON agent_user_data_consents
       (target_user_id, agent_principal_id, granted_at DESC, id DESC);

COMMENT ON TABLE agent_user_data_consents IS
    'D-2005/task-1998: target-user-owned, per-Agent, per-resource consent with expiry and revocation.';
