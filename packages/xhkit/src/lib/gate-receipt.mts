#!/usr/bin/env node

export const SCHEMA_VERSION = 1;

export const VERDICTS = Object.freeze(["pass", "fail", "error", "skipped"]);

export const CODES = Object.freeze({
    OK: "OK",
    E_GATE_FAILED: "E_GATE_FAILED",
    E_UNPARSABLE: "E_UNPARSABLE",
    E_FAKE_GREEN: "E_FAKE_GREEN",
    E_CMD_NOT_BARE: "E_CMD_NOT_BARE",
    E_USAGE: "E_USAGE",
    E_SKIPPED: "E_SKIPPED",
    E_SCHEMA: "E_SCHEMA",
    E_CP_NOT_AT_HEAD: "E_CP_NOT_AT_HEAD",
    E_STACK_NOT_READY: "E_STACK_NOT_READY",
    E_STACK_NOT_FOUND: "E_STACK_NOT_FOUND",
    E_STATUS_UNREADABLE: "E_STATUS_UNREADABLE",
    E_FORGED_STAMP: "E_FORGED_STAMP",
    E_NO_PAGES: "E_NO_PAGES",
    E_VERIFIER_MISSING: "E_VERIFIER_MISSING",
    E_CP_DIRTY: "E_CP_DIRTY",
    E_HEAD_MISMATCH: "E_HEAD_MISMATCH",
});

export function assertBareCommand(cmd) {
    if (typeof cmd !== "string" || cmd.trim() === "") {
        return { ok: false, code: CODES.E_USAGE, reason: "--cmd 不能为空" };
    }
    const trimmed = cmd.trim();
    const first = trimmed.split(/\s+/)[0];
    if (/^[A-Za-z_][A-Za-z0-9_]*=/.test(first)) {
        return {
            ok: false,
            code: CODES.E_CMD_NOT_BARE,
            reason: '--cmd 必须是裸命令，不能带环境变量前缀（首 token 为 "' + first + '"）；'
                + "请改用先设置环境变量再执行的方式，否则 baseline 腿会算错",
        };
    }
    if (first === "env" && /\s[A-Za-z_][A-Za-z0-9_]*=/.test(trimmed)) {
        return {
            ok: false,
            code: CODES.E_CMD_NOT_BARE,
            reason: "--cmd 必须是裸命令，不能用 env 前缀注入环境变量",
        };
    }
    return { ok: true, code: CODES.OK, reason: null };
}

export function parseOxfmt(stdout) {
    const files = /Finished in [\d.]+m?s on (\d+) files?/.exec(stdout);
    const offenders = (stdout.match(/^\S+\.(?:[cm]?[jt]s|vue|json|md) \([\d.]+m?s\)$/gm) ?? []).length;
    if (!files) return { parsed: false, numbers: { unformatted: offenders }, executed: { files: null } };
    return {
        parsed: true,
        numbers: { filesMatched: Number(files[1]), unformatted: offenders },
        executed: { files: Number(files[1]) },
    };
}

export function parseOxlint(stdout) {
    const found = /Found (\d+) warnings? and (\d+) errors?/.exec(stdout);
    const files = /Finished in [\d.]+m?s on (\d+) files?/.exec(stdout);
    if (!found || !files) {
        return { parsed: false, numbers: { warnings: null, errors: null }, executed: { files: null } };
    }
    return {
        parsed: true,
        numbers: {
            warnings: Number(found[1]),
            errors: Number(found[2]),
            filesLinted: Number(files[1]),
        },
        executed: { files: Number(files[1]) },
    };
}

export function parseTypecheck(stdout) {
    const errorLines = stdout.match(/^.+\(\d+,\d+\): error TS\d+/gm) ?? [];
    const fileLines = stdout.match(/^\S+\.(?:d\.ts|ts|tsx|vue|mts|cts)$/gm) ?? [];
    const files = fileLines.length;
    if (files === 0 && errorLines.length === 0) {
        return { parsed: false, numbers: { errors: null }, executed: { files: null } };
    }
    return {
        parsed: true,
        numbers: { errors: errorLines.length, filesChecked: files },
        executed: { files },
    };
}

export function parseVitest(stdout) {
    const filesLine = /Test Files\s+(.+)/.exec(stdout);
    const testsLine = /Tests\s+(.+)/.exec(stdout);
    if (!testsLine) {
        return { parsed: false, numbers: { passed: null, failed: null }, executed: { tests: null, files: null } };
    }
    const counts = (line) => {
        const out = { passed: 0, failed: 0, skipped: 0 };
        if (!line) return out;
        for (const m of line.matchAll(/(\d+) (passed|failed|skipped)/g)) out[m[2]] = Number(m[1]);
        return out;
    };
    const t = counts(testsLine[1]);
    const f = counts(filesLine?.[1]);
    return {
        parsed: true,
        numbers: {
            testsPassed: t.passed,
            testsFailed: t.failed,
            testsSkipped: t.skipped,
            files: f.passed + f.failed,
        },
        executed: { tests: t.passed + t.failed + t.skipped, files: f.passed + f.failed },
    };
}

export function parseMutate(stdout) {
    const pick = (key) => {
        const m = new RegExp("^" + key + "=(\\S+)$", "m").exec(stdout);
        return m ? m[1] : null;
    };
    const verdict = pick("VERDICT");
    const matchCount = pick("MATCH_COUNT");
    if (verdict === null) {
        return { parsed: false, numbers: {}, executed: { mutationLegs: null } };
    }
    const ran = pick("BASELINE_EXIT") !== null && pick("MUTATED_EXIT") !== null;
    return {
        parsed: true,
        numbers: {
            matchCount: matchCount === null ? null : Number(matchCount),
            verdict,
            gateCatches: verdict === "gate-catches",
        },
        executed: { mutationLegs: ran ? 1 : 0 },
    };
}

export function parseI18nScan(stdout) {
    let json;
    try {
        json = JSON.parse(stdout);
    } catch {
        return { parsed: false, numbers: {}, executed: { files: null } };
    }
    const counts = json?.counts ?? {};
    return {
        parsed: typeof counts.sourceFiles === "number",
        numbers: {
            sourceFiles: counts.sourceFiles ?? null,
            keyLiterals: counts.keyLiterals ?? null,
            uniqueKeys: counts.uniqueKeys ?? null,
            findings: Array.isArray(json.findings) ? json.findings.length : null,
        },
        executed: { files: counts.sourceFiles ?? null },
    };
}

export function parseScreenshotPreflight(stdout) {
    const text = typeof stdout === "string" ? stdout : "";
    const fail = () => ({ parsed: false, numbers: {}, executed: { checks: null } });
    const isOurs = (o) => o && typeof o === "object" && o.gate === "screenshot-preflight";
    try {
        const whole = JSON.parse(text.trim());
        if (isOurs(whole)) {
            return {
                parsed: true,
                numbers: whole.numbers ?? {},
                executed: whole.executed ?? { checks: null },
            };
        }
    } catch {
    }
    for (const line of text.split(/\r?\n/)) {
        const t = line.trim();
        if (!t.startsWith("{")) continue;
        try {
            const o = JSON.parse(t);
            if (isOurs(o)) {
                return { parsed: true, numbers: o.numbers ?? {}, executed: o.executed ?? { checks: null } };
            }
        } catch {
        }
    }
    return fail();
}

export const GATES = Object.freeze({
    typecheck: { parse: parseTypecheck, counter: "files" },
    oxfmt: { parse: parseOxfmt, counter: "files" },
    oxlint: { parse: parseOxlint, counter: "files" },
    vitest: { parse: parseVitest, counter: "tests" },
    mutate: { parse: parseMutate, counter: "mutationLegs", manual: true },
    "i18n-scan": { parse: parseI18nScan, counter: "files" },
    "screenshot-preflight": { parse: parseScreenshotPreflight, counter: "checks", manual: true },
});

export const GATE_IDS = Object.freeze(Object.keys(GATES));

export function createReceipt(input) {
    const { gate, verdict, code, numbers = {}, command, durationMs, executed, reason = null } = input;
    return {
        schemaVersion: SCHEMA_VERSION,
        gate,
        verdict,
        code,
        numbers,
        command,
        durationMs,
        executed,
        reason,
        at: input.at ?? new Date().toISOString(),
    };
}

export function receiptFromRun({ gate, stdout, exitCode, durationMs, command, at }) {
    const spec = GATES[gate];
    if (!spec) {
        return createReceipt({
            gate,
            verdict: "error",
            code: CODES.E_USAGE,
            numbers: {},
            command,
            durationMs,
            executed: {},
            reason: '未知的门 "' + gate + '"；已知：' + GATE_IDS.join(", "),
            at,
        });
    }
    const { parsed, numbers, executed } = spec.parse(stdout);
    if (!parsed) {
        return createReceipt({
            gate,
            verdict: "error",
            code: CODES.E_UNPARSABLE,
            numbers,
            command,
            durationMs,
            executed,
            reason: "命令输出里解析不出必需计数 —— 无法判定，不许当绿",
            at,
        });
    }
    const ok = exitCode === 0;
    return createReceipt({
        gate,
        verdict: ok ? "pass" : "fail",
        code: ok ? CODES.OK : CODES.E_GATE_FAILED,
        numbers,
        command,
        durationMs,
        executed,
        reason: ok ? null : "退出码 " + exitCode,
        at,
    });
}

export function isFakeGreen(receipt) {
    if (receipt?.verdict !== "pass") return false;
    const spec = GATES[receipt.gate];
    if (!spec) return false;
    const v = receipt.executed?.[spec.counter];
    return typeof v !== "number" || !(v > 0);
}

export function validateReceipt(r, { now = Date.now(), maxAgeMs = null } = {}) {
    const problems = [];
    if (!r || typeof r !== "object") return { ok: false, problems: ["receipt 不是对象"] };
    if (r.schemaVersion !== SCHEMA_VERSION) {
        problems.push("schemaVersion 应为 " + SCHEMA_VERSION + "，实为 " + r.schemaVersion);
    }
    if (!GATES[r.gate]) problems.push('未知门 "' + r.gate + '"');
    if (!VERDICTS.includes(r.verdict)) problems.push('verdict 非法："' + r.verdict + '"');
    if (!Object.values(CODES).includes(r.code)) problems.push('code 非法："' + r.code + '"');
    if (typeof r.command !== "string" || r.command.trim() === "") {
        problems.push("command 为空：receipt 必须能复现");
    }
    if (typeof r.durationMs !== "number" || r.durationMs < 0) problems.push("durationMs 非法");
    if (!r.executed || typeof r.executed !== "object") {
        problems.push("executed 缺失：这是本契约的核心字段");
    }
    if (r.verdict === "skipped" && !r.reason) problems.push("verdict=skipped 必须带 reason");
    if (r.verdict === "error" && !r.reason) problems.push("verdict=error 必须带 reason");
    if (maxAgeMs !== null) {
        const t = Date.parse(r.at);
        if (Number.isNaN(t)) problems.push('at 不是时间："' + r.at + '"');
        else if (now - t > maxAgeMs) {
            problems.push("receipt 过期：" + Math.round((now - t) / 1000) + "s > " + Math.round(maxAgeMs / 1000) + "s");
        }
    }
    return { ok: problems.length === 0, problems };
}
