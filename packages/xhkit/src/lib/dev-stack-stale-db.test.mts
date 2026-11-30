import assert from 'node:assert/strict';
import test from 'node:test';
import {
  findChecksumMismatches,
  redactDsn,
  staleDbReport,
  validateResetDbTarget,
} from './dev-stack-stale-db.mts';

const REAL_TAIL = `
Migration checksum mismatch for migration version 159
-> Applied to database : 381375342
-> Resolved locally    : 1489921400
Migration checksum mismatch for migration version 160
Migration checksum mismatch for migration version 162
Migration checksum mismatch for migration version 172
Migration checksum mismatch for migration version 162
`;

test('识别多条校验和失配并去重升序', () => {
  const found = findChecksumMismatches(REAL_TAIL);
  assert.deepEqual(found.versions, [159, 160, 162, 172]);
  assert.equal(found.lines.length, 5);
});

test('非失配日志得到空集合（不把普通 Flyway 输出当成陈旧库）', () => {
  const found = findChecksumMismatches('Successfully applied 12 migrations to schema "public"\n');
  assert.deepEqual(found.versions, []);
  assert.deepEqual(found.lines, []);
});

test('--reset-db 库名闸：只收本 stack 的 xihe_<n>', () => {
  assert.deepEqual(validateResetDbTarget({ database: 'xihe_7', stackIndex: 7 }), { ok: true, database: 'xihe_7' });
});

test('反证：非 xihe_ 前缀一律拒绝', () => {
  for (const database of ['postgres', 'xihe', 'xihe_', 'xihe_7x', 'XIHE_7', 'xihe_7; drop database postgres']) {
    const result = validateResetDbTarget({ database, stackIndex: 7 });
    assert.equal(result.ok, false, database);
    assert.match(result.reason, /does not match xihe_<n>/);
  }
});

test('反证：库名属于别的 stack ⇒ 拒绝（防 XIHE_PG_DATABASE 覆盖误删）', () => {
  const result = validateResetDbTarget({ database: 'xihe_5', stackIndex: 7 });
  assert.equal(result.ok, false);
  assert.match(result.reason, /belongs to stack-5/);
});

test('DSN 脱敏不泄露密码、空密码保持原样', () => {
  assert.equal(
    redactDsn('postgresql://xihe:s3cret@localhost:12704/xihe_5'),
    'postgresql://xihe:***@localhost:12704/xihe_5',
  );
  assert.equal(
    redactDsn('postgresql://xihe:@localhost:12704/xihe_5'),
    'postgresql://xihe:@localhost:12704/xihe_5',
  );
});

test('三条出口原文齐全，且 --reset-db 用实际 stack 号', () => {
  const lines = staleDbReport({
    stackId: 'stack-5',
    database: 'xihe_5',
    versions: [162, 172],
    container: 'abc123',
  });
  const text = lines.join('\n');
  assert.match(text, /^E_STALE_DB: dev database xihe_5/);
  assert.match(text, /--stack 5 --reset-db/);
  assert.match(text, /docker exec abc123 psql -U xihe -d xihe_5/);
  assert.match(text, /drop schema public cascade/);
  assert.match(text, /--stack 7 --with-pg/);
});

test('容器未解析时给查找提示，而不是伪造 id', () => {
  const lines = staleDbReport({
    stackId: 'stack-5',
    database: 'xihe_5',
    versions: [162],
    composeProject: 'xihe-stack-5',
  });
  assert.match(lines.join('\n'), /docker exec <postgres-container>/);
  assert.match(lines.join('\n'), /docker compose -p xihe-stack-5 ps -q postgres/);
});
