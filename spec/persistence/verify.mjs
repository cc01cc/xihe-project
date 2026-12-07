import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildManifest, latestMigrationCommit } from './generate-manifest.mjs';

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
const manifestSchemaPath = path.join(here, 'persistence-manifest.schema.json');
const ragFixturePath = path.join(repoRoot, 'spec', 'fixtures', 'rag', 'rag-seed.json');
const ragSeedPath = path.join(repoRoot, 'spec', 'fixtures', 'rag', 'seed.sql');
const ragSchemaPath = path.join(repoRoot, 'spec', 'fixtures', 'rag', 'rag-seed.schema.json');

const failures = [];

function check(condition, message) {
  if (!condition) {
    failures.push(message);
  }
}

function readJson(filePath) {
  return JSON.parse(fs.readFileSync(filePath, 'utf8'));
}

function sha256(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

function fileSha256(filePath) {
  return sha256(fs.readFileSync(filePath));
}

function uniqueIds(items, where) {
  const ids = new Set();
  for (const item of items) {
    check(typeof item.id === 'string' && item.id.length > 0, `${where}: id must be non-empty`);
    check(!ids.has(item.id), `${where}: duplicate id '${item.id}'`);
    ids.add(item.id);
  }
  return ids;
}

const manifest = readJson(manifestPath);
const manifestSchema = readJson(manifestSchemaPath);
const ragFixture = readJson(ragFixturePath);
const ragSchema = readJson(ragSchemaPath);
const generated = buildManifest();
const seedSql = fs.readFileSync(ragSeedPath, 'utf8');

check(manifest.contract === 'persistence', 'manifest.contract');
check(manifest.version === 1, 'manifest.version');
check(manifest.status === 'current-plus-target', 'manifest.status');
check(/^[0-9a-f]{40}$/.test(manifest.generatedFrom.head),
  'manifest.generatedFrom.head must be a full 40-character git SHA');
check(manifestSchema.$schema === 'https://json-schema.org/draft/2020-12/schema',
  'manifest schema $schema');
check(ragSchema.$schema === 'https://json-schema.org/draft/2020-12/schema',
  'RAG fixture schema $schema');
check(JSON.stringify(generated) === JSON.stringify(manifest),
  'manifest is stale: run node spec/persistence/generate-manifest.mjs');

const migrationNames = fs
  .readdirSync(migrationsDir)
  .filter(name => /^V\d+__.*\.sql$/.test(name))
  .sort((left, right) => Number(left.slice(1).split('__')[0]) - Number(right.slice(1).split('__')[0]));
const manifestNames = manifest.migrationInventory.files.map(file => file.name);
check(manifest.migrationInventory.count === migrationNames.length,
  'migrationInventory.count must match the V*.sql inventory');
check(manifest.migrationInventory.liveTableCount === manifest.tables.length,
  'migrationInventory.liveTableCount must equal tables.length');
check(manifest.migrationInventory.latest === migrationNames.at(-1),
  'migrationInventory.latest must be the last V*.sql file');
check(manifest.generatedFrom.head === latestMigrationCommit(migrationNames.at(-1)),
  'generatedFrom.head must be the commit that introduced the latest migration');
check(JSON.stringify(manifestNames) === JSON.stringify(migrationNames),
  'manifest migration file list must match the V*.sql inventory');
for (const file of manifest.migrationInventory.files) {
  const actual = fileSha256(path.join(migrationsDir, file.name));
  check(file.sha256 === actual, `migration hash mismatch: ${file.name}`);
}

const tableNames = new Set();
const domains = new Set([
  'identity',
  'workspace',
  'session',
  'collaboration',
  'automation',
  'rag',
  'harness',
  'config',
  'mcp',
  'provider',
  'plugin',
  'security',
]);
const scopeKinds = new Set(['direct', 'derived', 'owner', 'mixed', 'instance']);
const rlsTargets = new Set(['force', 'parent', 'not-applicable']);
const boundaryIds = new Set(
  manifest.invariants.transactionBoundaries.map(boundary => boundary.id),
);

for (const table of manifest.tables) {
  check(/^[a-z][a-z0-9_]*$/.test(table.name), `invalid table name '${table.name}'`);
  check(!tableNames.has(table.name), `duplicate table '${table.name}'`);
  tableNames.add(table.name);
  check(domains.has(table.domain), `${table.name}: unknown domain '${table.domain}'`);
  check(table.ownerRole === 'xihe_migrator', `${table.name}: ownerRole`);
  check(table.runtimeRole === 'xihe_cp_app', `${table.name}: runtimeRole`);
  check(table.dataPlane === 'cp', `${table.name}: dataPlane`);
  check(scopeKinds.has(table.workspaceScope.kind),
    `${table.name}: unknown workspaceScope '${table.workspaceScope.kind}'`);
  check(rlsTargets.has(table.rls.target), `${table.name}: unknown RLS target '${table.rls.target}'`);
  check(typeof table.rls.current.enabled === 'boolean', `${table.name}: rls.current.enabled`);
  check(typeof table.rls.current.forced === 'boolean', `${table.name}: rls.current.forced`);
  check(Array.isArray(table.rls.current.policies), `${table.name}: rls.current.policies`);
  if (table.rls.current.forced) {
    check(table.rls.current.enabled, `${table.name}: FORCE RLS requires ENABLE RLS`);
  }
  for (const policy of table.rls.current.policies) {
    check(migrationNames.includes(policy.source), `${table.name}: unknown policy source`);
  }
  for (const index of table.indexes) {
    check(migrationNames.includes(index.source), `${table.name}: unknown index source ${index.name}`);
  }
  for (const constraint of table.uniqueConstraints) {
    check(migrationNames.includes(constraint.source),
      `${table.name}: unknown constraint source ${constraint.name}`);
  }
  for (const boundary of table.transactionBoundaries) {
    check(boundaryIds.has(boundary), `${table.name}: unknown transaction boundary '${boundary}'`);
  }
  if (table.workspaceScope.kind === 'direct') {
    check(table.workspaceScope.keys.includes('workspace_id')
      || table.workspaceScope.keys.includes('id'), `${table.name}: direct scope lacks workspace key`);
  }
  if (table.workspaceScope.kind === 'mixed') {
    const keys = table.workspaceScope.keys;
    check(new Set(keys).size === keys.length, `${table.name}: duplicate mixed scope key`);
    check(
      keys.includes('workspace_id')
        || ((keys.includes('layer') || keys.includes('scope')) && keys.includes('scope_id')),
      `${table.name}: mixed scope must branch on workspace_id or layer/scope + scope_id`,
    );
  }
  if (table.versioning) {
    for (const [field, value] of Object.entries(table.versioning)) {
      check(typeof value === 'string' && value.length > 0,
        `${table.name}: versioning.${field} must be a non-empty string`);
    }
  }
}

check(manifest.migrationInventory.retiredTables.length
  === manifest.migrationInventory.retiredTableCount,
  'retiredTables must match retiredTableCount');
for (const retired of manifest.migrationInventory.retiredTables) {
  check(!tableNames.has(retired), `retired table ${retired} must not be live`);
}
check(manifest.roles.agent.exists === false, 'agent must have no PostgreSQL role');
check(manifest.roles.runtime.exists === false, 'runtime must have no PostgreSQL role');
check(manifest.roles.xihe_cp_app.superuser === false, 'xihe_cp_app must not be superuser');
check(manifest.roles.xihe_cp_app.bypassRls === false, 'xihe_cp_app must not bypass RLS');

const documentChunks = manifest.tables.find(table => table.name === 'document_chunks');
check(Boolean(documentChunks), 'document_chunks must be present');
if (documentChunks) {
  check(documentChunks.domain === 'rag', 'document_chunks.domain');
  check(documentChunks.workspaceScope.kind === 'direct', 'document_chunks.workspaceScope');
  check(documentChunks.workspaceScope.keys.includes('workspace_id'),
    'document_chunks.workspaceScope.workspace_id');
  check(documentChunks.rls.current.enabled === true, 'document_chunks RLS must be enabled');
  check(documentChunks.rls.current.forced === true, 'document_chunks RLS must be forced');
  check(documentChunks.rls.current.policies.some(
    policy => policy.name === 'document_chunks_workspace_isolation',
  ), 'document_chunks workspace policy');
  check(documentChunks.rls.target === 'force', 'document_chunks target RLS');
  check(documentChunks.transactionBoundaries.includes('rag-workspace-write'),
    'document_chunks transaction boundary');
  const hnsw = documentChunks.indexes.find(
    index => index.name === 'document_chunks_embedding_hnsw_idx',
  );
  check(Boolean(hnsw), 'document_chunks HNSW index');
  if (hnsw) {
    check(hnsw.method === 'hnsw', 'document_chunks HNSW method');
    check(hnsw.columns.some(column => column.includes('embedding')), 'HNSW embedding column');
  }
}

const requiredTableContracts = new Map([
  ['calendars', ['collaboration', 'owner', 'not-applicable']],
  ['config_layer_bounds', ['config', 'mixed', 'not-applicable']],
  ['session_config_overrides', ['session', 'derived', 'parent']],
  ['inter_session_messages', ['session', 'direct', 'force']],
  ['tool_descriptors', ['security', 'instance', 'not-applicable']],
  ['tool_settings', ['security', 'mixed', 'not-applicable']],
  ['user_layout_preferences', ['config', 'mixed', 'not-applicable']],
]);
for (const [name, [domain, scopeKind, rlsTarget]] of requiredTableContracts) {
  const table = manifest.tables.find(candidate => candidate.name === name);
  check(Boolean(table), `${name} must be present`);
  if (!table) continue;
  check(table.domain === domain, `${name}.domain`);
  check(table.workspaceScope.kind === scopeKind, `${name}.workspaceScope`);
  check(table.rls.target === rlsTarget, `${name}.rls.target`);
}

const harnessVersionContracts = new Map([
  ['harness_sources', { formatVersionColumn: 'detected_format_version' }],
  ['harness_sessions', { formatVersionColumn: 'source_format_version' }],
  ['harness_imports', { formatVersionColumn: 'format_version' }],
  ['harness_import_items', { formatVersionColumn: 'format_version' }],
  ['harness_dsh_v4_sessions', { domainVersion: 'v4', formatVersionColumn: 'format_version' }],
  ['harness_dsh_v4_session_edges', { domainVersion: 'v4' }],
  ['harness_dsh_v4_events', { domainVersion: 'v4' }],
  ['harness_dsh_v4_tasks', { domainVersion: 'v4' }],
  ['harness_dsh_v4_todos', { domainVersion: 'v4' }],
  ['harness_dsh_v4_subagents', { domainVersion: 'v4' }],
  ['harness_dsh_v4_attachments', { domainVersion: 'v4' }],
  ['harness_raw_snapshots', { formatVersionColumn: 'format_version' }],
  ['harness_raw_frames', {}],
]);
for (const [name, expected] of harnessVersionContracts) {
  const table = manifest.tables.find(candidate => candidate.name === name);
  check(Boolean(table), `${name} must be present`);
  if (!table) continue;
  check(table.domain === 'harness', `${name}.domain`);
  check(table.workspaceScope.kind === 'direct', `${name}.workspaceScope`);
  check(table.rls.target === 'force', `${name}.rls.target`);
  for (const [field, value] of Object.entries(expected)) {
    check(table.versioning?.[field] === value, `${name}.versioning.${field}`);
  }
}

check(manifest.invariants.rag.dimension === 768, 'RAG dimension must be 768');
check(manifest.invariants.rag.distance === 'cosine', 'RAG distance must be cosine');
check(manifest.invariants.rag.auditActions.length === 4, 'RAG audit actions');
check(manifest.fixtures.rag.jsonSha256 === fileSha256(ragFixturePath),
  'RAG fixture JSON hash mismatch');
check(manifest.fixtures.rag.sqlSha256 === fileSha256(ragSeedPath),
  'RAG fixture SQL hash mismatch');
for (const gap of manifest.knownGaps) {
  check(typeof gap.id === 'string' && gap.id.length > 0, 'known gap id');
  check(fs.existsSync(path.join(repoRoot, gap.exactPath)), `known gap path missing: ${gap.exactPath}`);
}

check(ragFixture.contract === 'rag-persistence', 'ragFixture.contract');
check(ragFixture.version === manifest.version, 'ragFixture.version must match manifest');
check(ragFixture.status === 'frozen', 'ragFixture.status');
check(ragFixture.table.name === 'document_chunks', 'ragFixture.table.name');
check(ragFixture.table.embeddingDimension === 768, 'ragFixture.table.embeddingDimension');
check(ragFixture.table.hnswIndex === 'document_chunks_embedding_hnsw_idx',
  'ragFixture.table.hnswIndex');
check(ragFixture.table.rlsPolicy === 'document_chunks_workspace_isolation',
  'ragFixture.table.rlsPolicy');

const canonicalIdSets = Object.values(ragFixture.canonicalIds).flatMap(value => Object.values(value));
check(new Set(canonicalIdSets).size === canonicalIdSets.length, 'canonical IDs must be unique');
const uuidPattern =
  /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const uuidCanonicalIds = [
  ...Object.values(ragFixture.canonicalIds.workspaces),
  ...Object.values(ragFixture.canonicalIds.users),
  ...Object.values(ragFixture.canonicalIds.providerConnections),
  ...Object.values(ragFixture.canonicalIds.documents),
  ...Object.values(ragFixture.canonicalIds.chunks),
  ...Object.values(ragFixture.canonicalIds.configRows),
];
for (const value of uuidCanonicalIds) {
  check(uuidPattern.test(value), `canonical id is not a UUID: ${value}`);
}

const profileIds = new Set(Object.values(ragFixture.canonicalIds.profiles));
const workspaceIds = new Set(Object.values(ragFixture.canonicalIds.workspaces));
const userIds = new Set(Object.values(ragFixture.canonicalIds.users));
const docIds = new Set(Object.values(ragFixture.canonicalIds.documents));
const chunkIds = new Set(Object.values(ragFixture.canonicalIds.chunks));
uniqueIds(ragFixture.profiles, 'ragFixture.profiles');
uniqueIds(ragFixture.chunks, 'ragFixture.chunks');
uniqueIds(ragFixture.cases, 'ragFixture.cases');

for (const profile of ragFixture.profiles) {
  check(profileIds.has(profile.id), `unknown profile id '${profile.id}'`);
  check(workspaceIds.has(profile.workspaceId), `unknown profile workspace '${profile.workspaceId}'`);
  check(userIds.has(profile.userId), `unknown profile user '${profile.userId}'`);
  check(profile.profileScope === 'user', `${profile.id}: profileScope`);
  check(profile.configRow.layer === 'user', `${profile.id}: configRow.layer`);
  check(profile.configRow.domain === 'embedding', `${profile.id}: configRow.domain`);
  check(profile.configRow.configKey === 'profile', `${profile.id}: configRow.configKey`);
  check(profile.connection.dimension === 768, `${profile.id}: connection.dimension`);
  check(profile.connection.connectionOwnerId === profile.workspaceId,
    `${profile.id}: connection owner must match workspace`);
  check(profile.connection.connectionOwnerType === 'WORKSPACE',
    `${profile.id}: connection owner type`);
  check(profile.connection.apiTypeId === 'dashscope-multimodal-embedding',
    `${profile.id}: apiTypeId`);
  check(profile.connection.modelId === 'tongyi-embedding-vision-flash-2026-03-06',
    `${profile.id}: modelId`);
}

for (const chunk of ragFixture.chunks) {
  check(chunkIds.has(chunk.id), `unknown chunk id '${chunk.id}'`);
  check(workspaceIds.has(chunk.workspaceId), `unknown chunk workspace '${chunk.workspaceId}'`);
  check(profileIds.has(chunk.profileId), `unknown chunk profile '${chunk.profileId}'`);
  check(docIds.has(chunk.docId), `unknown chunk document '${chunk.docId}'`);
  check(chunk.embedding.dimension === 768, `${chunk.id}: embedding dimension`);
  check(chunk.embedding.recipe.kind === 'one-hot', `${chunk.id}: embedding recipe`);
  check(chunk.embedding.recipe.index >= 0 && chunk.embedding.recipe.index < 768,
    `${chunk.id}: one-hot index`);
}

const requiredCases = new Set([
  'rag.search.same-workspace.allow',
  'rag.search.cross-workspace.deny',
  'rag.search.no-workspace-context.deny',
  'rag.delete.same-workspace.allow',
  'rag.delete.foreign-doc.deny',
  'rag.insert.foreign-workspace.deny',
  'rag.embedding.dimension.accept',
  'rag.embedding.dimension.mismatch',
  'rag.rls.force.required',
  'rag.role.no-bypass.required',
  'rag.audit.redaction.required',
]);
const caseIds = new Set(ragFixture.cases.map(testCase => testCase.id));
for (const required of requiredCases) {
  check(caseIds.has(required), `missing RAG case '${required}'`);
}
const operations = new Set([
  'search',
  'delete',
  'insert',
  'validate-vector',
  'rls-probe',
  'role-probe',
  'audit-probe',
]);
for (const testCase of ragFixture.cases) {
  check(operations.has(testCase.operation), `${testCase.id}: unknown operation`);
  check(testCase.expect && typeof testCase.expect === 'object', `${testCase.id}: expect object`);
}

const crossSearch = ragFixture.cases.find(testCase => testCase.id === 'rag.search.cross-workspace.deny');
check(crossSearch?.expect?.visibleDocIds?.length === 0,
  'cross-workspace search must return no visible documents');
const foreignDelete = ragFixture.cases.find(testCase => testCase.id === 'rag.delete.foreign-doc.deny');
check(foreignDelete?.expect?.code === 'RAG_DOCUMENT_NOT_FOUND',
  'foreign delete must return RAG_DOCUMENT_NOT_FOUND');
check(foreignDelete?.expect?.deletedRows === 0, 'foreign delete must delete zero rows');
const missingWorkspace = ragFixture.cases.find(
  testCase => testCase.id === 'rag.search.no-workspace-context.deny',
);
check(missingWorkspace?.expect?.code === 'WORKSPACE_CONTEXT_REQUIRED',
  'missing workspace must fail with WORKSPACE_CONTEXT_REQUIRED');
const dimensionMismatch = ragFixture.cases.find(
  testCase => testCase.id === 'rag.embedding.dimension.mismatch',
);
check(dimensionMismatch?.expect?.code === 'EMBEDDING_DIMENSION_MISMATCH',
  'dimension mismatch code');
const rlsProbe = ragFixture.cases.find(testCase => testCase.id === 'rag.rls.force.required');
check(rlsProbe?.expect?.enabled === true && rlsProbe?.expect?.forced === true,
  'RLS probe must require enabled and forced');
check(rlsProbe?.expect?.missingContextVisibleRows === 0,
  'RLS probe must fail closed without workspace context');
const roleProbe = ragFixture.cases.find(testCase => testCase.id === 'rag.role.no-bypass.required');
check(roleProbe?.expect?.superuser === false && roleProbe?.expect?.bypassRls === false,
  'role probe must reject superuser and bypass');

for (const chunkId of chunkIds) {
  check(seedSql.includes(chunkId), `seed.sql is missing chunk ${chunkId}`);
}
check(seedSql.includes('set_config(\'app.workspace_id\''), 'seed.sql must set app.workspace_id');
check(seedSql.includes('INSERT INTO document_chunks'), 'seed.sql must insert document_chunks');
check(seedSql.includes('ON CONFLICT (id) DO NOTHING'), 'seed.sql must be idempotent');
check(!/BEGIN;\s*SELECT\s+set_config\('app\.workspace_id',\s*null/i.test(seedSql),
  'seed.sql must not use a null workspace context');

if (failures.length > 0) {
  console.error(`persistence contract check FAILED (${failures.length})`);
  for (const failure of failures) {
    console.error(`- ${failure}`);
  }
  process.exit(1);
}

console.log('persistence contract check PASS');
console.log(
  `version=${manifest.version} migrations=${manifest.migrationInventory.count} ` +
    `tables=${manifest.tables.length} renames=${manifest.migrationInventory.renameCount}`,
);
console.log(
  `rag: dimension=${manifest.invariants.rag.dimension} ` +
    `profiles=${ragFixture.profiles.length} chunks=${ragFixture.chunks.length} ` +
    `cases=${ragFixture.cases.length}`,
);
