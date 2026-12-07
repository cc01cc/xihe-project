#!/usr/bin/env node

import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import { createWriteStream, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import {
    PACKAGED_PORT_KEYS,
    assertIsolatedPorts,
    assertOutsideCheckout,
    buildStageArgs,
    choosePortBase,
    coverageLocalAppData,
    firstInstallSpecCoverage,
    firstInstallSpecEnv,
    instanceDataRoot,
    instanceRunRoot,
    instanceSecretPath,
    isFirstRunPending,
    launcherChildEnv,
    launcherInstanceArgs,
    normalizeInstanceName,
    packagedPortSeed,
    parsePackagedPorts,
    resolveInstanceDataRoot,
    type PackagedLaneOptions,
    type PackagedPorts,
} from "./lib/packaged-first-install.mts";
import { loadEnvFileChain } from "./lib/env-file.mts";

const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..", "..");

// The packaged runner is often invoked directly by a human, not through the CP's
// DotenvLoader. Fill process.env gaps from the same .env chain so
// XIHE_DEEPSEEK_API_KEY in .env.local reaches the child spec process; OS env wins.
loadEnvFileChain({ cwd: REPO_ROOT });

const LAUNCHER_MAIN = "com.cc01cc.xihe.pkg.Launcher";
const START_TIMEOUT_MS = 5 * 60_000;
const BUILD_TIMEOUT_MS = 20 * 60_000;
const SPEC_TIMEOUT_MS = 20 * 60_000;
const STOP_TIMEOUT_MS = 90_000;

interface CliOptions extends PackagedLaneOptions {
    rootProvided: boolean;
    dataRoot?: string;
    noSpec: boolean;
}

interface RunResult {
    runId: string;
    instance: string;
    root: string;
    stage: string;
    dataRoot: string;
    ports: PackagedPorts | null;
    firstRunPending: boolean;
    specRan: boolean;
    specExitCode: number | null;
    specRuns: Array<{ locale: string; viewport: string; exitCode: number; log: string }>;
    stopExitCode: number | null;
    error: string | null;
    startedAt: string;
    finishedAt: string | null;
}

const HELP = `Usage:
  xhkit e2e first-install-packaged [options]

Builds or reuses a packaged stage, starts the real Java launcher with an isolated
LOCALAPPDATA data root and 27000-29999 ports, proves first-run.pending, then runs
goldpath-first-install.spec.ts and always stops the stack.

Options:
  --instance <id>              packaged instance id (default: default)
  --root <dir>                 isolated root outside the checkout
  --data-root <dir>            explicit instance data root (default <root>/localappdata/Xihe/instances/<id>)
  --stage <dir>                explicit packaged stage (default <root>/pkg/stage)
  --port-base <n>              first of five contiguous ports
  --reuse-stage                do not rebuild the stage
  --no-spec                    stop after first-run readiness
  --headless                   run Chrome Beta headless
  --install-playwright         exercise the onboarding Playwright MCP branch
  --allow-missing-provider-key run the spec even when the real DeepSeek key is absent
  --viewport <WxH>             viewport coverage (repeatable; default 1440x900,390x844)
  --locale <zh-Hans|en>        locale coverage (repeatable; default zh-Hans,en)
  --cp-jar <path>              pass through to build-installer
  --agent-dir <path>           pass through to build-installer
  --runtime-exe <path>         pass through to build-installer
  --ui-dist <path>             pass through to build-installer
  --pgvector <dir>             pinned pgvector distribution
  --empirical-pgvector <dir>   explicitly non-shipping empirical pgvector
  --skip-jre                   reuse cached jlink JRE
  --allow-stale-cp-jar         pass through to build-installer
  --help                       show this help
`;

function requireValue(argv: string[], index: number, flag: string): string {
    const value = argv[index + 1];
    if (value === undefined || value.startsWith("--")) {
        throw new Error(`${flag} expects a value`);
    }
    return value;
}

export function parseCliOptions(argv: string[], runId = "preview"): CliOptions {
    let root: string | undefined;
    let dataRoot: string | undefined;
    let stage: string | undefined;
    let portBase: number | undefined;
    let instance: string | undefined;
    let cpJar: string | undefined;
    let agentDir: string | undefined;
    let runtimeExe: string | undefined;
    let uiDist: string | undefined;
    let pgvector: string | undefined;
    let empiricalPgvector: string | undefined;
    let reuseStage = false;
    let noSpec = false;
    let headless = false;
    let installPlaywright = false;
    let allowMissingProviderKey = false;
    const viewports: string[] = [];
    const locales: string[] = [];
    let skipJre = false;
    let allowStaleCpJar = false;
    let help = false;

    for (let index = 0; index < argv.length; index += 1) {
        const token = argv[index]!;
        switch (token) {
            case "--root":
                root = requireValue(argv, index, token);
                index += 1;
                break;
            case "--data-root":
                dataRoot = requireValue(argv, index, token);
                index += 1;
                break;
            case "--instance":
                instance = requireValue(argv, index, token);
                index += 1;
                break;
            case "--stage":
                stage = requireValue(argv, index, token);
                index += 1;
                break;
            case "--port-base": {
                const value = Number(requireValue(argv, index, token));
                if (!Number.isInteger(value)) throw new Error("--port-base must be an integer");
                portBase = value;
                index += 1;
                break;
            }
            case "--cp-jar":
                cpJar = requireValue(argv, index, token);
                index += 1;
                break;
            case "--agent-dir":
                agentDir = requireValue(argv, index, token);
                index += 1;
                break;
            case "--runtime-exe":
                runtimeExe = requireValue(argv, index, token);
                index += 1;
                break;
            case "--ui-dist":
                uiDist = requireValue(argv, index, token);
                index += 1;
                break;
            case "--pgvector":
                pgvector = requireValue(argv, index, token);
                index += 1;
                break;
            case "--empirical-pgvector":
                empiricalPgvector = requireValue(argv, index, token);
                index += 1;
                break;
            case "--reuse-stage":
                reuseStage = true;
                break;
            case "--no-spec":
                noSpec = true;
                break;
            case "--headless":
                headless = true;
                break;
            case "--install-playwright":
                installPlaywright = true;
                break;
            case "--allow-missing-provider-key":
                allowMissingProviderKey = true;
                break;
            case "--viewport": {
                const value = requireValue(argv, index, token);
                viewports.push(value);
                index += 1;
                break;
            }
            case "--locale": {
                const value = requireValue(argv, index, token);
                locales.push(value);
                index += 1;
                break;
            }
            case "--skip-jre":
                skipJre = true;
                break;
            case "--allow-stale-cp-jar":
                allowStaleCpJar = true;
                break;
            case "--help":
            case "-h":
                help = true;
                break;
            default:
                throw new Error(`unknown argument ${token}`);
        }
    }

    if (help) {
        process.stdout.write(HELP);
        process.exit(0);
    }
    if (reuseStage && stage === undefined && root === undefined) {
        throw new Error("--reuse-stage needs --stage or --root");
    }

    const resolvedInstance = normalizeInstanceName(instance);
    const resolvedRoot = instanceRunRoot(
        resolve(root ?? join("G:/zeotmp", "xh-first-install", runId)),
        resolvedInstance,
    );
    return {
        instance: resolvedInstance,
        root: resolvedRoot,
        ...(dataRoot === undefined ? {} : { dataRoot: resolve(dataRoot) }),
        stage: resolve(stage ?? join(resolvedRoot, "pkg", "stage")),
        portBase: portBase ?? 0,
        build: !reuseStage,
        spec: !noSpec,
        headless,
        installPlaywright,
        allowMissingProviderKey,
        viewports,
        locales,
        ...(cpJar === undefined ? {} : { cpJar: resolve(cpJar) }),
        ...(agentDir === undefined ? {} : { agentDir: resolve(agentDir) }),
        ...(runtimeExe === undefined ? {} : { runtimeExe: resolve(runtimeExe) }),
        ...(uiDist === undefined ? {} : { uiDist: resolve(uiDist) }),
        ...(pgvector === undefined ? {} : { pgvector: resolve(pgvector) }),
        ...(empiricalPgvector === undefined
            ? {}
            : { empiricalPgvector: resolve(empiricalPgvector) }),
        skipJre,
        allowStaleCpJar,
        rootProvided: root !== undefined,
        noSpec,
    };
}

async function portIsFree(port: number): Promise<boolean> {
    return await new Promise((resolveFree) => {
        const server = createServer();
        server.once("error", () => resolveFree(false));
        server.listen({ host: "127.0.0.1", port, exclusive: true }, () => {
            server.close(() => resolveFree(true));
        });
    });
}

async function portIsClosed(port: number): Promise<boolean> {
    return await new Promise((resolveClosed) => {
        const socket = spawnSync(
            "powershell",
            [
                "-NoProfile",
                "-Command",
                `if (Get-NetTCPConnection -State Listen -LocalPort ${port} -ErrorAction SilentlyContinue) { exit 0 } else { exit 1 }`,
            ],
            { windowsHide: true },
        );
        resolveClosed(socket.status === 1);
    });
}

function timestampRunId(): string {
    return `${new Date().toISOString().replaceAll(/[-:.TZ]/g, "")}-${randomSuffix()}`;
}

function randomSuffix(): string {
    return Math.random().toString(16).slice(2, 8).padEnd(6, "0");
}

function killTree(pid: number | undefined): void {
    if (pid === undefined) return;
    spawnSync("taskkill.exe", ["/PID", String(pid), "/T", "/F"], { windowsHide: true });
}

async function runLogged(input: {
    command: string;
    args: string[];
    cwd: string;
    env: NodeJS.ProcessEnv;
    logPath: string;
    timeoutMs: number;
}): Promise<number> {
    const log = createWriteStream(input.logPath, { flags: "a" });
    log.write(`\n$ ${input.command} ${input.args.join(" ")}\n`);
    const child = spawn(input.command, input.args, {
        cwd: input.cwd,
        env: input.env,
        shell: process.platform === "win32" && input.command.toLowerCase().endsWith(".cmd"),
        windowsHide: true,
        stdio: ["ignore", "pipe", "pipe"],
    });
    child.stdout?.on("data", (chunk: Buffer) => log.write(chunk));
    child.stderr?.on("data", (chunk: Buffer) => log.write(chunk));
    return await waitForChild(
        child,
        input.timeoutMs,
        `${input.command} ${input.args[0] ?? ""}`,
    ).finally(() => log.end());
}

async function waitForChild(
    child: ChildProcess,
    timeoutMs: number,
    label: string,
): Promise<number> {
    return await new Promise((resolveExit, rejectExit) => {
        let timedOut = false;
        const timer = setTimeout(() => {
            timedOut = true;
            killTree(child.pid);
        }, timeoutMs);
        child.once("error", (error) => {
            clearTimeout(timer);
            rejectExit(new Error(`${label} failed to start: ${error.message}`));
        });
        child.once("close", (code) => {
            clearTimeout(timer);
            if (timedOut) {
                rejectExit(new Error(`${label} exceeded ${timeoutMs}ms and was killed`));
                return;
            }
            resolveExit(code ?? 2);
        });
    });
}

function tail(path: string, maxChars = 12_000): string {
    if (!existsSync(path)) return "(no log)";
    const text = readFileSync(path, "utf8");
    return text.slice(-maxChars);
}

function requireFile(path: string, label: string): void {
    if (!existsSync(path)) throw new Error(`${label} missing: ${path}`);
}

function validateStage(stage: string): void {
    const required = [
        ["app/xihe-launcher.jar", "launcher"],
        ["app/ports.json", "ports.json"],
        ["payload/cp/xihe-control-plane.jar", "Control Plane jar"],
        ["payload/agent/xihe-agent-onedir.exe", "Agent payload"],
        ["payload/runtime/xihe-runtime.exe", "Runtime exe"],
        ["payload/ui/index.html", "UI dist"],
        ["payload/pgsql.txz", "PostgreSQL payload"],
        ["payload/pgvector/lib/vector.dll", "pgvector DLL"],
        ["payload/jre/bin/java.exe", "packaged JRE"],
    ] as const;
    for (const [relativePath, label] of required) requireFile(join(stage, relativePath), label);
}

async function waitForJson(
    url: string,
    timeoutMs: number,
    judge: (payload: unknown) => boolean,
): Promise<unknown> {
    const deadline = Date.now() + timeoutMs;
    let last = "no response";
    while (Date.now() < deadline) {
        try {
            const response = await fetch(url, { signal: AbortSignal.timeout(3_000) });
            const text = await response.text();
            if (response.status === 200) {
                const payload = JSON.parse(text) as unknown;
                if (judge(payload)) return payload;
                last = `HTTP 200 but predicate false: ${text.slice(0, 500)}`;
            } else {
                last = `HTTP ${response.status}: ${text.slice(0, 500)}`;
            }
        } catch (error) {
            last = error instanceof Error ? error.message : String(error);
        }
        await new Promise((resolveWait) => setTimeout(resolveWait, 500));
    }
    throw new Error(`readiness timed out for ${url}; last=${last}`);
}

async function waitForHttpOk(url: string, timeoutMs: number): Promise<void> {
    const deadline = Date.now() + timeoutMs;
    let last = "no response";
    while (Date.now() < deadline) {
        try {
            const response = await fetch(url, { signal: AbortSignal.timeout(3_000) });
            if (response.ok) return;
            last = `HTTP ${response.status}`;
        } catch (error) {
            last = error instanceof Error ? error.message : String(error);
        }
        await new Promise((resolveWait) => setTimeout(resolveWait, 500));
    }
    throw new Error(`readiness timed out for ${url}; last=${last}`);
}

function providerKeyPresent(): boolean {
    return Boolean(
        process.env.XIHE_E2E_DEEPSEEK_KEY?.trim() || process.env.XIHE_DEEPSEEK_API_KEY?.trim(),
    );
}

function pnpmCommand(): string {
    return process.platform === "win32" ? "pnpm.cmd" : "pnpm";
}

async function stopStack(
    stage: string,
    instance: string,
    dataRoot: string,
    env: NodeJS.ProcessEnv,
    logPath: string,
): Promise<number> {
    const launcherJar = join(stage, "app", "xihe-launcher.jar");
    if (!existsSync(launcherJar)) return 0;
    return await runLogged({
        command: "java",
        args: [
            "-cp",
            launcherJar,
            LAUNCHER_MAIN,
            "stop",
            "--install",
            stage,
            ...launcherInstanceArgs(instance),
            "--data-root",
            dataRoot,
            "--quiet",
        ],
        cwd: stage,
        env,
        logPath,
        timeoutMs: STOP_TIMEOUT_MS,
    });
}

async function startStack(input: {
    stage: string;
    instance: string;
    dataRoot: string;
    env: NodeJS.ProcessEnv;
    logPath: string;
}): Promise<number> {
    const launcherJar = join(input.stage, "app", "xihe-launcher.jar");
    return await runLogged({
        command: "java",
        args: [
            "-cp",
            launcherJar,
            LAUNCHER_MAIN,
            "start",
            "--install",
            input.stage,
            ...launcherInstanceArgs(input.instance),
            "--data-root",
            input.dataRoot,
            "--no-browser",
            "--quiet",
            "--cleanup-on-failure",
        ],
        cwd: input.stage,
        env: input.env,
        logPath: input.logPath,
        timeoutMs: START_TIMEOUT_MS,
    });
}

async function waitForFirstRunReady(input: {
    cpPort: number;
    instance: string;
    dataRoot: string;
    localAppData: string;
}): Promise<void> {
    await waitForHttpOk(`http://127.0.0.1:${input.cpPort}/`, 60_000);
    const status = await waitForJson(
        `http://127.0.0.1:${input.cpPort}/api/v1/bootstrap/first-run-account/status`,
        60_000,
        isFirstRunPending,
    );
    if (!isFirstRunPending(status)) throw new Error("first-run status did not report pending=true");
    const resolvedDataRoot = resolveInstanceDataRoot(
        input.localAppData,
        input.instance,
        input.dataRoot,
    );
    requireFile(instanceSecretPath(resolvedDataRoot, "first-run.pending"), "first-run.pending");
    requireFile(
        instanceSecretPath(resolvedDataRoot, "admin-credentials.json"),
        "admin-credentials.json",
    );
    if (resolve(input.dataRoot) !== resolve(resolvedDataRoot)) {
        throw new Error(`instance data root drifted: ${resolvedDataRoot} != ${input.dataRoot}`);
    }
}

async function waitForPortsClosed(ports: PackagedPorts, timeoutMs: number): Promise<boolean> {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        const closed = await Promise.all(PACKAGED_PORT_KEYS.map((key) => portIsClosed(ports[key])));
        if (closed.every(Boolean)) return true;
        await new Promise((resolveWait) => setTimeout(resolveWait, 500));
    }
    return false;
}

async function runOne(input: {
    options: CliOptions;
    ports: PackagedPorts;
    coverage: { locale: string; viewport: string };
    index: number;
}): Promise<{
    dataRoot: string;
    firstRunPending: boolean;
    specRan: boolean;
    specExitCode: number | null;
    stopExitCode: number;
}> {
    const label = `${input.coverage.locale}/${input.coverage.viewport}`;
    const localAppData = coverageLocalAppData(input.options.root, input.coverage);
    // Keep the root reused across locale/viewport coverage in the same instance, but let a
    // caller supply an explicit absolute data root for A/B packaged isolation. The launcher
    // and `waitForFirstRunReady` still read `instance.json`, never a guessed path.
    const dataRoot =
        input.options.dataRoot ?? instanceDataRoot(localAppData, input.options.instance);
    if (existsSync(dataRoot)) {
        throw new Error(`refusing to reuse data root ${dataRoot}; use a new --root`);
    }
    const env = launcherChildEnv(process.env, localAppData);
    const suffix = `${input.index + 1}-${input.coverage.locale}-${input.coverage.viewport}`;
    const startLog = join(input.options.root, "logs", `launcher-start-${suffix}.log`);
    process.stdout.write(
        `[first-install] launcher start instance=${input.options.instance} stage=${input.options.stage} cp=${input.ports.cp} data=${dataRoot} (${label})\n`,
    );
    const startExit = await startStack({
        stage: input.options.stage,
        instance: input.options.instance,
        dataRoot,
        env,
        logPath: startLog,
    });
    if (startExit !== 0) {
        throw new Error(`launcher start exited ${startExit} (${label})\n${tail(startLog)}`);
    }
    let stopExitCode = 2;
    let primaryError: unknown = null;
    let outcome: {
        dataRoot: string;
        firstRunPending: boolean;
        specRan: boolean;
        specExitCode: number | null;
        stopExitCode: number;
    } | null = null;
    try {
        await waitForFirstRunReady({
            cpPort: input.ports.cp,
            instance: input.options.instance,
            dataRoot,
            localAppData,
        });
        if (!input.options.spec) {
            outcome = {
                dataRoot,
                firstRunPending: true,
                specRan: false,
                specExitCode: null,
                stopExitCode: 0,
            };
        } else {
            const specEnv = {
                ...process.env,
                ...firstInstallSpecEnv(
                    input.ports,
                    join(input.options.root, "playwright-artifacts"),
                    {
                        headless: input.options.headless,
                        installPlaywright: input.options.installPlaywright,
                        locale: input.coverage.locale,
                        viewport: input.coverage.viewport,
                        shotDir: join(input.options.root, "shots"),
                    },
                ),
            };
            const specLog = join(input.options.root, "logs", `spec-${suffix}.log`);
            process.stdout.write(
                `[first-install] running goldpath-first-install.spec.ts (${label})\n`,
            );
            const specExit = await runLogged({
                command: pnpmCommand(),
                args: [
                    "exec",
                    "playwright",
                    "test",
                    "e2e/real/goldpath-first-install.spec.ts",
                    "--config",
                    "e2e/playwright.config.ts",
                    "--retries=0",
                    "--workers=1",
                    "--reporter=line",
                ],
                cwd: join(REPO_ROOT, "packages", "ui"),
                env: specEnv,
                logPath: specLog,
                timeoutMs: SPEC_TIMEOUT_MS,
            });
            if (specExit !== 0) {
                throw new Error(
                    `goldpath-first-install.spec.ts (${label}) exited ${specExit}\n${tail(specLog)}`,
                );
            }
            outcome = {
                dataRoot,
                firstRunPending: true,
                specRan: true,
                specExitCode: specExit,
                stopExitCode: 0,
            };
        }
    } catch (error) {
        primaryError = error;
    }
    try {
        stopExitCode = await stopStack(
            input.options.stage,
            input.options.instance,
            dataRoot,
            env,
            join(input.options.root, "logs", `launcher-stop-${suffix}.log`),
        );
    } catch (error) {
        stopExitCode = 2;
        process.stderr.write(
            `[first-install] stop failed (${label}): ${error instanceof Error ? error.message : String(error)}\n`,
        );
    }
    const portsClosed = stopExitCode === 0 ? await waitForPortsClosed(input.ports, 30_000) : false;
    if (!portsClosed && stopExitCode === 0) {
        process.stderr.write(`[first-install] ports still listening after stop (${label})\n`);
    }
    if (primaryError !== null) throw primaryError;
    if (stopExitCode !== 0) throw new Error(`launcher stop exited ${stopExitCode} (${label})`);
    if (!portsClosed) throw new Error(`packaged ports are still listening after stop (${label})`);
    return outcome!;
}

async function main(argv: string[]): Promise<number> {
    const runId = timestampRunId();
    let options: CliOptions;
    try {
        options = parseCliOptions(argv, runId);
    } catch (error) {
        process.stderr.write(
            `[first-install] ${error instanceof Error ? error.message : String(error)}\n`,
        );
        process.stderr.write(HELP);
        return 4;
    }

    assertOutsideCheckout(REPO_ROOT, options.root, "--root");
    assertOutsideCheckout(REPO_ROOT, options.stage, "--stage");

    const logsDir = join(options.root, "logs");
    mkdirSync(logsDir, { recursive: true });
    const pkgRoot = join(options.root, "pkg");
    const coverage = firstInstallSpecCoverage(options);
    const result: RunResult = {
        runId,
        instance: options.instance,
        root: options.root,
        stage: options.stage,
        dataRoot:
            options.dataRoot ??
            instanceDataRoot(coverageLocalAppData(options.root, coverage[0]!), options.instance),
        ports: null,
        firstRunPending: false,
        specRan: false,
        specExitCode: null,
        specRuns: [],
        stopExitCode: null,
        error: null,
        startedAt: new Date().toISOString(),
        finishedAt: null,
    };
    let exitCode = 0;
    try {
        if (options.build) {
            const portBase =
                options.portBase > 0
                    ? options.portBase
                    : await choosePortBase(
                          packagedPortSeed(runId, options.instance),
                          portIsFree,
                      );
            options.portBase = portBase;
            process.stdout.write(
                `[first-install] build stage root=${pkgRoot} portBase=${portBase}\n`,
            );
            const buildExit = await runLogged({
                command: process.execPath,
                args: [
                    join(REPO_ROOT, "packages", "pkg", "build-installer.mjs"),
                    ...buildStageArgs(options, pkgRoot),
                ],
                cwd: REPO_ROOT,
                env: process.env,
                logPath: join(logsDir, "build.log"),
                timeoutMs: BUILD_TIMEOUT_MS,
            });
            if (buildExit !== 0) {
                throw new Error(
                    `packaged stage build exited ${buildExit}\n${tail(join(logsDir, "build.log"))}`,
                );
            }
        }

        validateStage(options.stage);
        const portsDocument = parsePackagedPorts(
            readFileSync(join(options.stage, "app", "ports.json"), "utf8"),
        );
        assertIsolatedPorts(portsDocument.ports);
        result.ports = portsDocument.ports;
        if (options.portBase > 0 && portsDocument.ports.ui !== options.portBase) {
            throw new Error(
                `stage ports.json starts at ${portsDocument.ports.ui}, expected --port-base ${options.portBase}`,
            );
        }

        if (options.spec && !providerKeyPresent() && !options.allowMissingProviderKey) {
            process.stdout.write(
                "[first-install] BLOCKED: XIHE_E2E_DEEPSEEK_KEY/XIHE_DEEPSEEK_API_KEY is absent; " +
                    "the real-provider spec was not started. Use --no-spec for lane-only verification.\n",
            );
            return 3;
        }

        for (const [index, item] of coverage.entries()) {
            const one = await runOne({
                options,
                ports: portsDocument.ports,
                coverage: item,
                index,
            });
            result.dataRoot = one.dataRoot;
            result.firstRunPending = one.firstRunPending;
            result.specRan = one.specRan;
            result.specExitCode = one.specExitCode;
            result.stopExitCode = one.stopExitCode;
            result.specRuns[index] = {
                ...item,
                exitCode: one.specExitCode,
                log: `spec-${index + 1}-${item.locale}-${item.viewport}.log`,
            };
            if (!options.spec) break;
        }
    } catch (error) {
        exitCode = 1;
        result.error = error instanceof Error ? error.message : String(error);
        process.stderr.write(`[first-install] FAILED: ${result.error}\n`);
    } finally {
        result.finishedAt = new Date().toISOString();
        writeFileSync(
            join(options.root, "result.json"),
            `${JSON.stringify(result, null, 2)}\n`,
            "utf8",
        );
        process.stdout.write(`[first-install] result=${join(options.root, "result.json")}\n`);
    }
    return exitCode;
}

if (process.argv[1] !== undefined && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    main(process.argv.slice(2)).then((code) => {
        process.exitCode = code;
    });
}
