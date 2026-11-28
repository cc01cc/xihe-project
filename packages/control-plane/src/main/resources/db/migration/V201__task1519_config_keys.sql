-- task-1519 / DEV-017 §2: config key declaration table (SSOT).
--
-- Seven columns exactly as DEV-017 §2: key / type / default / constraint / layers /
-- lockable / explicit_only. No alias columns and no deprecated_at (D-1953: MVP has no
-- compatibility layer).
--
-- Code reads this table at startup (ConfigKeyRegistry); the old CODE_DEFAULTS /
-- READ_FACE_DEFAULTS / EXPLICIT_ONLY_KEYS / INSTANCE_ONLY_KEYS / USER|WORKSPACE_WRITABLE /
-- BLOCKED_CLEAR_KEYS tables are deleted in the same batch.
--
-- type: string / int / number / bool / enum / json / array / secret-ref.
-- constraint: {min,max,enum,pattern,allowlist,locked,mode}; absent members are omitted.
--   For array types, max is maxItems and enum/pattern apply to each item.
-- layers: the layers where the key may be written; a layer outside the set is write 400 /
--   read 403. explicit_only: no cross-layer fallback.

CREATE TABLE config_keys (
    "key" VARCHAR(200) PRIMARY KEY,
    "type" VARCHAR(32) NOT NULL,
    "default" JSONB,
    "constraint" JSONB NOT NULL DEFAULT '{}'::jsonb,
    layers TEXT[] NOT NULL,
    lockable BOOLEAN NOT NULL,
    explicit_only BOOLEAN NOT NULL,
    CONSTRAINT ck_config_keys_type CHECK (
        "type" IN ('string', 'int', 'number', 'bool', 'enum', 'json', 'array', 'secret-ref')
    ),
    CONSTRAINT ck_config_keys_layers CHECK (
        layers <@ ARRAY['instance', 'user', 'workspace', 'workspace-default']::text[]
    )
);

INSERT INTO config_keys ("key", "type", "default", "constraint", layers, lockable, explicit_only) VALUES
    ('agent-config.budgetAccounting', 'enum', '"growth"'::jsonb, '{"enum":["growth","cumulative"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.defaultAgentPrincipalId', 'string', NULL, '{"pattern":"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.defaultParticipants', 'array', '[]'::jsonb, '{"max":20,"enum":["HUMAN","AGENT"],"pattern":"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.delegationMaxCountCeiling', 'int', '0'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.delegationMaxDepthCeiling', 'int', '0'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.instructions', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.loopErrorRunEscalate', 'int', '5'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopErrorRunEscalateCeiling', 'int', '10'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.loopErrorRunWarn', 'int', '3'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopExemptTools', 'array', NULL, '{"max":64,"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopRepeatEscalate', 'int', '5'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopRepeatEscalateCeiling', 'int', '10'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.loopRepeatRefuse', 'int', '3'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopRepeatWarn', 'int', '2'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopStaleResultEscalate', 'int', '5'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopStaleResultEscalateCeiling', 'int', '10'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.loopStaleResultWarn', 'int', '2'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopWindowSize', 'int', '20'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.loopWindowSizeCeiling', 'int', '50'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.maxConcurrentRunsPerSession', 'int', '2'::jsonb, '{"min":1,"max":4,"pattern":"^[1-4]$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.presets', 'array', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.providerRequestFingerprintEnabled', 'enum', 'true'::jsonb, '{"enum":["true","false"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.runMaxElapsedSeconds', 'int', '600'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.runMaxElapsedSecondsCeiling', 'int', '3600'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.runMaxTokens', 'int', '500000'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.runMaxTokensCeiling', 'int', '1000000'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.runMaxTurns', 'int', '25'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.runMaxTurnsCeiling', 'int', '100'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.systemToolTimeoutS', 'int', NULL, '{"min":1,"max":30,"pattern":"^(30|[12][0-9]|[1-9])$","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.templates', 'array', NULL, '{"locked":"clear","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.toolOutputLimitBytes', 'int', NULL, '{"min":1,"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.useRegistry', 'enum', NULL, '{"enum":["true","false"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.useSupervisor', 'enum', NULL, '{"enum":["true","false"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-config.wakeChainMaxDepth', 'int', '3'::jsonb, '{"min":1,"max":10,"pattern":"^([1-9]|10)$","mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('agent-config.workersDir', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('agent-profile.userName', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('approval-policy.askActionClasses', 'array', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'workspace', 'workspace-default'], true, false),
    ('approval-policy.mode', 'enum', '"manual"'::jsonb, '{"enum":["manual","auto"],"mode":"reject"}'::jsonb, ARRAY['instance', 'workspace', 'workspace-default'], true, false),
    ('context-templates.defaultTemplate', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, true),
    ('context-templates.providerModelDefaults', 'array', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, true),
    ('context-templates.templates', 'array', NULL, '{"locked":"clear","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, true),
    ('context-templates.userDefault', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, true),
    ('embedding.profile', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], false, false),
    ('job-policy.defaultTimeoutSecs', 'int', '3600'::jsonb, '{"min":1,"pattern":"^[1-9][0-9]*$","mode":"reject"}'::jsonb, ARRAY['instance', 'workspace', 'workspace-default'], true, false),
    ('job-policy.maxTimeoutSecs', 'int', '0'::jsonb, '{"min":0,"pattern":"^(0|[1-9][0-9]*)$","mode":"reject"}'::jsonb, ARRAY['instance', 'workspace', 'workspace-default'], true, false),
    ('logging.centralTelemetryEnabled', 'enum', 'false'::jsonb, '{"enum":["true","false"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('logging.levelAgent', 'enum', '"INFO"'::jsonb, '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('logging.levelCp', 'enum', '"INFO"'::jsonb, '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('logging.levelRuntime', 'enum', '"INFO"'::jsonb, '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('logging.levelUi', 'enum', NULL, '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('logging.logLevel', 'enum', '"INFO"'::jsonb, '{"enum":["TRACE","DEBUG","INFO","WARN","ERROR","trace","debug","info","warn","error"],"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('mcp.toolAllowlist', 'array', '[]'::jsonb, '{"allowlist":[],"mode":"reject"}'::jsonb, ARRAY['instance'], true, true),
    ('model-config.connectionDefaultTemplates', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, false),
    ('model-config.defaults', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.agentsMdMaxBytes', 'int', '32768'::jsonb, '{"min":1024,"max":262144,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.envMaxBytes', 'int', '4096'::jsonb, '{"min":256,"max":65536,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.fingerprintEnabled', 'bool', 'true'::jsonb, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.hardThresholdPct', 'number', NULL, '{"min":0.1,"max":1,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.keepRecentMessages', 'int', '10'::jsonb, '{"min":0,"max":200,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.maxConsecutiveIneffective', 'int', NULL, '{"min":1,"max":10,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.maxInputTokens', 'int', '128000'::jsonb, '{"min":8192,"max":10000000,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.pruneWindowChars', 'int', '80000'::jsonb, '{"min":2000,"max":2000000,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.recoveryBand', 'number', '0.8'::jsonb, '{"min":0.5,"max":0.95,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.softThresholdPct', 'number', '0.7'::jsonb, '{"min":0.1,"max":1,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.summaryModel', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.summaryProvider', 'enum', '"rule"'::jsonb, '{"enum":["llm","rule"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.defaults.summaryTimeoutMs', 'int', '15000'::jsonb, '{"min":1000,"max":60000,"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.imageProfile', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('model-config.imageProvider', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance'], true, false),
    ('model-config.modelParams', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.models', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.profile', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('model-config.providerModelBindings', 'string', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace'], true, false),
    ('model-config.templates', 'string', NULL, '{"locked":"clear","mode":"reject"}'::jsonb, ARRAY['instance', 'user', 'workspace', 'workspace-default'], true, false),
    ('pricing.models', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance'], false, false),
    ('rag.chunkOverlap', 'int', '200'::jsonb, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('rag.chunkSize', 'int', '1000'::jsonb, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('rag.minScore', 'number', '0'::jsonb, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('rag.topK', 'int', '5'::jsonb, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('user-preference.language', 'string', '"zh-CN"'::jsonb, '{"pattern":"^[a-z]{2}(-[A-Z][a-z]+)?$","mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('user-preference.layout.global', 'json', NULL, '{"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false),
    ('user-preference.theme', 'enum', '"system"'::jsonb, '{"enum":["dark","light","system"],"mode":"reject"}'::jsonb, ARRAY['instance', 'user'], true, false);
