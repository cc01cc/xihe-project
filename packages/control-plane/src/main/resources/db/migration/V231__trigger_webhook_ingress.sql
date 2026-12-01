-- task-1715 / D-1981: inbound webhooks are authenticated external facts, not commands.
--
-- One subscription owns at most one endpoint. The endpoint row carries the encrypted signing
-- secret; receipts carry the two replay/dedupe identities. The event row is written in the same
-- transaction as the receipt, and action execution remains the delivery worker's job.

ALTER TABLE trigger_events DROP CONSTRAINT ck_trigger_events_type;
ALTER TABLE trigger_events
    ADD CONSTRAINT ck_trigger_events_type CHECK (type IN (
        'approval.requested',
        'chat.run.terminal',
        'job.terminal',
        'workspace.file.changed',
        'schedule.due',
        'calendar.event.starting_soon',
        'workspace_task.completed',
        'webhook.received'
    ));

ALTER TABLE trigger_events DROP CONSTRAINT ck_trigger_events_source_kind;
ALTER TABLE trigger_events
    ADD CONSTRAINT ck_trigger_events_source_kind CHECK (source_kind IN (
        'approval', 'chat_run', 'workspace_job', 'file', 'schedule', 'calendar',
        'workspace_task', 'webhook'
    ));

ALTER TABLE trigger_subscriptions DROP CONSTRAINT ck_trigger_subscriptions_event_type;
ALTER TABLE trigger_subscriptions
    ADD CONSTRAINT ck_trigger_subscriptions_event_type CHECK (event_type IN (
        'approval.requested',
        'chat.run.terminal',
        'job.terminal',
        'workspace.file.changed',
        'schedule.due',
        'calendar.event.starting_soon',
        'workspace_task.completed',
        'webhook.received'
    ));

ALTER TABLE trigger_subscriptions DROP CONSTRAINT ck_trigger_subscriptions_action_matrix;
ALTER TABLE trigger_subscriptions
    ADD CONSTRAINT ck_trigger_subscriptions_action_matrix CHECK (
        (handler_kind = 'advice'
            AND action_kind = 'advise'
            AND event_type = 'approval.requested')
        OR
        (handler_kind = 'automation' AND (
            (action_kind IN ('notify_human', 'start_agent_run')
                AND event_type <> 'approval.requested')
            OR
            (action_kind = 'wake_agent' AND event_type IN (
                'chat.run.terminal',
                'schedule.due',
                'calendar.event.starting_soon',
                'workspace_task.completed'
            ))
            OR
            (action_kind = 'start_workspace_job' AND event_type IN (
                'job.terminal',
                'workspace.file.changed',
                'schedule.due',
                'workspace_task.completed',
                'webhook.received'
            ))
        ))
    );

CREATE TABLE webhook_endpoints (
    id                  UUID         PRIMARY KEY,
    subscription_id     UUID         NOT NULL,
    secret_ciphertext   TEXT         NOT NULL,
    key_version         VARCHAR(16)  NOT NULL,
    enabled             BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by          UUID         NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_webhook_endpoints_subscription
        FOREIGN KEY (subscription_id) REFERENCES trigger_subscriptions (id) ON DELETE CASCADE,
    CONSTRAINT fk_webhook_endpoints_created_by
        FOREIGN KEY (created_by) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT uq_webhook_endpoints_subscription UNIQUE (subscription_id),
    CONSTRAINT ck_webhook_endpoints_secret
        CHECK (length(secret_ciphertext) > 0),
    CONSTRAINT ck_webhook_endpoints_key_version
        CHECK (length(key_version) > 0)
);

CREATE INDEX idx_webhook_endpoints_enabled
    ON webhook_endpoints (enabled)
    WHERE enabled;

COMMENT ON TABLE webhook_endpoints IS
    'task-1715: one authenticated external ingress per trigger subscription; secret is encrypted';
COMMENT ON COLUMN webhook_endpoints.secret_ciphertext IS
    'envelope-encrypted signing secret; plaintext is disclosed only on create';

CREATE TABLE webhook_receipts (
    id                    UUID         PRIMARY KEY,
    endpoint_id           UUID         NOT NULL,
    event_id              UUID         NOT NULL,
    nonce                 VARCHAR(128) NOT NULL,
    external_event_id     VARCHAR(200) NOT NULL,
    request_timestamp     BIGINT       NOT NULL,
    body_sha256           CHAR(64)     NOT NULL,
    received_at           TIMESTAMPTZ  NOT NULL,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_webhook_receipts_endpoint
        FOREIGN KEY (endpoint_id) REFERENCES webhook_endpoints (id) ON DELETE CASCADE,
    CONSTRAINT fk_webhook_receipts_event
        FOREIGN KEY (event_id) REFERENCES trigger_events (id) ON DELETE CASCADE,
    CONSTRAINT uq_webhook_receipts_nonce UNIQUE (endpoint_id, nonce),
    CONSTRAINT uq_webhook_receipts_event UNIQUE (endpoint_id, external_event_id),
    CONSTRAINT ck_webhook_receipts_nonce CHECK (length(nonce) > 0),
    CONSTRAINT ck_webhook_receipts_external_event CHECK (length(external_event_id) > 0),
    CONSTRAINT ck_webhook_receipts_body_sha256 CHECK (body_sha256 ~ '^[0-9a-f]{64}$')
);

CREATE INDEX idx_webhook_receipts_received
    ON webhook_receipts (received_at DESC);

COMMENT ON TABLE webhook_receipts IS
    'task-1715: persistent nonce and external event identity; same transaction as trigger_events';
