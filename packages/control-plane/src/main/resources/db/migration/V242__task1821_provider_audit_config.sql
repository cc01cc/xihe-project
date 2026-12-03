-- task-1821: providerAudit is a product-owned agent-config key.
--
-- The Agent already reads agent-config.providerAudit to select the provider request
-- audit tier, but the key was never present in config_keys. ConfigService therefore
-- treated it as an undeclared key, dropped it from effective reads, and a normal
-- API write could never persist it.
--
-- Keep the tier set closed. "full" is the audit-preserving default: it must not be
-- silently weakened by an omitted value. The stored value is only the tier token;
-- provider request/response bodies are never part of this config row.

INSERT INTO config_keys (
    "key", "type", "default", "constraint", layers, lockable, explicit_only
) VALUES (
    'agent-config.providerAudit',
    'enum',
    '"full"'::jsonb,
    '{"enum":["full","metadata","off"],"mode":"reject"}'::jsonb,
    ARRAY['instance', 'user', 'workspace', 'workspace-default'],
    true,
    false
);
