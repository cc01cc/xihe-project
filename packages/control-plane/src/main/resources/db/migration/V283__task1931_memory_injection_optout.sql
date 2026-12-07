-- task-1931: make the per-user memory injection opt-out a declared config key.
--
-- The read side already resolves user-preference.memoryInjectionOptOut; without this
-- declaration ConfigKeyValueValidator rejects every user-layer write as undeclared.
-- The key is user-overridable (instance default, user override), lockable, and not
-- explicit-only, matching the existing user-preference keys.
INSERT INTO config_keys ("key", "type", "default", "constraint", layers, lockable, explicit_only)
VALUES (
    'user-preference.memoryInjectionOptOut',
    'bool',
    'false'::jsonb,
    '{"mode":"reject"}'::jsonb,
    ARRAY['instance', 'user'],
    true,
    false
);
