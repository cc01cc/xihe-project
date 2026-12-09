#!/usr/bin/env node
/**
 * W2 面审计：8 个核心面 × 1920×1080 / 1366×768 截图 + 既有断言 spec 读数。
 *
 * 合同 v1.2 §3.1 / task-749 第 7、8 条：
 *   - faces.json 的 8 个固定 face：auth / session-list / chat / to / members /
 *     settings / approval / run-status；
 *   - 每个 PASS 面必须有真实 shot1920 + shot1366 + assertion + assertionExit=0；
 *   - 任一截图缺失或 assertionExit≠0 ⇒ FAIL（本脚本绝不手写 PASS）。
 *
 * task-804（W2 CP/UI 同源）：
 *   - 启动前读 stack-2 CP 的 build-info，把 cpCommit / cpBuiltAt / cpDirty / cpVerdict
 *     写进 faces.json 顶层；
 *   - cpVerdict≠fresh 或 cpCommit≠a03.head ⇒ 依赖 CP 的面 FAIL(reason=cp_not_same_head)；
 *     无戳/读不到 ⇒ UNMEASURED，绝不混同 PASS；
 *   - auth 面按需保留（登录本身仍会打到 CP，但不把 UI 面同源判据绑在它上面）。
 *
 * task-852（W2 1920 容器轴）：
 *   - 每面在 1366 与 1920 两档都查「页面根 + 代表性容器」，口径与
 *     `packages/ui/e2e/mock/helpers/face-overflow.ts`（task-844）一致：等容器宽度连续
 *     200ms 不变后再断言 `scrollWidth <= clientWidth + 1` 且 `overflow-x !== "scroll"`；
 *     只查页面根会把被 `overflow-x: hidden|auto` 静默裁剪的面板判成绿。
 *   - 反证（入库）：`packages/ui/e2e/mock/task852-root-vs-container-overflow.spec.ts`
 *     注入流内 6000px 探针，证明「页面根仍绿、容器轴判红」。
 *
 * 登录/导航沿用 task-748 `journey.mjs`：stack-2 UI `http://127.0.0.1:12640`，
 * `admin@xihe.local` + `A03-xihe/.local/dev/admin-password`，chromium `chrome-beta`。
 *
 * task-920（W2 真 8/8）：
 *   - 频面「承载」显式化：`auth`/`run-status` 走真栈 UI，其余 6 面走 mock 预览
 *     （`XIHE_UI_MOCK_API=1` 的 `pnpm dev`，默认 12751；与断言用的 12750 分离）。
 *     依据：真栈 admin 有工作区但**无绑定 agent / 无可用 provider**，建不出会话；
 *     mock 预览的 API 中间件提供 sessions/approvals 等真实形状数据，且断言 spec 也在
 *     同一载体上跑。
 *   - `run-status` 断言改为 `e2e/real/environment.spec.ts`（同一环境页的直测；
 *     `plan-0507-session-monitor` 依赖 Docker PG + fake LLM host runner，外部栈跑不通）。
 *   - 新增最小 `--face <name>` 逐面诊断（只写 `faces.probe-<face>.json`，不污染 `faces.json`）。
 *
 * 用法：
 *   node scripts/webui-face-audit.mjs --dry-run
 *   node scripts/webui-face-audit.mjs --evidence-dir <合同 W2 目录>
 *   node scripts/webui-face-audit.mjs --face chat
 *
 * 安全：
 *   - `--dry-run` 不启动浏览器、不写任何文件，只校验路径/映射并打印计划；
 *   - 断言 spec 的 Playwright 产物写到证据目录（XIHE_MOCK_OUTPUT_DIR），
 *     不碰 `packages/ui/test-results/`（run7 等共享产物不会被清空）；
 *   - A03 工作树不干净时运行阶段直接拒绝（task-749 前置硬约束），`--allow-dirty` 才放行。
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { spawn, spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { connect } from "node:net";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import {
    OVERFLOW_TOLERANCE_PX,
    describeContainers,
    judgeOverflowAxis,
} from "./lib/face-overflow-axis.mjs";
import { parseContract } from "./mvp-verify.mjs";
import { parse } from "../packages/devkit-core/src/kernel/index.mts";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = resolve(HERE, "../..");
const A03_ROOT = join(ONE_ROOT, "A03-xihe");
const UI_DIR = join(A03_ROOT, "packages", "ui");
const DEFAULT_PASSWORD_FILE = join(A03_ROOT, ".local", "dev", "admin-password");
export const CONTRACT_PATH = join(
    ONE_ROOT,
    "internal",
    "A03-xihe",
    "docs",
    "history",
    "standards",
    "xh-mvp-acceptance-contract-v1.md",
);

const FACES = [
    {
        face: "auth",
        spec: "e2e/mock/login.spec.ts",
        route: "/login",
        kind: "mock",
        capture: "real",
        containers: ["main"],
    },
    {
        face: "session-list",
        spec: "e2e/mock/sidebar-workspace-groups.spec.ts",
        route: "/workspace/:workspaceId",
        kind: "mock",
        capture: "mock",
        containers: ['[data-testid="sidebar-panel"]'],
    },
    {
        face: "chat",
        spec: "e2e/mock/chat.spec.ts",
        route: "/workspace/:workspaceId/session/:sessionId",
        kind: "mock",
        capture: "mock",
        containers: ['[data-testid="chat-composer"]', '[data-testid="workspace-conversation"]'],
    },
    {
        face: "to",
        spec: "e2e/mock/session-matrix-role-actor.spec.ts",
        route: "/workspace/:workspaceId/session/:sessionId",
        kind: "mock",
        capture: "mock",
        containers: ['[data-testid="to-targets-bar"]', '[data-testid="composer-recipient-row"]'],
    },
    {
        face: "members",
        spec: "e2e/mock/workspace-members.spec.ts",
        route: "/workspace/:workspaceId/members",
        kind: "mock",
        capture: "mock",
        containers: ['[data-testid="ws-members-panel"]'],
    },
    {
        face: "settings",
        spec: "e2e/mock/plan-0752-settings-ia.spec.ts",
        route: "/settings/user/llm-provider",
        kind: "mock",
        capture: "mock",
        containers: ['[data-testid="provider-hub"]'],
    },
    {
        face: "approval",
        spec: "e2e/mock/approval.spec.ts",
        route: "/workspace/:workspaceId/session/:sessionId",
        kind: "mock",
        capture: "mock",
        containers: [
            '[data-testid="approval-modal-content"], [data-testid="modal-content"]',
        ],
    },
    {
        face: "run-status",
        spec: "e2e/real/environment.spec.ts",
        route: "/workspace/:workspaceId/environment",
        kind: "host",
        capture: "real",
        containers: ['section:has([data-testid="workspace-environment-heading"])'],
    },
];

function usage() {
    console.log(
        [
            "usage: node scripts/webui-face-audit.mjs [options]",
            "",
            "  --dry-run              只校验并打印计划（不启动浏览器、不写文件）",
            "  --evidence-dir <name>  evidence 子目录名（必须等于合同 W2 目录；默认从合同读取）",
            "  --base <url>           stack-2 UI（默认 http://127.0.0.1:12640）",
            "  --cp-port <n>          stack-2 CP 端口（默认 12641，仅 run-status 断言使用）",
            "  --mock-port <n>        mock 断言自启 UI 的端口（默认 12750，非 stack 段）",
            "  --capture-mock-port <n> mock 预览（截图载体）端口（默认 12751，非 stack 段）",
            "  --cp-target-dir <path> 显式 CP 构建目录（默认按 --cp-port 推断栈后读指针/最新目录）",
            "  --password-file <path> admin 口令文件（默认 A03-xihe/.local/dev/admin-password）",
            "  --face <name>          只跑指定面（诊断用；写 faces.probe-<name>.json）",
            "  --allow-dirty          允许 A03 工作树不干净（默认拒绝，task-749 前置）",
            "  --help                 打印本帮助",
        ].join("\n"),
    );
}

/**
 * 合同 §2 的 W2 行是产物目录与判定器共同的入口。这里复用
 * `xh-mvp-verify.mjs` 的表格解析，避免同一目录名在产出侧和判定侧各写一份。
 */
export function contractW2EvidenceDir(contractText) {
    const w2 = parseContract(contractText).rows.find((row) => row.id === "W2");
    if (!w2) throw new Error("合同 §2 缺少 W2 行");
    const prefix = "internal/A03-xihe/evidence/";
    const paths = w2.evidencePaths.filter((path) => path.startsWith(prefix));
    if (paths.length !== 1) {
        throw new Error(
            `合同 W2 行必须恰好给出一个内部 evidence 目录，实际：${w2.evidencePaths.join(", ") || "<none>"}`,
        );
    }
    const dir = paths[0].slice(prefix.length).replace(/\/+$/, "");
    if (!dir || dir.includes("/") || dir.includes("\\")) {
        throw new Error(`合同 W2 目录必须是 evidence 下的单层目录名：${paths[0]}`);
    }
    return dir;
}

export function readContractW2EvidenceDir(contractPath = CONTRACT_PATH) {
    return contractW2EvidenceDir(readFileSync(contractPath, "utf8"));
}

export function parseArgs(argv, contractPath = CONTRACT_PATH) {
    const contractEvidenceDir = readContractW2EvidenceDir(contractPath);
    const out = {
        dryRun: false,
        evidenceDir: contractEvidenceDir,
        contractEvidenceDir,
        base: "http://127.0.0.1:12640",
        cpPort: 12641,
        mockPort: 12750,
        captureMockPort: 12751,
        cpTargetDir: null,
        passwordFile: DEFAULT_PASSWORD_FILE,
        face: null,
        allowDirty: false,
        help: false,
    };
    let values;
    try {
        ({ values } = parse(argv, {
            strings: ["evidence-dir", "base", "cp-port", "mock-port", "capture-mock-port",
                "cp-target-dir", "password-file", "face"],
            booleans: ["dry-run", "allow-dirty", "help"],
        }));
    } catch (error) {
        throw new Error(`unknown argument: ${error.flag ?? error.message}`);
    }
    if (values["dry-run"] === true) out.dryRun = true;
    if (values["allow-dirty"] === true) out.allowDirty = true;
    if (values.help === true) out.help = true;
    if (values["evidence-dir"] !== undefined) out.evidenceDir = String(values["evidence-dir"]);
    if (values.base !== undefined) out.base = String(values.base);
    if (values["cp-port"] !== undefined) out.cpPort = Number(values["cp-port"]);
    if (values["mock-port"] !== undefined) out.mockPort = Number(values["mock-port"]);
    if (values["capture-mock-port"] !== undefined) out.captureMockPort = Number(values["capture-mock-port"]);
    if (values["cp-target-dir"] !== undefined) out.cpTargetDir = String(values["cp-target-dir"]);
    if (values["password-file"] !== undefined) out.passwordFile = resolve(String(values["password-file"]));
    if (values.face !== undefined) out.face = String(values.face);
    return out;
}

function fail(message, code = 2) {
    console.error(`[face-audit] ERROR ${message}`);
    process.exit(code);
}

function git(args) {
    const result = spawnSync("git", ["-C", A03_ROOT, ...args], { encoding: "utf8" });
    return {
        status: result.status ?? 1,
        stdout: (result.stdout ?? "").trim(),
        stderr: (result.stderr ?? "").trim(),
    };
}

function validateOptions(options) {
    if (!options.evidenceDir || isAbsolute(options.evidenceDir) || options.evidenceDir.includes("..")) {
        fail(`--evidence-dir 必须是 evidence 下的单层目录名：${options.evidenceDir}`);
    }
    if (options.evidenceDir !== options.contractEvidenceDir) {
        fail(
            `--evidence-dir=${options.evidenceDir} 与合同 W2 目录=` +
                `${options.contractEvidenceDir} 不一致；判定器只读合同目录，拒绝把 faces.json 写到无人读取的位置`,
        );
    }
    let baseUrl;
    try {
        baseUrl = new URL(options.base);
    } catch {
        fail(`--base 不是合法 URL：${options.base}`);
    }
    if (!/^https?:$/.test(baseUrl.protocol)) fail(`--base 只接受 http/https：${options.base}`);
    if (!Number.isInteger(options.cpPort) || options.cpPort <= 0) {
        fail(`--cp-port 非法：${options.cpPort}`);
    }
    if (!Number.isInteger(options.mockPort) || options.mockPort <= 0) {
        fail(`--mock-port 非法：${options.mockPort}`);
    }
    if (!Number.isInteger(options.captureMockPort) || options.captureMockPort <= 0) {
        fail(`--capture-mock-port 非法：${options.captureMockPort}`);
    }
    if (options.captureMockPort === options.mockPort) {
        fail(
            `--capture-mock-port=${options.captureMockPort} 不能与 --mock-port 相同：` +
                "截图预览与断言自启 server 必须各占一个端口",
        );
    }
    if (options.captureMockPort === Number(baseUrl.port)) {
        fail(`--capture-mock-port=${options.captureMockPort} 不能与 --base 同端口`);
    }
    if (options.face !== null) {
        if (!options.face) fail("--face 不能为空");
        if (!FACES.some((item) => item.face === options.face)) {
            fail(`--face 未知：${options.face}（可选：${FACES.map((item) => item.face).join(", ")}）`);
        }
    }
    if (options.cpTargetDir !== null && !options.cpTargetDir) {
        fail("--cp-target-dir 不能为空");
    }
    if (!existsSync(options.passwordFile)) {
        fail(`admin 口令文件不存在：${options.passwordFile}`);
    }
    if (!existsSync(join(UI_DIR, "e2e", "playwright.config.ts"))) {
        fail(`找不到 Playwright 配置：${join(UI_DIR, "e2e", "playwright.config.ts")}`);
    }
    if (!existsSync(join(UI_DIR, "node_modules", "@playwright", "test"))) {
        fail(`UI 未安装 @playwright/test：${join(UI_DIR, "node_modules", "@playwright", "test")}`);
    }
    for (const item of FACES) {
        const spec = join(UI_DIR, item.spec);
        if (!existsSync(spec)) fail(`face=${item.face} 的断言 spec 不存在：${spec}`);
    }
}

/** CP build dir 归属哪个栈：优先 cp 端口，其次 UI 端口；都对不上就不猜。 */
function stackIdForPorts(options, stackPorts) {
    let uiPort = null;
    try {
        uiPort = Number(new URL(options.base).port) || null;
    } catch {
        uiPort = null;
    }
    const entries = Object.entries(stackPorts);
    const byCp = entries.find(([, ports]) => ports.cp === options.cpPort);
    if (byCp) return byCp[0];
    const byUi = entries.find(([, ports]) => ports.ui === uiPort);
    return byUi ? byUi[0] : null;
}

/**
 * task-804：读 CP 构建身份并把「是否与 a03.head 同源」归一成 gate：
 *   pass       — cpVerdict=fresh 且 cpCommit == a03.head
 *   fail       — 有戳但 stale/dirty（reason=cp_not_same_head）
 *   unmeasured — 无戳/读不到/HEAD 未知（记 UNMEASURED，不写 PASS）
 */
async function inspectCpBuild(options, headCommit) {
    const [
        { externalCpBuildCheck, mavenTargetDirArg, readBuildInfo, sameCommit },
        { cpBuildRoot, resolveBuildTargetForStack },
        { STACK_PORTS },
    ] = await Promise.all([
        import("../packages/xhkit/src/lib/cp-build-info.mts"),
        import("../packages/xhkit/src/lib/cp-build-dir.mts"),
        import("../packages/xhkit/src/lib/stack-ports.mts"),
    ]);
    let targetDir = null;
    if (options.cpTargetDir) {
        targetDir = resolveFaceAuditCpTargetDir(options.cpTargetDir, mavenTargetDirArg);
    }
    let targetDirSource = options.cpTargetDir ? "arg" : null;
    let stackId = null;
    if (!targetDir) {
        stackId = stackIdForPorts(options, STACK_PORTS);
        if (!stackId) {
            return {
                gate: "unmeasured",
                reason: "cp_unmeasured",
                detail: `cannot map --cp-port=${options.cpPort} / --base=${options.base} to a stack id`,
                cpCommit: null,
                cpBuiltAt: null,
                cpDirty: null,
                cpVerdict: "unmeasured",
                cpSameHead: false,
                cpTargetDir: null,
                cpTargetDirSource: null,
                cpExpectedCommit: headCommit || null,
                cpMessage: "未指定 --cp-target-dir，且端口无法映射到已登记栈",
            };
        }
        const resolved = resolveBuildTargetForStack({
            root: cpBuildRoot({ env: process.env }),
            stackId,
            env: process.env,
            commit: headCommit || null,
            dirty: false,
        });
        targetDir = resolved.targetDir;
        targetDirSource = resolved.source;
    }

    if (!targetDir) {
        return {
            gate: "unmeasured",
            reason: "cp_unmeasured",
            detail: `stack=${stackId ?? "<unknown>"} has no CP build target dir`,
            cpCommit: null,
            cpBuiltAt: null,
            cpDirty: null,
            cpVerdict: "unmeasured",
            cpSameHead: false,
            cpTargetDir: null,
            cpTargetDirSource: targetDirSource,
            cpExpectedCommit: headCommit || null,
            cpMessage: "没有可读的 CP 构建目录",
        };
    }

    const check = externalCpBuildCheck({
        targetDir,
        expectedCommit: headCommit || null,
        headCommit: headCommit || null,
    });
    const stamp = readBuildInfo(targetDir);
    const cpCommit = check.runningCommit ?? stamp.info?.commit ?? null;
    const cpBuiltAt = stamp.info?.builtAt ?? null;
    const cpDirty = stamp.info?.dirty ?? null;
    const cpVerdict = check.verdict;
    const cpSameHead = Boolean(headCommit && sameCommit(headCommit, cpCommit));
    const measurable = cpVerdict === "fresh" || cpVerdict === "stale" || cpVerdict === "dirty";
    const gate = !measurable ? "unmeasured" : cpVerdict === "fresh" && cpSameHead ? "pass" : "fail";
    return {
        gate,
        reason: gate === "pass" ? null : gate === "fail" ? "cp_not_same_head" : "cp_unmeasured",
        detail:
            gate === "pass"
                ? `cpCommit=${cpCommit} == a03.head=${headCommit} (${cpVerdict})`
                : gate === "fail"
                  ? `cpVerdict=${cpVerdict} cpCommit=${cpCommit ?? "<none>"} a03.head=${headCommit ?? "<unknown>"}`
                  : `cpVerdict=${cpVerdict}: ${check.message}`,
        cpCommit,
        cpBuiltAt,
        cpDirty,
        cpVerdict,
        cpSameHead,
        cpTargetDir: targetDir,
        cpTargetDirSource: targetDirSource,
        cpExpectedCommit: check.expectedCommit,
        cpMessage: check.message,
    };
}

/**
 * The CP target dir is display/read evidence, not Maven input, but it must still use the same
 * one grammar: a backslash path or an escaped drive colon is exactly the "directory nobody can
 * read" shape this script should never record as a build source.
 *
 * @param {string} value
 * @param {(value: string) => string} normalize
 * @returns {string}
 */
export function resolveFaceAuditCpTargetDir(value, normalize) {
    try {
        return resolve(normalize(value));
    } catch (error) {
        fail(`--cp-target-dir 非法：${error?.message ?? error}`);
    }
}

function cpPlanLines(cpPlan) {
    return [
        `[face-audit] cp.targetDir=${cpPlan.cpTargetDir ?? "<none>"} source=${cpPlan.cpTargetDirSource ?? "<none>"}`,
        `[face-audit] cpCommit=${cpPlan.cpCommit ?? "<none>"} cpBuiltAt=${cpPlan.cpBuiltAt ?? "<none>"} ` +
            `cpDirty=${cpPlan.cpDirty === null ? "<none>" : cpPlan.cpDirty} cpVerdict=${cpPlan.cpVerdict}`,
        `[face-audit] cpSameHead=${cpPlan.cpSameHead} gate=${cpPlan.gate.toUpperCase()} ` +
            `reason=${cpPlan.reason ?? "<none>"}`,
        `[face-audit] cp detail: ${cpPlan.detail}`,
    ];
}

export function evidenceDirFor(root, evidenceDir) {
    return join(root, "internal", "A03-xihe", "evidence", evidenceDir);
}

function resolveEvidence(options) {
    return evidenceDirFor(ONE_ROOT, options.evidenceDir);
}

function routeFor(item, ids) {
    return item.route
        .replace(":workspaceId", ids.workspaceId ?? "<workspaceId>")
        .replace(":sessionId", ids.sessionId ?? "<sessionId>");
}

function selectedFaces(options) {
    return options.face ? FACES.filter((item) => item.face === options.face) : FACES;
}

function planLines(options) {
    const evidence = resolveEvidence(options);
    const dirty = git(["status", "--short"]);
    const head = git(["rev-parse", "HEAD"]);
    const lines = [
        `[face-audit] one=${ONE_ROOT}`,
        `[face-audit] a03=${A03_ROOT}`,
        `[face-audit] evidence=${relative(ONE_ROOT, evidence)}`,
        `[face-audit] base=${options.base} cpPort=${options.cpPort} mockPort=${options.mockPort}` +
            ` captureMockPort=${options.captureMockPort}`,
        `[face-audit] carrier: real=${FACES.filter((item) => item.capture === "real").map((item) => item.face).join("|")} ` +
            `mock=${FACES.filter((item) => item.capture === "mock").map((item) => item.face).join("|")}`,
        `[face-audit] faceFilter=${options.face ?? "<all>"}`,
        `[face-audit] passwordFile=${relative(ONE_ROOT, options.passwordFile)} (exists)`,
        `[face-audit] a03.head=${head.stdout || "<unknown>"}`,
        `[face-audit] a03.dirty=${dirty.stdout ? `${dirty.stdout.split("\n").length} file(s)` : "clean"}`,
        "[face-audit] mode=" + (options.dryRun ? "DRY-RUN (no browser, no writes)" : "RUN"),
        "[face-audit] shared test-results: untouched (XIHE_MOCK_OUTPUT_DIR per face)",
        "",
        "face          kind  capture assertion spec                                route",
    ];
    for (const item of selectedFaces(options)) {
        lines.push(
            `${item.face.padEnd(13)} ${item.kind.padEnd(5)} ${item.capture.padEnd(7)} ` +
                `${item.spec.padEnd(40)} ${routeFor(item, {})}`,
        );
    }
    lines.push("", "planned screenshots:");
    for (const item of selectedFaces(options)) {
        lines.push(
            `  shots/${item.face}-1920.png  shots/${item.face}-1366.png`,
        );
    }
    lines.push("", "planned checks per face:");
    lines.push(
        "  shot1920-exists · shot1366-exists · assertion-exit-0 · ready-marker-visible",
    );
    lines.push(
        "  no-horizontal-overflow-1920 · container-overflow-1920 · " +
            "no-horizontal-overflow-1366 · container-overflow-1366",
    );
    lines.push(
        "  approval adds approval-surface-visible（无 pending approval 时该面按 FAIL 记录，不伪造截图）",
    );
    lines.push("", "container axis per face（与 e2e/mock/helpers/face-overflow.ts 同口径）:");
    for (const item of selectedFaces(options)) {
        lines.push(`  ${item.face.padEnd(13)} ${item.containers.join(" + ")}`);
    }
    return { lines, evidence, head: head.stdout, dirty: dirty.stdout };
}

function readPassword(file) {
    return readFileSync(file, "utf8").trim();
}

function playwrightRequire() {
    const require = createRequire(join(UI_DIR, "package.json"));
    return require("@playwright/test");
}

async function apiJson(page, path, init = {}) {
    const result = await page.evaluate(
        async ({ path, init }) => {
            const token = localStorage.getItem("xihe-token");
            const headers = {
                ...(init.headers ?? {}),
                ...(token ? { Authorization: `Bearer ${token}` } : {}),
            };
            const response = await fetch(path, { ...init, headers });
            const text = await response.text();
            let body = null;
            try {
                body = text ? JSON.parse(text) : null;
            } catch {
                body = text;
            }
            return { status: response.status, body };
        },
        { path, init },
    );
    return result;
}

function settleLayout(page) {
    return page.evaluate(
        () =>
            new Promise((resolve) => {
                requestAnimationFrame(() => requestAnimationFrame(() => resolve(true)));
            }),
    );
}

/**
 * task-852：与 `packages/ui/e2e/mock/helpers/face-overflow.ts`（task-844）同口径的
 * 容器轴横向溢出读数。只读页面根会漏掉被 `overflow-x: hidden|auto` 静默裁剪的面板
 * （根仍是 `scrollWidth <= innerWidth`，容器却能 3735/1356）。
 *
 * 判据（不放宽）：
 *   1. `document.documentElement.scrollWidth <= window.innerWidth`（合同 §3 原文）；
 *   2. 每个代表性容器 `scrollWidth <= clientWidth + 1`（1px 吸收子像素）；
 *   3. 容器 `overflow-x !== "scroll"`（常驻横向滚动条）；
 *   4. 采样前等容器宽度连续 200ms 不变（布局过渡期 `scrollWidth == clientWidth`
 *      恒成立，不等收敛就是假绿）。
 */
const OVERFLOW_SETTLE_MS = 3_000;
const OVERFLOW_POLL_MS = 100;
const OVERFLOW_STABLE_SAMPLES = 2;
const OVERFLOW_STABLE_MS = OVERFLOW_STABLE_SAMPLES * OVERFLOW_POLL_MS;

async function waitForOverflowSettled(page, selectors) {
    await page
        .waitForFunction(
            ({ sels, tolerance, stableMs }) => {
                const doc = document.documentElement;
                if (doc.scrollWidth > window.innerWidth) return false;
                const store = window;
                const now = performance.now();
                for (const sel of sels) {
                    const el = document.querySelector(sel);
                    if (!el) return false;
                    if (el.scrollWidth > el.clientWidth + tolerance) return false;
                    const key = `__task852Settle:${sel}`;
                    const state = store[key];
                    if (!state || state.width !== el.clientWidth) {
                        store[key] = { width: el.clientWidth, since: now };
                        return false;
                    }
                    if (now - state.since < stableMs) return false;
                }
                return true;
            },
            { sels: selectors, tolerance: OVERFLOW_TOLERANCE_PX, stableMs: OVERFLOW_STABLE_MS },
            { polling: OVERFLOW_POLL_MS, timeout: OVERFLOW_SETTLE_MS },
        )
        .catch(() => {
            // 收敛超时不在这里抛；下面的断言会带真实读数与最宽子元素判红。
        });
}

async function readOverflowAxis(page, selectors) {
    return page.evaluate((sels) => {
        const doc = document.documentElement;
        const containers = sels.map((sel) => {
            const el = document.querySelector(sel);
            if (!el) return { selector: sel, found: false };
            let widest = null;
            for (const child of Array.from(el.querySelectorAll("*"))) {
                const box = child.getBoundingClientRect();
                if (box.width > (widest?.width ?? 0)) {
                    widest = {
                        tag: child.tagName.toLowerCase(),
                        cls: (child.getAttribute("class") ?? "").slice(0, 80),
                        width: Math.round(box.width),
                    };
                }
            }
            return {
                selector: sel,
                found: true,
                tag: el.tagName.toLowerCase(),
                cls: (el.getAttribute("class") ?? "").slice(0, 80),
                scrollWidth: el.scrollWidth,
                clientWidth: el.clientWidth,
                overflowX: getComputedStyle(el).overflowX,
                widest,
            };
        });
        return {
            docScrollWidth: doc.scrollWidth,
            innerWidth: window.innerWidth,
            containers,
        };
    }, selectors);
}

/**
 * 采样 → 收敛窗口 → 把页面根 + 每个容器各落一条 check。
 * 返回读数便于写进 faces.json；任何一条不过都是 FAIL，不做面级豁免。
 */
async function checkOverflowAxis(page, label, viewport, selectors, checks) {
    await waitForOverflowSettled(page, selectors);
    const reading = await readOverflowAxis(page, selectors);
    const verdict = judgeOverflowAxis(reading);
    checks.push({
        name: `no-horizontal-overflow-${viewport}`,
        pass: verdict.rootPass,
        detail:
            `documentElement.scrollWidth=${reading.docScrollWidth}` +
            ` window.innerWidth=${reading.innerWidth}`,
    });
    const failing = verdict.containers.filter((item) => !item.pass);
    checks.push({
        name: `container-overflow-${viewport}`,
        pass: failing.length === 0,
        detail:
            describeContainers(reading) +
            (failing.length ? ` || ${failing.map((item) => `${item.selector}:${item.reason}`).join("; ")}` : ""),
    });
    console.log(
        `[face-audit] ${label} @${viewport}: root=` +
            `${reading.docScrollWidth}/${reading.innerWidth} ` +
            `${failing.length === 0 ? "containers=ok" : "containers=OVERFLOW"} ` +
            `(${describeContainers(reading)})`,
    );
    return reading;
}

async function ensureWorkspace(page) {
    const workspaces = await apiJson(page, "/api/v1/workspaces");
    if (workspaces.status !== 200 || !Array.isArray(workspaces.body) || workspaces.body.length === 0) {
        throw new Error(`no accessible workspace (GET /workspaces → ${workspaces.status})`);
    }
    return String(workspaces.body[0].id);
}

async function existingSessionId(page, workspaceId) {
    const sessions = await apiJson(page, "/api/v1/sessions", {
        headers: { "X-Workspace-Id": workspaceId },
    });
    if (sessions.status !== 200) {
        throw new Error(`GET /sessions → ${sessions.status} ${JSON.stringify(sessions.body)}`);
    }
    // CP 返回 `{ sessions: [...], workspace: {...} }`（api.ts normalizeSessionListPayload）
    const rows = Array.isArray(sessions.body)
        ? sessions.body
        : Array.isArray(sessions.body?.sessions)
          ? sessions.body.sessions
          : [];
    const first = rows[0];
    return first ? String(first.id ?? first.session?.id ?? "") || null : null;
}

/**
 * task-748 journey.mjs 同款建会话路径：可见的 sidebar 新建入口 → 工作区会话。
 * `POST /sessions` 的 `agentPrincipalId` 是 CP 合同必填字段（api.ts:3883-3895），
 * 所以不能拿空 body 直接打 API；走 UI 才会按当前产品面处理 agent picker。
 */
async function createSessionViaUi(page, base, workspaceId) {
    await page.goto(`${base}/workspace/${workspaceId}`, { waitUntil: "load" });
    await page.getByTestId("workspace-conversation").waitFor({ state: "visible", timeout: 30000 });
    await page.getByTestId("sidebar-new-chat").click();
    await page.getByTestId("sidebar-new-chat-workspace").click();
    const agentSelect = page.getByTestId("workspace-agent-principal-select");
    const needPicker = await agentSelect
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    if (needPicker) {
        await agentSelect.click();
        await page.getByRole("option").first().click();
        await page.getByTestId("workspace-create-agent-session").click();
    }
    await page.waitForURL(/\/workspace\/[^/]+\/session\/[^/]+/, { timeout: 30000 });
    const match = page.url().match(/\/workspace\/([^/]+)\/session\/([^/]+)/);
    if (!match) throw new Error(`session created but URL not parseable: ${page.url()}`);
    return { workspaceId: match[1], sessionId: match[2] };
}

async function waitReady(page, face) {
    const markers = {
        auth: 'input[name="identifier"]',
        "session-list": '[data-testid="sidebar"]',
        chat: '[data-testid="chat-input"]',
        to: '[data-testid="to-targets-bar"], [data-testid="chat-input"]',
        members: '[data-testid="workspace-members-page"]',
        settings: '[data-testid="provider-hub"]',
        approval: '[data-testid="chat-input"]',
        "run-status": '[data-testid="workspace-environment-heading"]',
    };
    const marker = markers[face];
    const locator = marker.includes(",") ? page.locator(marker).first() : page.locator(marker);
    await locator.waitFor({ state: "visible", timeout: 30000 });
}

function assertionEnv(item, options, evidence) {
    const baseEnv = { ...process.env };
    const outputDir = join(evidence, "gate-output", "playwright", item.face);
    if (item.kind === "host") {
        return {
            ...baseEnv,
            XIHE_E2E_PROFILE: "host",
            XIHE_E2E_EXTERNAL_SERVER: "1",
            XIHE_UI_PORT: new URL(options.base).port || "12640",
            XIHE_CP_PORT: String(options.cpPort),
            XIHE_MOCK_OUTPUT_DIR: outputDir,
        };
    }
    return {
        ...baseEnv,
        XIHE_E2E_PROFILE: "mock",
        // 绝不继承 shell 的 XIHE_UI_PORT：若外部环境是 stack-2（12640），mock 车道会去占
        // 真栈端口。mock 断言永远用自己的非 stack 端口。
        XIHE_UI_PORT: String(options.mockPort),
        XIHE_MOCK_OUTPUT_DIR: outputDir,
    };
}

function runAssertion(item, options, evidence) {
    const logDir = join(evidence, "gate-output", "assertions");
    mkdirSync(logDir, { recursive: true });
    const logPath = join(logDir, `${item.face}.log`);
    const command = process.platform === "win32" ? "pnpm.cmd" : "pnpm";
    const result = spawnSync(
        command,
        [
            "exec",
            "playwright",
            "test",
            item.spec,
            "--config",
            "e2e/playwright.config.ts",
            "--retries=0",
            "--reporter=line",
        ],
        {
            cwd: UI_DIR,
            env: assertionEnv(item, options, evidence),
            encoding: "utf8",
            // Node 24 在 Windows 上以 shell:false spawn `.cmd` 会 EINVAL（CVE-2024-27980 后的行为）。
            shell: process.platform === "win32",
        },
    );
    const output = `${result.stdout ?? ""}${result.stderr ?? ""}`;
    writeFileSync(logPath, output, "utf8");
    return {
        exit: result.status ?? 1,
        log: relative(evidence, logPath),
        output,
    };
}

/** mock 预览（截图载体）用的固定 token：mock API 只判“有没有 token”。 */
const CAPTURE_MOCK_TOKEN = "face-audit-mock-token";

function captureMockBase(options) {
    return `http://localhost:${options.captureMockPort}`;
}

function portListening(port, host = "localhost") {
    return new Promise((resolvePromise) => {
        const socket = connect({ port, host });
        const done = (value) => {
            socket.removeAllListeners();
            socket.destroy();
            resolvePromise(value);
        };
        socket.setTimeout(1500, () => done(false));
        socket.once("connect", () => done(true));
        socket.once("error", () => done(false));
    });
}

function delay(ms) {
    return new Promise((resolvePromise) => setTimeout(resolvePromise, ms));
}

/**
 * 启动 mock 预览（`pnpm dev` + `XIHE_UI_MOCK_API=1`）作为 mock 面截图载体。
 * 端口必须先空：不复用来路不明的 server（与断言车道 `reuseExistingServer:false` 同口径）。
 */
async function startMockPreview(options, evidence) {
    if (await portListening(options.captureMockPort)) {
        throw new Error(
            `capture mock port ${options.captureMockPort} is already in use；` +
                "关闭占用进程或换 --capture-mock-port（不得静默复用）",
        );
    }
    const logPath = join(evidence, `mock-preview-${options.captureMockPort}.log`);
    const log = [];
    const writeLog = () => writeFileSync(logPath, log.join(""), "utf8");
    const command = process.platform === "win32" ? "pnpm.cmd" : "pnpm";
    const child = spawn(command, ["dev"], {
        cwd: UI_DIR,
        env: {
            ...process.env,
            XIHE_UI_PORT: String(options.captureMockPort),
            XIHE_UI_MOCK_API: "1",
        },
        shell: process.platform === "win32",
        windowsHide: true,
        stdio: ["ignore", "pipe", "pipe"],
    });
    child.stdout.on("data", (chunk) => {
        log.push(String(chunk));
        writeLog();
    });
    child.stderr.on("data", (chunk) => {
        log.push(String(chunk));
        writeLog();
    });
    const deadline = Date.now() + 90_000;
    let workspaceId = null;
    while (Date.now() < deadline) {
        if (child.exitCode !== null) {
            throw new Error(
                `mock preview exited early (code=${child.exitCode})；log=${relative(evidence, logPath)}`,
            );
        }
        try {
            const response = await fetch(`${captureMockBase(options)}/api/v1/workspaces`);
            if (response.ok) {
                const body = await response.json();
                if (Array.isArray(body) && body[0]?.id) {
                    workspaceId = String(body[0].id);
                    break;
                }
            }
        } catch {
            // 未就绪：继续轮询（不固定 sleep）。
        }
        await delay(500);
    }
    if (!workspaceId) {
        spawnSync(
            process.platform === "win32" ? "taskkill.exe" : "kill",
            process.platform === "win32"
                ? ["/PID", String(child.pid), "/T", "/F"]
                : ["-TERM", String(child.pid)],
            { windowsHide: true },
        );
        throw new Error(`mock preview not ready within 90s；log=${relative(evidence, logPath)}`);
    }
    console.log(
        `[face-audit] mock preview ready at ${captureMockBase(options)} ` +
            `(workspace=${workspaceId}) log=${relative(evidence, logPath)}`,
    );
    return { child, workspaceId, logPath };
}

function stopMockPreview(state) {
    if (!state?.child || state.child.exitCode !== null) return;
    if (process.platform === "win32") {
        spawnSync("taskkill.exe", ["/PID", String(state.child.pid), "/T", "/F"], {
            windowsHide: true,
        });
    } else {
        state.child.kill("SIGTERM");
    }
}

/**
 * approval 面的截图需要一张“待审批”卡：mock 预览的 `/api/v1/events` 只保活、不推帧，
 * 真栈又没有 pending approval。这里在**真实 UI** 上装 SSE 注入（与
 * `e2e/mock/helpers/approval-sse.ts` 同形态），让 ChatPanel 按产品逻辑自己弹出审批卡。
 */
async function installApprovalSeed(page, ids) {
    await page.addInitScript(
        ({ workspaceId, sessionId }) => {
            const payload = {
                requestId: "11111111-1111-4111-8111-111111111111",
                runId: "22222222-2222-4222-8222-222222222222",
                sessionId,
                workspaceId,
                tool: "request_approval",
                action: "delete file",
                details: "workspace/README.md",
                argumentsHash:
                    "sha256:0000000000000000000000000000000000000000000000000000000000000000",
                expiresAt: new Date(Date.now() + 5 * 60_000).toISOString(),
                state: "pending",
                replayed: false,
                policy: {
                    effect: "ask",
                    sourceLayer: "workspace",
                    matchedRule: null,
                    reason: "No matching allow rule",
                    mode: "manual",
                    actionClass: "delete",
                    shape: "structured",
                },
            };
            const encode = (value) => new TextEncoder().encode(value);
            const frame =
                `retry: 1000\n\n` +
                `event: approval_request\ndata: ${JSON.stringify(payload)}\n\n`;
            const originalFetch = window.fetch.bind(window);
            window.fetch = async (input, init) => {
                const requestUrl =
                    typeof input === "string"
                        ? input
                        : input instanceof Request
                          ? input.url
                          : input.href;
                if (requestUrl.includes("/api/v1/approvals/pending")) {
                    return new Response(
                        JSON.stringify([
                            {
                                sessionId,
                                workspaceId,
                                count: 1,
                                oldestRequestedAt: new Date().toISOString(),
                            },
                        ]),
                        {
                            status: 200,
                            headers: { "content-type": "application/json" },
                        },
                    );
                }
                if (requestUrl.includes("/api/v1/events")) {
                    const body = new ReadableStream({
                        start(controller) {
                            controller.enqueue(encode(`retry: 1000\n\n`));
                            setTimeout(() => {
                                try {
                                    controller.enqueue(encode(frame.slice("retry: 1000\n\n".length)));
                                } catch {
                                    // stream 已关闭：忽略。
                                }
                            }, 1200);
                        },
                    });
                    return new Response(body, {
                        status: 200,
                        headers: { "content-type": "text/event-stream; charset=utf-8" },
                    });
                }
                return originalFetch(input, init);
            };
        },
        { workspaceId: ids.workspaceId, sessionId: ids.sessionId },
    );
}

async function loginReal(page, options, password) {
    await page.goto(`${options.base}/login`, { waitUntil: "load" });
    await page.locator('input[name="identifier"]').fill("admin@xihe.local");
    await page.locator('input[type="password"]').fill(password);
    await page.locator('button[type="submit"]').click();
    await page.waitForURL(/\/workbench|\/workspace/, { timeout: 30000 });
}

async function resolveIds(page) {
    const workspaceId = await ensureWorkspace(page);
    const sessionId = await existingSessionId(page, workspaceId);
    if (!sessionId) {
        throw new Error(`workspace ${workspaceId} has no session (GET /api/v1/sessions empty)`);
    }
    return { workspaceId, sessionId };
}

/**
 * 每个视口单独一个 context/page：从 1920 缩到 1366 会残留右栏/侧栏的布局状态，
 * 实测 1366 会话列表面会被 auto-yield 压成 56px 轨道（截图与读数都失真）。
 * 独立导航可保证两档视口都是“冷启动 + 该视口”的真实布局。
 */
async function openFacePage(browser, item, options, password, viewport) {
    const context = await browser.newContext({ viewport });
    const page = await context.newPage();
    if (item.capture === "mock") {
        await context.addInitScript(
            (token) => localStorage.setItem("xihe-token", token),
            CAPTURE_MOCK_TOKEN,
        );
        await page.goto(`${captureMockBase(options)}/`, { waitUntil: "load" });
        const ids = await resolveIds(page);
        if (item.face === "approval") {
            await installApprovalSeed(page, ids);
        }
        await page.goto(`${captureMockBase(options)}${routeFor(item, ids)}`, { waitUntil: "load" });
        await waitReady(page, item.face);
        return { context, page, ids };
    }
    if (item.face === "auth") {
        await page.goto(`${options.base}/login`, { waitUntil: "load" });
        await waitReady(page, item.face);
        return { context, page, ids: { workspaceId: null, sessionId: null } };
    }
    await loginReal(page, options, password);
    const ids = { workspaceId: await ensureWorkspace(page), sessionId: null };
    await page.goto(`${options.base}${routeFor(item, ids)}`, { waitUntil: "load" });
    await waitReady(page, item.face);
    return { context, page, ids };
}

async function captureFace(
    browser,
    item,
    options,
    password,
    viewport,
    label,
    shotPath,
    checks,
) {
    const { context, page } = await openFacePage(browser, item, options, password, viewport);
    try {
        if (item.face === "approval" && label === "1920") {
            const approval = page
                .locator(
                    '[data-testid="approval-modal-content"], [data-testid="modal-content"]',
                )
                .first();
            const visible = await approval
                .waitFor({ state: "visible", timeout: 8000 })
                .then(() => true)
                .catch(() => false);
            checks.push({
                name: "approval-surface-visible",
                pass: visible,
                detail: visible ? "approval modal visible" : "no pending approval in this session",
            });
        }
        await waitForOverflowSettled(page, item.containers);
        await settleLayout(page);
        await page.screenshot({ path: shotPath, fullPage: false });
        checks.push({
            name: `shot${label}-exists`,
            pass: existsSync(shotPath),
            detail: `shots/${item.face}-${label}.png`,
        });
        return await checkOverflowAxis(page, item.face, label, item.containers, checks);
    } finally {
        await context.close().catch(() => {});
    }
}

async function main() {
    let options;
    try {
        options = parseArgs(process.argv.slice(2));
    } catch (error) {
        fail(error instanceof Error ? error.message : String(error));
    }
    if (options.help) {
        usage();
        return;
    }
    validateOptions(options);
    const plan = planLines(options);
    const cpPlan = await inspectCpBuild(options, plan.head);

    if (options.dryRun) {
        for (const line of plan.lines) console.log(line);
        for (const line of cpPlanLines(cpPlan)) console.log(line);
        if (cpPlan.gate !== "pass") {
            console.log(
                `[face-audit] CP gate=${cpPlan.gate.toUpperCase()} ⇒ 依赖 CP 的面将记 ` +
                    `${cpPlan.gate === "fail" ? "FAIL(reason=cp_not_same_head)" : "UNMEASURED(reason=cp_unmeasured)"}；auth 面照常`,
            );
        }
        console.log("\n[face-audit] DRY-RUN OK（未启动浏览器、未写证据）");
        return;
    }

    if (plan.dirty && !options.allowDirty) {
        fail(
            `A03 工作树不干净（task-749 前置要求 clean）：\n${plan.dirty}\n` +
                "先提交/清理，或显式 --allow-dirty 承担 HEAD 绑定风险。",
        );
    }

    const evidence = plan.evidence;
    mkdirSync(join(evidence, "shots"), { recursive: true });
    const password = readPassword(options.passwordFile);
    const { chromium } = playwrightRequire();
    const browser = await chromium.launch({ channel: "chrome-beta", headless: true });
    const faces = [];
    const runFaces = selectedFaces(options);
    let mockPreview = null;

    try {
        if (runFaces.some((item) => item.capture === "mock")) {
            mockPreview = await startMockPreview(options, evidence);
        }
        for (const item of runFaces) {
            if (item.face !== "auth" && cpPlan.gate !== "pass") {
                const status = cpPlan.gate === "fail" ? "FAIL" : "UNMEASURED";
                faces.push({
                    face: item.face,
                    status,
                    reason: cpPlan.reason,
                    shot1920: null,
                    shot1366: null,
                    assertion: null,
                    assertionExit: null,
                    checks: [
                        {
                            name: "cp-same-head",
                            pass: false,
                            detail: cpPlan.detail,
                        },
                    ],
                });
                console.log(`[face-audit] ${item.face} ${status} reason=${cpPlan.reason} (skipped capture)`);
                continue;
            }
            const checks = [];
            const shot1920Rel = `shots/${item.face}-1920.png`;
            const shot1366Rel = `shots/${item.face}-1366.png`;
            const shot1920 = join(evidence, shot1920Rel);
            const shot1366 = join(evidence, shot1366Rel);
            let assertionExit = null;
            let assertionLog = null;
            let overflow1920 = null;
            let overflow1366 = null;

            try {
                overflow1920 = await captureFace(
                    browser,
                    item,
                    options,
                    password,
                    { width: 1920, height: 1080 },
                    "1920",
                    shot1920,
                    checks,
                );
            } catch (error) {
                const detail =
                    error instanceof Error ? `${error.name}: ${error.message}` : String(error);
                checks.push({ name: "capture-1920", pass: false, detail });
            }
            try {
                overflow1366 = await captureFace(
                    browser,
                    item,
                    options,
                    password,
                    { width: 1366, height: 768 },
                    "1366",
                    shot1366,
                    checks,
                );
            } catch (error) {
                const detail =
                    error instanceof Error ? `${error.name}: ${error.message}` : String(error);
                checks.push({ name: "capture-1366", pass: false, detail });
            }

            const assertion = runAssertion(item, options, evidence);
            assertionExit = assertion.exit;
            assertionLog = assertion.log;
            checks.push({
                name: "assertion-exit-0",
                pass: assertionExit === 0,
                detail: `${item.spec} exit=${assertionExit} log=${assertionLog}`,
            });
            const status =
                existsSync(shot1920) &&
                existsSync(shot1366) &&
                assertionExit === 0 &&
                checks.every((check) => check.pass)
                    ? "PASS"
                    : "FAIL";
            faces.push({
                face: item.face,
                status,
                shot1920: shot1920Rel,
                shot1366: shot1366Rel,
                assertion: item.spec,
                assertionExit,
                checks,
                overflow1920,
                overflow1366,
            });
            console.log(`[face-audit] ${item.face} ${status} assertionExit=${assertionExit}`);
        }
    } finally {
        await browser.close().catch(() => {});
        stopMockPreview(mockPreview);
    }

    const generatedAt = new Date().toISOString();
    const worktreeDirty = Boolean(plan.dirty);
    const payload = {
        task: "w2-face-audit",
        generatedAt,
        capturedAt: generatedAt,
        base: options.base,
        a03Head: plan.head || null,
        a03Dirty: worktreeDirty,
        worktreeDirty,
        cpCommit: cpPlan.cpCommit,
        cpBuiltAt: cpPlan.cpBuiltAt,
        cpDirty: cpPlan.cpDirty,
        cpVerdict: cpPlan.cpVerdict,
        cpSameHead: cpPlan.cpSameHead,
        cpGate: cpPlan.gate,
        cpReason: cpPlan.reason,
        cpTargetDir: cpPlan.cpTargetDir,
        cpTargetDirSource: cpPlan.cpTargetDirSource,
        cpExpectedCommit: cpPlan.cpExpectedCommit,
        cpMessage: cpPlan.cpMessage,
        faces,
    };
    const outputName = options.face ? `faces.probe-${options.face}.json` : "faces.json";
    writeFileSync(join(evidence, outputName), JSON.stringify(payload, null, 2) + "\n", "utf8");
    const failed = faces.filter((item) => item.status !== "PASS");
    console.log(
        `[face-audit] faces=${faces.length} pass=${faces.length - failed.length} fail=${failed.length}`,
    );
    console.log(`[face-audit] ${outputName}=${join(evidence, outputName)}`);
    if (failed.length > 0) process.exitCode = 1;
}

const invokedDirectly =
    process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (invokedDirectly) await main();
