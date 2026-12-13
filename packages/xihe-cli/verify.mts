import { fileURLToPath } from 'node:url';
import { CliError, confirmAction, createDataClient } from './provider.mts';
import { discoverDrivePrincipal } from './drive.mts';
import {
  bindingRequestBody,
  describeBinding,
  resolveSessionBinding,
} from './session-binding.mjs';
import {
  SSE_TIMEOUT_MS,
  TERMINAL_SUCCESS,
  deriveStackEnv,
  openSse,
  pollRun,
} from './verify-transport.mts';
import {
  countModels,
  runPersonalLifecycleProbe,
  runResourceLimitProbe,
  runWorkspaceLifecycleProbe,
  whitelistedAgentHealth,
} from './verify-probes.mts';

const projectRoot = fileURLToPath(new URL('../../', import.meta.url));

const DEFAULT_WAIT_SECONDS = 120;
const MAX_WAIT_SECONDS = 3600;

// 复用 drive 的 --principal + discoverDrivePrincipal 口径。
// OpenAPI SessionCreateRequest.agentPrincipalId 是 format:uuid；用法层先拦非法形状（exit 2）。
const UUID_SHAPE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** 显式 principal（--principal 或 XIHE_VERIFY_AGENT_PRINCIPAL_ID）必须是 UUID 形状；空串按未给。 */
function parseExplicitPrincipal(raw) {
  const value = typeof raw === 'string' ? raw.trim() : '';
  if (value === '') return null;
  if (!UUID_SHAPE.test(value)) {
    throw new CliError('INVALID_ARGUMENT', '--principal must be an agent principal UUID (see xihe agent list).', {}, 2);
  }
  return value;
}

class VerifyFailure extends Error {
  code: string;

  constructor(code, message) {
    super(message);
    this.name = 'VerifyFailure';
    this.code = code;
  }
}

function requireTargetOption(options, flag) {
  const value = options[flag];
  if (typeof value !== 'string' || value.trim() === '') return null;
  return value.trim();
}

export function parseWaitSeconds(raw) {
  if (raw === undefined) return DEFAULT_WAIT_SECONDS;
  if (!/^\d{1,4}$/.test(String(raw))) {
    throw new CliError('INVALID_ARGUMENT', '--wait-seconds must be an integer between 1 and 3600.', {}, 1);
  }
  const value = Number(raw);
  if (value < 1 || value > MAX_WAIT_SECONDS) {
    throw new CliError('INVALID_ARGUMENT', '--wait-seconds must be an integer between 1 and 3600.', {}, 1);
  }
  return value;
}

export async function runVerify({
  env,
  fetchImpl = fetch,
  options,
  json = false,
  stdout = process.stdout,
  stderr = process.stderr,
  promptSecret,
  confirm = confirmAction,
  spawnSyncImpl,
  stdin = process.stdin,
  nowImpl = Date.now,
  sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
  root = projectRoot,
}: any) {
  const missing = ['--stack', '--email', '--workspace']
    .map((flag) => [flag, requireTargetOption(options, flag)])
    .filter(([, value]) => value === null)
    .map(([flag]) => flag);
  if (missing.length > 0) {
    throw new CliError(
      'VERIFY_TARGET_REQUIRED',
      `xihe verify requires an explicit target: ${missing.join(', ')}. The CLI never falls back to a default workspace.`,
      { missing },
      2,
    );
  }
  const stack = requireTargetOption(options, '--stack');
  const email = requireTargetOption(options, '--email');
  const workspaceId = requireTargetOption(options, '--workspace');
  const waitSeconds = parseWaitSeconds(options['--wait-seconds']);
  // 显式 --principal 优先，其次 XIHE_VERIFY_AGENT_PRINCIPAL_ID；都未给走只读发现。
  const explicitPrincipal = parseExplicitPrincipal(options['--principal'])
    ?? parseExplicitPrincipal(env.XIHE_VERIFY_AGENT_PRINCIPAL_ID);

  let password = env.XIHE_VERIFY_PASSWORD || env.XIHE_DEV_ADMIN_PASSWORD || '';
  if (!password) {
    if (stdin?.isTTY && typeof promptSecret === 'function') {
      password = await promptSecret('XH local admin password');
    }
  }
  if (!password) {
    throw new CliError(
      'VERIFY_CREDENTIALS_REQUIRED',
      'A password is required: set XIHE_VERIFY_PASSWORD (or XIHE_DEV_ADMIN_PASSWORD), or run in a TTY.',
      {},
      2,
    );
  }

  const { cpPort, agentPort } = deriveStackEnv({ stack, root, spawnSyncImpl });
  const apiBase = `http://127.0.0.1:${cpPort}`;
  const agentHealthUrl = `http://127.0.0.1:${agentPort}/internal/v1/agent/health`;
  const report = (line) => (json ? stderr : stdout).write(`${line}\n`);

  stderr.write(`verify target: stack=${stack} cp=${apiBase} agent=127.0.0.1:${agentPort} email=${email} workspace=${workspaceId}\n`);
  stderr.write('verify creates an agent principal (when none exists), a session and a chat run; it calls the configured model provider and may incur cost.\n');
  if (!options['--yes']) {
    await confirm({
      message: `Run verification against stack ${stack} workspace ${workspaceId}?`,
      stdin,
      output: stderr,
    });
  }

  const auth = { token: '' };
  const client = createDataClient({
    apiBase, fetchImpl, auth, workspaceId,
    // Formerly verify-transport.mts: 20 s default, auth.token read per call (login fills it later),
    // and `workspace: false` stripping the workspace header on the health/login calls.
    timeoutMs: 20_000, authorization: 'if-token', workspaceMode: 'toggle',
  });
  const state: any = {
    principalId: explicitPrincipal,
    // 来源口径与 drive 一致——explicit / discovered:workspace-agents / discovered:agent-principals。
    principalSource: explicitPrincipal ? 'explicit' : 'unresolved',
    sessionId: null,
    sessionOutcome: 'not_created',
    runId: null,
  };
  const steps = [];
  const data: any = {
    stack,
    cpBase: apiBase,
    agentPort,
    email,
    workspaceId,
    steps,
    personal: { status: 'NOT_RUN' },
    limit: { status: 'NOT_RUN' },
    a: { status: 'NOT_RUN' },
    b: { status: 'NOT_RUN', detail: null, runId: null },
    run: { status: 'NOT_RUN', terminalStatus: null, errorCode: null, waitedMs: 0 },
    cleanup: {
      sse: 'not_opened',
      runCancel: null,
      session: { status: 'not_created' },
      principal: { status: 'not_created' },
    },
    result: 'FAIL',
  };

  const step = (name, status, detail = null) => {
    steps.push({ name, status, ...(detail ? { detail } : {}) });
    report(`${name}: ${status}${detail ? ` (${detail})` : ''}`);
  };
  const failA = (name, code, message) => {
    step(name, 'FAIL', code);
    throw new VerifyFailure(code, message);
  };

  let sse = null;
  let failure = null;
  let bStatus = 'NOT_RUN';
  let timedOut = false;

  try {
    const health = await client.call('GET', '/api/v1/health', { workspace: false });
    if (health.status !== 200) failA('A1 CP health', 'CP_HEALTH_FAILED', 'CP /api/v1/health did not return 200.');
    step('A1 CP health', 'PASS');

    const loginResponse = await client.call('POST', '/api/v1/auth/login', {
      body: { identifier: email, password },
      workspace: false,
    });
    if (loginResponse.status !== 200 || typeof loginResponse.body?.accessToken !== 'string') {
      failA('A2 login', 'LOGIN_FAILED', `Login failed (HTTP ${loginResponse.status}${loginResponse.code ? ` ${loginResponse.code}` : ''}).`);
    }
    auth.token = loginResponse.body.accessToken;
    step('A2 login', 'PASS');

    const workspace = await client.call('GET', `/api/v1/workspaces/${encodeURIComponent(workspaceId)}`);
    if (workspace.status !== 200) {
      failA('A3 workspace access', 'WORKSPACE_NOT_ACCESSIBLE', `The account cannot access workspace ${workspaceId} (HTTP ${workspace.status}).`);
    }
    // Preflight: verification creates sessions/chat runs (execution) — a docker-backend
    // workspace cannot run while the backend is frozen. Fail before any principal/session/
    // provider work, with the same code CP would return later.
    const workspaceExecutionMode = String(workspace.body?.executionMode ?? 'docker').trim().toLowerCase();
    const dockerBackendEnabled = String(env.XIHE_WORKSPACE_DOCKER_BACKEND ?? '').trim().toLowerCase() === 'enabled';
    if (workspaceExecutionMode === 'docker' && !dockerBackendEnabled) {
      failA(
        'A3 workspace access',
        'BACKEND_DISABLED',
        `Workspace ${workspaceId} runs on the frozen docker execution backend; verification would execute in it. `
          + 'Use a direct_attach workspace (windows-host/windows-mxc). The docker backend is frozen together with '
          + 'its product surface (UI/CLI) and the E2E docker-frozen markers; thaw them together with '
          + 'XIHE_WORKSPACE_DOCKER_BACKEND=enabled (E2E additionally needs --include-docker-frozen).',
      );
    }
    step('A3 workspace access', 'PASS');

    // 复用 drive#discoverDrivePrincipal 的只读发现口径。
    // 显式 --principal/env 优先；否则只 GET 发现（workspace-agents bound 面优先，agent-principals 回落），
    // 发现失败即 fail-closed——**不做 create+bind 兜底**：真 CP 回 {agents:[WorkspaceAgentView]}（含
    // bound/disabled 旗标），「裸数组取首行 + 自动建」在该契约下恒失败且制造假绿。
    if (state.principalId) {
      step('A4 agent principal', 'PASS', `explicit principal=${state.principalId} reused unchanged`);
    } else {
      const found: any = await discoverDrivePrincipal({ client, workspaceId });
      if (found.error) {
        failA('A4 agent principal', found.error.code, `无法确定 agentPrincipalId：${found.error.message}`);
      }
      state.principalId = found.principalId;
      state.principalSource = found.source;
      step('A4 agent principal', 'PASS', `discovered principal=${state.principalId} source=${state.principalSource}`);
    }
    data.agentPrincipalId = state.principalId;
    data.principalSource = state.principalSource;

    // CP rejects chat on Sessions without an explicit template + connection binding
    // (409 API_TYPE_REBIND_REQUIRED), so resolve that binding before creating the Session.
    const resolved: any = await resolveSessionBinding({ client, stack });
    if (resolved.error) {
      step('A5 session binding', 'FAIL', resolved.error.code);
      throw new CliError(resolved.error.code, resolved.error.message, { stack }, 2);
    }
    state.binding = resolved.binding;
    data.binding = {
      connectionId: resolved.binding.connectionId,
      providerId: resolved.binding.providerId,
      modelName: resolved.binding.modelName,
      template: {
        layer: resolved.binding.templateLayer,
        id: resolved.binding.templateId,
        version: resolved.binding.templateVersion,
      },
    };
    step('A5 session binding', 'PASS', describeBinding(resolved.binding));

    const session = await client.call('POST', '/api/v1/sessions', {
      body: bindingRequestBody(resolved.binding, {
        title: 'xihe-verify',
        agentPrincipalId: state.principalId,
      }),
    });
    state.sessionId = typeof session.body?.id === 'string'
      ? session.body.id
      : typeof session.body?.sessionId === 'string' ? session.body.sessionId : null;
    if (![200, 201].includes(session.status) || !state.sessionId) {
      state.sessionOutcome = session.status === 0 || session.status >= 500 || [200, 201].includes(session.status)
        ? 'unknown'
        : 'failed';
      // 绑定校验失败要可读——CP problem 的 code+detail 原样带出，并点名 principal/source。
      failA('A5 session', 'SESSION_CREATE_FAILED',
        `Creating the verification session failed (HTTP ${session.status}${session.code ? ` ${session.code}` : ''})`
        + `${session.detail ? `：${session.detail}` : ''}`
        + `（principal=${state.principalId} source=${state.principalSource}）.`);
    }
    state.sessionOutcome = 'created';
    step('A5 session', 'PASS', `session=${state.sessionId}`);

    const branches = await client.call('GET', `/api/v1/sessions/${encodeURIComponent(state.sessionId)}/branches`);
    const branchId = Array.isArray(branches.body?.items) ? branches.body.items[0]?.branchId : null;
    if (branches.status !== 200 || typeof branchId !== 'string') {
      failA('A6 branches', 'SESSION_BRANCH_MISSING', 'The verification session has no root branch.');
    }
    step('A6 branches', 'PASS', `branch=${branchId}`);

    const messages = await client.call(
      'GET',
      `/api/v1/sessions/${encodeURIComponent(state.sessionId)}/messages?branchId=${encodeURIComponent(branchId)}`,
    );
    if (messages.status !== 200) {
      failA('A7 messages', 'SESSION_MESSAGES_UNREADABLE', `Reading the branch messages failed (HTTP ${messages.status}${messages.code ? ` ${messages.code}` : ''}).`);
    }
    step('A7 messages', 'PASS');

    sse = await openSse({
      apiBase,
      fetchImpl,
      token: auth.token,
      workspaceId,
      sessionId: state.sessionId,
    });
    data.cleanup.sse = sse.connected ? 'open' : 'not_connected';
    if (!sse.connected) failA('A8 SSE', 'SSE_NOT_CONNECTED', 'SSE did not report connected within 10 seconds.');
    step('A8 SSE', 'PASS');

    const models = await client.call('GET', '/api/v1/models');
    const modelCount = models.status === 200 ? countModels(models.body?.models) : 0;
    if (models.status !== 200 || modelCount === 0) {
      failA('A9 models', 'MODELS_UNAVAILABLE', `The workspace has no available models (HTTP ${models.status}).`);
    }
    step('A9 models', 'PASS', `models=${modelCount}`);

    let agentHealth = { status: 0, body: null };
    try {
      const response = await fetchImpl(agentHealthUrl, { signal: AbortSignal.timeout(SSE_TIMEOUT_MS) });
      let text = '';
      try { text = await response.text(); } catch { /* status carries the result */ }
      let body = null;
      try { body = text ? JSON.parse(text) : null; } catch { body = null; }
      agentHealth = { status: response.status, body };
    } catch {
      agentHealth = { status: 0, body: null };
    }
    if (agentHealth.status !== 200) {
      failA('A10 agent health', 'AGENT_HEALTH_FAILED', `The loopback Agent health check failed (${agentHealth.status || 'unreachable'}).`);
    }
    data.agent = whitelistedAgentHealth(agentHealth.body);
    step('A10 agent health', 'PASS', `status=${data.agent.status ?? 'unknown'} llmReady=${data.agent.llmReady ?? 'unknown'}`);

    // A5 = PERSONAL agent lifecycle, A6 = connection limit 429.
    // Until the CP track delivers scope/governor, these steps are SKIP_PROVISIONAL with an
    // actionable reason — never a fabricated PASS.
    // A5 splits in two (CP V4 three-source merge semantics):
    // A5a PERSONAL：来源决定可见性（未绑也可见；unbind 后仍可见）
    // A5b WORKSPACE：绑定决定可见性（未绑不可见；unbind 后不可见）
    const personal = await runPersonalLifecycleProbe({ client, workspaceId });
    data.personal = personal;
    step('A5a PERSONAL lifecycle', personal.status, personal.detail);
    if (personal.status === 'FAIL') {
      failA('A5a PERSONAL lifecycle', personal.code, personal.detail);
    }
    const workspacePrincipal: any = await runWorkspaceLifecycleProbe({ client, workspaceId });
    data.workspacePrincipal = workspacePrincipal;
    step('A5b WORKSPACE lifecycle', workspacePrincipal.status, workspacePrincipal.detail);
    if (workspacePrincipal.status === 'FAIL') {
      failA('A5b WORKSPACE lifecycle', workspacePrincipal.code, workspacePrincipal.detail);
    }

    const limit = await runResourceLimitProbe({
      client,
      connectionId: data.binding?.connectionId ?? null,
      sessionId: state.sessionId,
      branchId,
    });
    data.limit = limit;
    step('A6 RESOURCE_EXHAUSTED 429', limit.status, limit.detail);
    if (limit.status === 'FAIL') {
      failA('A6 RESOURCE_EXHAUSTED 429', limit.code, limit.detail);
    }

    data.a.status = 'PASS';

    const chat = await client.call('POST', '/api/v1/chat', {
      body: { sessionId: state.sessionId, branchId, content: 'xihe verify ping' },
    });
    const runId = typeof chat.body?.runId === 'string' ? chat.body.runId : null;
    data.b.runId = runId;
    if ([200, 202].includes(chat.status) && runId) {
      state.runId = runId;
      bStatus = 'PASS';
      data.b = { status: 'PASS', detail: `accepted (HTTP ${chat.status})`, runId };
      step('B chat accepted', 'PASS', `run=${runId}`);
    } else if ([403, 409, 503].includes(chat.status)) {
      bStatus = 'NOT_AVAILABLE';
      data.b = { status: 'NOT_AVAILABLE', detail: `HTTP ${chat.status}${chat.code ? ` ${chat.code}` : ''}`, runId: null };
      step('B chat accepted', 'NOT_AVAILABLE', data.b.detail);
    } else {
      bStatus = 'FAIL';
      data.b = { status: 'FAIL', detail: `HTTP ${chat.status}${chat.code ? ` ${chat.code}` : ''}`, runId: null };
      step('B chat accepted', 'FAIL', data.b.detail);
    }
  } catch (error) {
    if (!(error instanceof VerifyFailure)) throw error;
    failure = error;
    data.a = { status: 'FAIL', code: error.code, message: error.message };
  } finally {
    if (sse) {
      sse.close();
      data.cleanup.sse = sse.connected ? 'closed' : 'not_connected';
    }
    if (state.runId && bStatus === 'PASS') {
      const runOutcome: any = await pollRun({
        client,
        runId: state.runId,
        waitMs: waitSeconds * 1000,
        nowImpl,
        sleepImpl,
      });
      data.run = {
        status: runOutcome.outcome === 'TERMINAL'
          ? (runOutcome.status === TERMINAL_SUCCESS ? 'SUCCEEDED' : 'TERMINAL_FAILURE')
          : runOutcome.outcome,
        terminalStatus: runOutcome.status ?? null,
        errorCode: runOutcome.errorCode ?? null,
        waitedMs: runOutcome.waitedMs ?? 0,
      };
      if (runOutcome.outcome === 'TERMINAL') {
        step('B run terminal', runOutcome.status === TERMINAL_SUCCESS ? 'PASS' : 'FAIL', runOutcome.status);
      } else {
        timedOut = runOutcome.outcome === 'TIMEOUT';
        step('B run terminal', runOutcome.outcome, runOutcome.errorCode ?? undefined);
      }
    }
    if (timedOut && state.runId) {
      const cancel: any = await client.call('POST', `/api/v1/chat/runs/${encodeURIComponent(state.runId)}/cancel`, {
        body: { reason: 'verify_timeout' },
      });
      data.cleanup.runCancel = {
        status: cancel.status === 200 ? 'cancelled' : cancel.status === 409 ? 'not_cancellable' : 'failed',
        httpStatus: cancel.status || null,
        code: cancel.code,
        requestId: cancel.requestId,
      };
    }
    if (state.sessionId) {
      const deleted: any = await client.call('DELETE', `/api/v1/sessions/${encodeURIComponent(state.sessionId)}`);
      data.cleanup.session = deleted.status === 204
        ? { status: 'deleted' }
        : deleted.status === 404
          ? { status: 'already_absent' }
          : { status: 'failed', httpStatus: deleted.status || null, code: deleted.code, requestId: deleted.requestId };
    } else if (state.sessionOutcome === 'unknown') {
      data.cleanup.session = { status: 'unknown', reason: 'CREATE_OUTCOME_UNKNOWN' };
    }
    // verify 只复用显式/只读发现的行，不 create+bind ⇒ 无残留可清理。
    data.cleanup.principal = state.principalId
      ? { status: 'reused', principalId: state.principalId, source: state.principalSource, modified: false }
      : { status: 'not_resolved' };
  }

  if (failure) {
    data.b = { status: bStatus, detail: null, runId: null };
    data.result = 'FAIL';
    return { exitCode: 1, data };
  }
  if (bStatus === 'NOT_AVAILABLE') {
    data.result = 'NOT_AVAILABLE';
    return { exitCode: 4, data };
  }
  if (bStatus !== 'PASS') {
    data.result = 'FAIL';
    return { exitCode: 1, data };
  }
  if (data.run.status === 'SUCCEEDED') {
    data.result = 'PASS';
    return { exitCode: 0, data };
  }
  if (data.run.status === 'TIMEOUT') {
    data.result = 'TIMEOUT';
    return { exitCode: 5, data };
  }
  data.result = 'FAIL';
  return { exitCode: 1, data };
}

// Lifecycle probes live in verify-probes.mts; re-exported here so `./verify.mts` stays
// the single import surface for callers (run-agent-e2e imports the probe entrypoints).
export {
  runPersonalLifecycleProbe,
  runResourceLimitProbe,
  runWorkspaceLifecycleProbe,
} from './verify-probes.mts';
