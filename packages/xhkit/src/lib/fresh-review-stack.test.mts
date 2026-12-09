import assert from 'node:assert/strict';
import { join } from 'node:path';
import test from 'node:test';
import {
  FRESH_REVIEW_COUNTS_SQL,
  FRESH_REVIEW_PROTECTED_STACKS,
  judgeFreshReviewSeed,
  parseFreshReviewCounts,
  planFreshReviewQuarantine,
  validateFreshReviewTarget,
} from './fresh-review-stack.mts';

const root = 'H:\\zeogit\\one\\A03-xihe';

test('fresh-review 拒绝验收锚点与受保护槽位', () => {
  for (const stackId of FRESH_REVIEW_PROTECTED_STACKS) {
    const verdict = validateFreshReviewTarget({ stackId });
    assert.equal(verdict.ok, false, stackId);
    assert.equal(verdict.code, 'E_PROTECTED_STACK');
  }
  const stack2 = validateFreshReviewTarget({ stackId: 'stack-2', protectedStacks: [] });
  assert.equal(stack2.ok, true, 'the protection list is the only reason stack-2 is special');
});

test('fresh-review 拒绝仍在运行的槽位，冷槽位通过', () => {
  const busy = validateFreshReviewTarget({
    stackId: 'stack-7',
    serviceFacts: [
      { service: 'cp', alive: true, listening: true },
      { service: 'ui', alive: false, listening: true },
    ],
  });
  assert.equal(busy.ok, false);
  assert.equal(busy.code, 'E_STACK_BUSY');
  assert.match(busy.reason, /cp, ui/);

  const cold = validateFreshReviewTarget({
    stackId: 'stack-7',
    serviceFacts: [{ service: 'cp', alive: false, listening: false }],
  });
  assert.deepEqual(cold, { ok: true });
});

test('quarantine 落在本栈目录内且给出恢复路径', () => {
  const plan = planFreshReviewQuarantine({
    projectRoot: root,
    stackIndex: 7,
    hostRoot: '.xihe-stacks/7/workspaces',
    runtimeStateDir: '.xihe-stacks/7/state',
    env: {},
    stamp: '2026-12-09T11-00-00-000Z',
  });
  assert.equal(plan.quarantineRoot, join(root, '.xihe-stacks', '7', 'quarantine', '2026-12-09T11-00-00-000Z'));
  assert.equal(plan.targets[0].source, join(root, '.xihe-stacks', '7', 'workspaces'));
  assert.equal(plan.targets[1].source, join(root, '.xihe-stacks', '7', 'state'));
  assert.match(plan.restore, /move .*\\workspaces back to .*\\workspaces/);
});

test('quarantine 拒绝把数据根指到别的栈或 checkout 之外', () => {
  assert.throws(
    () => planFreshReviewQuarantine({
      projectRoot: root,
      stackIndex: 7,
      hostRoot: '.xihe-stacks/7/workspaces',
      runtimeStateDir: '.xihe-stacks/7/state',
      env: { XIHE_WORKSPACE_HOST_ROOT: '.xihe-stacks/2/workspaces' },
    }),
    /E_PATH_OVERRIDE/,
  );
  assert.throws(
    () => planFreshReviewQuarantine({
      projectRoot: root,
      stackIndex: 7,
      hostRoot: '.xihe-stacks/7/workspaces',
      runtimeStateDir: '.xihe-stacks/7/state',
      env: { XIHE_RUNTIME_STATE_DIR: '..\\elsewhere\\state' },
    }),
    /E_PATH_OVERRIDE/,
  );
});

test('judge 只有 DB 计数与 seed-status 同时齐全才通过', () => {
  const counts = {
    adminUsers: 1,
    agentPrincipals: 7,
    seededAgents: 3, guardPrincipals: 4, guardOrgMembers: 4,
    seededSkills: 3, skillBindings: 3,
    providerConnections: 2, credentialedConnections: 0,
    workspaces: 1, workspaceAgents: 7,
    defaultWorkspaceAgents: 7, guardWorkspaceAgents: 4,
  };
  const seedStatus = {
    initialized: true,
    pending: false,
    groups: Object.fromEntries(['connections', 'subjects', 'grants', 'defaultAgentSet', 'workspace', 'skills']
      .map((name) => [name, { status: 'complete' }])),
  };
  assert.deepEqual(judgeFreshReviewSeed({ counts, seedStatus }), { ok: true, reasons: [] });

  const missingSkill = judgeFreshReviewSeed({ counts: { ...counts, seededSkills: 2 }, seedStatus });
  assert.equal(missingSkill.ok, false);
  assert.match(missingSkill.reasons.join(' | '), /seededSkills=2 < 3/);

  const pending = judgeFreshReviewSeed({
    counts,
    seedStatus: { ...seedStatus, pending: true, groups: { ...seedStatus.groups, skills: { status: 'pending' } } },
  });
  assert.equal(pending.ok, false);
  assert.match(pending.reasons.join(' | '), /pending is not false/);
  assert.match(pending.reasons.join(' | '), /skills/);
});

test('3 个业务 Agent + 0 个 guard 成员不再判绿', () => {
  const counts = {
    adminUsers: 1,
    agentPrincipals: 3,
    seededAgents: 3, guardPrincipals: 0, guardOrgMembers: 0,
    seededSkills: 3, skillBindings: 3,
    providerConnections: 2, credentialedConnections: 0,
    workspaces: 1, workspaceAgents: 3,
    defaultWorkspaceAgents: 3, guardWorkspaceAgents: 0,
  };
  const seedStatus = {
    initialized: true,
    pending: false,
    groups: Object.fromEntries(['connections', 'subjects', 'grants', 'defaultAgentSet', 'workspace', 'skills']
      .map((name) => [name, { status: 'complete' }])),
  };
  const verdict = judgeFreshReviewSeed({ counts, seedStatus });
  assert.equal(verdict.ok, false);
  assert.match(verdict.reasons.join(' | '), /agentPrincipals=3 != 7/);
  assert.match(verdict.reasons.join(' | '), /guardOrgMembers=0 != 4/);
  assert.match(verdict.reasons.join(' | '), /guardWorkspaceAgents=0 != 4/);
});

test('任一 provider connection 带凭据时判红', () => {
  const counts = {
    adminUsers: 1,
    agentPrincipals: 7,
    seededAgents: 3, guardPrincipals: 4, guardOrgMembers: 4,
    seededSkills: 3, skillBindings: 3,
    providerConnections: 2, credentialedConnections: 1,
    workspaces: 1, workspaceAgents: 7,
    defaultWorkspaceAgents: 7, guardWorkspaceAgents: 4,
  };
  const seedStatus = {
    initialized: true,
    pending: false,
    groups: Object.fromEntries(['connections', 'subjects', 'grants', 'defaultAgentSet', 'workspace', 'skills']
      .map((name) => [name, { status: 'complete' }])),
  };
  const verdict = judgeFreshReviewSeed({ counts, seedStatus });
  assert.equal(verdict.ok, false);
  assert.match(verdict.reasons.join(' | '), /credentialedConnections=1 != 0/);
});

test('counts SQL 一行且覆盖全部默认内容读数', () => {
  assert.equal(FRESH_REVIEW_COUNTS_SQL.includes('\n'), false);
  for (const key of [
    'adminUsers', 'agentPrincipals', 'seededAgents', 'guardPrincipals', 'guardOrgMembers',
    'seededSkills', 'skillBindings', 'providerConnections', 'credentialedConnections',
    'workspaces', 'workspaceAgents', 'defaultWorkspaceAgents', 'guardWorkspaceAgents',
  ]) {
    assert.match(FRESH_REVIEW_COUNTS_SQL, new RegExp(`'${key}'`));
  }
  assert.deepEqual(parseFreshReviewCounts('{"seededAgents":3}'), { seededAgents: 3 });
  assert.equal(parseFreshReviewCounts('not json'), null);
});
