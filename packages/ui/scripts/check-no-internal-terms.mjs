#!/usr/bin/env node
/**
 * no-internal-terms — user-visible copy must use product language.
 *
 * Scans every i18n value in both locales plus string literals in
 * `src/lib/errorMessages.ts` and `src/composables/api/_errors.ts`. Placeholder
 * names are masked because they are code identifiers, not rendered text.
 * Whitelist entries are accepted only for an exact folded diagnostic key and
 * must carry a reason, owner task and `location: "technical-details"`.
 *
 * Usage:
 *   node scripts/check-no-internal-terms.mjs
 *   node scripts/check-no-internal-terms.mjs --json
 *   node scripts/check-no-internal-terms.mjs --selftest
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

import {
    INTERNAL_TERM_COPY_EXCEPTIONS,
    INTERNAL_TERM_FAMILIES,
    INTERNAL_TERM_WHITELIST,
    findInternalTerms,
    validateCopyExceptions,
    validateWhitelist,
} from "../src/lib/userTerminology.ts";

const HERE = import.meta.dirname;
const UI_ROOT = path.resolve(HERE, "..");
const ERROR_COPY_FILE = path.join(UI_ROOT, "src", "lib", "errorMessages.ts");
const JOB_ERROR_COPY_FILE = path.join(UI_ROOT, "src", "composables", "api", "_errors.ts");

export function flattenMessages(node, prefix = [], out = []) {
    if (typeof node === "string") {
        out.push({ path: prefix.join("."), text: node });
        return out;
    }
    if (node && typeof node === "object") {
        for (const [key, value] of Object.entries(node)) {
            flattenMessages(value, [...prefix, key], out);
        }
    }
    return out;
}

export function evaluateEntries(
    entries,
    whitelist = INTERNAL_TERM_WHITELIST,
    copyExceptions = INTERNAL_TERM_COPY_EXCEPTIONS,
) {
    const whitelistErrors = validateWhitelist(whitelist);
    const exceptionErrors = validateCopyExceptions(copyExceptions);
    const allowed = new Set(whitelist.map((entry) => `${entry.path}::${entry.family}`));
    const allowedCopy = new Set(
        copyExceptions.map((entry) => `${entry.path}::${entry.family}::${entry.match}`),
    );
    const hits = [];
    let whitelisted = 0;
    let excepted = 0;
    for (const entry of entries) {
        const localePrefix = entry.locale ? `${entry.locale}.` : "";
        const barePath =
            localePrefix && entry.path.startsWith(localePrefix)
                ? entry.path.slice(localePrefix.length)
                : entry.path;
        const folded =
            entry.location === "technical-details" ||
            /(?:technical|diagnostic|raw)/i.test(barePath);
        for (const hit of findInternalTerms(entry.text)) {
            const key = `${barePath}::${hit.family}`;
            if (folded && allowed.has(key)) {
                whitelisted += 1;
                continue;
            }
            const copyKey = `${barePath}::${hit.family}::${hit.match}`;
            if (allowedCopy.has(copyKey)) {
                excepted += 1;
                continue;
            }
            hits.push({ path: entry.path, locale: entry.locale, ...hit, text: entry.text });
        }
    }
    return { hits, whitelisted, excepted, whitelistErrors, exceptionErrors };
}

export function verdict({ entries, locales, errorStrings, evaluation }) {
    if (entries.length === 0 || locales < 2 || errorStrings === 0) return 1;
    return evaluation.whitelistErrors.length > 0 ||
        evaluation.exceptionErrors.length > 0 ||
        evaluation.hits.length > 0
        ? 1
        : 0;
}

export async function loadI18nEntries() {
    const { createServer } = await import("vite");
    const server = await createServer({
        root: UI_ROOT,
        server: { middlewareMode: true },
        appType: "custom",
        logLevel: "error",
    });
    try {
        const { messages } = await server.ssrLoadModule("/src/i18n/index.ts");
        const entries = [];
        for (const [locale, tree] of Object.entries(messages)) {
            for (const entry of flattenMessages(tree)) {
                entries.push({
                    path: `${locale}.${entry.path}`,
                    text: entry.text,
                    locale,
                });
            }
        }
        return entries;
    } finally {
        await server.close();
    }
}

export async function collectErrorEntries(file = ERROR_COPY_FILE) {
    const tsEntry = pathToFileURL(
        path.join(UI_ROOT, "node_modules", "typescript", "lib", "typescript.js"),
    ).href;
    const ts = (await import(tsEntry)).default;
    const sourceText = fs.readFileSync(file, "utf8");
    const sf = ts.createSourceFile(file, sourceText, ts.ScriptTarget.Latest, true);
    const entries = [];
    function visit(node) {
        if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
            const parent = node.parent;
            const isCase = parent && ts.isCaseClause(parent);
            const isKeyLike =
                /^[A-Z][A-Z0-9_]+$/.test(node.text) ||
                /^[a-z][A-Za-z0-9_.-]*$/.test(node.text) ||
                node.text.includes("/");
            if (!isCase && !isKeyLike) {
                const { line } = sf.getLineAndCharacterOfPosition(node.getStart(sf));
                entries.push({
                    locale: "errorMessages",
                    path: `errorMessages.ts:${line + 1}`,
                    text: node.text,
                });
            }
        }
        ts.forEachChild(node, visit);
    }
    visit(sf);
    return entries;
}

function runSelftest() {
    const failures = [];
    const check = (name, condition) => {
        if (!condition) failures.push(name);
    };
    check("placeholder is ignored", findInternalTerms("Use {provider} / {principal}").length === 0);
    check(
        "runtime injection",
        findInternalTerms("Runtime unreachable").some((h) => h.family === "runtime"),
    );
    check(
        "Chinese runtime injection",
        findInternalTerms("运行时不可用").some((h) => h.family === "runtime"),
    );
    check(
        "apiTypeId injection",
        findInternalTerms("与 apiTypeId 一起定位").some((h) => h.family === "api_type"),
    );
    check(
        "idempotency injection",
        findInternalTerms("幂等键冲突").some((h) => h.family === "idempotency"),
    );
    check(
        "provider injection",
        findInternalTerms("Provider connection").some((h) => h.family === "provider"),
    );
    check(
        "grant injection",
        findInternalTerms("grant preset").some((h) => h.family === "grant"),
    );
    check(
        "job injection",
        findInternalTerms("Background job output").some((h) => h.family === "job"),
    );
    check(
        "slice injection",
        findInternalTerms("切片能力不可用").some((h) => h.family === "slice"),
    );
    const folded = evaluateEntries(
        [{ path: "zh-Hans.chat.technicalDetails", locale: "zh-Hans", text: "Provider 原始错误" }],
        [
            {
                path: "chat.technicalDetails",
                family: "provider",
                location: "technical-details",
                reason: "raw diagnostic only",
                ownerTask: "task-2285",
            },
        ],
    );
    check("folded whitelist accepted", folded.whitelisted === 1 && folded.hits.length === 0);
    const excepted = evaluateEntries(
        [
            {
                path: "zh-Hans.onboarding.providerWizardMcpRuntimeChecking",
                locale: "zh-Hans",
                text: "正在检查 Node.js 运行时…",
            },
        ],
        [],
        [
            {
                path: "onboarding.providerWizardMcpRuntimeChecking",
                family: "runtime",
                match: "运行时",
                reason: "product component name",
                ownerTask: "task-2285",
            },
        ],
    );
    check("exact copy exception accepted", excepted.excepted === 1 && excepted.hits.length === 0);
    const wrongPath = evaluateEntries(
        [
            {
                path: "zh-Hans.onboarding.providerWizardOther",
                locale: "zh-Hans",
                text: "正在检查 Node.js 运行时…",
            },
        ],
        [],
        [
            {
                path: "onboarding.providerWizardMcpRuntimeChecking",
                family: "runtime",
                match: "运行时",
                reason: "product component name",
                ownerTask: "task-2285",
            },
        ],
    );
    check("copy exception is path exact", wrongPath.hits.length === 1);
    const invalid = validateWhitelist([
        {
            path: "chat.error",
            family: "provider",
            location: "technical-details",
            reason: "test",
            ownerTask: "task-2285",
        },
    ]);
    check("non-fold whitelist rejected", invalid.length > 0);
    const valid = validateWhitelist([
        {
            path: "chat.approvalTechnicalDetails",
            family: "provider",
            location: "technical-details",
            reason: "test",
            ownerTask: "task-2285",
        },
    ]);
    check("fold whitelist accepted", valid.length === 0);
    const evaluation = evaluateEntries(
        [{ path: "chat.primary", locale: "zh-Hans", text: "Runtime 不可达" }],
        [],
    );
    check("injection reaches gate", evaluation.hits.length === 1);
    check(
        "Chinese injection reaches gate",
        evaluateEntries([{ path: "zh-Hans.chat.primary", locale: "zh-Hans", text: "运行时不可用" }])
            .hits.length === 1,
    );
    check(
        "empty scan is red",
        verdict({
            entries: [],
            locales: 0,
            errorStrings: 0,
            evaluation: { hits: [], whitelistErrors: [] },
        }) === 1,
    );
    if (failures.length > 0) {
        console.error("[no-internal-terms] SELFTEST FAIL: " + failures.join(", "));
        return 1;
    }
    console.log("[no-internal-terms] SELFTEST PASS cases=17");
    return 0;
}

export async function runCli(argv) {
    if (argv.includes("--selftest")) return runSelftest();
    const json = argv.includes("--json");
    const whitelistErrors = validateWhitelist(INTERNAL_TERM_WHITELIST);
    const exceptionErrors = validateCopyExceptions(INTERNAL_TERM_COPY_EXCEPTIONS);
    if (whitelistErrors.length > 0) {
        for (const error of whitelistErrors) console.error("[no-internal-terms] " + error);
        return 1;
    }
    if (exceptionErrors.length > 0) {
        for (const error of exceptionErrors) console.error("[no-internal-terms] " + error);
        return 1;
    }
    let i18nEntries;
    let errorEntries;
    try {
        i18nEntries = await loadI18nEntries();
        errorEntries = [
            ...(await collectErrorEntries(ERROR_COPY_FILE)),
            ...(await collectErrorEntries(JOB_ERROR_COPY_FILE)),
        ];
    } catch (error) {
        console.error("[no-internal-terms] environment: " + (error?.message ?? error));
        return 2;
    }
    const entries = [...i18nEntries, ...errorEntries];
    const evaluation = evaluateEntries(entries);
    const locales = new Set(i18nEntries.map((entry) => entry.locale)).size;
    const exit = verdict({
        entries,
        locales,
        errorStrings: errorEntries.length,
        evaluation,
    });
    const report = {
        ok: exit === 0,
        strings: entries.length,
        i18nStrings: i18nEntries.length,
        errorStrings: errorEntries.length,
        locales,
        families: INTERNAL_TERM_FAMILIES.length,
        whitelist: INTERNAL_TERM_WHITELIST.length,
        exceptions: INTERNAL_TERM_COPY_EXCEPTIONS.length,
        whitelisted: evaluation.whitelisted,
        excepted: evaluation.excepted,
        hits: evaluation.hits,
    };
    if (json) {
        console.log(JSON.stringify(report, null, 2));
    } else if (exit === 0) {
        console.log(
            `[no-internal-terms] PASS strings=${report.strings} locales=${report.locales} ` +
                `errors=${report.errorStrings} whitelist=${report.whitelist} ` +
                `exceptions=${report.exceptions}`,
        );
    } else {
        console.error(
            `[no-internal-terms] FAIL strings=${report.strings} locales=${report.locales} ` +
                `hits=${report.hits.length}`,
        );
        for (const hit of report.hits.slice(0, 50)) {
            console.error(`  ${hit.path} [${hit.family}] ${hit.match}: ${hit.text}`);
        }
    }
    return exit;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (invokedDirectly) {
    runCli(process.argv.slice(2)).then((code) => process.exit(code));
}
