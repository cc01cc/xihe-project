#!/usr/bin/env node
/**
 * task-1236 · three-source authorization snapshot consistency gate (card B: 强制同批).
 *
 * WHAT IT ENFORCES
 *   Every Java unit under the scan root that mutates `source='assigned'` grant rows
 *   (creates them via setSource(SOURCE_ASSIGNED), or bulk-writes/deletes them via
 *   grantRepository.saveAll/deleteAll) must, in the same file, actually CALL
 *   syncBaselineBindingSnapshots(...) — the helper that recomputes the 副本2 binding
 *   snapshot (workspace_agents.permissions_snapshot) in the same transaction.
 *
 * WHY STATIC (not a live DB scan)
 *   The value-level invariant (snapshot == union(assigned + credential_binding)) is a runtime
 *   data property proven by PresetGrantMaterializerTest and GrantAuthorizationServiceIntegrationTest.
 *   The write path that can violate it is ONE class (PresetGrantMaterializer); this gate is the
 *   structural regression guard: it goes red if a future assigned-grant writer appears without the
 *   snapshot reconcile, which is exactly how this bug would come back.
 *
 * EXCLUSIONS (printed, never silently skipped)
 *   - 副本3 (sessions.agent_permissions_snapshot): frozen at session creation (DEV-037 §11).
 *   - liveSessionTokens: activity is a SQL predicate, never cached (DEV-037 §11).
 *
 * EXIT
 *   0 = every assigned-grant mutation site is paired with the reconcile; checked=N>0
 *   1 = an assigned-grant mutation site is not paired (names file:line + snapshot 副本2)
 *   2 = the scan set is empty OR the root is unreadable ⇒ the scanner is blind, refuse to pass
 */
import { readdirSync, readFileSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { parse } from "../packages/devkit-core/src/kernel/index.mjs";

const HERE = fileURLToPath(new URL(".", import.meta.url));
const DEFAULT_ROOT = join(HERE, "..", "packages", "control-plane", "src", "main", "java");

const ASSIGNED_CREATE = /\.setSource\(\s*(?:SOURCE_ASSIGNED|GrantSources\.ASSIGNED|"assigned")\s*\)/;
const GRANT_BULK = /grantRepository\.(?:saveAll|deleteAll)\s*\(/;
const MANAGES_ASSIGNED = /SOURCE_ASSIGNED|GrantSources\.ASSIGNED/;
const SYNC_CALL = /\bsyncBaselineBindingSnapshots\s*\(/;
const SYNC_DEF = /\bvoid\s+syncBaselineBindingSnapshots\s*\(/;
const SESSION_SNAPSHOT_WRITE = /setAgentPermissionsSnapshot\s*\(/;

function parseArgs(argv) {
    // 复用 devkit 的声明式参数解析（task-1285 adoption 契约），不再手写 process.argv 循环。
    const { values, positionals } = parse(argv, {
        strings: ["root"],
        booleans: ["json", "help"],
        aliases: { h: "help" },
    });
    if (positionals.length > 0) throw new Error("unknown argument: " + positionals[0]);
    return { root: values.root ?? DEFAULT_ROOT, json: Boolean(values.json), help: Boolean(values.help) };
}

function walk(dir, out) {
    for (const name of readdirSync(dir)) {
        const p = join(dir, name);
        const s = statSync(p);
        if (s.isDirectory()) walk(p, out);
        else if (name.endsWith(".java")) out.push(p);
    }
    return out;
}

function scan(root) {
    const files = walk(root, []);
    let checked = 0;
    let sessionSnapshotWrites = 0;
    let liveSessionTokens = 0;
    const failures = [];
    for (const file of files) {
        const text = readFileSync(file, "utf8");
        const lines = text.split(/\r?\n/);
        const managesAssigned = MANAGES_ASSIGNED.test(text);
        const sites = [];
        for (let i = 0; i < lines.length; i += 1) {
            if (ASSIGNED_CREATE.test(lines[i])) sites.push(i + 1);
            else if (managesAssigned && GRANT_BULK.test(lines[i])) sites.push(i + 1);
            if (SESSION_SNAPSHOT_WRITE.test(lines[i])) sessionSnapshotWrites += 1;
        }
        if (/\bliveSessionTokens\s*\(/.test(text)) liveSessionTokens += 1;
        if (sites.length === 0) continue;
        checked += sites.length;
        const hasCall = lines.some((l) => SYNC_CALL.test(l) && !SYNC_DEF.test(l));
        if (!hasCall) {
            failures.push({
                file: relative(root, file),
                line: sites[0],
                snapshot: "副本2(binding)",
                detail: "source='assigned' grant mutation without syncBaselineBindingSnapshots(...)",
            });
        }
    }
    return { files: files.length, checked, failures, sessionSnapshotWrites, liveSessionTokens };
}

function main() {
    let opts;
    try {
        opts = parseArgs(process.argv.slice(2));
    } catch (error) {
        console.error("[check-authz-snapshot-sync] " + error.message);
        process.exit(2);
    }
    if (opts.help) {
        console.log("usage: check-authz-snapshot-sync.mjs [--root <dir>] [--json]");
        process.exit(0);
    }
    let result;
    try {
        result = scan(opts.root);
    } catch (error) {
        console.error("[check-authz-snapshot-sync] E_SCAN_ROOT_UNREADABLE " + opts.root + " — " + error.message);
        process.exit(2);
    }
    if (opts.json) {
        console.log(JSON.stringify({ ...result, root: opts.root }, null, 2));
    }
    if (result.checked === 0) {
        console.error(
            "[check-authz-snapshot-sync] E_SNAPSHOT_SCAN_EMPTY — no source='assigned' grant mutation " +
            "sites found under " + opts.root + " (checked=0). The scanner is blind; refusing to pass.");
        process.exit(2);
    }
    if (result.failures.length > 0) {
        for (const f of result.failures) {
            console.error(
                "[check-authz-snapshot-sync] E_SNAPSHOT_UNSYNCED " + f.file + ":" + f.line +
                " snapshot=" + f.snapshot + " — " + f.detail);
        }
        console.error(
            "[check-authz-snapshot-sync] FAIL checked=" + result.checked + " files=" + result.files +
            " failures=" + result.failures.length +
            " ｜ excluded: 副本3(session frozen) sessionSnapshotWrites=" + result.sessionSnapshotWrites +
            " liveSessionTokensSites=" + result.liveSessionTokens);
        process.exit(1);
    }
    if (!opts.json) {
        console.log(
            "[check-authz-snapshot-sync] PASS checked=" + result.checked + " files=" + result.files +
            " ｜ excluded: 副本3(session frozen) sessionSnapshotWrites=" + result.sessionSnapshotWrites +
            " liveSessionTokensSites=" + result.liveSessionTokens +
            " (frozen per DEV-037 §11)");
    }
}

main();
