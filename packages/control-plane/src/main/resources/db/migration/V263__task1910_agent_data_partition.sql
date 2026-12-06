ALTER TABLE agent_principals
    ADD COLUMN data_partition TEXT NOT NULL DEFAULT 'principal',
    ADD COLUMN content_visibility_policy TEXT NOT NULL DEFAULT 'owner_metadata_only',
    ADD CONSTRAINT ck_agent_principals_data_partition
        CHECK (data_partition IN ('principal', 'acting_user', 'workspace')),
    ADD CONSTRAINT ck_agent_principals_content_visibility_policy
        CHECK (content_visibility_policy IN (
            'owner_metadata_only',
            'owner_content_with_consent',
            'owner_content_always',
            'break_glass_only'
        ));
