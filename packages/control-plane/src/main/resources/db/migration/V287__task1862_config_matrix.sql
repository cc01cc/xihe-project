-- task-1862: complete the inheritable whole-unit matrix for context templates.
--
-- ContextTemplateService already accepts a workspace-default layer and resolves it between
-- workspace and user. The declaration table was the missing half: context-templates existed on
-- instance/user/workspace only, so the generic layer gate rejected the workspace-default row set
-- before the service could read or write it.
--
-- This is a declaration-only change. Existing rows keep their layer; no value is copied.
-- The model-config template exception (D-1140 / task-1408) and D-1122 49A's exclusion of the
-- model domains from workspace-scoped layers are unchanged.

UPDATE config_keys
   SET layers = ARRAY['instance', 'user', 'workspace-default', 'workspace']::text[]
 WHERE "key" IN (
     'context-templates.defaultTemplate',
     'context-templates.providerModelDefaults',
     'context-templates.templates',
     'context-templates.userDefault'
 );

COMMENT ON TABLE config_keys IS
    'task-1519 declaration table; task-1862 classifies scalar/collection, whole-unit, guardrail and session-only inheritance';
