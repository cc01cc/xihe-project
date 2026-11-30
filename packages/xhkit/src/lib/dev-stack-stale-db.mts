#!/usr/bin/env node
/**
 * dev-stack 的「陈旧 dev 库」识别与出口文案（task-1385）。
 *
 * 背景：`V162__plan0773_*` / `V172__task188_team_tasks.sql` 在 2026-11-22 `0c5bb735e` 被改过并已合入
 * develop，而早于该提交创建的 dev 库（`xihe_5` 等）里存的是旧校验和 ⇒ CP 启动时 Flyway 校验失败：
 * `Migration checksum mismatch for migration version 162 / 172`。
 *
 * `check-migration-immutability` 只比「工作树 vs HEAD」，对这种**已合入的历史改动**是盲的
 * （实测 exit 0）。所以识别必须发生在启动失败现场：扫 CP 日志，而不是信任那个门。
 *
 * 本模块只做纯函数（无 IO、无进程）：识别 / 库名校验 / DSN 脱敏 / 三条出口文案。
 * 破坏性动作在 dev-stack.mjs 里，且必须显式 `--reset-db`。
 */

export const CHECKSUM_MISMATCH_RE = /Migration checksum mismatch for migration version (\d+)/g;

/**
 * 从日志文本里收集校验和失配的迁移版本号。
 * 同一版本可能重复出现（Flyway 会先列 applied/resolved 再报下一行），这里去重并升序。
 *
 * @param {string} text
 * @returns {{versions: number[], lines: string[]}}
 */
export function findChecksumMismatches(text) {
  const versions = [];
  const lines = [];
  CHECKSUM_MISMATCH_RE.lastIndex = 0;
  for (const match of String(text ?? '').matchAll(CHECKSUM_MISMATCH_RE)) {
    const version = Number(match[1]);
    if (!versions.includes(version)) versions.push(version);
    lines.push(match[0]);
  }
  versions.sort((a, b) => a - b);
  return { versions, lines };
}

/**
 * `--reset-db` 的库名闸：只允许**本 stack 自己的** `xihe_<index>`。
 *
 * 比「以 xihe_ 开头」更严：`XIHE_PG_DATABASE` 覆盖可以把一个栈指向别的库，
 * 若只判前缀，`start --stack 7 --reset-db` 在覆盖到 `xihe_5` 时会静默删掉别人的库。
 *
 * @param {{database: string, stackIndex: number}} input
 * @returns {{ok: true, database: string} | {ok: false, reason: string}}
 */
export function validateResetDbTarget({ database, stackIndex }) {
  const raw = String(database ?? '');
  const match = /^xihe_(\d+)$/.exec(raw);
  if (!match) {
    return {
      ok: false,
      reason: `database ${JSON.stringify(raw)} does not match xihe_<n>; refusing to drop an unknown database`,
    };
  }
  if (Number(match[1]) !== Number(stackIndex)) {
    return {
      ok: false,
      reason: `database ${raw} belongs to stack-${match[1]}, not stack-${stackIndex}; --reset-db only drops the database of the stack it starts`,
    };
  }
  return { ok: true, database: raw };
}

/** 脱敏：`postgresql://user:pass@host` → `postgresql://user:***@host`（空密码不动）。 */
export function redactDsn(dsn) {
  return String(dsn ?? '').replace(/(\/\/[^:/@\s]+):([^@\s]+)@/g, (_all, user) => `${user}:***@`);
}

/**
 * 失败现场的三条可执行出口（卡面要求「不要丢原始堆栈就完事」）。
 *
 * @param {{stackId: string, database: string, versions: number[], container?: string,
 *          nextStack?: string, composeProject?: string}} input
 * @returns {string[]}
 */
export function staleDbReport({
  stackId,
  database,
  versions,
  container = '<postgres-container>',
  nextStack = 'stack-7',
  composeProject = null,
}) {
  const index = String(stackId ?? '').replace(/^stack-/, '');
  const nextIndex = String(nextStack ?? 'stack-7').replace(/^stack-/, '');
  const versionText = (versions ?? []).join('/');
  return [
    `E_STALE_DB: dev database ${database} predates the edit of migration ${versionText || '?'}; Flyway checksums no longer match.`
      + ' The code is fine — this dev DB is stale.',
    `  exit 1) reset THIS dev database (drops schema public in ${database}, then re-runs migrate):`
      + ` node packages/xhkit/src/dev-stack.mts start --stack ${index} --reset-db`,
    `  exit 2) reset by hand:`
      + ` docker exec ${container} psql -U xihe -d ${database} -v ON_ERROR_STOP=1`
      + " -c 'drop schema public cascade;' -c 'create schema public;'",
    `  exit 3) keep the old DB and use a new stack:`
      + ` node packages/xhkit/src/dev-stack.mts start --stack ${nextIndex} --with-pg`,
    ...(container === '<postgres-container>' && composeProject
      ? [`  (find the container with: docker compose -p ${composeProject} ps -q postgres)`]
      : []),
  ];
}
