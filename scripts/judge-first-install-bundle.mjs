#!/usr/bin/env node
// task-2042: read-only judge for the packaged first-install four-run bundle.
// Consumes task-2041 run roots; never starts a stack, never edits product code.
// Usage: node packages/onekit/... no; standalone:
//   node G:/zeotmp/lead-commits-20261207/judge-2042.mjs <runs-root>
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";

const root = process.argv[2];
if (!root) {
    console.error("usage: judge-2042.mjs <runs-root containing zh-Hans-*/ and en-*/ >");
    process.exit(2);
}
if (!existsSync(root)) {
    console.error(`EVIDENCE_MISSING runs-root does not exist: ${root}`);
    process.exit(3);
}

const groups = readdirSync(root, { withFileTypes: true })
    .filter((e) => e.isDirectory())
    .map((e) => e.name)
    .filter((n) => /^(zh-Hans|en)-(1440x900|390x844)$/.test(n));

const out = [];
const read = (p) => (existsSync(p) ? readFileSync(p, "utf8") : null);
const json = (p) => {
    const t = read(p);
    if (t === null) return null;
    try { return JSON.parse(t); } catch { return null; }
};

// task-2041: the packaged launcher writes CP logs under
// <run>/localappdata/<locale>-<viewport>/Xihe/instances/<instance>/logs/cp.log,
// not <run>/logs/cp.log. Keep the direct path as a compatibility probe, then
// walk the localappdata tree with a bounded depth.
function findCpLog(dir) {
    const direct = join(dir, "logs", "cp.log");
    if (existsSync(direct)) return read(direct) ?? "";
    const base = join(dir, "localappdata");
    if (!existsSync(base)) return "";
    const queue = [{ path: base, depth: 0 }];
    while (queue.length > 0) {
        const { path, depth } = queue.shift();
        if (depth > 6) continue;
        let entries = [];
        try { entries = readdirSync(path, { withFileTypes: true }); } catch { continue; }
        for (const entry of entries) {
            if (!entry.isDirectory()) continue;
            const child = join(path, entry.name);
            if (entry.name === "logs") {
                const candidate = join(child, "cp.log");
                if (existsSync(candidate)) return read(candidate) ?? "";
                continue;
            }
            queue.push({ path: child, depth: depth + 1 });
        }
    }
    return "";
}

for (const g of groups) {
    const dir = join(root, g);
    const result = json(join(dir, "result.json"));
    const errors = json(join(dir, "playwright-artifacts", "browser-errors.json"));
    const ack = json(join(dir, "playwright-artifacts", "first-run-status-after-ack.json"));
    const artDir = join(dir, "playwright-artifacts");
    let geo = null;
    if (existsSync(artDir)) {
        for (const f of readdirSync(artDir)) {
            if (f.startsWith("assistant-reply-visibility-") && f.endsWith(".json")) {
                geo = json(join(artDir, f));
                if (geo) break;
            }
        }
    }
    const cpLog = findCpLog(dir);
    const specLogs = existsSync(join(dir, "logs"))
        ? readdirSync(join(dir, "logs")).filter((f) => f.startsWith("spec-"))
        : [];
    const specText = specLogs.map((f) => read(join(dir, "logs", f)) ?? "").join("\n");

    out.push({
        group: g,
        result: result
            ? { specRan: result.specRan, specExitCode: result.specExitCode, stopExitCode: result.stopExitCode, error: result.error ?? null }
            : null,
        browserErrors: errors
            ? {
                  console: (errors.consoleErrors ?? []).length,
                  page: (errors.pageErrors ?? []).length,
                  failed: (errors.failedResponses ?? []).length,
                  requestFailures: (errors.requestFailures ?? []).length,
                  requestFailureDetails: (errors.requestFailures ?? []).map((entry) => ({
                      url: entry.url,
                      failure: entry.failure,
                  })),
              }
            : null,
        ackStatus: ack ? { status: ack.status, pending: ack.body?.pending } : null,
        geometry: geo
            ? { hasText: geo.hasText, intersects: geo.intersects, intersectionHeight: geo.intersectionHeight }
            : null,
        checkpointRowMissing: (cpLog.match(/CHECKPOINT_ROW_MISSING/g) ?? []).length,
        viteSvg404: (specText + cpLog).includes("vite.svg") ? "mentioned" : "absent",
        specPassed: /1 passed/.test(specText),
        shot: existsSync(join(dir, "shots")) ? readdirSync(join(dir, "shots")).join(",") : "",
    });
}

const card = (name, ok, why) => ({ card: name, verdict: ok ? "PASS" : "EVIDENCE_MISSING", why });
const all = out.length === 4;
const every = (fn) => all && out.every(fn);

const cards = [
    card("1854", every((g) => g.specPassed && g.geometry?.hasText === true),
        "needs spec pass plus a reply with text on each group"),
    card("1937", every((g) => {
        const errors = g.browserErrors;
        if (!errors) return false;
        if (errors.console !== 0 || errors.page !== 0 || errors.failed !== 0) return false;
        return errors.requestFailureDetails.every((entry) =>
            /\/api\/v1\/events(\?|$)/.test(entry.url) && entry.failure === "net::ERR_ABORTED");
    }),
        "needs zero console/page/failed responses and only session-close ERR_ABORTED on /api/v1/events"),
    card("1940", every((g) => g.ackStatus?.status === 200 && g.ackStatus?.pending === false),
        "needs first-run-status-after-ack.json 200/pending=false per group"),
    card("1943", every((g) => g.result?.specExitCode === 0 && g.result?.stopExitCode === 0),
        "needs spec and stop exit 0 per group"),
    card("1946", every((g) => g.checkpointRowMissing === 0),
        "needs zero CHECKPOINT_ROW_MISSING hits per group"),
    card("1983", every((g) => g.geometry?.intersects === true && (g.geometry?.intersectionHeight ?? 0) > 0),
        "needs intersects=true and height>0 per group"),
];
if (!all) for (const c of cards) { c.verdict = "EVIDENCE_MISSING"; c.why = `only ${out.length}/4 group roots found`; }

console.log(JSON.stringify({ runsRoot: root, groupCount: out.length, groups: out, cards }, null, 2));
process.exit(all ? 0 : 3);
