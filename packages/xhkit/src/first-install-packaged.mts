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
    firstInstallSpecEnv,
    instanceSecretPath,
    isFirstRunPending,
    launcherChildEnv,
    parsePackagedPorts,
    resolveInstanceDataRoot,
    type PackagedLaneOptions,
    type PackagedPorts,
} from "./lib/packaged-first-install.mts";

const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..", "..");
const LAUNCHER_MAIN = "com.cc01cc.xihe.pkg.Launcher";
const START_TIMEOUT_MS = 5 * 60_000;
const BUILD_TIMEOUT_MS = 20 * 60_000;
const SPEC_TIMEOUT_MS = 20 * 60_000;
const STOP_TIMEOUT_MS = 90_000;

interface CliOptions extends PackagedLaneOptions {
    rootProvided: boolean;
    noSpec: boolean;
}

interface RunResult {
    runId: string;
    root: string;
    stage: string;
    dataRoot: string;
    ports: PackagedPorts | null;
    firstRunPending: boolean;
    specRan: boolean;
    specExitCode: number | null;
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
  --root <dir>                 isolated root outside the checkout
  --stage <dir>                explicit packaged stage (default <root>/pkg/stage)
  --port-base <n>              first of five contiguous ports
  --reuse-stage                do not rebuild the stage
  --no-spec                    stop after first-run readiness
  --headless                   run Chrome Beta headless
  --install-playwright         exercise the onboarding Playwright MCP branch
  --allow-missing-provider-key run the spec even when the real DeepSeek key is absent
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
    let stage: string | undefined;
    let portBase: number | undefined;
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

    const resolvedRoot = resolve(root ?? join("G:/zeotmp", "xh-first-install", runId));
    return {
        root: resolvedRoot,
        stage: resolve(stage ?? join(resolvedRoot, "pkg", "stage")),
        portBase: portBase ?? 0,
        build: !reuseStage,
        spec: !noSpec,
        headless,
        installPlaywright,
        allowMissingProviderKey,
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

async function stopStack(stage: string, env: NodeJS.ProcessEnv, logPath: string): Promise<number> {
    const launcherJar = join(stage, "app", "xihe-launcher.jar");
    if (!existsSync(launcherJar)) return 0;
    if (!existsSync(join(stage, "logs", "launcher-pids.json"))) return 0;
    return await runLogged({
        command: "java",
        args: ["-cp", launcherJar, LAUNCHER_MAIN, "stop", "--install", stage, "--quiet"],
        cwd: stage,
        env,
        logPath,
        timeoutMs: STOP_TIMEOUT_MS,
    });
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
    const localAppData = join(options.root, "localappdata");
    const dataRoot = join(localAppData, "Xihe");
    if (existsSync(dataRoot)) {
        process.stderr.write(
            `[first-install] refusing to reuse data root ${dataRoot}; use a new --root for a one-shot first install\n`,
        );
        return 2;
    }

    const result: RunResult = {
        runId,
        root: options.root,
        stage: options.stage,
        dataRoot,
        ports: null,
        firstRunPending: false,
        specRan: false,
        specExitCode: null,
        stopExitCode: null,
        error: null,
        startedAt: new Date().toISOString(),
        finishedAt: null,
    };
    let exitCode = 0;
    const launcherEnv = launcherChildEnv(process.env, localAppData);
    let launched = false;

    try {
        if (options.build) {
            const portBase =
                options.portBase > 0 ? options.portBase : await choosePortBase(runId, portIsFree);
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

        const launcherJar = join(options.stage, "app", "xihe-launcher.jar");
        process.stdout.write(
            `[first-install] launcher start stage=${options.stage} cp=${portsDocument.ports.cp} data=${dataRoot}\n`,
        );
        const startExit = await runLogged({
            command: "java",
            args: [
                "-cp",
                launcherJar,
                LAUNCHER_MAIN,
                "start",
                "--install",
                options.stage,
                "--no-browser",
                "--quiet",
                "--cleanup-on-failure",
            ],
            cwd: options.stage,
            env: launcherEnv,
            logPath: join(logsDir, "launcher-start.log"),
            timeoutMs: START_TIMEOUT_MS,
        });
        launched = true;
        if (startExit !== 0) {
            throw new Error(
                `launcher start exited ${startExit}\n${tail(join(logsDir, "launcher-start.log"))}`,
            );
        }

        await waitForHttpOk(`http://127.0.0.1:${portsDocument.ports.cp}/`, 60_000);
        const status = await waitForJson(
            `http://127.0.0.1:${portsDocument.ports.cp}/api/v1/bootstrap/first-run-account/status`,
            60_000,
            isFirstRunPending,
        );
        if (!isFirstRunPending(status))
            throw new Error("first-run status did not report pending=true");
        const instanceDataRoot = resolveInstanceDataRoot(localAppData);
        result.dataRoot = instanceDataRoot;
        requireFile(instanceSecretPath(instanceDataRoot, "first-run.pending"), "first-run.pending");
        requireFile(
            instanceSecretPath(instanceDataRoot, "admin-credentials.json"),
            "admin-credentials.json",
        );
        result.firstRunPending = true;

        process.stdout.write(
            `[first-install] ready cp=http://127.0.0.1:${portsDocument.ports.cp} firstRunPending=true\n`,
        );
        if (!options.spec) {
            process.stdout.write("[first-install] --no-spec: stopping after readiness\n");
            return 0;
        }

        if (!providerKeyPresent() && !options.allowMissingProviderKey) {
            process.stdout.write(
                "[first-install] BLOCKED: XIHE_E2E_DEEPSEEK_KEY/XIHE_DEEPSEEK_API_KEY is absent; " +
                    "the real-provider spec was not started. Use --no-spec for lane-only verification.\n",
            );
            return 3;
        }

        const specEnv = {
            ...process.env,
            ...firstInstallSpecEnv(
                portsDocument.ports,
                join(options.root, "playwright-artifacts"),
                {
                    headless: options.headless,
                    installPlaywright: options.installPlaywright,
                },
            ),
        };
        result.specRan = true;
        process.stdout.write("[first-install] running goldpath-first-install.spec.ts\n");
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
            logPath: join(logsDir, "spec.log"),
            timeoutMs: SPEC_TIMEOUT_MS,
        });
        result.specExitCode = specExit;
        if (specExit !== 0) {
            throw new Error(
                `goldpath-first-install.spec.ts exited ${specExit}\n${tail(join(logsDir, "spec.log"))}`,
            );
        }
    } catch (error) {
        exitCode = 1;
        result.error = error instanceof Error ? error.message : String(error);
        process.stderr.write(`[first-install] FAILED: ${result.error}\n`);
    } finally {
        const pidFile = join(options.stage, "logs", "launcher-pids.json");
        if (launched || existsSync(pidFile)) {
            process.stdout.write("[first-install] stopping packaged stack\n");
            try {
                result.stopExitCode = await stopStack(
                    options.stage,
                    launcherEnv,
                    join(logsDir, "launcher-stop.log"),
                );
            } catch (error) {
                result.stopExitCode = 2;
                process.stderr.write(
                    `[first-install] stop failed: ${error instanceof Error ? error.message : String(error)}\n`,
                );
            }
            if (result.ports !== null) {
                const closed = await waitForPortsClosed(result.ports, 30_000);
                if (!closed) {
                    exitCode = exitCode === 0 ? 1 : exitCode;
                    result.error = result.error ?? "packaged ports are still listening after stop";
                }
            }
            if (result.stopExitCode !== 0) exitCode = exitCode === 0 ? 1 : exitCode;
        }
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
