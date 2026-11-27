#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-atom-evaluated.test.mjs
// sha256: 41b6c342a34cdf6a58ccefedc0e07e5bba26d09df0c3134d62521fab0ead0c19  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/** task-968: fixtures for check-atom-evaluated (the script also has --selftest). */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';

import { evaluate } from './check-atom-evaluated.mjs';

const POLICY = 'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy';

function fixture(files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'atom-evaluated-test-'));
  for (const [rel, text] of Object.entries(files)) {
    const full = path.join(root, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, text, 'utf8');
  }
  return root;
}

function registry(body) {
  return [
    'public final class ToolFaceRegistry {',
    body,
    '}',
  ].join('\n');
}

test('face mount is an evaluation site', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      [
        '    public static final String ACTION_READ = "read";',
        '    void init() { builder.put("read_file", new Face(ACTION_READ, ToolShape.STRUCTURED)); }',
      ].join('\n'),
    ),
    [path.join(POLICY, 'Users.java')]: 'class Users {}',
  });
  try {
    const result = evaluate({ repoRoot: root });
    assert.deepEqual(result.findings, []);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('EXTRA_ACTION_CLASSES value is an evaluation site', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      [
        '    public static final String ACTION_WRITE = "write";',
        '    private static final Map<String, List<String>> EXTRA_ACTION_CLASSES = Map.of(',
        '            "move_file", List.of(ACTION_WRITE));',
      ].join('\n'),
    ),
    [path.join(POLICY, 'Users.java')]: 'class Users {}',
  });
  try {
    const result = evaluate({ repoRoot: root });
    assert.deepEqual(result.findings, []);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('constant reference is an evaluation site; comment and string mentions are not', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      [
        '    public static final String ACTION_EXEC = "exec";',
        '    public static final String ACTION_NETWORK = "network";',
      ].join('\n'),
    ),
    [path.join(POLICY, 'Users.java')]: [
      'class Users {',
      '    boolean run(Authority a) { return a.holdsActionAtom(subject, ToolFaceRegistry.ACTION_EXEC, null); }',
      '    // ACTION_NETWORK is only mentioned here.',
      '    String note = "ACTION_NETWORK";',
      '}',
    ].join('\n'),
  });
  try {
    const result = evaluate({ repoRoot: root });
    assert.equal(result.findings.length, 1);
    assert.equal(result.findings[0].atom, 'ACTION_NETWORK');
    assert.equal(result.findings[0].code, 'E_ATOM_UNEVALUATED');
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('bare-string holdsActionAtom is an evaluation site', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      '    public static final String ACTION_MANAGE = "MANAGE_WORKSPACE_DEFAULT_CONFIG";',
    ),
    [path.join(POLICY, 'ConfigController.java')]: [
      'class ConfigController {',
      '    @PreAuthorize("@requesterAuthority.holdsActionAtom(\'MANAGE_WORKSPACE_DEFAULT_CONFIG\')")',
      '    void endpoint() {}',
      '}',
    ].join('\n'),
  });
  try {
    const result = evaluate({ repoRoot: root });
    assert.deepEqual(result.findings, []);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('no form at all is red and prints atom | bare | forms', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      '    public static final String ACTION_CLONE = "clone";',
    ),
    [path.join(POLICY, 'Users.java')]: 'class Users {}',
  });
  try {
    const result = evaluate({ repoRoot: root });
    const finding = result.findings.find((f) => f.atom === 'ACTION_CLONE');
    assert.ok(finding);
    assert.equal(finding.bare, 'clone');
    assert.deepEqual(finding.forms, { face: false, reference: false, bare: false });
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('declaration-only files do not count as constant references', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      '    public static final String ACTION_APPROVE = "approve";',
    ),
    [path.join(POLICY, 'PermissionAtomCatalog.java')]: 'class C { String a = ToolFaceRegistry.ACTION_APPROVE; }',
    [path.join(POLICY, 'PermissionAtomLabels.java')]: 'class L { String a = ToolFaceRegistry.ACTION_APPROVE; }',
    [path.join(POLICY, 'SystemGrantPresetCatalog.java')]: 'class P { String a = ToolFaceRegistry.ACTION_APPROVE; }',
  });
  try {
    const result = evaluate({ repoRoot: root });
    assert.equal(result.findings[0].atom, 'ACTION_APPROVE');
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('exemptions are owned, only-shrink and time-boxed', () => {
  const root = fixture({
    [path.join(POLICY, 'ToolFaceRegistry.java')]: registry(
      [
        '    public static final String ACTION_A = "a";',
        '    public static final String ACTION_B = "b";',
      ].join('\n'),
    ),
    [path.join(POLICY, 'Users.java')]: 'class Users { String a = ToolFaceRegistry.ACTION_B; }',
  });
  const entry = (atom, reviewBy) => ({ atom, reason: 'fixture', ownerCard: 'task-968', reviewBy });
  try {
    const exempt = evaluate({ repoRoot: root, exemptions: { maxEntries: 1, entries: [entry('ACTION_A', '2099-12-31')] } });
    assert.equal(exempt.findings.find((f) => f.atom === 'ACTION_A')?.exempted, true);

    assert.ok(
      evaluate({ repoRoot: root, exemptions: { maxEntries: 0, entries: [entry('ACTION_A', '2099-12-31')] } })
        .findings.some((f) => f.code === 'E_EXEMPTIONS_GREW'),
    );
    assert.ok(
      evaluate({ repoRoot: root, exemptions: { maxEntries: 1, entries: [entry('ACTION_B', '2099-12-31')] } })
        .findings.some((f) => f.code === 'E_EXEMPTION_STALE'),
    );
    assert.ok(
      evaluate({ repoRoot: root, exemptions: { maxEntries: 1, entries: [entry('ACTION_A', '2000-01-01')] } })
        .findings.some((f) => f.code === 'E_EXEMPTION_EXPIRED'),
    );
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
