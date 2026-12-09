import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(here, '..', '..');
const migrationsDir = path.join(
  repoRoot,
  'packages',
  'control-plane',
  'src',
  'main',
  'resources',
  'db',
  'migration',
);
const manifestPath = path.join(here, 'persistence-manifest.json');
const ragFixtureDir = path.join(repoRoot, 'spec', 'fixtures', 'rag');

const DOMAIN_BY_TABLE = new Map();
const SCOPE_BY_TABLE = new Map();
const RLS_TARGET_BY_TABLE = new Map();
const TX_BY_TABLE = new Map();

function assignDomain(domain, names) {
  for (const name of names) {
    DOMAIN_BY_TABLE.set(name, domain);
  }
}

function assignScope(scope, names) {
  for (const name of names) {
    SCOPE_BY_TABLE.set(name, scope);
  }
}

function assignRls(target, names) {
  for (const name of names) {
    RLS_TARGET_BY_TABLE.set(name, target);
  }
}

function assignTx(boundary, names) {
  for (const name of names) {
    const list = TX_BY_TABLE.get(name) ?? [];
    if (!list.includes(boundary)) {
      list.push(boundary);
    }
    TX_BY_TABLE.set(name, list);
  }
}

assignDomain('identity', [
  'users',
  'instance_identity',
  'instance_owner',
  'org_units',
  'org_unit_members',
  'org_unit_preset_bindings',
  'grant_presets',
  'grant_preset_atoms',
  'grant_preset_bindings',
  'agent_principal_preset_bindings',
  'grants',
  'permission_sets',
]);
assignDomain('workspace', [
  'workspaces',
  'workspace_agents',
  'workspace_execution_specs',
  'workspace_imports',
  'workspace_job_history',
  'workspace_jobs',
  'workspace_lifecycle_operations',
  'workspace_mcp_disabled',
  'workspace_member_permission_defaults',
  'workspace_roots',
  'workspace_tasks',
  'task_execution_links',
  'terminal_sandboxes',
]);
assignDomain('session', [
  'sessions',
  'session_allowed_config',
  'session_branches',
  'session_config_overrides',
  'session_follow_up_items',
  'session_fork_requests',
  'session_operations',
  'session_participant_cursors',
  'session_participants',
  'session_plugin_bindings',
  'session_temporary_grants',
  'messages',
  'chat_runs',
  'chat_run_child_joins',
  'chat_run_guidance',
  'chat_run_history',
  'chat_run_provider_requests',
  'chat_run_transport_attempts',
  'run_checkpoints',
  'context_events',
  'context_projections',
  'context_source_hashes',
  'inbox',
  'approval_requests',
  'approval_history',
  'judge_decisions',
  'agent_graph_checkpoint_lineages',
  'agent_graph_checkpoint_writes',
  'agent_graph_checkpoints',
  'task_plans',
  'task_items',
  'team_tasks',
  'conversation_threads',
  'inter_session_messages',
  'user_questions',
]);
assignDomain('collaboration', [
  'announcements',
  'announcement_reads',
  'announcement_subscriptions',
  'calendars',
  'calendar_events',
  'calendar_reminder_configs',
  'collab_decisions',
  'scratchpad_containers',
  'scratchpad_notebooks',
]);
assignDomain('automation', [
  'trigger_events',
  'trigger_subscriptions',
  'trigger_deliveries',
  'trigger_schedule_occurrences',
  'human_notifications',
  'webhook_endpoints',
  'webhook_receipts',
  'scheduled_tasks',
]);
assignDomain('rag', ['document_chunks']);
assignDomain('harness', [
  'harness_sources',
  'harness_sessions',
  'harness_events',
  'harness_event_chunks',
  'harness_imports',
  'harness_import_items',
  'harness_dsh_v4_sessions',
  'harness_dsh_v4_session_edges',
  'harness_dsh_v4_events',
  'harness_dsh_v4_tasks',
  'harness_dsh_v4_todos',
  'harness_dsh_v4_subagents',
  'harness_dsh_v4_attachments',
  'harness_raw_snapshots',
  'harness_raw_frames',
]);
assignDomain('config', [
  'config',
  'config_audit',
  'config_layer_bounds',
  'config_keys',
  'config_locks',
  'user_layout_preferences',
]);
assignDomain('mcp', [
  'mcp_attempts',
  'mcp_budget_caps',
  'mcp_budget_counters',
  'mcp_budget_entries',
  'mcp_budget_instance_limits',
  'mcp_dispatch_history',
  'mcp_instance_servers',
  'mcp_invocations',
  'mcp_packages',
  'mcp_remote_servers',
  'mcp_stdio_servers',
  'mcp_tool_aliases',
  'mcp_workspace_materialization_state',
  'mcp_workspace_materializations',
]);
assignDomain('provider', [
  'provider_connection_audit',
  'provider_connection_model_limits',
  'provider_connection_profiles',
  'provider_connections',
  'provider_credential_leases',
  'credentials',
  'credential_events',
  'credential_leases',
  'oauth_credentials',
  'proxy_registry',
  'proxy_instance_policy',
  'proxy_workspace_policy',
  'proxy_session_selection',
  'proxy_run_freeze',
]);
assignDomain('plugin', [
  'plugins',
  'plugin_bindings',
  'plugin_index_declarations',
  'plugin_kv',
  'plugin_records',
]);
assignDomain('security', [
  'audit_logs',
  'files',
  'blob_objects',
  'message_attachments',
  'session_draft_files',
  'harness_attachment_links',
  'policy_rules',
  'tool_faces',
  'agent_principals',
  'agent_template_presets',
  'agent_templates',
  'agent_user_data_consents',
  'memories',
  'memory_refs',
  'agent_lineage_invocations',
  'agent_run_tokens',
  'skills',
  'skill_bindings',
  'policy_revision',
  'tool_descriptors',
  'tool_settings',
  'decision_guard_profiles',
  'decision_ledger',
  'guard_surface_applications',
]);

const direct = (keys = ['workspace_id']) => ({ kind: 'direct', keys });
assignScope(direct(), [
  'announcements',
  'approval_requests',
  'calendar_reminder_configs',
  'chat_runs',
  'collab_decisions',
  'guard_surface_applications',
  'context_events',
  'context_projections',
  'context_source_hashes',
  'document_chunks',
  'files',
  'harness_sources',
  'harness_sessions',
  'harness_events',
  'harness_event_chunks',
  'harness_attachment_links',
  'harness_imports',
  'harness_import_items',
  'harness_dsh_v4_sessions',
  'harness_dsh_v4_session_edges',
  'harness_dsh_v4_events',
  'harness_dsh_v4_tasks',
  'harness_dsh_v4_todos',
  'harness_dsh_v4_subagents',
  'harness_dsh_v4_attachments',
  'harness_raw_snapshots',
  'harness_raw_frames',
  'human_notifications',
  'mcp_budget_entries',
  'mcp_invocations',
  'mcp_remote_servers',
  'mcp_stdio_servers',
  'mcp_tool_aliases',
  'mcp_workspace_materialization_state',
  'mcp_workspace_materializations',
  'oauth_credentials',
  'plugin_bindings',
  'provider_credential_leases',
  'sessions',
  'task_execution_links',
  'task_plans',
  'team_tasks',
  'terminal_sandboxes',
  'trigger_events',
  'trigger_subscriptions',
  'inter_session_messages',
  'workspace_agents',
  'workspace_execution_specs',
  'workspace_imports',
  'workspace_jobs',
  'workspace_lifecycle_operations',
  'workspace_mcp_disabled',
  'workspace_member_permission_defaults',
  'workspace_roots',
  'workspace_tasks',
]);
assignScope({ kind: 'mixed', keys: ['layer', 'user_id', 'workspace_id'] }, ['config']);
assignScope({ kind: 'mixed', keys: ['layer', 'scope_id'] }, ['config_layer_bounds']);
assignScope({ kind: 'mixed', keys: ['scope', 'scope_id'] }, [
  'agent_template_presets',
  'agent_templates',
]);
assignScope({ kind: 'mixed', keys: ['owner_user_id', 'workspace_id'] }, ['calendar_events']);
assignScope({ kind: 'mixed', keys: ['owner_user_id', 'workspace_id'] }, ['files']);
assignScope({ kind: 'mixed', keys: ['user_id', 'workspace_id'] }, ['audit_logs']);
assignScope({ kind: 'mixed', keys: ['user_id', 'workspace_id'] }, ['user_layout_preferences']);
assignScope({ kind: 'mixed', keys: ['layer', 'scope_id'] }, ['tool_settings']);
assignScope({ kind: 'direct', keys: ['id'] }, ['workspaces']);
assignScope({ kind: 'owner', keys: ['owner_user_id', 'principal_id'] }, ['decision_guard_profiles']);
assignScope(
  { kind: 'owner', keys: ['owner_principal_kind', 'owner_principal_id'] },
  ['calendars'],
);
assignScope({ kind: 'derived', via: 'sessions.workspace_id' }, [
  'agent_graph_checkpoint_lineages',
  'approval_history',
  'chat_run_guidance',
  'chat_run_history',
  'chat_run_provider_requests',
  'chat_run_transport_attempts',
  'context_events',
  'context_projections',
  'inbox',
  'judge_decisions',
  'messages',
  'session_allowed_config',
  'session_branches',
  'session_config_overrides',
  'session_follow_up_items',
  'session_fork_requests',
  'session_operations',
  'session_participant_cursors',
  'session_participants',
  'session_plugin_bindings',
  'session_temporary_grants',
  'message_attachments',
  'session_draft_files',
  'conversation_threads',
  'user_questions',
]);
assignScope({ kind: 'derived', via: 'trigger_events.workspace_id' }, [
  'trigger_deliveries',
  'webhook_receipts',
]);
assignScope({ kind: 'derived', via: 'trigger_subscriptions.workspace_id' }, [
  'webhook_endpoints',
]);
assignScope({ kind: 'derived', via: 'scheduled_tasks.id' }, [
  'trigger_schedule_occurrences',
]);
assignScope({ kind: 'derived', via: 'workspace_jobs.workspace_id' }, [
  'workspace_job_history',
]);
assignScope({ kind: 'derived', via: 'task_plans.run_id/session_id' }, ['task_items']);
assignScope({ kind: 'derived', via: 'chat_runs.run_id' }, ['agent_graph_checkpoints']);
assignScope({ kind: 'derived', via: 'chat_runs.run_id' }, ['agent_graph_checkpoint_writes']);
assignScope({ kind: 'derived', via: 'mcp_invocations.id' }, [
  'mcp_attempts',
  'mcp_dispatch_history',
]);
assignScope({ kind: 'derived', via: 'plugin_bindings.workspace_id' }, [
  'plugin_index_declarations',
  'plugin_kv',
  'plugin_records',
]);
assignScope({ kind: 'owner', keys: ['owner_type', 'owner_id'] }, [
  'credentials',
  'credential_events',
  'credential_leases',
  'provider_connections',
  'provider_connection_audit',
  'provider_connection_model_limits',
  'mcp_instance_servers',
  'skill_bindings',
]);
assignScope(
  { kind: 'owner', keys: ['owner_principal_type', 'owner_principal_id'] },
  ['scratchpad_containers'],
);
assignScope({ kind: 'derived', via: 'scratchpad_containers.id' }, ['scratchpad_notebooks']);
assignScope({ kind: 'derived', via: 'sessions.workspace_id' }, ['proxy_session_selection']);
assignScope({ kind: 'derived', via: 'chat_runs.workspace_id' }, ['proxy_run_freeze']);
assignScope(
  { kind: 'derived', via: 'provider_connections.id' },
  ['provider_connection_profiles'],
);
assignScope({ kind: 'instance' }, [
  'agent_principals',
  'agent_principal_preset_bindings',
  'agent_user_data_consents',
  'memories',
  'memory_refs',
  'agent_lineage_invocations',
  'agent_run_tokens',
  'config_keys',
  'config_locks',
  'grant_presets',
  'grant_preset_atoms',
  'grant_preset_bindings',
  'grants',
  'instance_identity',
  'instance_owner',
  'mcp_budget_caps',
  'mcp_budget_counters',
  'mcp_budget_instance_limits',
  'mcp_packages',
  'org_unit_members',
  'org_unit_preset_bindings',
  'org_units',
  'permission_sets',
  'plugins',
  'policy_rules',
  'tool_faces',
  'tool_descriptors',
  'users',
  'skills',
  'policy_revision',
]);

assignRls('force', [
  'announcements',
  'approval_requests',
  'calendar_reminder_configs',
  'chat_runs',
  'collab_decisions',
  'context_events',
  'context_projections',
  'context_source_hashes',
  'document_chunks',
  'files',
  'harness_sources',
  'harness_sessions',
  'harness_events',
  'harness_event_chunks',
  'harness_attachment_links',
  'harness_imports',
  'harness_import_items',
  'harness_dsh_v4_sessions',
  'harness_dsh_v4_session_edges',
  'harness_dsh_v4_events',
  'harness_dsh_v4_tasks',
  'harness_dsh_v4_todos',
  'harness_dsh_v4_subagents',
  'harness_dsh_v4_attachments',
  'harness_raw_snapshots',
  'harness_raw_frames',
  'human_notifications',
  'mcp_budget_entries',
  'mcp_invocations',
  'mcp_remote_servers',
  'mcp_stdio_servers',
  'mcp_tool_aliases',
  'mcp_workspace_materialization_state',
  'mcp_workspace_materializations',
  'plugin_bindings',
  'scratchpad_containers',
  'scratchpad_notebooks',
  'provider_credential_leases',
  'sessions',
  'task_execution_links',
  'task_plans',
  'team_tasks',
  'terminal_sandboxes',
  'trigger_events',
  'trigger_subscriptions',
  'inter_session_messages',
  'workspace_agents',
  'workspace_execution_specs',
  'workspace_imports',
  'workspace_jobs',
  'workspace_lifecycle_operations',
  'workspace_mcp_disabled',
  'workspace_member_permission_defaults',
  'workspace_roots',
  'workspace_tasks',
  'workspaces',
]);
assignRls('parent', [
  'agent_graph_checkpoint_lineages',
  'approval_history',
  'chat_run_guidance',
  'chat_run_history',
  'chat_run_provider_requests',
  'chat_run_transport_attempts',
  'inbox',
  'judge_decisions',
  'messages',
  'session_allowed_config',
  'session_branches',
  'session_config_overrides',
  'session_follow_up_items',
  'session_fork_requests',
  'session_operations',
  'session_participant_cursors',
  'session_participants',
  'session_plugin_bindings',
  'session_temporary_grants',
  'conversation_threads',
  'user_questions',
  'trigger_deliveries',
  'trigger_schedule_occurrences',
  'webhook_endpoints',
  'webhook_receipts',
  'workspace_job_history',
  'task_items',
  'agent_graph_checkpoints',
  'agent_graph_checkpoint_writes',
  'message_attachments',
  'session_draft_files',
  'mcp_attempts',
  'mcp_dispatch_history',
  'plugin_index_declarations',
  'plugin_kv',
  'plugin_records',
]);
assignRls('not-applicable', [
  'agent_principals',
  'agent_principal_preset_bindings',
  'agent_user_data_consents',
  'memories',
  'memory_refs',
  'agent_lineage_invocations',
  'agent_run_tokens',
  'audit_logs',
  'calendars',
  'calendar_events',
  'blob_objects',
  'config',
  'config_audit',
  'config_layer_bounds',
  'config_keys',
  'config_locks',
  'credential_events',
  'credential_leases',
  'credentials',
  'grant_presets',
  'grant_preset_atoms',
  'grant_preset_bindings',
  'grants',
  'instance_identity',
  'instance_owner',
  'mcp_budget_caps',
  'mcp_budget_counters',
  'mcp_budget_instance_limits',
  'mcp_instance_servers',
  'mcp_packages',
  'oauth_credentials',
  'org_unit_members',
  'org_unit_preset_bindings',
  'org_units',
  'permission_sets',
  'plugins',
  'policy_rules',
  'provider_connection_audit',
  'provider_connection_model_limits',
  'provider_connection_profiles',
  'provider_connections',
  'tool_descriptors',
  'tool_faces',
  'tool_settings',
  'user_layout_preferences',
  'users',
]);

assignTx('rag-workspace-write', ['document_chunks', 'audit_logs']);
assignTx('harness-session-import', [
  'harness_sources',
  'harness_sessions',
  'harness_events',
  'harness_event_chunks',
  'harness_attachment_links',
]);
assignTx('trigger-event-fanout', [
  'trigger_events',
  'trigger_subscriptions',
  'trigger_deliveries',
]);
assignTx('trigger-delivery-action', ['trigger_deliveries', 'human_notifications']);
assignTx('schedule-occurrence', [
  'scheduled_tasks',
  'trigger_schedule_occurrences',
  'trigger_events',
]);
assignTx('workspace-task-completion', [
  'workspace_tasks',
  'audit_logs',
  'trigger_subscriptions',
  'trigger_events',
]);
assignTx('calendar-reminder-projection', [
  'calendar_events',
  'calendar_reminder_configs',
  'scheduled_tasks',
  'trigger_subscriptions',
]);

const TRANSACTION_BOUNDARIES = [
  {
    id: 'rag-workspace-write',
    scope: 'document_chunks + audit_logs success row',
    rule:
      'Every RAG statement runs in one CP transaction after set_config(app.workspace_id, <uuid>, true); the success audit row joins that transaction. A failure audit uses REQUIRES_NEW so rollback cannot erase it.',
    sources: [
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/rag/RagWorkspaceTransaction.java',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/rag/RagAudit.java',
    ],
  },
  {
    id: 'trigger-event-fanout',
    scope: 'trigger_events + trigger_subscriptions + trigger_deliveries',
    rule:
      'The fact insert, subscription snapshot, delivery inserts and fanout_at claim share one transaction. (subscription_id, event_id) is the delivery dedupe key; event_key is the global fact dedupe key.',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V224__trigger_foundation.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/trigger/TriggerFanoutService.java',
    ],
  },
  {
    id: 'trigger-delivery-action',
    scope: 'trigger_deliveries + action-owned rows',
    rule:
      'A leased delivery is settled by CAS. The stable delivery id is the downstream idempotency key; notify_human inserts are deduped by (delivery_id, recipient_user_id).',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V224__trigger_foundation.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/trigger/TriggerDeliveryActionService.java',
    ],
  },
  {
    id: 'schedule-occurrence',
    scope: 'scheduled_tasks + trigger_schedule_occurrences + trigger_events',
    rule:
      'The scanner claims scheduled_tasks, inserts one occurrence, publishes one schedule.due fact and advances next_fire_at in one transaction. (schedule_id, occurrence_key) is the occurrence identity.',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V229__trigger_schedule_occurrences.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/scheduled/CalendarReminderDueService.java',
    ],
  },
  {
    id: 'workspace-task-completion',
    scope: 'workspace_tasks + audit_logs + trigger_subscriptions + trigger_events',
    rule:
      'Only the CAS transition in_progress -> completed publishes workspace_task.completed. The CAS, audit row, route projection and event fact share the service transaction; event_key embeds task id and post-CAS revision.',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V212__collab_task_panel.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/WorkspaceTaskService.java',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/WorkspaceTaskSupport.java',
    ],
  },
  {
    id: 'calendar-reminder-projection',
    scope: 'calendar_events + calendar_reminder_configs + scheduled_tasks + trigger_subscriptions',
    rule:
      'The calendar occurrence remains authoritative; reminder configuration is a projection keyed by occurrence_key and offset, and scheduled_tasks is only the time source. Update/cancel must retire or re-arm the old projection.',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V213__collab_calendar.sql',
      'packages/control-plane/src/main/resources/db/migration/V230__calendar_starting_soon_reminders.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/calendar/CalendarService.java',
    ],
  },
  {
    id: 'harness-session-import',
    scope:
      'harness_sources + harness_sessions + harness_events + harness_event_chunks + harness_attachment_links',
    rule:
      'A source session is replaced atomically after set_config(app.workspace_id, <uuid>, true); the session projection, events, chunks and typed attachment links share one transaction. Existing files.blob bytes are never copied.',
    sources: [
      'packages/control-plane/src/main/resources/db/migration/V243__task1819_harness_history.sql',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/harness/JdbcHarnessHistoryStore.java',
      'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/harness/HarnessImportService.java',
    ],
  },
];

function stripLineComments(sql) {
  return sql.replace(/--[^\n\r]*/g, '');
}

function normalizeSpace(value) {
  return value.replace(/\s+/g, ' ').trim();
}

function unquoteIdentifier(value) {
  return value.replace(/^"|"$/g, '');
}

function splitTopLevel(value) {
  const parts = [];
  let start = 0;
  let depth = 0;
  let quote = false;
  for (let index = 0; index < value.length; index += 1) {
    const char = value[index];
    if (char === "'") {
      if (quote && value[index + 1] === "'") {
        index += 1;
        continue;
      }
      quote = !quote;
      continue;
    }
    if (quote) {
      continue;
    }
    if (char === '(') {
      depth += 1;
    } else if (char === ')') {
      depth -= 1;
    } else if (char === ',' && depth === 0) {
      parts.push(value.slice(start, index));
      start = index + 1;
    }
  }
  parts.push(value.slice(start));
  return parts.map(part => part.trim()).filter(Boolean);
}

function balancedEnd(sql, openIndex) {
  let depth = 1;
  let quote = false;
  for (let index = openIndex + 1; index < sql.length; index += 1) {
    const char = sql[index];
    if (char === "'") {
      if (quote && sql[index + 1] === "'") {
        index += 1;
        continue;
      }
      quote = !quote;
      continue;
    }
    if (quote) {
      continue;
    }
    if (char === '(') {
      depth += 1;
    } else if (char === ')') {
      depth -= 1;
      if (depth === 0) {
        return index;
      }
    }
  }
  throw new Error(`unbalanced parenthesis at ${openIndex}`);
}

function sha256(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

function fileSha256(filePath) {
  return sha256(fs.readFileSync(filePath));
}

export function latestMigrationCommit(fileName) {
  const migrationPath = path.relative(repoRoot, path.join(migrationsDir, fileName))
    .split(path.sep)
    .join('/');
  const head = execFileSync(
    'git',
    ['-C', repoRoot, 'log', '-1', '--format=%H', '--', migrationPath],
    { encoding: 'utf8' },
  ).trim();
  if (!/^[0-9a-f]{40}$/.test(head)) {
    throw new Error(`latest migration is not committed: ${fileName}`);
  }
  return head;
}

function migrationFiles() {
  return fs
    .readdirSync(migrationsDir)
    .filter(name => /^V\d+__.*\.sql$/.test(name))
    .sort((left, right) => Number(left.slice(1).split('__')[0]) - Number(right.slice(1).split('__')[0]));
}

function tableColumnsFromDefinition(table, definition) {
  const normalized = normalizeSpace(definition);
  const unique = normalized.match(
    /^(?:CONSTRAINT\s+("?[A-Za-z0-9_]+"?)\s+)?UNIQUE\s*\(([\s\S]*)\)/i,
  );
  if (unique) {
    return {
      uniqueConstraint: {
        name: unique[1] ? unquoteIdentifier(unique[1]) : `${table}_unique`,
        columns: splitTopLevel(unique[2]).map(normalizeSpace),
        source: null,
      },
    };
  }
  if (/^(CONSTRAINT|PRIMARY|FOREIGN|CHECK|EXCLUDE)\b/i.test(normalized)) {
    return {};
  }
  const column = normalized.match(/^"?([A-Za-z0-9_]+)"?\s+/);
  if (!column) {
    return {};
  }
  const name = column[1].toLowerCase();
  if (/\bUNIQUE\b/i.test(normalized)) {
    return {
      column: name,
      uniqueConstraint: {
        name: `${table}_${name}_key`,
        columns: [name],
        source: null,
      },
    };
  }
  return { column: name };
}

function parseTablesAndIndexes() {
  const tables = new Map();
  const everCreated = new Set();
  const dropped = new Set();
  const renameEvents = [];
  const files = migrationFiles();

  for (const file of files) {
    const raw = fs.readFileSync(path.join(migrationsDir, file), 'utf8');
    const sql = stripLineComments(raw);
    const events = [];

    for (const match of sql.matchAll(
      /CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s*\(/gi,
    )) {
      events.push({ pos: match.index, type: 'create-table', match });
    }
    for (const match of sql.matchAll(
      /DROP\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'drop-table', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+RENAME\s+TO\s+"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'rename-table', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+ADD\s+COLUMN(?:\s+IF\s+NOT\s+EXISTS)?\s+/gi,
    )) {
      events.push({ pos: match.index, type: 'add-column', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+DROP\s+COLUMN(?:\s+IF\s+EXISTS)?\s+"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'drop-column', match });
    }
    for (const match of sql.matchAll(
      /CREATE\s+(UNIQUE\s+)?INDEX(?:\s+CONCURRENTLY)?(?:\s+IF\s+NOT\s+EXISTS)?\s+"?([A-Za-z0-9_]+)"?\s+ON\s+(?:ONLY\s+)?(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s*(?:USING\s+([A-Za-z0-9_]+)\s*)?\(/gi,
    )) {
      events.push({ pos: match.index, type: 'create-index', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+ADD\s+CONSTRAINT\s+"?([A-Za-z0-9_]+)"?\s+UNIQUE\s*\(/gi,
    )) {
      events.push({ pos: match.index, type: 'add-unique', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+DROP\s+CONSTRAINT(?:\s+IF\s+EXISTS)?\s+"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'drop-constraint', match });
    }
    for (const match of sql.matchAll(
      /DROP\s+INDEX(?:\s+CONCURRENTLY)?(?:\s+IF\s+EXISTS)?\s+"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'drop-index', match });
    }
    for (const match of sql.matchAll(
      /ALTER\s+TABLE(?:\s+IF\s+EXISTS)?\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?\s+(ENABLE|FORCE)\s+ROW\s+LEVEL\s+SECURITY/gi,
    )) {
      events.push({ pos: match.index, type: 'rls', match });
    }
    for (const match of sql.matchAll(
      /CREATE\s+POLICY\s+"?([A-Za-z0-9_]+)"?\s+ON\s+(?:"public"\.)?"?([A-Za-z0-9_]+)"?/gi,
    )) {
      events.push({ pos: match.index, type: 'policy', match });
    }

    events.sort((left, right) => left.pos - right.pos);

    for (const event of events) {
      const { match } = event;
      if (event.type === 'create-table') {
        const name = unquoteIdentifier(match[1]);
        const open = sql.indexOf('(', match.index + match[0].length - 1);
        const close = balancedEnd(sql, open);
        const body = sql.slice(open + 1, close);
        const table = {
          name,
          createdIn: file,
          renamedFrom: [],
          renamedIn: [],
          columns: new Set(),
          uniqueConstraints: [],
          indexes: [],
          rls: { enabled: false, forced: false, policies: [] },
        };
        for (const definition of splitTopLevel(body)) {
          const parsed = tableColumnsFromDefinition(name, definition);
          if (parsed.column) {
            table.columns.add(parsed.column);
          }
          if (parsed.uniqueConstraint) {
            table.uniqueConstraints.push({
              ...parsed.uniqueConstraint,
              source: file,
            });
          }
        }
        tables.set(name, table);
        everCreated.add(name);
        dropped.delete(name);
        continue;
      }

      if (event.type === 'drop-table') {
        const name = unquoteIdentifier(match[1]);
        tables.delete(name);
        dropped.add(name);
        continue;
      }

      if (event.type === 'drop-index') {
        const indexName = unquoteIdentifier(match[1]);
        for (const candidate of tables.values()) {
          candidate.indexes = candidate.indexes.filter(index => index.name !== indexName);
        }
        continue;
      }

      if (event.type === 'rename-table') {
        const from = unquoteIdentifier(match[1]);
        const to = unquoteIdentifier(match[2]);
        const table = tables.get(from);
        if (table) {
          tables.delete(from);
          table.name = to;
          table.renamedFrom.push(from);
          table.renamedIn.push(file);
          tables.set(to, table);
        }
        renameEvents.push({ from, to, file });
        continue;
      }

      const name = unquoteIdentifier(
        event.type === 'create-index'
          ? match[3]
          : event.type === 'policy'
            ? match[2]
            : match[1],
      );
      const table = tables.get(name);
      if (!table) {
        continue;
      }

      if (event.type === 'add-column') {
        const end = sql.indexOf(';', match.index + match[0].length);
        const body = sql.slice(match.index + match[0].length, end >= 0 ? end : undefined);
        for (const definition of splitTopLevel(body)) {
          const parsed = tableColumnsFromDefinition(
            table.name,
            definition.replace(/^ADD\s+COLUMN(?:\s+IF\s+NOT\s+EXISTS)?\s+/i, ''),
          );
          if (parsed.column) {
            table.columns.add(parsed.column);
          }
          if (parsed.uniqueConstraint) {
            table.uniqueConstraints.push({ ...parsed.uniqueConstraint, source: file });
          }
        }
        continue;
      }
      if (event.type === 'drop-column') {
        table.columns.delete(unquoteIdentifier(match[2]).toLowerCase());
        continue;
      }
      if (event.type === 'rls') {
        const mode = match[2].toUpperCase();
        if (mode === 'ENABLE') {
          table.rls.enabled = true;
        } else {
          table.rls.forced = true;
        }
        continue;
      }
      if (event.type === 'policy') {
        table.rls.policies.push({
          name: unquoteIdentifier(match[1]),
          source: file,
        });
        continue;
      }
      if (event.type === 'add-unique') {
        const open = sql.indexOf('(', match.index + match[0].length - 1);
        const close = balancedEnd(sql, open);
        table.uniqueConstraints = table.uniqueConstraints.filter(
          constraint => constraint.name !== unquoteIdentifier(match[2]),
        );
        table.uniqueConstraints.push({
          name: unquoteIdentifier(match[2]),
          columns: splitTopLevel(sql.slice(open + 1, close)).map(normalizeSpace),
          source: file,
        });
        continue;
      }
      if (event.type === 'drop-constraint') {
        const constraintName = unquoteIdentifier(match[2]);
        table.uniqueConstraints = table.uniqueConstraints.filter(
          constraint => constraint.name !== constraintName,
        );
        continue;
      }
      if (event.type === 'create-index') {
        const open = sql.indexOf('(', match.index + match[0].length - 1);
        const close = balancedEnd(sql, open);
        const tail = sql.slice(close + 1, sql.indexOf(';', close));
        const predicateMatch = tail.match(/\bWHERE\s+([\s\S]+)$/i);
        const indexName = unquoteIdentifier(match[2]);
        table.indexes = table.indexes.filter(index => index.name !== indexName);
        table.indexes.push({
          name: indexName,
          unique: Boolean(match[1]),
          method: (match[4] || 'btree').toLowerCase(),
          columns: splitTopLevel(sql.slice(open + 1, close)).map(normalizeSpace),
          predicate: predicateMatch ? normalizeSpace(predicateMatch[1]) : null,
          source: file,
        });
      }
    }
  }

  return {
    files,
    tables,
    everCreated,
    dropped,
    renameEvents,
  };
}

function domainFor(name) {
  return DOMAIN_BY_TABLE.get(name) ?? 'unclassified';
}

function scopeFor(name, columns) {
  if (SCOPE_BY_TABLE.has(name)) {
    return SCOPE_BY_TABLE.get(name);
  }
  if (columns.has('workspace_id')) {
    return { kind: 'direct', keys: ['workspace_id'] };
  }
  return { kind: 'instance' };
}

function versioningFor(table) {
  const domainVersion = table.name.match(/_v(\d+)_/)?.[1];
  const versioning = {
    ...(domainVersion ? { domainVersion: `v${domainVersion}` } : {}),
    ...(table.columns.has('format_family') ? { formatFamilyColumn: 'format_family' } : {}),
    ...(table.columns.has('detected_format_version')
      ? { formatVersionColumn: 'detected_format_version' }
      : table.columns.has('source_format_version')
        ? { formatVersionColumn: 'source_format_version' }
        : table.columns.has('format_version')
          ? { formatVersionColumn: 'format_version' }
          : {}),
    ...(table.columns.has('adapter_version') ? { adapterVersionColumn: 'adapter_version' } : {}),
    ...(table.columns.has('normalized_schema_version')
      ? { normalizedSchemaVersionColumn: 'normalized_schema_version' }
      : {}),
    ...(table.columns.has('projection_domain')
      ? { projectionDomainColumn: 'projection_domain' }
      : {}),
  };
  return Object.keys(versioning).length > 0 ? versioning : undefined;
}

function rlsTargetFor(name) {
  return RLS_TARGET_BY_TABLE.get(name) ?? 'not-applicable';
}

function txFor(name) {
  return TX_BY_TABLE.get(name) ?? [];
}

export function buildManifest() {
  const parsed = parseTablesAndIndexes();
  const tables = [...parsed.tables.values()]
    .map(table => {
      const versioning = versioningFor(table);
      return {
        name: table.name,
        domain: domainFor(table.name),
        createdIn: table.createdIn,
        renamedFrom: table.renamedFrom,
        renamedIn: table.renamedIn,
        ownerRole: 'xihe_migrator',
        runtimeRole: 'xihe_cp_app',
        dataPlane: 'cp',
        workspaceScope: scopeFor(table.name, table.columns),
        ...(versioning ? { versioning } : {}),
        rls: {
          current: {
            enabled: table.rls.enabled,
            forced: table.rls.forced,
            policies: table.rls.policies,
          },
          target: rlsTargetFor(table.name),
        },
        indexes: table.indexes.sort((left, right) => left.name.localeCompare(right.name)),
        uniqueConstraints: table.uniqueConstraints.sort(
          (left, right) => left.name.localeCompare(right.name),
        ),
        transactionBoundaries: txFor(table.name),
      };
    })
    .sort((left, right) => left.name.localeCompare(right.name));

  const unclassified = tables.filter(table => table.domain === 'unclassified').map(table => table.name);
  if (unclassified.length > 0) {
    throw new Error(`unclassified tables: ${unclassified.join(', ')}`);
  }
  const retiredTables = [...parsed.dropped]
    .filter(name => !parsed.tables.has(name))
    .sort((left, right) => left.localeCompare(right));
  const forcedTables = tables.filter(table => table.rls.current.forced).map(table => table.name);

  const fixtureFiles = {
    seed: path.join(ragFixtureDir, 'seed.sql'),
    cases: path.join(ragFixtureDir, 'rag-seed.json'),
  };
  for (const fixture of Object.values(fixtureFiles)) {
    if (!fs.existsSync(fixture)) {
      throw new Error(`missing fixture: ${fixture}`);
    }
  }

  const files = parsed.files.map(name => ({
    name,
    sha256: fileSha256(path.join(migrationsDir, name)),
  }));
  const latestMigration = files.at(-1)?.name;
  if (!latestMigration) {
    throw new Error('no Flyway migrations found');
  }

  return {
    contract: 'persistence',
    version: 1,
    status: 'current-plus-target',
    generatedFrom: {
      repository: 'A03-xihe',
      head: latestMigrationCommit(latestMigration),
      sourceDir: 'packages/control-plane/src/main/resources/db/migration',
    },
    database: {
      engine: 'PostgreSQL',
      majorVersion: 17,
      extensions: ['vector', 'ltree'],
      ddlAuthority: 'Flyway',
      schemaValidation: 'Hibernate ddl-auto=validate',
    },
    roles: {
      xihe_bootstrap: {
        purpose: 'first-run database, role and extension bootstrap only',
        superuser: false,
        bypassRls: false,
        ownsSchema: false,
        ownsTables: false,
      },
      xihe_migrator: {
        purpose: 'Flyway migration and schema owner',
        superuser: false,
        bypassRls: false,
        ownsSchema: true,
        ownsTables: true,
      },
      xihe_cp_app: {
        purpose: 'CP runtime DML only',
        superuser: false,
        bypassRls: false,
        ownsSchema: false,
        ownsTables: false,
        privileges: ['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'USAGE', 'EXECUTE'],
      },
      agent: {
        purpose: 'no PostgreSQL role; Agent must not receive a DSN',
        exists: false,
      },
      runtime: {
        purpose: 'no PostgreSQL role; Runtime must not receive a DSN',
        exists: false,
      },
    },
    migrationInventory: {
      count: files.length,
      latest: files.at(-1)?.name ?? null,
      liveTableCount: tables.length,
      retiredTableCount: retiredTables.length,
      renameCount: parsed.renameEvents.length,
      retiredTables,
      files,
    },
    invariants: {
      ownership: [
        'Every table is created by Flyway and owned by xihe_migrator; xihe_cp_app never owns a table and never has DDL.',
        'No Agent or Runtime role exists. Neither process receives XIHE_PG_DSN or XIHE_CP_DATASOURCE_* credentials.',
        'CP is the only PostgreSQL data plane for contract tables. Research implementations consume the manifest and fixtures, not production migrations.',
      ],
      workspaceIsolation: [
        'direct scope requires a non-null workspace key and an RLS predicate matching app.workspace_id; a missing setting exposes zero rows and rejects writes.',
        'derived scope must be reached through the named parent path; a query that starts from the child table without a workspace-bearing parent join is non-conforming.',
        'owner scope is authorized by owner_type + owner_id and must not be widened by a caller-supplied workspace.',
        'instance scope is not tenant data; it must still be authorized by CP atoms and never treated as workspace-private.',
        'Workspace identity is a UUID; callers never supply a partition tuple that is not resolved by CP.',
      ],
      rls: [
        'current.enabled/current.forced are facts from V*.sql, not a promise about unlisted tables.',
        'target=force means the table must own a FORCE RLS policy before a language implementation may claim parity.',
        'target=parent means isolation is inherited from the named parent; the parent policy is the enforcement point.',
        'target=not-applicable covers instance, owner or mixed-scope rows; CP application authorization remains mandatory.',
      ],
      transactionBoundaries: TRANSACTION_BOUNDARIES,
      rag: {
        table: 'document_chunks',
        ownerRole: 'xihe_migrator',
        runtimeRole: 'xihe_cp_app',
        dimension: 768,
        distance: 'cosine',
        index: 'document_chunks_embedding_hnsw_idx',
        indexMethod: 'hnsw',
        workspaceKey: 'workspace_id',
        partitionColumns: [
          'workspace_id',
          'connection_owner_type',
          'connection_owner_id',
          'provider_connection_id',
          'api_type_id',
          'api_type_version',
          'model_id',
          'dimension',
        ],
        forbiddenPayload: ['content', 'embedding', 'credential', 'provider response'],
        auditActions: ['rag.ingest', 'rag.search', 'rag.stats', 'rag.delete'],
      },
    },
    fixtures: {
      rag: {
        json: 'spec/fixtures/rag/rag-seed.json',
        sql: 'spec/fixtures/rag/seed.sql',
        jsonSha256: fileSha256(fixtureFiles.cases),
        sqlSha256: fileSha256(fixtureFiles.seed),
      },
    },
    knownGaps: [
      {
        id: 'embedding-profile-workspace-layer',
        status: 'observed-gap',
        observed:
          'V201 declares embedding.profile writable at instance/user only, while the embedding contract describes workspace -> user -> instance resolution.',
        exactPath: 'packages/control-plane/src/main/resources/db/migration/V201__task1519_config_keys.sql',
        currentFact:
          'The fixture uses the user layer for the canonical profile so it does not depend on an unlanded workspace layer.',
        followUp: 'CP config owner must decide whether workspace-layer embedding profile is in scope.',
      },
      {
        id: 'rls-not-yet-table-wide',
        status: 'observed-gap',
        observed:
          'V243 added FORCE RLS to the five original harness tables; V255/V256/V258 add the same policy shape to harness ingress, DSH projects and raw replay.',
        exactPath: 'packages/control-plane/src/main/resources/db/migration/V235__rag_document_chunks.sql',
        currentFact:
          `${forcedTables.length} tables currently have current.forced=true; other workspace-scoped tables still rely on the intended force/parent split.`,
        followUp: 'Keep the two-workspace probe in the harness PostgreSQL test and add equivalent probes as other tables receive policies.',
      },
    ],
    tables,
  };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const manifest = buildManifest();
  fs.writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  console.log(
    `persistence manifest: ${manifest.migrationInventory.liveTableCount} live tables, ` +
      `${manifest.migrationInventory.count} migrations, ${manifest.migrationInventory.renameCount} renames`,
  );
}
