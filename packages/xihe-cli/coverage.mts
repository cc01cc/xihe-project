#!/usr/bin/env node
// Command/test coverage report for the XH CLI.
// Sources of truth:
//   * command registry: the dispatch sources — `index.mts` plus its split-out dispatch library
//     `index-dispatch-library.mts` — scanned for `group === '…'` / `command === '…'` blocks, plus
//     the usage lines in `help.mts` (the only evidence for 3-level commands such as
//     `session participants list`). Both files must be scanned: `me` / `models` /
//     `api-input-types` / `api` dispatch from the library, so scanning only `index.mts`
//     reports them as missing commands and keeps `groups.added` / the matrix red forever.
//   * contract snapshot: the group and command lists below. They are frozen here on purpose so
//     the gate stays dependency-free and reproducible with no external document.
//   * test evidence: top-level `test('…')` blocks in `packages/xihe-cli/__tests__/*.test.mjs`.
// Usage:
//   node packages/xihe-cli/coverage.mts           # human summary, exit 0
//   node packages/xihe-cli/coverage.mts --json    # JSON report
//   node packages/xihe-cli/coverage.mts --strict  # exit 1 when any command is absent/untested
// Zero dependencies, Node 24 (ESM).

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '../..');
// 分派源会继续被拆（library / platform …），所以不写死文件名：扫 `index.mts` 与全部
// `index-dispatch-*.mts`。新增分派模块时不需要再改本脚本，也就不会再出现
// 「某个被拆出去的组被判成命令不存在」这类假红。
const cliSources = fs
    .readdirSync(path.join(root, 'packages/xihe-cli'))
    .filter((name) => name === 'index.mts' || /^index-dispatch-[a-z]+\.mts$/.test(name))
    .sort()
    .map((name) => fs.readFileSync(path.join(root, 'packages/xihe-cli', name), 'utf8'));
// The chat/session subcommand dispatch lives in its own module; its `command === '…'`
// branches are part of the registry and must be scanned too.
const chatSessionSource = fs.readFileSync(path.join(root, 'packages/xihe-cli/chat-session.mts'), 'utf8');
// The suite is split per command; the registry scan still needs every `test('…')` title,
// so read the whole directory in a stable order.
const testDir = path.join(root, 'packages/xihe-cli/__tests__');
const testSource = fs.readdirSync(testDir)
  .filter((name) => name.endsWith('.test.mjs'))
  .sort()
  .map((name) => fs.readFileSync(path.join(testDir, name), 'utf8'))
  .join('\n');

// The pre-existing groups (denominator A).
const EXISTING_GROUPS = [
    'provider', 'credential', 'agent', 'session', 'chat', 'skill', 'workspace', 'job',
    'checkpoint', 'scheduled-task', 'audit', 'status', 'dev', 'config', 'verify', 'test',
];
// Groups added on top of the pre-existing set: auth/api plus the admin and catalog faces.
const ADDED_GROUPS = ['auth', 'api', 'config-locks', 'me', 'models', 'api-input-types', 'events'];
// The `groups.added` count mixes NEW groups with EXISTING groups extended by a new
// flagship command — the first of its kind on that group.
const EXTENDED_GROUPS = [
    { group: 'config', via: 'config put' },
    { group: 'chat', via: 'chat run' },
    { group: 'session', via: 'session export' },
    { group: 'provider', via: 'provider catalog' },
    { group: 'workspace', via: 'workspace create' },
    { group: 'scheduled-task', via: 'scheduled-task create' },
];
// spec/cli-contract.md §2 "本期" column: the command matrix (denominator B, >= 25).
const MATRIX = [
    'config get', 'config meta', 'config unset', 'config set', 'config put', 'config export',
    'config-locks list', 'config-locks set', 'config-locks delete',
    'chat run', 'chat cancel', 'chat approvals', 'chat approve', 'chat reject',
    'session list', 'session get', 'session export',
    'provider catalog', 'models', 'api-input-types', 'me permissions',
    'workspace create', 'workspace delete', 'workspace members', 'workspace roots',
    'scheduled-task create', 'scheduled-task delete', 'scheduled-task rerun',
    'scheduled-task remove', 'scheduled-task postpone',
    'events tail', 'api-input-types list', 'api',
];

// --- registry --------------------------------------------------------------------------------
// Walk the dispatch blocks by indentation: a group block opens at 4 spaces and closes at 4 spaces.
// A line may name several groups (`if (group === 'me' || group === 'models' …)`), so every
// occurrence is captured — the old single-match regex silently dropped the 2nd/3rd group.
const groups = new Set();
const dispatchCommands = new Set();
for (const cliSource of cliSources) {
let currentGroup = null;
for (const line of cliSource.split('\n')) {
    const groupHits = [...line.matchAll(/group === '([\w-]+)'/g)];
    const commandHit = line.match(/(?:else )?if \(command === '([\w-]+)'/);
    if (groupHits.length > 0) {
        for (const hit of groupHits) groups.add(hit[1]);
        currentGroup = groupHits[0][1];
        if (commandHit) {
            for (const hit of groupHits) dispatchCommands.add(`${hit[1]} ${commandHit[1]}`);
        }
    } else if (commandHit && currentGroup) {
        dispatchCommands.add(`${currentGroup} ${commandHit[1]}`);
    }
    if (/^ {4}\}/.test(line)) currentGroup = null;
}
}
// chat-session.mjs dispatchers map to their groups by function name; each
// `command === 'x'` branch (all alternates captured) registers `<group> <cmd>`.
const DISPATCHER_GROUPS = { runChatCommand: 'chat', runSessionCommand: 'session' };
let moduleGroup = null;
for (const line of chatSessionSource.split('\n')) {
    const fnHit = line.match(/async function (runChatCommand|runSessionCommand)\b/);
    if (fnHit) {
        moduleGroup = DISPATCHER_GROUPS[fnHit[1]];
        continue;
    }
    if (moduleGroup) {
        for (const m of line.matchAll(/command === '([\w-]+)'/g)) {
            dispatchCommands.add(`${moduleGroup} ${m[1]}`);
        }
    }
    if (line.startsWith('}')) moduleGroup = null;
}
// 3-level commands only appear in the help registry (`help.mts`), so import it instead of
// slicing a function body by string index.
const { HELP_GROUPS } = await import('./help.mts');
const usageCommands = new Set();
for (const group of HELP_GROUPS) {
    for (const command of group.commands) {
        const prefix = `${group.name} `;
        const rest = command.name.startsWith(prefix) ? command.name.slice(prefix.length) : command.name;
        // `chat approve|reject` contributes `chat approve`, matching the old regex's first token.
        const head = rest.split(/[ |]/)[0];
        usageCommands.add(head === '' || head === group.name ? group.name : `${group.name} ${head}`);
    }
}

const groupPresent = (group) => groups.has(group);
const commandPresent = (name) =>
    name.includes(' ') ? dispatchCommands.has(name) || usageCommands.has(name) : groupPresent(name);

// --- test evidence ---------------------------------------------------------------------------
const marks = [...testSource.matchAll(/^test\('([^']+)'/gm)].map((m) => ({ name: m[1], index: m.index }));
const blocks = marks.map((mark, i) => ({
    name: mark.name,
    body: testSource.slice(mark.index, i + 1 < marks.length ? marks[i + 1].index : testSource.length),
}));

function commandsOf(block) {
    // A block may execute several commands; extract `['group', 'sub']` pairs from argv arrays.
    const found = new Set();
    for (const m of block.body.matchAll(/\[\s*'([\w-]+)'(?:\s*,\s*'([\w-]+)')?/g)) {
        found.add(m[2] ? `${m[1]} ${m[2]}` : m[1]);
    }
    return found;
}

// --- report ----------------------------------------------------------------------------------
const allNames = [...new Set([...EXISTING_GROUPS, ...ADDED_GROUPS, ...MATRIX])];
const commands = allNames.map((name) => {
    const [group] = name.split(' ');
    const lower = name.toLowerCase();
    const tests = blocks.filter((block) => {
        if (block.name.toLowerCase().includes(lower)) return true;
        return commandsOf(block).has(name) || (name.includes(' ') && commandsOf(block).has(name.split(' ')[0]));
    }).map((block) => block.name);
    return { name, group, present: commandPresent(name), tested: tests.length > 0, testNames: tests };
});

const existing = EXISTING_GROUPS.map((group) => ({ group, present: groupPresent(group) }));
// `groups.added` counts new groups AND extended existing groups
// (6 new + 6 extended).
const addedNew = ADDED_GROUPS.map((group) => ({ group, present: groupPresent(group), kind: 'new' }));
const addedExtended = EXTENDED_GROUPS.map(({ group, via }) => ({
    group, present: commandPresent(via), kind: 'extended', via,
}));
const added = [...addedNew, ...addedExtended];
const matrix = MATRIX.map((name) => {
    const row = commands.find((command) => command.name === name);
    return { command: name, present: row.present, tested: row.tested };
});
const uncovered = commands.filter((command) => !command.present || !command.tested);

const report = {
    commands,
    groups: {
        existing: { total: existing.length, present: existing.filter((row) => row.present).length, missing: existing.filter((row) => !row.present).map((row) => row.group) },
        added: {
            total: added.length,
            present: added.filter((row) => row.present).length,
            names: addedNew.map((row) => row.group),
            extensions: addedExtended,
        },
        total: existing.length + ADDED_GROUPS.length,
    },
    matrix: {
        total: matrix.length,
        covered: matrix.filter((row) => row.present).length,
        items: matrix,
    },
    summary: {
        commands: commands.length,
        present: commands.filter((command) => command.present).length,
        tested: commands.filter((command) => command.tested).length,
        untested: uncovered.map((command) => command.name),
    },
};

const strict = process.argv.includes('--strict');
if (process.argv.includes('--json')) {
    process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
} else {
    const { groups: box, matrix: matrixBox, summary } = report;
    process.stdout.write(
        `groups: existing ${box.existing.present}/${box.existing.total}` +
            `${box.existing.missing.length ? ` missing=${box.existing.missing.join(',')}` : ''}` +
            ` | added ${box.added.present}/${box.added.total}` +
            ` (new ${addedNew.filter((row) => row.present).length}/${addedNew.length}` +
            ` + extended ${addedExtended.filter((row) => row.present).length}/${addedExtended.length})\n` +
            `matrix: ${matrixBox.covered}/${matrixBox.total} covered\n` +
            `commands: ${summary.present}/${summary.commands} present, ${summary.tested}/${summary.commands} tested\n`,
    );
    if (uncovered.length) process.stdout.write(`uncovered: ${uncovered.map((c) => c.name).join(', ')}\n`);
}
process.exit(strict && uncovered.length ? 1 : 0);
