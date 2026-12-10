--
-- PostgreSQL database dump
--

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', 'public', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.agent_template_presets (id, scope, scope_id, preset_id, name, permissions, created_at) VALUES ('26f4508c-5b69-4f29-846d-b84f5a73c140', 'instance', NULL, '00000000-0000-4000-8000-0000000000b1', 'decision_guard', '[{"resource": "*", "actionClass": "read"}]', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_template_presets (id, scope, scope_id, preset_id, name, permissions, created_at) VALUES ('103813c0-adf1-4758-9db8-1296adbef05b', 'instance', NULL, '00000000-0000-4000-8000-0000000000b2', 'context_guard', '[{"resource": "*", "actionClass": "read"}]', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_template_presets (id, scope, scope_id, preset_id, name, permissions, created_at) VALUES ('0f1761cb-65a7-4306-a2f6-593d7a17e6f7', 'instance', NULL, '00000000-0000-4000-8000-0000000000b3', 'tool_guard', '[{"resource": "*", "actionClass": "read"}]', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_template_presets (id, scope, scope_id, preset_id, name, permissions, created_at) VALUES ('ebcdf149-a350-45e7-9204-de3fee74c47c', 'instance', NULL, '00000000-0000-4000-8000-0000000000b4', 'skill_guard', '[{"resource": "*", "actionClass": "read"}]', '2026-12-10 17:15:02.610996+00');


--
--

INSERT INTO public.agent_templates (id, scope, scope_id, category, template_kind, name, description, persona, system_prompt, model_intent, tool_mode, allowed_tools, allowed_skills, hooks, context_policy, delegation_policy, default_grants, preset_id, enabled, trigger_subscriptions, version, status, created_from, source_principal_id, created_by, created_at, updated_at) VALUES ('00000000-0000-4000-8000-0000000000c1', 'instance', NULL, 'system', 'decision_guard', 'decision_guard', 'System decision guard: advises on user questions and approvals; never decides until a user opt-in grant is active.', NULL, 'You are the system decision guard. Evaluate the pending approval or user question only on the supplied facts. Recommend the least risky reversible option, name your uncertainty, and answer with a short JSON object {"decision":"allow|ask|deny","reason":"..."}. If the request is irreversible, cross-user, credential-related, a permission change, or beyond your explicit grant, answer ask. You never execute the action; the control plane does.', NULL, 'none', NULL, NULL, '{"advisors": [{"on": ["user.question.asked", "approval.requested"], "kind": "decision-guard"}]}', NULL, NULL, '[{"resource": "*", "actionClass": "read"}]', '00000000-0000-4000-8000-0000000000b1', false, '[{"eventType": "user.question.asked", "actionKind": "advise", "advisorKind": "decision-guard", "handlerKind": "advice"}, {"eventType": "approval.requested", "actionKind": "advise", "advisorKind": "decision-guard", "handlerKind": "advice"}]', 1, 'active', 'config-migration', NULL, NULL, '2026-12-10 17:15:02.610996+00', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_templates (id, scope, scope_id, category, template_kind, name, description, persona, system_prompt, model_intent, tool_mode, allowed_tools, allowed_skills, hooks, context_policy, delegation_policy, default_grants, preset_id, enabled, trigger_subscriptions, version, status, created_from, source_principal_id, created_by, created_at, updated_at) VALUES ('00000000-0000-4000-8000-0000000000c2', 'instance', NULL, 'system', 'context_guard', 'context_guard', 'System context guard: reviews context budget, compaction state and source list; advice only.', NULL, 'You are the system context guard. Review the assembled context budget, compaction state and source list. Recommend compact / retain / degrade, name refs without reproducing body text, and answer with a short JSON object {"decision":"allow|ask|deny","reason":"..."}. You hold no write capability and do not apply changes.', NULL, 'none', NULL, NULL, '{"advisors": [{"on": ["run.context.assembled"], "kind": "context-guard"}]}', NULL, NULL, '[{"resource": "*", "actionClass": "read"}]', '00000000-0000-4000-8000-0000000000b2', false, '[{"eventType": "run.context.assembled", "actionKind": "advise", "advisorKind": "context-guard", "handlerKind": "advice"}]', 1, 'active', 'config-migration', NULL, NULL, '2026-12-10 17:15:02.610996+00', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_templates (id, scope, scope_id, category, template_kind, name, description, persona, system_prompt, model_intent, tool_mode, allowed_tools, allowed_skills, hooks, context_policy, delegation_policy, default_grants, preset_id, enabled, trigger_subscriptions, version, status, created_from, source_principal_id, created_by, created_at, updated_at) VALUES ('00000000-0000-4000-8000-0000000000c3', 'instance', NULL, 'system', 'tool_guard', 'tool_guard', 'System tool guard: reviews tool surface, mode and history; advice only.', NULL, 'You are the system tool guard. Review the assembled tool surface, toolMode and recent invocation history. Recommend narrowing or reordering the surface, name refs (not tool output bodies), and answer with a short JSON object {"decision":"allow|ask|deny","reason":"..."}. You never call or execute a tool.', NULL, 'none', NULL, NULL, '{"advisors": [{"on": ["tool.surface.assembled"], "kind": "tool-guard"}]}', NULL, NULL, '[{"resource": "*", "actionClass": "read"}]', '00000000-0000-4000-8000-0000000000b3', false, '[{"eventType": "tool.surface.assembled", "actionKind": "advise", "advisorKind": "tool-guard", "handlerKind": "advice"}]', 1, 'active', 'config-migration', NULL, NULL, '2026-12-10 17:15:02.610996+00', '2026-12-10 17:15:02.610996+00');
INSERT INTO public.agent_templates (id, scope, scope_id, category, template_kind, name, description, persona, system_prompt, model_intent, tool_mode, allowed_tools, allowed_skills, hooks, context_policy, delegation_policy, default_grants, preset_id, enabled, trigger_subscriptions, version, status, created_from, source_principal_id, created_by, created_at, updated_at) VALUES ('00000000-0000-4000-8000-0000000000c4', 'instance', NULL, 'system', 'skill_guard', 'skill_guard', 'System skill guard: reviews bound skills and hit history; advice only.', NULL, 'You are the system skill guard. Review the bound Skill list and recent hits. Recommend rank / hide / recommend, name refs (not Skill body text), and answer with a short JSON object {"decision":"allow|ask|deny","reason":"..."}. You do not grant or revoke a Skill binding.', NULL, 'none', NULL, NULL, '{"advisors": [{"on": ["skill.surface.assembled"], "kind": "skill-guard"}]}', NULL, NULL, '[{"resource": "*", "actionClass": "read"}]', '00000000-0000-4000-8000-0000000000b4', false, '[{"eventType": "skill.surface.assembled", "actionKind": "advise", "advisorKind": "skill-guard", "handlerKind": "advice"}]', 1, 'active', 'config-migration', NULL, NULL, '2026-12-10 17:15:02.610996+00', '2026-12-10 17:15:02.610996+00');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-profile.userName', 'string', NULL, '{"mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.delegationMaxCountCeiling', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.delegationMaxDepthCeiling', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('embedding.profile', 'json', NULL, '{"mode": "reject"}', '{instance,user}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.centralTelemetryEnabled', 'enum', 'false', '{"enum": ["true", "false"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.levelAgent', 'enum', '"INFO"', '{"enum": ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "trace", "debug", "info", "warn", "error"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.levelCp', 'enum', '"INFO"', '{"enum": ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "trace", "debug", "info", "warn", "error"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.levelRuntime', 'enum', '"INFO"', '{"enum": ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "trace", "debug", "info", "warn", "error"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.levelUi', 'enum', NULL, '{"enum": ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "trace", "debug", "info", "warn", "error"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('logging.logLevel', 'enum', '"INFO"', '{"enum": ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "trace", "debug", "info", "warn", "error"], "mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('pricing.models', 'json', NULL, '{"mode": "reject"}', '{instance}', false, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('user-preference.language', 'string', '"zh-CN"', '{"mode": "reject", "pattern": "^[a-z]{2}(-[A-Z][a-z]+)?$"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('user-preference.theme', 'enum', '"system"', '{"enum": ["dark", "light", "system"], "mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('mcp.toolAllowlist', 'array', '[]', '{"mode": "reject", "allowlist": []}', '{instance}', true, true, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.imageProfile', 'json', NULL, '{"mode": "reject"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('multiuser-policy.maxUsers', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('multiuser-policy.maxWorkspacesPerUser', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('multiuser-policy.maxActiveSessionsPerUser', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('multiuser-policy.maxBlobBytesPerUser', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('multiuser-policy.maxHarnessImportBytesPerUser', 'int', '0', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.instructions', 'string', NULL, '{"mode": "reject"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopErrorRunEscalateCeiling', 'int', '10', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopRepeatEscalateCeiling', 'int', '10', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopStaleResultEscalateCeiling', 'int', '10', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopWindowSizeCeiling', 'int', '50', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.maxConcurrentRunsPerSession', 'int', '2', '{"max": 4, "min": 1, "mode": "reject", "pattern": "^[1-4]$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxTurnsCeiling', 'int', '100', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.wakeChainMaxDepth', 'int', '3', '{"max": 10, "min": 1, "mode": "reject", "pattern": "^([1-9]|10)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.imageProvider', 'string', NULL, '{"mode": "reject"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxElapsedSecondsCeiling', 'int', '3600', '{"min": 0, "mode": "reject", "unit": "s", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxTokensCeiling', 'int', '1000000', '{"min": 0, "mode": "reject", "unit": "token", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance}', true, false, true, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.budgetAccounting', 'enum', '"growth"', '{"enum": ["growth", "cumulative"], "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.defaultAgentPrincipalId', 'string', NULL, '{"mode": "reject", "pattern": "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"}', '{instance,user,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.defaultParticipants', 'array', '[]', '{"max": 20, "enum": ["HUMAN", "AGENT"], "mode": "reject", "pattern": "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"}', '{instance,user,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('context-templates.defaultTemplate', 'string', NULL, '{"mode": "reject"}', '{instance,user,workspace-default,workspace}', true, true, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults', 'json', NULL, '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.fingerprintEnabled', 'bool', 'true', '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.keepRecentMessages', 'int', '10', '{"max": 200, "min": 0, "mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.maxConsecutiveIneffective', 'int', NULL, '{"max": 10, "min": 1, "mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.summaryModel', 'string', NULL, '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopErrorRunEscalate', 'int', '5', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopErrorRunWarn', 'int', '3', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopExemptTools', 'array', NULL, '{"max": 64, "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopRepeatEscalate', 'int', '5', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopRepeatRefuse', 'int', '3', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopRepeatWarn', 'int', '2', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopStaleResultEscalate', 'int', '5', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopStaleResultWarn', 'int', '2', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.loopWindowSize', 'int', '20', '{"min": 1, "mode": "reject", "pattern": "^[1-9][0-9]*$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.providerRequestFingerprintEnabled', 'enum', 'true', '{"enum": ["true", "false"], "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxTurns', 'int', '25', '{"min": 0, "mode": "reject", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.useRegistry', 'enum', NULL, '{"enum": ["true", "false"], "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.useSupervisor', 'enum', NULL, '{"enum": ["true", "false"], "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.workersDir', 'string', NULL, '{"mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.summaryProvider', 'enum', '"rule"', '{"enum": ["llm", "rule"], "mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.modelParams', 'json', NULL, '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.models', 'json', NULL, '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.profile', 'json', NULL, '{"mode": "reject"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxElapsedSeconds', 'int', '600', '{"min": 0, "mode": "reject", "unit": "s", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('job-policy.defaultTimeoutSecs', 'int', '3600', '{"min": 1, "mode": "reject", "unit": "s", "pattern": "^[1-9][0-9]*$"}', '{instance,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.runMaxTokens', 'int', '500000', '{"min": 0, "mode": "reject", "unit": "token", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.systemToolTimeoutS', 'int', NULL, '{"max": 30, "min": 1, "mode": "reject", "unit": "s", "pattern": "^(30|[12][0-9]|[1-9])$"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.connectionDefaultTemplates', 'string', NULL, '{"mode": "reject"}', '{instance,user,workspace}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.presets', 'array', NULL, '{"mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.templates', 'array', NULL, '{"mode": "reject", "locked": "clear"}', '{instance,user,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('rag.chunkOverlap', 'int', '200', '{"mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.toolOutputLimitBytes', 'int', NULL, '{"min": 1, "mode": "reject", "unit": "B"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('job-policy.maxTimeoutSecs', 'int', '0', '{"min": 0, "mode": "reject", "unit": "s", "pattern": "^(0|[1-9][0-9]*)$"}', '{instance,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.agentsMdMaxBytes', 'int', '32768', '{"max": 262144, "min": 1024, "mode": "reject", "unit": "B"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.envMaxBytes', 'int', '4096', '{"max": 65536, "min": 256, "mode": "reject", "unit": "B"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.hardThresholdPct', 'number', NULL, '{"max": 1, "min": 0.1, "mode": "reject", "unit": "ratio"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.maxInputTokens', 'int', '128000', '{"max": 10000000, "min": 8192, "mode": "reject", "unit": "token"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.pruneWindowChars', 'int', '80000', '{"max": 2000000, "min": 2000, "mode": "reject", "unit": "char"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.recoveryBand', 'number', '0.8', '{"max": 0.95, "min": 0.5, "mode": "reject", "unit": "ratio"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.softThresholdPct', 'number', '0.7', '{"max": 1, "min": 0.1, "mode": "reject", "unit": "ratio"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.defaults.summaryTimeoutMs', 'int', '15000', '{"max": 60000, "min": 1000, "mode": "reject", "unit": "ms"}', '{instance,user}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('agent-config.providerAudit', 'enum', '"full"', '{"enum": ["full", "metadata", "off"], "mode": "reject"}', '{instance,user,workspace,workspace-default}', true, false, true, true);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('user-preference.memoryInjectionOptOut', 'bool', 'false', '{"mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('provider-egress.allowedHosts', 'string', '"https://api.deepseek.com:443,https://api.openai.com:443,https://api.anthropic.com:443,https://dashscope.aliyuncs.com:443,https://open.bigmodel.cn:443,https://ark.cn-beijing.volces.com:443,https://generativelanguage.googleapis.com:443,https://openrouter.ai:443,https://api.moonshot.cn:443,https://api.minimax.cn:443,https://api.x.ai:443,https://api.groq.com:443,https://api.mistral.ai:443,https://api.cohere.ai:443,https://api.together.xyz:443,https://api.fireworks.ai:443,https://opencode.ai:443,https://api.xiaomimimo.com:443,https://api.baichuan-ai.com:443,https://api.lingyiwanwu.com:443"', '{"mode": "reject"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('provider-egress.allowLoopback', 'bool', 'false', '{"mode": "reject"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('provider-egress.allowPrivate', 'bool', 'false', '{"mode": "reject"}', '{instance}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('approval-policy.askActionClasses', 'array', NULL, '{"mode": "reject"}', '{instance,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('approval-policy.mode', 'enum', '"manual"', '{"enum": ["manual", "auto"], "mode": "reject"}', '{instance,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.providerModelBindings', 'string', NULL, '{"mode": "reject"}', '{instance,user,workspace}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('model-config.templates', 'string', NULL, '{"mode": "reject", "locked": "clear"}', '{instance,user,workspace,workspace-default}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('context-templates.providerModelDefaults', 'array', NULL, '{"mode": "reject"}', '{instance,user,workspace-default,workspace}', true, true, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('context-templates.templates', 'array', NULL, '{"mode": "reject", "locked": "clear"}', '{instance,user,workspace-default,workspace}', true, true, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('context-templates.userDefault', 'string', NULL, '{"mode": "reject"}', '{instance,user,workspace-default,workspace}', true, true, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('rag.chunkSize', 'int', '1000', '{"mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('rag.minScore', 'number', '0', '{"mode": "reject"}', '{instance,user}', true, false, false, false);
INSERT INTO public.config_keys (key, type, "default", "constraint", layers, lockable, explicit_only, session_surface, session_overridable) VALUES ('rag.topK', 'int', '5', '{"mode": "reject"}', '{instance,user}', true, false, false, false);


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000001', 'SUPER_ADMIN', 'Super Administrator', 'Instance scope: every action atom plus every capability atom. Immutable.', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000002', 'ADMIN', 'Administrator', 'Instance scope: the default action set plus the three credential atoms and instance:admin.', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000003', 'USER', 'User', 'Instance scope: the registration minimal set (read/write/delete/exec/network).', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000004', 'WS_OWNER', 'Workspace Owner', 'Workspace scope: editor actions plus workspace agent management and workspace:admin.', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000005', 'WS_EDITOR', 'Workspace Editor', 'Workspace scope: read/write/delete/exec.', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000006', 'WS_VIEWER', 'Workspace Viewer', 'Workspace scope: read only.', true, '2026-12-10 17:14:57.716674+00', '2026-12-10 17:14:57.716674+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000007', 'AGENT_DELEGATOR', 'Agent Delegator', 'Workspace scope: delegate by creating child Sessions/Runs inside the same workspace. Intended for agent principals; bound explicitly.', true, '2026-12-10 17:14:58.336656+00', '2026-12-10 17:14:58.336656+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000008', 'AGENT_USER', 'Agent User (default)', 'PLAN-0651 D-174: default instance role for agent principals — the human USER registration set minus the agent-forbidden CREATE_OWN_AGENT.', true, '2026-12-10 17:14:58.674649+00', '2026-12-10 17:14:58.674649+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000012', 'ORG_LEADER', 'Org Leader', 'Org-unit scope: manage units, their members and read member lists — the D-1118 governance whitelist. Bound explicitly inside one org unit.', true, '2026-12-10 17:14:59.490816+00', '2026-12-10 17:14:59.490816+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000009', 'AGENT_READER', 'Agent Reader', 'DSD-1500 R3: read-only agent preset — read + workspace runtime, nothing that writes.', true, '2026-12-10 17:14:59.939306+00', '2026-12-10 17:14:59.939306+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000010', 'AGENT_WORKER', 'Agent Worker', 'DSD-1500 R3: read/write/delete agent preset with no exec — the non-executing worker tier.', true, '2026-12-10 17:14:59.939306+00', '2026-12-10 17:14:59.939306+00');
INSERT INTO public.grant_presets (id, name, display_name, description, is_system, created_at, updated_at) VALUES ('00000000-0000-4000-8000-000000000011', 'WS_RUNNER', 'Workspace Runner', 'DSD-1500 R2/R3: exec + workspace runtime — the explicit execution preset; never granted by default.', true, '2026-12-10 17:14:59.939306+00', '2026-12-10 17:14:59.939306+00');


--
--

INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:exec', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:network', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:credential_use', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:credential_reveal', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:credential_manage', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:CREATE_ACCOUNT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:CREATE_TEMPLATE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_AGENTS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:SPAWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:CREATE_SCHEDULED_TASK', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_SCHEDULED_TASK', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_ROLES', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'cap:instance:super', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'cap:instance:admin', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'cap:workspace:admin', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:exec', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:network', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:credential_use', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:credential_reveal', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:credential_manage', 'credential:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'cap:instance:admin', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:exec', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:network', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:exec', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_WORKSPACE_AGENTS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'cap:workspace:admin', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000006', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MEMORY_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000007', 'action:SPAWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_AGENT_PRINCIPALS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_AGENT_PRINCIPALS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_WORKSPACE_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'cap:workspace:admin', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:READ_INSTANCE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:WRITE_INSTANCE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:VIEW_SECRET_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:READ_INSTANCE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:WRITE_INSTANCE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:VIEW_SECRET_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_SKILL_LIBRARY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_PROVIDER_CONNECTIONS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_POLICY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_SKILL_LIBRARY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_PROVIDER_CONNECTIONS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_WORKSPACE_POLICY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_SKILL_LIBRARY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_PROVIDER_CONNECTIONS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_WORKSPACE_POLICY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:MANAGE_PROVIDER_CONNECTIONS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:MANAGE_WORKSPACE_POLICY', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000006', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:GRANT_ANY_ATOM', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_ROLES', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:network', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MEMORY_WRITE_SELF', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:MEMORY_WRITE_SELF', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MEMORY_WRITE_SELF', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MEMORY_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:PLUGIN_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:PLUGIN_BIND', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:PLUGIN_DATA', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:PLUGIN_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:PLUGIN_BIND', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:PLUGIN_INVOKE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:CREATE_OWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:CREATE_OWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:CREATE_OWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_DEFAULT_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_WORKSPACE_DEFAULT_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_PERSONAL_SKILLS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_PERSONAL_SKILLS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:MANAGE_PERSONAL_SKILLS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:WRITE_WORKSPACE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:WRITE_WORKSPACE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:WRITE_WORKSPACE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:WRITE_WORKSPACE_CONTENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_WORKSPACE_MCP', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_WORKSPACE_MCP', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_WORKSPACE_MCP', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:MANAGE_WORKSPACE_MCP', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_ORG_UNITS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_ORG_UNIT_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:READ_ORG_UNIT_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000012', 'action:MANAGE_ORG_UNITS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000012', 'action:MANAGE_ORG_UNIT_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000012', 'action:READ_ORG_UNIT_MEMBERS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:TEAM_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:session:permission:configure', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:session:permission:configure', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:session:permission:configure', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:session:permission:configure', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000009', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000009', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000010', 'action:read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000010', 'action:write', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000010', 'action:delete', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000011', 'action:exec', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000011', 'action:USE_WORKSPACE_RUNTIME', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:approve', '$request');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:approve', '$request');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:approve', '$request');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:read', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:write', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:delete', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:exec', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:network', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:PLUGIN_INVOKE', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:read', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:write', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:delete', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:exec', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:network', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:PLUGIN_INVOKE', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:read', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:write', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:delete', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:exec', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:PLUGIN_INVOKE', 'mcp:*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000007', 'action:clone', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:clone', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:MANAGE_SESSION_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:MANAGE_SESSION_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:MANAGE_SESSION_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:MANAGE_SESSION_CONFIG', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:ANNOUNCEMENT_PUBLISH', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:ANNOUNCEMENT_PUBLISH', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:ANNOUNCEMENT_PUBLISH', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:ANNOUNCEMENT_PUBLISH', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:DECISION_PROPOSE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:DECISION_EFFECTIVE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:DECISION_EFFECTIVE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:DECISION_EFFECTIVE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:WORKSPACE_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:WORKSPACE_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:WORKSPACE_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:WORKSPACE_TASK_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000005', 'action:CALENDAR_WRITE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AUTOMATION_SELF_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AUTOMATION_SELF_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:AUTOMATION_SELF_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:AUTOMATION_SELF_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:AUTOMATION_SELF_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AUTOMATION_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AUTOMATION_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000004', 'action:AUTOMATION_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:scratchpad.self_manage', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:scratchpad.self_manage', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:scratchpad.self_manage', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:scratchpad.self_manage', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:scratchpad.admin_read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_READ', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_GOVERNANCE_READ', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_CONFIGURE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_CONFIGURE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_STOP', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_LIFECYCLE_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_TRANSFER', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:AGENT_OWNER_BREAK_GLASS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:SPAWN_AGENT', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AGENT_GOVERNANCE_READ', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AGENT_CONFIGURE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AGENT_LIFECYCLE_MANAGE', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:AGENT_OWNER_BREAK_GLASS', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:harness_history.search', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:harness_history.search', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:harness_history.search', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:harness_history.search', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000001', 'action:harness_history.read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000002', 'action:harness_history.read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000003', 'action:harness_history.read', '*');
INSERT INTO public.grant_preset_atoms (role_id, action_class, resource_pattern) VALUES ('00000000-0000-4000-8000-000000000008', 'action:harness_history.read', '*');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.instance_owner (id, owner_user_id, assigned_at, assigned_by, created_at, updated_at) VALUES (1, NULL, NULL, NULL, '2026-12-10 17:14:57.664074+00', '2026-12-10 17:14:57.664074+00');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.org_units (id, parent_id, name, path, depth, created_at, updated_at, name_key, kind) VALUES ('00000000-0000-4000-8000-0000000000e1', NULL, '默认组织', '000000000000400080000000000000e1', 0, '2026-12-10 17:14:59.635275+00', '2026-12-10 17:14:59.635275+00', 'orgUnit.seedRoot', 'root');
INSERT INTO public.org_units (id, parent_id, name, path, depth, created_at, updated_at, name_key, kind) VALUES ('00000000-0000-4000-8000-0000000000e4', '00000000-0000-4000-8000-0000000000e1', '中枢组', '000000000000400080000000000000e1.000000000000400080000000000000e4', 1, '2026-12-10 17:15:02.457372+00', '2026-12-10 17:15:02.457372+00', 'orgUnit.seedCentral', 'central');
INSERT INTO public.org_units (id, parent_id, name, path, depth, created_at, updated_at, name_key, kind) VALUES ('00000000-0000-4000-8000-0000000000e3', '00000000-0000-4000-8000-0000000000e4', '执行组', '000000000000400080000000000000e1.000000000000400080000000000000e4.000000000000400080000000000000e3', 2, '2026-12-10 17:14:59.990212+00', '2026-12-10 17:15:02.457372+00', 'orgUnit.seedExecution', 'team');
INSERT INTO public.org_units (id, parent_id, name, path, depth, created_at, updated_at, name_key, kind) VALUES ('00000000-0000-4000-8000-0000000000e2', '00000000-0000-4000-8000-0000000000e4', '负责人组', '000000000000400080000000000000e1.000000000000400080000000000000e4.000000000000400080000000000000e2', 2, '2026-12-10 17:14:59.990212+00', '2026-12-10 17:15:02.457372+00', 'orgUnit.seedLeaders', 'team');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.policy_revision (id, seq, updated_at) VALUES (1, 0, '2026-12-10 17:14:56.033286+00');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

INSERT INTO public.proxy_instance_policy (exit_kind, default_selection, approved_proxy_keys, allow_direct, revision, updated_at) VALUES ('provider_connection', 'system', '{}', true, 2, '2026-12-10 17:15:02.393138+00');
INSERT INTO public.proxy_instance_policy (exit_kind, default_selection, approved_proxy_keys, allow_direct, revision, updated_at) VALUES ('remote_mcp', 'system', '{}', true, 2, '2026-12-10 17:15:02.393138+00');
INSERT INTO public.proxy_instance_policy (exit_kind, default_selection, approved_proxy_keys, allow_direct, revision, updated_at) VALUES ('node_download', 'system', '{}', true, 2, '2026-12-10 17:15:02.393138+00');


--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
--

--
-- PostgreSQL database dump complete
--


