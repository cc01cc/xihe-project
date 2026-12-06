ALTER TABLE human_notifications
    ALTER COLUMN workspace_id DROP NOT NULL,
    ALTER COLUMN source_event_id DROP NOT NULL,
    ALTER COLUMN delivery_id DROP NOT NULL,
    ALTER COLUMN title DROP NOT NULL;

ALTER TABLE human_notifications
    ADD COLUMN notification_type VARCHAR(40) NOT NULL DEFAULT 'trigger',
    ADD COLUMN audit_log_id UUID,
    ADD COLUMN actor_user_id UUID,
    ADD COLUMN agent_principal_id UUID,
    ADD COLUMN security_resource_type VARCHAR(40),
    ADD COLUMN security_resource_id VARCHAR(200),
    ADD COLUMN reason VARCHAR(500),
    ADD COLUMN accessed_at TIMESTAMPTZ;

ALTER TABLE human_notifications
    ADD CONSTRAINT fk_human_notifications_audit
        FOREIGN KEY (audit_log_id) REFERENCES audit_logs (id) ON DELETE CASCADE,
    ADD CONSTRAINT fk_human_notifications_security_actor
        FOREIGN KEY (actor_user_id) REFERENCES users (id) ON DELETE CASCADE,
    ADD CONSTRAINT fk_human_notifications_security_agent
        FOREIGN KEY (agent_principal_id) REFERENCES agent_principals (id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_human_notifications_type
        CHECK (notification_type IN ('trigger', 'agent_owner_access', 'instance_admin_access')),
    ADD CONSTRAINT ck_human_notifications_security_shape
        CHECK (
            (
                notification_type = 'trigger'
                AND workspace_id IS NOT NULL
                AND source_event_id IS NOT NULL
                AND delivery_id IS NOT NULL
                AND title IS NOT NULL
                AND audit_log_id IS NULL
                AND actor_user_id IS NULL
                AND agent_principal_id IS NULL
                AND security_resource_type IS NULL
                AND security_resource_id IS NULL
                AND reason IS NULL
                AND accessed_at IS NULL
            )
            OR
            (
                notification_type IN ('agent_owner_access', 'instance_admin_access')
                AND workspace_id IS NULL
                AND source_event_id IS NULL
                AND delivery_id IS NULL
                AND audit_log_id IS NOT NULL
                AND actor_user_id IS NOT NULL
                AND security_resource_type IN ('memory', 'calendar_event', 'scratchpad_note')
                AND security_resource_id IS NOT NULL
                AND reason IS NOT NULL
                AND accessed_at IS NOT NULL
            )
        );

CREATE UNIQUE INDEX uq_human_notifications_audit_recipient
    ON human_notifications (audit_log_id, recipient_user_id)
    WHERE audit_log_id IS NOT NULL;

CREATE INDEX idx_human_notifications_security_inbox
    ON human_notifications (recipient_user_id, accessed_at DESC, id DESC)
    WHERE audit_log_id IS NOT NULL;
