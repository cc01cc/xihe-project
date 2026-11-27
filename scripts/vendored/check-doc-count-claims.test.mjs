#!/usr/bin/env node
// vendored — 禁止手改
// upstream: .agents/skills/doc/scripts/check-doc-count-claims.test.mjs
// sha256: 1d5e2854babd205aea605a911379d03851595aa3aa7691b238c7cde29368fbde  synced: 2026-11-27
// 改上游后重跑: node scripts/sync-vendored.mjs --repo A03-xihe --skill doc --file check-doc-count-claims.test.mjs --upstream-path .agents/skills/doc/scripts/check-doc-count-claims.test.mjs ｜ 正文与上游逐字节相同
/** task-898: fixtures for the DEV-038 resource-family count gate. */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';

const SCRIPT = path.join(import.meta.dirname, 'check-doc-count-claims.mjs');

const JAVA = [
  'private static Map<String, Namespace> registry() {',
  '    Map<String, Namespace> namespaces = new LinkedHashMap<>();',
  '    register(namespaces, FS, Matcher.PREFIX, Grantability.GRANTABLE);',
  '    register(namespaces, PHYS, Matcher.PREFIX, Grantability.EVALUATION_ONLY);',
  '    register(namespaces, CREDENTIAL, Matcher.EXACT, Grantability.GRANTABLE);',
  '    register(namespaces, SKILL, Matcher.PREFIX, Grantability.GRANTABLE);',
  '    register(namespaces, MCP, Matcher.EXACT, Grantability.GRANTABLE);',
  '    return Collections.unmodifiableMap(namespaces);',
  '}',
].join('\n');

const ZH = [
  '## 1. 一张表',
  '',
  '| 层 | 当前数量 |',
  '|---|---|',
  '| 资源族 | 5 个已登记命名空间（另有裸形态，见 §5） |',
  '',
  '## 5. 资源族',
  '',
  '**是什么**：资源是判据的第二轴。当前有 5 个命名空间 + 裸形态，共 6 行：',
  '',
  '| 资源族 | 形态 |',
  '|---|---|',
  '| 文件声明键 | `fs:` |',
  '| 文件物理键 | `phys:` |',
  '| 凭证 | `credential:` |',
  '| 技能 | `skill:` |',
  '| MCP server | `mcp:` |',
  '| 裸形态 | `*` |',
  '',
  '## 6. 下一节',
].join('\n');

const EN = [
  '## 1. Table',
  '',
  '| Layer | Current count |',
  '|---|---|',
  '| Resource family | 5 registered namespaces (plus the bare form, see §5) |',
  '',
  '## 5. Resource families',
  '',
  '**What it is**: resources are the second axis. There are 5 registered namespaces plus the bare form, six rows in total:',
  '',
  '| Resource family | Shape |',
  '|---|---|',
  '| File declaration key | `fs:` |',
  '| File physical key | `phys:` |',
  '| Credential | `credential:` |',
  '| Skill | `skill:` |',
  '| MCP server | `mcp:` |',
  '| Bare shape | `*` |',
  '',
  '## 6. Next',
].join('\n');

function fixture() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'doc-count-claims-'));
  const files = {
    java: path.join(dir, 'ResourceNamespaces.java'),
    zh: path.join(dir, 'DEV-038.zh.md'),
    en: path.join(dir, 'DEV-038.en.md'),
  };
  fs.writeFileSync(files.java, JAVA);
  fs.writeFileSync(files.zh, ZH);
  fs.writeFileSync(files.en, EN);
  return { files, dir, cleanup: () => fs.rmSync(dir, { recursive: true, force: true }) };
}

function run(files) {
  return spawnSync(
    process.execPath,
    [SCRIPT, '--java', files.java, '--zh', files.zh, '--en', files.en],
    { encoding: 'utf8' },
  );
}

test('consistent unit-bearing counts ⇒ exit 0', () => {
  const fx = fixture();
  try {
    const result = run(fx.files);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /namespaces=5/);
    assert.match(result.stdout, /count-claims OK/);
  } finally {
    fx.cleanup();
  }
});

test('§1 namespace count changed to 6 ⇒ exit 1; restore ⇒ exit 0', () => {
  const fx = fixture();
  try {
    fs.writeFileSync(fx.files.zh, ZH.replace('5 个已登记命名空间', '6 个已登记命名空间'));
    const bad = run(fx.files);
    assert.equal(bad.status, 1, bad.stderr);
    assert.match(bad.stderr, /E_NS_COUNT/);
    assert.match(bad.stderr, /声明=6 实测=5/);

    fs.writeFileSync(fx.files.zh, ZH);
    const good = run(fx.files);
    assert.equal(good.status, 0, good.stderr);
  } finally {
    fx.cleanup();
  }
});

test('§5 table row deleted while declaring 6 rows ⇒ exit 1', () => {
  const fx = fixture();
  try {
    fs.writeFileSync(fx.files.zh, ZH.replace('| 裸形态 | `*` |\n', ''));
    const result = run(fx.files);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_ROW_COUNT/);
    assert.match(result.stderr, /声明=6 实测=5/);
  } finally {
    fx.cleanup();
  }
});

test('legacy unit-less wording ("5 类形态" / "six shapes") ⇒ exit 1 with E_UNIT_MISSING', () => {
  const fx = fixture();
  try {
    fs.writeFileSync(
      fx.files.zh,
      ZH.replace('5 个已登记命名空间（另有裸形态，见 §5）', '5 类形态').replace(
        '当前有 5 个命名空间 + 裸形态，共 6 行',
        '当前有六类形态',
      ),
    );
    fs.writeFileSync(
      fx.files.en,
      EN.replace(
        '5 registered namespaces (plus the bare form, see §5)',
        '5 shapes',
      ).replace(
        'There are 5 registered namespaces plus the bare form, six rows in total',
        'There are six shapes today',
      ),
    );
    const result = run(fx.files);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_UNIT_MISSING/);
    assert.equal((result.stderr.match(/E_UNIT_MISSING/g) || []).length, 4);
  } finally {
    fx.cleanup();
  }
});
