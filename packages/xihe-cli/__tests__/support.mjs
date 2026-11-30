// Shared fixtures for the split xihe-cli suites (task-1396).
// Everything that used to sit above the first `test(...)` in scripts/xihe-cli.test.mjs
// now lives here so each per-command file can import one stable surface.
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import { createServer } from 'node:http';
import { PassThrough, Readable } from 'node:stream';
import { test } from 'node:test';
import path from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { printResult, runCommand } from '../../xihe-cli/index.mts';
import { acquireLoginLock, loginLockPath } from '../../xihe-cli/login-lock.mts';
import { HELP_GROUPS } from '../../xihe-cli/help.mts';
import { login, promptSecret, readResponseText } from '../../xihe-cli/provider.mts';
import { clearToken, readStore } from '../../xihe-cli/token-store.mts';
import { applySetToEnv, applyUrlSyncToEnv, parseStackSetArgs } from '../../../packages/xhkit/src/lib/stack-set.mts';
import { createReceipt, validateReceipt } from '../../../packages/xhkit/src/lib/gate-receipt.mts';
import {
  DRIVE_GATE,
  buildDriveReceipt,
  driveReceiptDir,
  isDriveFakeGreen,
  pollRunToTerminal,
  validateDriveReceipt,
  writeDriveReceipt,
} from '../../xihe-cli/drive.mts';
import { resolveSessionBinding } from '../../xihe-cli/session-binding.mjs';


const TEST_KEY = 'test-provider-secret-value';

const TEST_PASSWORD = 'test-admin-password';


function json(response, status, body) {
  response.writeHead(status, { 'Content-Type': 'application/json' });
  response.end(JSON.stringify(body));
}


async function requestBody(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return chunks.length ? JSON.parse(Buffer.concat(chunks).toString('utf8')) : undefined;
}


function createView(id, patch = {}) {
  return {
    id,
    providerId: 'xiaomi',
    label: 'XH local MiMo',
    scope: 'USER',
    ownerId: 'user-1',
    baseUrl: 'https://api.xiaomimimo.com/v1',
    connectionKey: 'default',
    hasKey: true,
    maskedKey: '****alue',
    enabled: true,
    // task-50: the mock mirrors CP's uppercase enum (ProviderConnection.STATUS_VERIFYING).
    // It used to say 'verifying', which made the fixtures agree with the CLI's lowercase bug.
    status: 'VERIFYING',
    lastVerifiedAt: null,
    lastErrorCode: null,
    revision: 1,
    ...patch,
  };
}


async function startCpMock({ barrierFirstTwoLists = false, dropCreateResponse = false, dropPatchResponse = false, dropVerifyResponse = false } = {}) {
  const state = {
    connections: [],
    lastCreateBody: null,
    dropCreateResponse,
    dropPatchResponse,
    dropVerifyResponse,
    createRequests: 0,
    patchRequests: 0,
    verifyRequests: 0,
    loginRequests: 0,
    catalogRequests: 0,
    listRequests: 0,
    configImportRequests: 0,
    configImportStatus: 200,
    importedConfig: null,
    deleteImpactRequests: 0,
    deleteRequests: 0,
    deleteStatus: 204,
    deleteBody: null,
  };
  let releaseLists;
  const firstListsReleased = new Promise((resolve) => { releaseLists = resolve; });
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (url.pathname === '/actuator/health' && request.method === 'GET') {
      json(response, 200, { status: 'UP' });
      return;
    }
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      state.loginRequests += 1;
      const body = await requestBody(request);
      if (body.identifier !== 'admin@xihe.local' || body.password !== TEST_PASSWORD) {
        json(response, 401, { code: 'AUTHENTICATION_FAILED', detail: 'must not be printed' });
        return;
      }
      json(response, 200, { accessToken: 'test-access-token' });
      return;
    }
    if (url.pathname === '/api/v1/config/import' && request.method === 'POST') {
      state.configImportRequests += 1;
      state.importedConfig = await requestBody(request);
      json(response, state.configImportStatus, state.configImportStatus >= 500
        ? { code: 'INTERNAL_ERROR', detail: 'must not be printed' }
        : { imported: ['llm-provider'] });
      return;
    }
    if (url.pathname === '/api/v1/provider-catalog' && request.method === 'GET') {
      state.catalogRequests += 1;
      json(response, 200, {
      providers: [{
          id: 'xiaomi',
          displayName: 'Xiaomi MiMo',
          defaultBaseUrl: 'https://api.xiaomimimo.com/v1',
          modelDiscovery: 'remote-models',
          credential: { required: true },
        }, {
          id: 'volcengine-ark',
          displayName: 'Volcengine Ark',
          defaultBaseUrl: 'https://ark.cn-beijing.volces.com/api/v3',
          modelDiscovery: 'manual',
          credential: { required: true },
          supports: { customBaseUrl: true },
        }],
      });
      return;
    }
    if (url.pathname === '/api/v1/provider-connections' && request.method === 'GET') {
      state.listRequests += 1;
      if (barrierFirstTwoLists && state.listRequests <= 2) {
        if (state.listRequests === 2) releaseLists();
        await firstListsReleased;
      }
      json(response, 200, { connections: state.connections.map((connection) => ({ ...connection })) });
      return;
    }
    if (url.pathname === '/api/v1/provider-connections' && request.method === 'POST') {
      state.createRequests += 1;
      const body = await requestBody(request);
      // Mirrors CP: ProviderConnectionService.requireConnectionKey rejects a missing or malformed
      // key with this exact code. Keeping the mock faithful is what makes the CLI tests able to
      // catch the defect this fix removes -- a lenient mock would have stayed green.
      if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(body.connectionKey ?? '')) {
        json(response, 400, { code: 'PROVIDER_CONNECTION_KEY_INVALID', detail: 'invalid key; must not be printed' });
        return;
      }
      if (state.connections.some((item) => item.providerId === body.providerId
        && item.scope === body.scope && item.connectionKey === body.connectionKey)) {
        json(response, 409, { code: 'PROVIDER_CONNECTION_KEY_CONFLICT', detail: 'duplicate key; must not be printed' });
        return;
      }
      if (body.apiKey !== TEST_KEY) {
        json(response, 400, { code: 'PROVIDER_CONNECTION_INVALID', detail: 'Invalid key; must not be printed' });
        return;
      }
      const catalogDefaults = { xiaomi: 'remote-models', 'volcengine-ark': 'manual' };
      state.lastCreateBody = body;
      const connection = createView('connection-1', {
        connectionKey: body.connectionKey,
        providerId: body.providerId,
        label: body.label,
        modelDiscovery: body.modelDiscovery ?? catalogDefaults[body.providerId],
        manualModels: body.manualModels,
        status: 'VERIFYING',
      });
      state.connections.push(connection);
      if (state.dropCreateResponse) {
        response.socket.destroy();
        return;
      }
      json(response, 201, connection);
      return;
    }
    const connectionMatch = url.pathname.match(/^\/api\/v1\/provider-connections\/([^/]+)(?:\/(verify))?$/);
    if (connectionMatch && request.method === 'PATCH' && !connectionMatch[2]) {
      state.patchRequests += 1;
      const body = await requestBody(request);
      const connection = state.connections.find((item) => item.id === connectionMatch[1]);
      if (!connection) {
        json(response, 404, { code: 'NOT_FOUND', detail: 'not found' });
        return;
      }
      if (body.apiKey && body.apiKey !== TEST_KEY) {
        json(response, 400, { code: 'PROVIDER_CONNECTION_INVALID', detail: 'Invalid key; must not be printed' });
        return;
      }
      Object.assign(connection, body, { revision: connection.revision + 1, status: 'VERIFYING' });
      if (state.dropPatchResponse) {
        response.socket.destroy();
        return;
      }
      json(response, 200, connection);
      return;
    }
    if (connectionMatch && request.method === 'POST' && connectionMatch[2] === 'verify') {
      state.verifyRequests += 1;
      const connection = state.connections.find((item) => item.id === connectionMatch[1]);
      if (!connection) {
        json(response, 404, { code: 'NOT_FOUND', detail: 'not found' });
        return;
      }
      if (connection.modelDiscovery === 'manual' && (!connection.manualModels || connection.manualModels.length === 0)) {
        // CP maps any non-CREDENTIALS_INVALID verify failure to UNREACHABLE (markVerificationFailure),
        // never to 'failed' - another fixture value the real CP does not use.
        Object.assign(connection, { status: 'UNREACHABLE', lastErrorCode: 'LLM_MODEL_CATALOG_INVALID' });
        json(response, 200, { connection, models: [] });
        return;
      }
      Object.assign(connection, { status: 'READY', lastErrorCode: null, lastVerifiedAt: '2026-10-02T00:00:00Z' });
      if (state.dropVerifyResponse) {
        response.socket.destroy();
        return;
      }
      json(response, 200, { connection, models: [] });
      return;
    }
    const impactMatch = url.pathname.match(/^\/api\/v1\/provider-connections\/([^/]+)\/delete-impact$/);
    if (impactMatch && request.method === 'GET') {
      state.deleteImpactRequests += 1;
      json(response, 200, {
        connectionId: impactMatch[1],
        providerId: 'xiaomi',
        connectionKey: 'owner-1',
        bindingCount: 2,
        bindingUserScopes: ['user-a', 'user-b'],
        defaultTemplateRef: 'default',
        profileCount: 1,
        profileScopes: ['scope-a'],
        sessionCount: 3,
        blocked: false,
      });
      return;
    }
    if (connectionMatch && request.method === 'DELETE' && !connectionMatch[2]) {
      state.deleteRequests += 1;
      if (state.deleteStatus === 204) {
        response.writeHead(204);
        response.end();
        return;
      }
      json(response, state.deleteStatus, state.deleteBody ?? { code: 'CONNECTION_IN_USE' });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  return {
    server,
    state,
    env: {
      XIHE_CP_PORT: String(port),
      XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD,
      XIHE_XIAOMI_API_KEY: TEST_KEY,
    },
    close: () => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())),
  };
}


function runImportHelper(configPath, env) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ['packages/xhkit/src/dev-host-import-config.mts'], {
      cwd: process.cwd(),
      env: { ...env, XIHE_DEV_IMPORT_CONFIG_PATH: configPath },
      stdio: ['ignore', 'pipe', 'pipe'],
      windowsHide: true,
    });
    let stdout = '';
    let stderr = '';
    child.stdout.setEncoding('utf8').on('data', (chunk) => { stdout += chunk; });
    child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr += chunk; });
    child.once('error', reject);
    child.once('close', (code, signal) => resolve({ code, signal, stdout, stderr }));
  });
}


const noPrompt = async () => {
  throw new Error('unexpected secure prompt');
};


// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0574 M1: verify / config export / provider delete / version
// ─────────────────────────────────────────────────────────────────────────────

function sink() {
  const chunks = [];
  return {
    chunks,
    write(chunk) { chunks.push(String(chunk)); return true; },
    text() { return chunks.join(''); },
  };
}


async function startVerifyCpMock({
  // task-38（Q1=b）：verify 不再 create+bind，只复用显式/只读发现的行 ⇒ 默认给一个已绑定可用行供发现。
  existingPrincipal = 'principal-existing',
  // task-38: 真 CP GET /workspaces/{id}/agents 回 {agents:[WorkspaceAgentView]}（含 bound/disabled）。
  // null ⇒ 用 existingPrincipal + 探针行合成默认 envelope；非 null ⇒ 原样返回（发现负例/回落腿用）。
  wsAgentsFace = null,
  // task-38: 回落面 GET /agent-principals?workspaceId=…（reach ∪ owned，无 bound 旗标，有 disabledAt）。
  principalsFace = { status: 200, body: { principals: [] } },
  // task-38: 建会话被 CP 拒（403 未绑/409 停用/404 不存在）⇒ 可读原因腿用。
  sessionCreateReject = null,
  chatResponse = { status: 202, body: { status: 'accepted', runId: 'run-1' } },
  runResponses = [{ status: 'succeeded' }],
  workspaceStatus = 200,
  agentHealthStatus = 200,
  dropSessionResponse = false,
  connections = [{
    id: 'conn-1',
    providerId: 'custom-openai-compatible',
    apiTypeId: 'openai-compatible',
    apiTypeVersion: 1,
    operation: 'chat',
    enabled: true,
    status: 'READY',
    connectionKey: 'default',
    manualModels: ['fake-openai'],
  }],
  templatesByLayer = {
    user: [{
      id: 'tpl-user',
      version: 2,
      status: 'published',
      apiTypeId: 'openai-compatible',
      apiTypeVersion: 1,
    }],
  },
} = {}) {
  const state = { calls: [], runIndex: 0, createdPrincipals: [], boundPrincipals: new Set(), workspaceAgentsGets: 0 };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const pathname = url.pathname;
    let body;
    if (request.method !== 'GET' && request.method !== 'DELETE' && request.method !== 'HEAD') {
      try { body = await requestBody(request); } catch { body = undefined; }
    }
    state.calls.push({ method: request.method, pathname, search: url.search, headers: request.headers, body });

    if (pathname === '/api/v1/health' && request.method === 'GET') {
      json(response, 200, { status: 'UP' });
      return;
    }
    if (pathname === '/api/v1/auth/login' && request.method === 'POST') {
      if (body?.password !== TEST_PASSWORD) {
        json(response, 401, { code: 'AUTHENTICATION_FAILED', detail: 'must not be printed' });
        return;
      }
      json(response, 200, { accessToken: 'verify-token' });
      return;
    }
    if (pathname === '/api/v1/workspaces/ws-1' && request.method === 'GET') {
      if (workspaceStatus !== 200) {
        json(response, workspaceStatus, { code: 'WORKSPACE_NOT_FOUND' });
        return;
      }
      // PLAN-0612 M4: verify preflights the workspace execution backend; a direct_attach
      // workspace is not affected by the frozen docker backend.
      json(response, 200, { id: 'ws-1', storageMode: 'direct_attach', executionMode: 'windows-host' });
      return;
    }
    if (pathname === '/api/v1/workspaces/ws-1/agents' && request.method === 'GET') {
      // task-38: 真 CP 契约形 = {agents:[WorkspaceAgentView]}（openapi.yaml:7201，required 含 bound/disabled）。
      // 旧 mock 回裸数组 ⇒ verify 旧发现块 Array.isArray(bound.body) 在真栈恒失败=假绿源头；此处同步真形状。
      // wsAgentsFace 覆盖只作用于**首次** GET（A4 发现）；A5 探活仍需读自己新建的行，用下面默认合成逻辑。
      if (wsAgentsFace && state.workspaceAgentsGets === 0) {
        state.workspaceAgentsGets += 1;
        json(response, wsAgentsFace.status, wsAgentsFace.body);
        return;
      }
      state.workspaceAgentsGets = (state.workspaceAgentsGets ?? 0) + 1;
      // V4 reach semantics (PLAN-0750 M2): the pre-existing row plus lifecycle-probe rows.
      // A user-door PERSONAL probe row stays visible unbound (source=personal, three-source merge
      // in this fake); a workspace-door row is visible only while bound (source=workspace).
      // task-38: 预存行按「已绑定可用」建模（bound:true, disabled:false），供只读发现取用。
      const agents = existingPrincipal
        ? [{ principalId: existingPrincipal, name: 'pre-existing', bound: true, disabled: false, permissionsSnapshot: [] }]
        : [];
      for (const row of state.createdPrincipals) {
        if (row.personal) {
          agents.push({ principalId: row.principalId, source: 'personal', bound: state.boundPrincipals.has(row.principalId), disabled: false });
        } else if (state.boundPrincipals.has(row.principalId)) {
          agents.push({ principalId: row.principalId, source: 'workspace', bound: true, disabled: false });
        }
      }
      json(response, 200, { agents });
      return;
    }
    if (pathname === '/api/v1/agent-principals' && request.method === 'GET') {
      // task-38: 回落面 GET /agent-principals?workspaceId=…（reach ∪ owned，无 bound 旗标，有 disabledAt）。
      // D-174: 已废止 scope query ⇒ 400（防旧口径复活）；真 CP 忽略未知 query，此 fake 故意更严。
      if (url.searchParams.has('scope')) {
        json(response, 400, { code: 'INVALID_REQUEST', detail: 'scope retired (D-174)' });
        return;
      }
      json(response, principalsFace.status, principalsFace.body);
      return;
    }
    if (pathname === '/api/v1/agent-principals' && request.method === 'POST') {
      // D-174 strict wire gate mirror: the retired scope key is a 400, like the real CP.
      if (body && Object.hasOwn(body, 'scope')) {
        json(response, 400, { code: 'INVALID_REQUEST', detail: 'scope retired (D-174)' });
        return;
      }
      // Door semantics: X-Workspace-Id header ⇒ workspace-tier row; no header ⇒ user-level
      // (personal) row. The A5 probes rely on this distinction for visibility. The tier-A
      // create keeps the historical 'principal-new' id; probe rows get suffixed ids.
      const personal = !request.headers['x-workspace-id'];
      const isProbe = String(body?.name ?? '').startsWith('xihe-verify-personal-')
        || String(body?.name ?? '').startsWith('xihe-verify-workspace-');
      const principalId = isProbe ? `principal-probe-${state.createdPrincipals.length + 1}` : 'principal-new';
      state.createdPrincipals.push({ principalId, personal });
      json(response, 201, { principalId, name: body?.name, ownership: 'USER', ownerUserId: null });
      return;
    }
    const wsAgentBind = pathname.match(/^\/api\/v1\/workspaces\/ws-1\/agents\/([^/]+)$/);
    if (wsAgentBind && request.method === 'PUT') {
      const principalId = decodeURIComponent(wsAgentBind[1]);
      state.boundPrincipals.add(principalId);
      json(response, 200, { principalId, workspaceId: 'ws-1', permissions: [] });
      return;
    }
    if (wsAgentBind && request.method === 'DELETE') {
      state.boundPrincipals.delete(decodeURIComponent(wsAgentBind[1]));
      response.writeHead(204);
      response.end();
      return;
    }
    if (pathname === '/api/v1/provider-connections' && request.method === 'GET') {
      json(response, 200, { connections });
      return;
    }
    if (pathname === '/api/v1/config/api-request-templates' && request.method === 'GET') {
      const layer = url.searchParams.get('layer') ?? 'user';
      const entries = templatesByLayer[layer] ?? [];
      json(response, 200, { templates: JSON.stringify(entries) });
      return;
    }
    if (pathname === '/api/v1/sessions' && request.method === 'POST') {
      if (dropSessionResponse) {
        response.socket.destroy();
        return;
      }
      // task-38: B3 契约镜像——缺 principal ⇒ 400（SessionService.java:248 同款 problem）。
      if (typeof body?.agentPrincipalId !== 'string' || body.agentPrincipalId.trim() === '') {
        json(response, 400, { code: 'INVALID_REQUEST', detail: 'agentPrincipalId is required' });
        return;
      }
      if (sessionCreateReject) {
        json(response, sessionCreateReject.status, sessionCreateReject.body);
        return;
      }
      json(response, 201, { id: 'session-1', agentPrincipalId: body?.agentPrincipalId });
      return;
    }
    if (pathname === '/api/v1/sessions/session-1/branches' && request.method === 'GET') {
      json(response, 200, { sessionId: 'session-1', items: [{ branchId: 'branch-1' }] });
      return;
    }
    if (pathname === '/api/v1/sessions/session-1/messages' && request.method === 'GET') {
      json(response, 200, { items: [] });
      return;
    }
    if (pathname === '/api/v1/events' && request.method === 'GET') {
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      response.write('data: {"type":"connected","sessionId":"session-1"}\n\n');
      response.end();
      return;
    }
    if (pathname === '/api/v1/models' && request.method === 'GET') {
      json(response, 200, { models: [{ id: 'model-a' }], configRevision: 'rev-1' });
      return;
    }
    if (pathname === '/api/v1/chat' && request.method === 'POST') {
      json(response, chatResponse.status, chatResponse.body);
      return;
    }
    if (pathname === '/api/v1/chat/runs/run-1' && request.method === 'GET') {
      const index = Math.min(state.runIndex, runResponses.length - 1);
      state.runIndex += 1;
      json(response, 200, runResponses[index]);
      return;
    }
    if (pathname === '/api/v1/chat/runs/run-1/cancel' && request.method === 'POST') {
      json(response, 200, { status: 'cancel_accepted', runId: 'run-1' });
      return;
    }
    if (pathname === '/api/v1/sessions/session-1' && request.method === 'DELETE') {
      response.writeHead(204);
      response.end();
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const cpPort = server.address().port;
  const agent = createServer((request, response) => {
    response.writeHead(agentHealthStatus, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify({
      status: 'ok',
      llmReady: true,
      configRevision: 'rev-1',
      mcpInitialized: false,
      rawLogLine: 'agent log must not be printed',
    }));
  });
  await new Promise((resolve) => agent.listen(0, '127.0.0.1', resolve));
  const agentPort = agent.address().port;
  return {
    state,
    cpPort,
    agentPort,
    env: {
      XIHE_CP_PORT: String(cpPort),
      XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD,
    },
    spawnSyncImpl: () => ({
      status: 0,
      stdout: JSON.stringify({ env: { XIHE_CP_PORT: String(cpPort), XIHE_AGENT_PORT: String(agentPort) } }),
      stderr: '',
    }),
    close: async () => {
      await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
      await new Promise((resolve, reject) => agent.close((error) => error ? reject(error) : resolve()));
    },
  };
}


async function startExportMock({ body = '{ // JSONC comment\n  "domain": { "a": 1 }\n}\n' } = {}) {
  const state = { requests: 0, queries: [] };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      await requestBody(request);
      json(response, 200, { accessToken: 'export-token' });
      return;
    }
    if (url.pathname === '/api/v1/config/export' && request.method === 'GET') {
      state.requests += 1;
      state.queries.push(url.searchParams);
      response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      response.end(body);
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    body,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())),
  };
}

// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0574 M2: read-only surface (status / workspace / job / checkpoint /
// scheduled-task / audit)
// ─────────────────────────────────────────────────────────────────────────────

function captureStdout(fn) {
  const chunks = [];
  const original = process.stdout.write;
  process.stdout.write = (chunk) => { chunks.push(String(chunk)); return true; };
  try {
    fn();
  } finally {
    process.stdout.write = original;
  }
  return chunks.join('');
}


async function startReadonlyMock({
  versionStatus = 200,
  environmentStatus = 200,
  retentionStatus = 200,
  jobOutputResponse = null,
  cancelResponse = null,
  previewResponse = null,
} = {}) {
  const state = { queries: [], headers: [] };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const body = await requestBody(request).catch(() => undefined);
    state.headers.push({ method: request.method, pathname: url.pathname, workspaceId: request.headers['x-workspace-id'] ?? null, body: body ?? null });

    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      json(response, 200, { accessToken: 'readonly-token' });
      return;
    }
    if (url.pathname === '/api/v1/status' && request.method === 'GET') {
      json(response, 200, { status: 'healthy', services: [{ name: 'cp', key: 'cp', status: 'up' }] });
      return;
    }
    if (url.pathname === '/api/v1/health' && request.method === 'GET') {
      json(response, 200, { status: 'UP' });
      return;
    }
    if (url.pathname === '/api/v1/version' && request.method === 'GET') {
      if (versionStatus !== 200) {
        json(response, versionStatus, { code: 'HTTP_503' });
        return;
      }
      json(response, 200, { stackId: 'stack-1', modules: { cp: { version: '0.1.0' } } });
      return;
    }
    if (url.pathname === '/api/v1/workspaces' && request.method === 'GET') {
      json(response, 200, [{ id: 'ws-1', name: 'alpha', workspaceRole: 'OWNER', canWrite: true }]);
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1' && request.method === 'GET') {
      json(response, 200, { id: 'ws-1', name: 'alpha', workspaceRole: 'OWNER' });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/environment' && request.method === 'GET') {
      if (environmentStatus !== 200) {
        json(response, environmentStatus, { code: 'RUNTIME_UNAVAILABLE', requestId: 'req-env-1' });
        return;
      }
      json(response, 200, { workspaceId: 'ws-1', status: 'ready', executionMode: 'docker', storageBackend: 'local' });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/jobs' && request.method === 'GET') {
      json(response, 200, [{ jobId: 'job-1', status: 'succeeded', startedAt: '2026-10-29T00:00:00Z' }]);
      return;
    }
    if (url.pathname.startsWith('/api/v1/workspaces/ws-1/jobs/') && url.pathname.endsWith('/output') && request.method === 'GET') {
      state.queries.push({ pathname: url.pathname, params: url.searchParams });
      if (jobOutputResponse) {
        json(response, jobOutputResponse.status, jobOutputResponse.body);
        return;
      }
      json(response, 200, {
        jobId: url.pathname.split('/')[6],
        runtimeJobId: 'rt-1',
        stream: url.searchParams.get('stream') ?? 'stdout',
        offset: Number(url.searchParams.get('offset') ?? 0),
        nextOffset: 5,
        sizeBytes: 5,
        truncated: false,
        data: 'line-1\nline-2\n',
        jobStatus: 'succeeded',
      });
      return;
    }
    if (url.pathname.startsWith('/api/v1/workspaces/ws-1/jobs/') && url.pathname.endsWith('/cancel') && request.method === 'POST') {
      if (cancelResponse) {
        json(response, cancelResponse.status, cancelResponse.body);
        return;
      }
      json(response, 200, { jobId: url.pathname.split('/')[6], status: 'cancelled', changed: true });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/checkpoints/revert/preview' && request.method === 'POST') {
      if (previewResponse) {
        json(response, previewResponse.status, previewResponse.body);
        return;
      }
      json(response, 200, {
        sliceRef: body?.sliceRef ?? null,
        counts: { files: 2, hunks: 5 },
        entries: [{ path: 'a.txt' }, { path: 'b.txt' }],
        truncated: false,
        opaqueNestedRepos: 0,
      });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/checkpoints' && request.method === 'GET') {
      json(response, 200, [{ id: 'ck-1', sliceRef: 'slice-1', state: 'unrollable', capturedAt: '2026-10-29T00:00:00Z' }]);
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/checkpoints/retention' && request.method === 'GET') {
      if (retentionStatus !== 200) {
        json(response, retentionStatus, { code: 'RUNTIME_UNAVAILABLE', requestId: 'req-ret-1' });
        return;
      }
      json(response, 200, { maxRuns: 20, ttlDays: 30, unsealedNeverDeleted: false, currentRuns: 3, currentRefs: 3 });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks' && request.method === 'GET') {
      state.queries.push({ pathname: url.pathname, params: url.searchParams });
      json(response, 200, {
        workspaceId: 'ws-1',
        page: Number(url.searchParams.get('page') ?? 0),
        size: Number(url.searchParams.get('size') ?? 100),
        tasks: [{ id: 'task-1', status: 'active', triggerKind: 'cron', cronExpr: '0 9 * * *', nextFireAt: '2026-10-30T09:00:00Z' }],
      });
      return;
    }
    if (url.pathname === '/api/v1/audit/entries' && request.method === 'GET') {
      state.queries.push({ pathname: url.pathname, params: url.searchParams });
      json(response, 200, {
        entries: [{ id: 'entry-1', type: 'config.export', status: 'ok', createdAt: '2026-10-29T00:00:00Z' }],
        page: Number(url.searchParams.get('page') ?? 0),
        size: Number(url.searchParams.get('size') ?? 20),
        totalElements: 1,
        totalPages: 1,
      });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())),
  };
}


// ── PLAN-0575: credential CLI (M1 read surface + M2 write surface) ──

const CREDENTIAL_ID = '11111111-2222-3333-4444-555555555555';

const CREDENTIAL_WORKSPACE = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';

const CREDENTIAL_AGENT = '99999999-8888-7777-6666-555555555555';

const CREDENTIAL_AGENT_TWO = '77777777-6666-5555-4444-333333333333';

const CREDENTIAL_TOKEN = 'sk-test-credential-0575';

const CREDENTIAL_ACCESS_KEY = 'AK-test-access-0575';

const CREDENTIAL_SECRET_KEY = 'SK-test-secret-0575';

const CREDENTIAL_REVEAL_PASSWORD = 'step-up-password-0575';

const CREDENTIAL_REVEAL_VALUE = JSON.stringify({ token: 'sk-test-reveal-0575' });

const CREDENTIAL_SENTINEL = 'TEST_SENTINEL_DETAIL_0575';


function credentialBody(patch = {}) {
  return {
    id: CREDENTIAL_ID,
    label: 'ops-token',
    kind: 'token',
    deliveryTier: 'lease',
    ownerType: 'USER',
    ownerId: 'user-1',
    status: 'active',
    fingerprint: 'fp-abc123',
    revision: 1,
    referenceCount: 0,
    createdAt: '2026-10-29T00:00:00Z',
    replacedAt: null,
    ...patch,
  };
}


async function startCredentialMock(overrides = {}) {
  const state = {
    calls: [],
    listQueries: [],
    createBodies: [],
    replaceBodies: [],
    precheckBodies: [],
    bindingsBodies: [],
    revealBodies: [],
    deleteRequests: 0,
    listResponse: { credentials: [credentialBody()], count: 1 },
    referencesResponse: {
      references: [
        { source: 'grant', subjectType: 'agent_principal', subjectId: CREDENTIAL_AGENT, actionClass: 'credential_use', resource: `credential:${CREDENTIAL_ID}` },
      ],
    },
    eventsResponse: { events: [{ id: 'evt-1', eventType: 'created', actor: 'user-1', createdAt: '2026-10-29T00:00:00Z' }] },
    precheckResponse: { uncovered: ['credential_reveal@credential:*'] },
    createResponse: { status: 201, body: credentialBody() },
    replaceResponse: { status: 200, body: credentialBody({ revision: 2 }) },
    referencesResponseOverride: null,
    deleteResponse: { status: 200, body: { id: CREDENTIAL_ID, deleted: true, references: [] } },
    bindingsResponse: { status: 200, body: { credentialId: CREDENTIAL_ID, agentPrincipalIds: [CREDENTIAL_AGENT], bound: true } },
    revealResponse: { status: 200, body: { credentialId: CREDENTIAL_ID, revision: 3, value: CREDENTIAL_REVEAL_VALUE } },
    ...overrides,
  };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const method = request.method;
    const pathname = url.pathname;
    const workspaceHeader = request.headers['x-workspace-id'] ?? null;
    const note = (extra = {}) => state.calls.push({ method, pathname, workspaceHeader, ...extra });

    if (pathname === '/api/v1/auth/login' && method === 'POST') {
      await requestBody(request);
      json(response, 200, { accessToken: 'credential-access-token' });
      return;
    }
    if (pathname === '/api/v1/credentials' && method === 'GET') {
      state.listQueries.push(url.searchParams);
      note();
      json(response, 200, state.listResponse);
      return;
    }
    if (pathname === '/api/v1/credentials' && method === 'POST') {
      const body = await requestBody(request);
      state.createBodies.push(body);
      note();
      json(response, state.createResponse.status, state.createResponse.body);
      return;
    }
    if (pathname === '/api/v1/credentials/precheck' && method === 'POST') {
      const body = await requestBody(request);
      state.precheckBodies.push(body);
      note();
      json(response, 200, state.precheckResponse);
      return;
    }
    const references = pathname.match(/^\/api\/v1\/credentials\/([^/]+)\/references$/);
    if (references && method === 'GET') {
      note();
      json(response, 200, state.referencesResponseOverride ?? state.referencesResponse);
      return;
    }
    const events = pathname.match(/^\/api\/v1\/credentials\/([^/]+)\/events$/);
    if (events && method === 'GET') {
      note();
      json(response, 200, state.eventsResponse);
      return;
    }
    const replace = pathname.match(/^\/api\/v1\/credentials\/([^/]+)\/replace$/);
    if (replace && method === 'POST') {
      const body = await requestBody(request);
      state.replaceBodies.push(body);
      note();
      json(response, state.replaceResponse.status, state.replaceResponse.body);
      return;
    }
    const bindings = pathname.match(/^\/api\/v1\/credentials\/([^/]+)\/bindings$/);
    if (bindings && (method === 'POST' || method === 'DELETE')) {
      const body = await requestBody(request);
      state.bindingsBodies.push(body);
      note();
      const bound = method === 'POST';
      json(response, state.bindingsResponse.status, {
        ...state.bindingsResponse.body,
        bound,
        agentPrincipalIds: Array.isArray(body?.agentPrincipalIds) ? body.agentPrincipalIds : state.bindingsResponse.body.agentPrincipalIds,
      });
      return;
    }
    const reveal = pathname.match(/^\/api\/v1\/credentials\/([^/]+)\/reveal$/);
    if (reveal && method === 'POST') {
      const body = await requestBody(request);
      state.revealBodies.push(body);
      note();
      json(response, state.revealResponse.status, state.revealResponse.body);
      return;
    }
    const deletion = pathname.match(/^\/api\/v1\/credentials\/([^/]+)$/);
    if (deletion && method === 'DELETE') {
      state.deleteRequests += 1;
      note();
      json(response, state.deleteResponse.status, state.deleteResponse.body);
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())),
  };
}


function printedText(result) {
  return captureStdout(() => printResult(result));
}


// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0628 M3: the `skill` command at the runCommand layer
//
// The domain module has its own suite (scripts/xihe-cli/skill.test.mjs), and that suite cannot see
// the three places the command breaks without touching the domain: the `if (group === 'skill')`
// registration branch, the `helpText()` entries, and the `printResult` rendering branches. Broken
// there, every domain test stays green and a human only sees `Command completed.` — so these cases
// are asserted end to end: real HTTP mock → `runCommand` → the text a user reads.
// ─────────────────────────────────────────────────────────────────────────────

async function startSkillCpMock() {
  const state = { requests: [], importBody: null };
  const skills = [
    { skillId: 's-1', name: 'writing', version: 3, definitionScope: { type: 'instance' } },
    {
      skillId: 's-2',
      name: 'notes',
      version: 1,
      definitionScope: { type: 'workspace', workspaceId: 'ws-1' },
      oversize: true,
      trusted: true,
    },
  ];
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const body = await requestBody(request).catch(() => undefined);
    state.requests.push({
      method: request.method,
      pathname: url.pathname,
      search: url.search,
      authorization: request.headers.authorization ?? null,
      body,
    });

    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      if (body?.identifier !== 'admin@xihe.local' || body?.password !== TEST_PASSWORD) {
        json(response, 401, { code: 'AUTHENTICATION_FAILED', detail: 'must not be printed' });
        return;
      }
      json(response, 200, { accessToken: 'skill-token' });
      return;
    }
    if (url.pathname === '/api/v1/skills' && request.method === 'GET') {
      json(response, 200, { items: skills });
      return;
    }
    if (url.pathname === '/api/v1/skills/import' && request.method === 'POST') {
      state.importBody = body;
      json(response, 200, {
        results: [{ skillId: 's-1', action: 'created' }],
        rejected: [{
          code: 'SKILL_NAME_INVALID',
          sourcePath: 'bad/SKILL.md',
          detail: 'name must be lowercase',
        }],
        summary: { created: 1, updated: 0, unchanged: 0, rejected: 1, oversize: 0 },
      });
      return;
    }
    const bindingsMatch = url.pathname.match(/^\/api\/v1\/skills\/([^/]+)\/bindings$/);
    if (bindingsMatch && request.method === 'GET') {
      json(response, 200, {
        items: [
          { bindingId: 'b-1', subjectType: 'user', subjectId: 'u-1', scopeType: 'instance' },
          {
            bindingId: 'b-2',
            subjectType: 'agent_principal',
            subjectId: 'p-1',
            scopeType: 'workspace',
            scopeId: 'ws-1',
          },
        ],
      });
      return;
    }
    const skillMatch = url.pathname.match(/^\/api\/v1\/skills\/([^/]+)$/);
    if (skillMatch && request.method === 'GET') {
      json(response, 200, {
        skillId: skillMatch[1],
        name: 'writing',
        version: 3,
        bodyTokensEst: 812,
        oversize: true,
      });
      return;
    }
    if (skillMatch && request.method === 'DELETE') {
      response.writeHead(204);
      response.end();
      return;
    }
    if (url.pathname === '/api/v1/skill-bindings' && request.method === 'POST') {
      json(response, 200, { bindingId: 'b-9', skillId: body?.skillId });
      return;
    }
    const bindingMatch = url.pathname.match(/^\/api\/v1\/skill-bindings\/([^/]+)$/);
    if (bindingMatch && request.method === 'DELETE') {
      response.writeHead(204);
      response.end();
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    server,
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => {
      server.close((error) => (error ? reject(error) : resolve()));
    }),
  };
}

/** Like `captureStdout`, but both streams: the import rendering writes rejections to stderr. */

function captureOutput(fn) {
  const stdout = [];
  const stderr = [];
  const originalOut = process.stdout.write;
  const originalErr = process.stderr.write;
  process.stdout.write = (chunk) => { stdout.push(String(chunk)); return true; };
  process.stderr.write = (chunk) => { stderr.push(String(chunk)); return true; };
  try {
    fn();
  } finally {
    process.stdout.write = originalOut;
    process.stderr.write = originalErr;
  }
  return { stdout: stdout.join(''), stderr: stderr.join('') };
}


// ── PLAN-0643 T1.1/T1.6/T1.8: escape hatch ────────────────────────────────

async function startApiEscapeMock({ responseType = 'json', status = 200, bodyText } = {}) {
  const state = { requests: [], lastQuery: null, lastMethod: null, lastBody: null, lastHeaders: null };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    state.requests.push(`${request.method} ${url.pathname}${url.search}`);
    state.lastQuery = url.searchParams;
    state.lastMethod = request.method;
    state.lastHeaders = request.headers;
    state.lastBody = await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      json(response, 200, { accessToken: 'test-token' });
      return;
    }
    if (bodyText !== undefined) {
      response.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
      response.end(bodyText);
      return;
    }
    if (responseType === 'sse') {
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      response.end('data: {}\n\n');
      return;
    }
    if (responseType === 'text') {
      response.writeHead(200, { 'Content-Type': 'text/plain' });
      response.end('plain body');
      return;
    }
    if (url.pathname === '/api/v1/status') {
      json(response, 200, { status: 'ok', instance: 'xihe' });
      return;
    }
    if (url.pathname === '/api/v1/config/export') {
      json(response, 200, { domains: { 'llm-provider': {} } });
      return;
    }
    json(response, status, status >= 400 ? { code: 'NOT_FOUND', detail: 'nope' } : { ok: true });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


// ── PLAN-0643 T1.2–T1.5: token cache ──────────────────────────────────────

function tempTokenFile() {
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-cli-token-'));
  return { directory, file: path.join(directory, 'cli-token.json'), cleanup: () => fs.rmSync(directory, { recursive: true, force: true }) };
}


function readTokenFile(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'));
}


async function startAuthMock({ status = 200 } = {}) {
  const state = { loginRequests: 0, statusRequests: 0, statusCode: status, lastAuthHeader: null };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'access-token-1' });
      return;
    }
    if (url.pathname === '/api/v1/status') {
      state.statusRequests += 1;
      state.lastAuthHeader = request.headers.authorization ?? null;
      json(response, state.statusCode, state.statusCode === 200 ? { status: 'ok' } : { code: 'AUTHENTICATION_FAILED' });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


// PLAN-0643 R5: a fake CP that rejects a stale token with 401 and accepts the token
// issued by the (single) re-login. `forbidden` makes every business call 403 instead.
async function startAuthRefreshMock({ freshToken = 'fresh-token', loginStatus = 200, forbidden = false } = {}) {
  const state = { loginRequests: 0, staleRequests: 0, freshRequests: 0 };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      state.loginRequests += 1;
      if (loginStatus !== 200) {
        json(response, loginStatus, { code: 'AUTHENTICATION_FAILED' });
        return;
      }
      json(response, 200, { accessToken: freshToken });
      return;
    }
    if (forbidden) {
      json(response, 403, { code: 'ACCESS_DENIED' });
      return;
    }
    if (url.pathname === '/api/v1/provider-connections') {
      if (String(request.headers.authorization ?? '') === `Bearer ${freshToken}`) {
        state.freshRequests += 1;
        json(response, 200, { connections: [] });
        return;
      }
      state.staleRequests += 1;
      json(response, 401, { code: 'AUTHENTICATION_FAILED' });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const baseUrl = `http://127.0.0.1:${server.address().port}`;
  return {
    state,
    baseUrl,
    env: { XIHE_CP_PORT: String(server.address().port) },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


function seedStaleToken(file, baseUrl, token = 'stale-token') {
  fs.writeFileSync(file, JSON.stringify({
    version: 1,
    tokens: { [baseUrl]: { token, email: null, expiresAt: '2099-01-01T00:00:00.000Z', obtainedAt: '2026-01-01T00:00:00.000Z' } },
  }));
}


// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0643 T2 (M6-1): config get/set/unset/meta/put + config-locks (V36–V43)
// ─────────────────────────────────────────────────────────────────────────────

async function startConfigCpMock({
  envOverrides = { runMaxTurns: '12' },
  putInstanceStatus = 200,
  putInstanceCode = 'CONFIG_KEY_LOCKED',
  deleteKeyStatus = 200,
  deleteKeyCode = 'CONFIG_ENV_LOCKED',
  locksStatus = 200,
  configGetStatus = 200,
  configGetCode = 'INVALID_DOMAIN',
} = {}) {
  const state = {
    loginRequests: 0,
    configGetRequests: 0,
    lastConfigQuery: null,
    lastConfigDomain: null,
    instancePutRequests: 0,
    lastPutDomain: null,
    lastPutBody: null,
    deleteKeyRequests: 0,
    lastDeleteDomain: null,
    lastDeleteKey: null,
    domainPutRequests: 0,
    lastDomainPutLayer: null,
    lastDomainPutDomain: null,
    lastDomainPutBody: null,
    lastDomainPutQuery: null,
    metaRequests: 0,
    lastMetaQuery: null,
    locksListRequests: 0,
    lastLocksQuery: null,
    locksSetRequests: 0,
    lastLocksPutPath: null,
    lastLocksPutBody: null,
    locksDeleteRequests: 0,
    lastLocksDeleteQuery: null,
  };
  const domains = {
    'agent-runtime': { instance: { runMaxTurns: '10', rateLimitPerMin: '3' }, user: {}, workspace: {} },
    'agent-templates': { instance: { 'tpl.default': 'base-v2' }, user: {}, workspace: {} },
  };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'test-access-token' });
      return;
    }
    if (request.method === 'GET' && url.pathname === '/api/v1/config-locks') {
      state.locksListRequests += 1;
      state.lastLocksQuery = url.searchParams;
      if (locksStatus !== 200) {
        json(response, locksStatus, { code: 'FORBIDDEN', detail: 'must not be printed' });
        return;
      }
      json(response, 200, {
        domain: url.searchParams.get('domain'),
        revision: 3,
        keys: [
          { key: 'runMaxTurns', lockable: true, notLockableReason: null, locked: true, reason: 'pin for demo', mode: 'enforce_value', updatedBy: 'admin', updatedAt: '2026-11-06T00:00:00Z', revision: 3, valuePresent: true },
          { key: 'rateLimitPerMin', lockable: true, notLockableReason: null, locked: false, reason: null, mode: null, updatedBy: null, updatedAt: null, revision: 0, valuePresent: true },
        ],
      });
      return;
    }
    if (request.method === 'PUT' && url.pathname.startsWith('/api/v1/config-locks/')) {
      state.locksSetRequests += 1;
      state.lastLocksPutPath = url.pathname;
      state.lastLocksPutBody = await requestBody(request);
      if (locksStatus !== 200) {
        json(response, locksStatus, { code: 'FORBIDDEN', detail: 'must not be printed' });
        return;
      }
      json(response, 200, {
        key: 'runMaxTurns', lockable: true, notLockableReason: null, locked: true,
        reason: state.lastLocksPutBody?.reason ?? null, mode: state.lastLocksPutBody?.mode ?? 'enforce_value',
        updatedBy: 'admin', updatedAt: '2026-11-06T00:00:00Z', revision: 3, valuePresent: true,
      });
      return;
    }
    if (request.method === 'DELETE' && url.pathname.startsWith('/api/v1/config-locks/')) {
      state.locksDeleteRequests += 1;
      state.lastLocksDeleteQuery = url.searchParams;
      json(response, 200, { status: 'ok' });
      return;
    }
    if (request.method === 'GET' && url.pathname.startsWith('/api/v1/config/')) {
      const tail = url.pathname.slice('/api/v1/config/'.length);
      if (tail.endsWith('/meta')) {
        state.metaRequests += 1;
        state.lastMetaQuery = url.searchParams;
        json(response, 200, {
          domain: decodeURIComponent(tail.slice(0, -'/meta'.length)),
          layer: url.searchParams.get('layer'),
          keys: [
            { key: 'runMaxTurns', source: 'env', locked: true, writable: false },
            { key: 'rateLimitPerMin', source: 'instance', locked: false, writable: true },
            { key: 'timeoutMs', source: 'default', locked: false, writable: true },
          ],
        });
        return;
      }
      state.configGetRequests += 1;
      state.lastConfigQuery = url.searchParams;
      state.lastConfigDomain = decodeURIComponent(tail);
      if (configGetStatus !== 200) {
        json(response, configGetStatus, { code: configGetCode, detail: 'must not be printed' });
        return;
      }
      if (state.lastConfigDomain === 'not-a-domain') {
        json(response, 400, { code: 'INVALID_DOMAIN', detail: 'must not be printed' });
        return;
      }
      const layer = url.searchParams.get('layer');
      const includeMeta = url.searchParams.get('includeMeta') === 'true';
      const rows = layer
        ? { ...domains[state.lastConfigDomain]?.[layer] }
        : {
            ...domains[state.lastConfigDomain]?.instance,
            ...domains[state.lastConfigDomain]?.user,
            ...domains[state.lastConfigDomain]?.workspace,
            ...envOverrides,
          };
      if (includeMeta) {
        json(response, 200, { domain: state.lastConfigDomain, entries: rows, envOverridden: layer ? {} : envOverrides });
        return;
      }
      json(response, 200, rows);
      return;
    }
    if (request.method === 'PUT' && url.pathname.startsWith('/api/v1/config/instance/')) {
      state.instancePutRequests += 1;
      state.lastPutDomain = decodeURIComponent(url.pathname.slice('/api/v1/config/instance/'.length));
      state.lastPutBody = await requestBody(request);
      if (putInstanceStatus !== 200) {
        json(response, putInstanceStatus, { code: putInstanceCode, detail: 'must not be printed' });
        return;
      }
      domains[state.lastPutDomain] = domains[state.lastPutDomain] ?? { instance: {}, user: {}, workspace: {} };
      domains[state.lastPutDomain].instance = { ...domains[state.lastPutDomain].instance, ...state.lastPutBody };
      json(response, 200, state.lastPutBody);
      return;
    }
    if (request.method === 'DELETE' && url.pathname.startsWith('/api/v1/config/instance/')) {
      const parts = url.pathname.slice('/api/v1/config/instance/'.length).split('/');
      state.deleteKeyRequests += 1;
      state.lastDeleteDomain = decodeURIComponent(parts[0]);
      state.lastDeleteKey = decodeURIComponent(parts[1] ?? '');
      if (deleteKeyStatus !== 200) {
        json(response, deleteKeyStatus, { code: deleteKeyCode, detail: 'must not be printed' });
        return;
      }
      delete domains[state.lastDeleteDomain]?.instance?.[state.lastDeleteKey];
      json(response, 200, { status: 'ok' });
      return;
    }
    if (request.method === 'PUT' && (url.pathname.startsWith('/api/v1/config/user/') || url.pathname.startsWith('/api/v1/config/workspace/'))) {
      state.domainPutRequests += 1;
      state.lastDomainPutLayer = url.pathname.startsWith('/api/v1/config/user/') ? 'user' : 'workspace';
      state.lastDomainPutDomain = decodeURIComponent(url.pathname.split('/').pop());
      state.lastDomainPutBody = await requestBody(request);
      state.lastDomainPutQuery = url.searchParams;
      json(response, 200, state.lastDomainPutBody);
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'nope' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


function writeTempEntriesFile(t, content) {
  const dir = fs.mkdtempSync(path.join(tmpdir(), 'xihe-config-put-'));
  const file = path.join(dir, 'entries.json');
  fs.writeFileSync(file, typeof content === 'string' ? content : JSON.stringify(content), 'utf8');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return file;
}


// ---------------------------------------------------------------------------
// PLAN-0643 M6-2 (T3.1-T3.5): chat run/cancel/approvals + session read surface,
// chat send Idempotency-Key, workspace header injection and conflict detection.
// ---------------------------------------------------------------------------

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;


// Real-process tests must reach the in-test loopback mock directly: strip the
// operator's proxy environment (NODE_USE_ENV_PROXY/HTTP(S)_PROXY/ALL_PROXY) so
// Node's env-proxy cannot route the child's fetch away from 127.0.0.1.
async function startChatSessionMock() {
  const state = {
    loginRequests: 0,
    chatIdempotencyKeys: [],
    lastWorkspaceHeader: null,
    lastCancelBody: null,
    lastDecisionBody: null,
    lastExportQuery: null,
    lastExportHeader: null,
    exportMarkdown: '# Session export\n\nhello from the fake CP export surface.\n',
  };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const body = await requestBody(request);
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'test-access-token' });
      return;
    }
    if (url.pathname === '/api/v1/chat' && request.method === 'POST') {
      state.chatIdempotencyKeys.push(request.headers['idempotency-key'] ?? null);
      state.lastWorkspaceHeader = request.headers['x-workspace-id'] ?? null;
      json(response, 202, { runId: 'run-new', status: 'accepted' });
      return;
    }
    if (url.pathname === '/api/v1/chat/runs/run-1' && request.method === 'GET') {
      json(response, 200, {
        runId: 'run-1', sessionId: 'session-1', origin: 'user_submission',
        status: 'running', terminalOutcome: null, leaseExpired: false, pendingApprovals: [],
      });
      return;
    }
    if (url.pathname === '/api/v1/chat/runs/run-1/attempts' && request.method === 'GET') {
      json(response, 200, [{ attempt: 1, httpStatus: 200 }]);
      return;
    }
    if (url.pathname === '/api/v1/chat/runs/run-1/trace' && request.method === 'GET') {
      json(response, 200, { steps: ['cp', 'agent'] });
      return;
    }
    if (url.pathname === '/api/v1/chat/runs/run-1/cancel' && request.method === 'POST') {
      state.lastCancelBody = body;
      json(response, 200, { status: 'cancel_accepted', runId: 'run-1' });
      return;
    }
    if (url.pathname === '/api/v1/approvals/pending' && request.method === 'GET') {
      json(response, 200, [
        { sessionId: 'session-1', workspaceId: 'ws-1', count: 2, oldestRequestedAt: '2026-11-06T01:00:00.000Z' },
      ]);
      return;
    }
    if (url.pathname === '/api/v1/chat/approvals/req-1/decision' && request.method === 'POST') {
      state.lastDecisionBody = body;
      json(response, 200, { requestId: 'req-1', state: 'accepted' });
      return;
    }
    if (url.pathname === '/api/v1/sessions' && request.method === 'GET') {
      state.lastWorkspaceHeader = request.headers['x-workspace-id'] ?? null;
      json(response, 200, {
        sessions: [{ id: 'session-1', title: 'Demo', kind: null, archived: false, workspaceId: 'ws-1', agentPrincipalId: null }],
      });
      return;
    }
    if (url.pathname === '/api/v1/sessions/session-1' && request.method === 'GET') {
      json(response, 200, { id: 'session-1', workspaceId: 'ws-1', title: 'Demo', archived: false, agentPrincipalId: null });
      return;
    }
    if (url.pathname === '/api/v1/sessions/session-1/export' && request.method === 'GET') {
      state.lastExportQuery = url.searchParams.get('branchId');
      state.lastExportHeader = request.headers['x-workspace-id'] ?? null;
      response.writeHead(200, { 'Content-Type': 'text/markdown' });
      response.end(state.exportMarkdown);
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


// ── BL-396: cross-process first-login single-flight (PLAN-0643 V23) ────────
// The V23 test above only covers the in-process map; these cover the lock that
// makes five *independent* processes converge on one login.

function startLoginCounterMock({ loginDelayMs = 0, rateLimitFailures = 0 } = {}) {
  const state = { loginRequests: 0, statusRequests: 0, rateLimited: 0 };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      state.loginRequests += 1;
      if (state.loginRequests <= rateLimitFailures) {
        state.rateLimited += 1;
        // CP's real 429 shape (AuthController.rateLimited): Retry-After + AUTH_RATE_LIMITED.
        response.writeHead(429, { 'content-type': 'application/problem+json', 'retry-after': '0', 'cache-control': 'no-store' });
        response.end(JSON.stringify({ code: 'AUTH_RATE_LIMITED', status: 429, detail: 'Too many login attempts; retry later' }));
        return;
      }
      if (loginDelayMs > 0) await new Promise((resolve) => setTimeout(resolve, loginDelayMs));
      json(response, 200, { accessToken: 'shared-token' });
      return;
    }
    if (url.pathname === '/api/v1/status') {
      state.statusRequests += 1;
      json(response, 200, { status: 'ok' });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  return { state, server };
}


async function startCounterMock(options) {
  const mock = startLoginCounterMock(options);
  await new Promise((resolve) => mock.server.listen(0, '127.0.0.1', resolve));
  return {
    state: mock.state,
    env: { XIHE_CP_PORT: String(mock.server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => mock.server.close((error) => (error ? reject(error) : resolve()))),
  };
}


function spawnCliStatus(env) {
  const child = spawn(process.execPath, [path.resolve('packages/xihe-cli/bin.mjs'), 'status', '--json'], {
    cwd: process.cwd(),
    // XIHE_CP_URL wins over XIHE_CP_PORT in resolveBaseUrl (design D5), and an empty
    // value would be refilled from the developer's .env chain, so pin the mock URL.
    env: { ...process.env, ...env, XIHE_CP_URL: `http://127.0.0.1:${env.XIHE_CP_PORT}` },
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', (chunk) => { stdout += chunk; });
  child.stderr.on('data', (chunk) => { stderr += chunk; });
  return new Promise((resolve) => {
    child.on('close', (code) => resolve({ code, stdout, stderr }));
  });
}


function findDeadPid() {
  for (let pid = 3_000_000; pid < 3_000_200; pid += 1) {
    try {
      process.kill(pid, 0);
    } catch (error) {
      if (error?.code === 'ESRCH') return pid;
    }
  }
  throw new Error('could not find an unused pid for the V24 sweep fixture');
}


// ---------------------------------------------------------------------------
// PLAN-0643 M6-3 (T4.x, V47/V48/V49/V2): catalog reads, workspace write face,
// scheduled-task verbs, events tail, and the groups.added re-judge.
// Same-process only (runCommand + fake CP): child HTTP is a documented sandbox
// boundary; real-process acceptance belongs to the Lead (V13/V23 precedent).
// ---------------------------------------------------------------------------

async function startM63Mock() {
  const state = { loginRequests: 0, requests: [] };
  const record = (request, url, body) => state.requests.push({
    method: request.method,
    path: url.pathname,
    body: body ?? null,
    idempotencyKey: request.headers['idempotency-key'] ?? null,
    workspaceHeader: request.headers['x-workspace-id'] ?? null,
  });
  const hits = (method, path) => state.requests.filter((r) => r.method === method && r.path === path);
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    const body = await requestBody(request);
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'test-access-token' });
      return;
    }
    if (url.pathname === '/api/v1/provider-catalog' && request.method === 'GET') {
      record(request, url, body);
      json(response, 200, {
        providers: { 'xiaomi:mimo': { displayName: 'MiMo', apiTypeId: 'openai-compat', apiTypeVersion: 1, operation: 'chat' } },
      });
      return;
    }
    if (url.pathname === '/api/v1/models' && request.method === 'GET') {
      record(request, url, body);
      json(response, 200, {
        providers: { 'conn-1': { connectionId: 'conn-1', providerId: 'xiaomi', status: 'ready', models: ['model-a', 'model-b'] } },
        models: { xiaomi: ['model-a', 'model-b'] },
        configRevision: 'rev-7',
      });
      return;
    }
    if (url.pathname === '/api/v1/api-input-types' && request.method === 'GET') {
      record(request, url, body);
      json(response, 200, {
        types: [{
          apiTypeId: 'openai-compat', version: 1, operation: 'chat', method: 'POST',
          path: '/v1/chat/completions', requiredBaseSuffix: '',
          requestShape: {}, responseShape: {}, streamShape: {},
        }],
      });
      return;
    }
    if (url.pathname === '/api/v1/me/permissions' && request.method === 'GET') {
      record(request, url, body);
      json(response, 200, {
        userId: 'user-1',
        instanceCapabilities: ['chat.run', 'workspace.create'],
        instancePermissions: [{ atom: 'workspace:create', granted: true }],
        workspaces: [{ workspaceId: 'ws-1', role: 'OWNER', permissions: ['workspace:read'] }],
      });
      return;
    }
    if (url.pathname === '/api/v1/workspaces' && request.method === 'POST') {
      record(request, url, body);
      // task-10: mirror CP's binding contract. CreateWorkspaceRequest.roots is
      // List<Map<String,String>>; a string array is a Jackson binding failure and CP
      // answers 400 INVALID_REQUEST *before* any service validation. The mock refuses
      // the same shape so the CLI regression is caught here, not only in a live stack.
      if (body.roots !== undefined && body.roots !== null) {
        const bad = !Array.isArray(body.roots)
          || body.roots.some((entry) => entry === null || typeof entry !== 'object' || Array.isArray(entry));
        if (bad) {
          json(response, 400, { code: 'INVALID_REQUEST', message: 'mock CP: roots must be a list of objects' });
          return;
        }
      }
      json(response, 201, {
        id: 'ws-new', name: body.name, storageMode: body.storageMode,
        hostPath: body.hostPath ?? null, roots: body.roots ?? null,
        executionMode: body.executionMode ?? null, generation: 1,
      });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1' && request.method === 'DELETE') {
      record(request, url, body);
      response.writeHead(204);
      response.end();
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/members' && request.method === 'GET') {
      record(request, url, body);
      json(response, 200, [{ userId: 'u-1', username: 'alice', role: 'OWNER', createdAt: '2026-11-06T00:00:00.000Z' }]);
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/members' && request.method === 'POST') {
      record(request, url, body);
      json(response, 201, { userId: 'u-2', username: body.username, role: body.role, createdAt: '2026-11-06T00:00:00.000Z' });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/members/u-2' && request.method === 'PATCH') {
      record(request, url, body);
      json(response, 200, { userId: 'u-2', username: 'bob', role: body.role });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/members/u-2' && request.method === 'DELETE') {
      record(request, url, body);
      response.writeHead(204);
      response.end();
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/roots' && request.method === 'POST') {
      record(request, url, body);
      json(response, 201, { id: 'root-2', position: 1, alias: body.alias ?? null });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/roots/root-2' && request.method === 'PATCH') {
      record(request, url, body);
      json(response, 200, { id: 'root-2', position: body.position ?? 0, alias: body.alias ?? null });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/roots/root-2' && request.method === 'DELETE') {
      record(request, url, body);
      response.writeHead(204);
      response.end();
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks' && request.method === 'POST') {
      record(request, url, body);
      json(response, 201, {
        id: 'task-1', status: 'scheduled', triggerKind: body.triggerKind,
        cronExpr: body.cronExpr ?? null, nextFireAt: '2026-11-07T00:00:00.000Z',
      });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks/task-1' && request.method === 'DELETE') {
      record(request, url, body);
      json(response, 200, { taskId: 'task-1', status: 'cancelled', changed: true, task: null });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks/task-1/rerun' && request.method === 'POST') {
      record(request, url, body);
      json(response, 200, { id: 'task-1', status: 'scheduled', triggerKind: 'cron', nextFireAt: '2026-11-07T01:00:00.000Z' });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks/task-1/remove' && request.method === 'POST') {
      record(request, url, body);
      json(response, 200, { taskId: 'task-1', status: 'cancelled', changed: true });
      return;
    }
    if (url.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks/task-1/postpone' && request.method === 'POST') {
      record(request, url, body);
      json(response, 200, { id: 'task-1', status: 'scheduled', triggerKind: 'delay_once', nextFireAt: body.at });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND', detail: 'unknown endpoint' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const env = {
    XIHE_CP_PORT: String(server.address().port),
    XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD,
    XIHE_WORKSPACE_ID: 'ws-1',
  };
  return {
    state, hits, env,
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


const collectStdoutStream = () => {
  const stream = new PassThrough();
  stream.setEncoding('utf8');
  let text = '';
  stream.on('data', (chunk) => { text += chunk; });
  return { stream, text: () => text };
};


async function waitFor(predicate, { timeoutMs = 2000, stepMs = 10 } = {}) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (predicate()) return true;
    await new Promise((resolve) => setTimeout(resolve, stepMs));
  }
  return false;
}


async function startEventsSseMock({ status = 200, frames = [], closeAfter = true } = {}) {
  const state = { loginRequests: 0, lastSinceHeader: null, lastQuerySessionId: null };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (url.pathname === '/api/v1/auth/login' && request.method === 'POST') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'test-access-token' });
      return;
    }
    if (url.pathname === '/api/v1/events' && request.method === 'GET') {
      state.lastSinceHeader = request.headers['last-event-id'] ?? null;
      state.lastQuerySessionId = url.searchParams.get('sessionId');
      if (status !== 200) {
        json(response, status, { code: 'SESSION_ACCESS_DENIED', message: 'not your session' });
        return;
      }
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      for (const frame of frames) {
        response.write(`event: ${frame.event}\ndata: ${JSON.stringify(frame.data)}\n\n`);
      }
      response.write(': transport heartbeat comment\n\n');
      if (closeAfter) response.end();
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


// ── PLAN-0643 T5.3: read-only four-class assertions + five-command concurrency ──
// T5.3 asks for success / parameter-error / permission-4xx / `--json`-shape per command
// plus one concurrency case over five read-only commands. The per-batch matrix already
// covers most single-command faces (see the M6 task rows); the gap this block closes is
// "five *different* read-only commands in parallel" — V23 and the R5 cases race copies
// of the same command. `--json`'s envelope shape ({"ok":…,"data":…}) is asserted by the
// existing spawn-level cases; here every command's `data` shape is asserted instead.

const READ_ONLY_COMMANDS = [
  ['status', ['status', '--json'], 'status'],
  ['provider catalog', ['provider', 'catalog', '--json'], 'provider-catalog'],
  ['me permissions', ['me', 'permissions', '--json'], 'me-permissions'],
  ['session list', ['session', 'list', '--json'], 'session-list'],
  ['config get agent-runtime', ['config', 'get', 'agent-runtime', '--json'], 'config-get'],
];


// One fake CP for the whole read-only face: status fans out to /status + /health + /version,
// the other four are single GETs. `deny` turns every business call into a 403 so the same
// five commands can assert the permission-4xx class.
async function startReadOnlyMock({ deny = false } = {}) {
  const state = { loginRequests: 0, hits: [], authHeaders: [] };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      state.loginRequests += 1;
      json(response, 200, { accessToken: 'read-only-token' });
      return;
    }
    state.hits.push(`${request.method} ${url.pathname}`);
    state.authHeaders.push(request.headers.authorization ?? null);
    if (deny) {
      json(response, 403, { code: 'ACCESS_DENIED', detail: TEST_KEY });
      return;
    }
    if (url.pathname === '/api/v1/status' && request.method === 'GET') { json(response, 200, { status: 'ok' }); return; }
    if (url.pathname === '/api/v1/health' && request.method === 'GET') { json(response, 200, { status: 'UP' }); return; }
    if (url.pathname === '/api/v1/version' && request.method === 'GET') { json(response, 200, { version: 'test-version' }); return; }
    if (url.pathname === '/api/v1/provider-catalog' && request.method === 'GET') { json(response, 200, { providers: [] }); return; }
    if (url.pathname === '/api/v1/me/permissions' && request.method === 'GET') { json(response, 200, { permissions: ['instance:admin'] }); return; }
    if (url.pathname === '/api/v1/sessions' && request.method === 'GET') { json(response, 200, { sessions: [] }); return; }
    if (url.pathname === '/api/v1/config/agent-runtime' && request.method === 'GET') { json(response, 200, { runMaxTurns: 5 }); return; }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return {
    state,
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    close: () => new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve()))),
  };
}


const runReadOnly = (argv, env) => runCommand([...argv], {
  env, promptSecret: noPrompt, stderr: sink(),
});


// ── task-95 ②「建会话 → 发消息 → 等终态」一条命令（drive）────────────────────────────
// 卡面判据：一条命令给回「会话 id / 事件数 / 终态 / 耗时 / 是否报错」的**机读**结果，
// 且是 receipt 形态（task-93 同一份契约）。三条硬要求由用例钉着：
//   ① 白名单只减「未知门」这一类，且只在 gate === 'drive-chat' 时减（别的未注册 gate 必须仍报错）；
//   ② receipt 落盘目录与 gate 批次分离（否则汇总器读到未知门 ⇒ 整批判 ERROR）；
//   ③ 0 事件 / 超时 / 未受理 ⇒ error，不许 pass（假绿判据）。

// 用真 createReceipt 造（不手写对象）：字段集与 schemaVersion 跟着契约走，
// 有人改契约时这里会跟着变，而不是留下一份自造的平行形状。
function baseDriveReceipt({ verdict, code, events, drive = {}, reason = null }) {
  return {
    ...createReceipt({
      gate: DRIVE_GATE,
      verdict,
      code,
      numbers: { events, waitedMs: 12, polls: 1 },
      command: 'node packages/xihe-cli/bin.mjs drive --workspace ws-1 --content <4 chars> --timeout 5',
      durationMs: 12,
      executed: { events },
      reason,
      at: '2026-11-16T12:00:00.000Z',
    }),
    drive: { sessionId: 's-1', runId: 'run-1', events, ...drive },
  };
}


// ── task-32: /api/v1/models 的 object-keyed 契约（ProviderModelCatalog.models）────────────
// 根因：session-binding.mjs:142 旧口径只认 Array.isArray，真 CP 返回
// {providers:{…}, models:{<connectionId>: ["model-a"]}, configRevision} ⇒ models 恒空 ⇒
// pickModelName 三源全空 ⇒ drive/verify/run-agent-e2e 的建会话链全断（VERIFY_MODEL_MISSING）。
// 三条腿钉死：object 能选 model / array 旧形态不回归 / 空 object fail-closed 且原因可读。
function sessionBindingFakeCp(models) {
  const calls = [];
  const client = {
    async call(method, pathname) {
      calls.push({ method, pathname });
      if (pathname === '/api/v1/provider-connections') {
        return { status: 200, body: { connections: [{
          id: 'c-1', providerId: 'openai-compatible', status: 'READY', enabled: true,
          apiTypeId: 'openai-chat-completions', apiTypeVersion: 1,
        }] }, code: null };
      }
      if (pathname.startsWith('/api/v1/config/api-request-templates')) {
        return { status: 200, body: { templates: [{
          id: 't-1', status: 'published', version: 1,
          apiTypeId: 'openai-chat-completions', apiTypeVersion: 1,
        }] }, code: null };
      }
      if (pathname === '/api/v1/models') return { status: 200, body: { models }, code: null };
      throw new Error('unexpected call ' + pathname);
    },
  };
  return { client, calls };
}


// ── task-34（PLAN-0689 B3）：drive 的 agentPrincipalId 支持 ────────────────────────────────
// 根因（task-30 窗口 drive 二跑 FAIL）：POST /api/v1/sessions → 400 "agentPrincipalId is required"。
// SessionCreateRequest.required=[agentPrincipalId]（openapi.yaml），drive/bindingRequestBody 均无该字段。
// 修法（Lead 裁定）：drive.mjs 侧 spread 补字段，不动 session-binding.mjs；--principal 显式优先，
// 未指定走只读发现（workspace-agents bound 面优先，agent-principals 回落）；receipt 记来源；禁伪造 id。
// 本组用例钉死：请求体含 agentPrincipalId × 两来源分支 + 绑定校验可读原因（403/409/404）+ 发现负例 fail-closed。
const P_UUID_A = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';

const P_UUID_B = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';


function principalDriveFakeCp({
  wsAgents = { status: 200, body: { agents: [
    { principalId: 'p-owned', name: 'owned-unbound', bound: false, disabled: false },
    { principalId: P_UUID_B, name: 'bound-usable', bound: true, disabled: false },
  ] } },
  principals = { status: 200, body: { principals: [{ principalId: P_UUID_A, name: 'list-row', ownership: 'USER', disabledAt: null }] } },
  createReject = null,
} = {}) {
  const encoder = new TextEncoder();
  const state = { sessionBodies: [], calls: [], chats: 0, deleted: 0 };
  const fetchImpl = async (url, init = {}) => {
    const target = new URL(url);
    const method = init.method ?? 'GET';
    state.calls.push({ method, pathname: target.pathname, search: target.search, headers: init.headers ?? {} });
    const respond = (status, payload) => new Response(JSON.stringify(payload), {
      status, headers: { 'Content-Type': 'application/json' },
    });
    if (target.pathname === '/api/v1/provider-connections') {
      return respond(200, { connections: [{
        id: 'c-1', status: 'READY', enabled: true, connectionKey: 'c-1',
        apiTypeId: 'openai-chat-completions', apiTypeVersion: 1, manualModels: ['gpt-5'],
      }] });
    }
    if (target.pathname === '/api/v1/config/api-request-templates') {
      return respond(200, { templates: [{ id: 't-1', status: 'published', version: 1, apiTypeId: 'openai-chat-completions', apiTypeVersion: 1 }] });
    }
    if (target.pathname === '/api/v1/models') return respond(200, { models: { 'c-1': ['gpt-5'] } });
    if (target.pathname === '/api/v1/workspaces/ws-1/agents' && method === 'GET') {
      return respond(wsAgents.status, wsAgents.body);
    }
    if (target.pathname === '/api/v1/agent-principals' && method === 'GET') {
      // 真 CP 忽略未知 query；这里按 D-174 严格拒绝已废止的 scope（防旧口径复活）。
      if (target.searchParams.has('scope')) return respond(400, { code: 'INVALID_REQUEST', detail: 'scope is retired' });
      return respond(principals.status, principals.body);
    }
    if (target.pathname === '/api/v1/sessions' && method === 'POST') {
      const body = init.body ? JSON.parse(init.body) : {};
      state.sessionBodies.push(body);
      // B3 契约镜像：缺 principal ⇒ 400（SessionService.java:248 同款 problem）。
      if (typeof body.agentPrincipalId !== 'string' || body.agentPrincipalId.trim() === '') {
        return respond(400, { code: 'INVALID_REQUEST', detail: 'agentPrincipalId is required' });
      }
      if (createReject) return respond(createReject.status, createReject.body);
      return respond(201, { id: 's-9' });
    }
    if (target.pathname === '/api/v1/sessions/s-9/branches') return respond(200, { items: [{ branchId: 'b-9' }] });
    if (target.pathname === '/api/v1/sessions/s-9' && method === 'DELETE') {
      state.deleted += 1;
      return new Response(null, { status: 204 });
    }
    if (target.pathname === '/api/v1/events') {
      const stream = new ReadableStream({
        start(controller) {
          controller.enqueue(encoder.encode('event: connected\ndata: {"type":"connected"}\n\n'));
          controller.enqueue(encoder.encode('event: agent_done\ndata: {"type":"agent_done"}\n\n'));
        },
      });
      return new Response(stream, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
    }
    if (target.pathname === '/api/v1/chat' && method === 'POST') {
      state.chats += 1;
      return respond(202, { runId: 'r-9' });
    }
    if (target.pathname === '/api/v1/chat/runs/r-9') {
      return respond(200, { status: 'succeeded', terminalOutcome: 'success', errorCode: null });
    }
    return respond(404, { code: 'NOT_FOUND' });
  };
  return { fetchImpl, state };
}


async function runPrincipalDrive(cp, tmp, extraArgs = []) {
  return runCommand(
    ['drive', '--workspace', 'ws-1', '--content', 'ping', '--timeout', '5',
      '--out', path.join(tmp, `drive-${Math.random().toString(36).slice(2)}.json`), '--json', ...extraArgs],
    {
      env: { XIHE_TOKEN: 'drive-token' },
      fetchImpl: cp.fetchImpl,
      promptSecret: noPrompt,
      sleepImpl: () => new Promise((resolve) => setTimeout(resolve, 0)),
    },
  );
}


// ── task-38（PLAN-0689 B3 第二/三消费方）：verify / run-agent-e2e 复用 drive 的 --principal + 只读发现口径 ──
// 根因（task-34 遗留②）：两文件建会话链虽已带 agentPrincipalId，但 principal 解析偏离 drive 口径——
// verify 旧发现读裸数组（真 CP 回 {agents:[WorkspaceAgentView]}，含 bound/disabled）⇒ 真栈恒失败→create+bind 假绿；
// run-agent-e2e 用 A5a 探针行、无 --principal/无发现复用。Lead 裁定 Q1=b：纯只读发现+fail-closed，去 create+bind 兜底。
// 本组钉死：body 含 agentPrincipalId × 两来源分支（explicit/discovered:*）+ 发现负例 fail-closed + 用法校验 + help 静态门。
const V_UUID_A = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';

const V_UUID_B = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';


function runVerifyWith(cp, extraArgs = [], extraEnv = {}) {
  return runCommand(
    ['verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes', ...extraArgs],
    {
      env: { ...cp.env, ...extraEnv },
      spawnSyncImpl: cp.spawnSyncImpl,
      promptSecret: noPrompt,
      stdout: sink(),
      stderr: sink(),
    },
  );
}

export {
  CREDENTIAL_ACCESS_KEY,
  CREDENTIAL_AGENT,
  CREDENTIAL_AGENT_TWO,
  CREDENTIAL_ID,
  CREDENTIAL_REVEAL_PASSWORD,
  CREDENTIAL_REVEAL_VALUE,
  CREDENTIAL_SECRET_KEY,
  CREDENTIAL_SENTINEL,
  CREDENTIAL_TOKEN,
  CREDENTIAL_WORKSPACE,
  DRIVE_GATE,
  EventEmitter,
  HELP_GROUPS,
  P_UUID_A,
  P_UUID_B,
  PassThrough,
  READ_ONLY_COMMANDS,
  Readable,
  TEST_KEY,
  TEST_PASSWORD,
  UUID_RE,
  V_UUID_A,
  V_UUID_B,
  acquireLoginLock,
  applySetToEnv,
  applyUrlSyncToEnv,
  assert,
  baseDriveReceipt,
  buildDriveReceipt,
  captureOutput,
  captureStdout,
  clearToken,
  collectStdoutStream,
  createReceipt,
  createServer,
  createView,
  credentialBody,
  driveReceiptDir,
  findDeadPid,
  fs,
  isDriveFakeGreen,
  json,
  login,
  loginLockPath,
  noPrompt,
  parseStackSetArgs,
  path,
  pathToFileURL,
  pollRunToTerminal,
  principalDriveFakeCp,
  printResult,
  printedText,
  promptSecret,
  readResponseText,
  readStore,
  readTokenFile,
  requestBody,
  resolveSessionBinding,
  runCommand,
  runImportHelper,
  runPrincipalDrive,
  runReadOnly,
  runVerifyWith,
  seedStaleToken,
  sessionBindingFakeCp,
  sink,
  spawn,
  spawnCliStatus,
  spawnSync,
  startApiEscapeMock,
  startAuthMock,
  startAuthRefreshMock,
  startChatSessionMock,
  startConfigCpMock,
  startCounterMock,
  startCpMock,
  startCredentialMock,
  startEventsSseMock,
  startExportMock,
  startLoginCounterMock,
  startM63Mock,
  startReadOnlyMock,
  startReadonlyMock,
  startSkillCpMock,
  startVerifyCpMock,
  tempTokenFile,
  test,
  tmpdir,
  validateDriveReceipt,
  validateReceipt,
  waitFor,
  writeDriveReceipt,
  writeTempEntriesFile,
};
