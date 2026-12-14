/**
 * task-12 C 组的 CP 进程控制、SSE 采集与 psql 读数。
 *
 * <p>由 `team-c-group.spec.ts` 拆分而来。
 */
import { execFileSync, spawn } from "node:child_process";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync } from "node:fs";
import path from "node:path";
import {
    RUN_ID,
    CP_PORT,
    PG_CONTAINER,
    PG_DATABASE,
    PG_USER,
    HOST_ROOT,
    BUDGET,
    pollUntil,
    declareExpectedServiceExit,
    E2E_PORT_MIN,
    E2E_PORT_MAX,
} from "./team-c-env";

export function listeningPid(port: number): number | null {
    try {
        const out = execFileSync("netstat", ["-ano", "-p", "tcp"], { encoding: "utf8" });
        const line = out
            .split(/\r?\n/)
            .find((entry) => entry.includes(`:${port} `) && entry.includes("LISTENING"));
        const pid = line?.trim().split(/\s+/).pop();
        return pid ? Number(pid) : null;
    } catch {
        return null;
    }
}

export async function cpHealthStatus(): Promise<number> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 4000 /* timeout-exempt: 单次健康探针 */);
    try {
        const response = await fetch(`http://127.0.0.1:${CP_PORT}/actuator/health`, {
            signal: controller.signal,
        });
        return response.status;
    } catch {
        return 0;
    } finally {
        clearTimeout(timer);
    }
}

export async function waitForCpHealth(predicate: (status: number) => boolean, budgetMs: number) {
    return pollUntil(cpHealthStatus, predicate, budgetMs, 2000);
}

export function assertE2ePort(port: number): void {
    if (!(port >= E2E_PORT_MIN && port <= E2E_PORT_MAX)) {
        throw new Error(
            `refusing to touch CP on port ${port}: outside the e2e block ${E2E_PORT_MIN}-${E2E_PORT_MAX}`,
        );
    }
}

/** 杀掉 CP。**调用方必须先写 declaration**（本文件只通过 killControlPlane 调用它）。 */
export async function killCpDeclared(): Promise<{
    pid: number;
    killedAt: string;
    declarationConsumed: boolean;
}> {
    assertE2ePort(CP_PORT);
    const pid = listeningPid(CP_PORT);
    if (!pid) throw new Error(`no CP listener on port ${CP_PORT}`);
    // Declare BEFORE the kill; the runner consumes the file on the observed exit (single use).
    const declaration = declareExpectedServiceExit("control-plane");
    const killedAt = new Date().toISOString();
    execFileSync("taskkill", ["/PID", String(pid), "/T", "/F"], { stdio: "ignore" });
    const stopped = await waitForCpHealth((status) => status !== 200, BUDGET.short);
    if (!stopped.ok) {
        declaration.dispose();
        throw new Error(`CP on port ${CP_PORT} still answers /actuator/health after the kill`);
    }
    // Do NOT delete right after the kill: the runner's child-exit handler consumes it slightly later.
    // Poll until it disappears (consumed), and only remove a declaration that was never consumed.
    const remained = await pollUntil(
        () => (declaration.file ? existsSync(declaration.file) : false),
        (stillThere) => !stillThere,
        BUDGET.short,
        100,
    );
    if (remained.value) declaration.dispose();
    return { pid, killedAt, declarationConsumed: !remained.value };
}

export interface CpRestartEnv {
    datasourcePassword: string;
    jar: string;
}

export function pgPasswordFromContainer(): string {
    const env = execFileSync(
        "docker",
        ["inspect", "-f", "{{range .Config.Env}}{{println .}}{{end}}", PG_CONTAINER],
        { encoding: "utf8" },
    );
    const line = env.split(/\r?\n/).find((entry) => entry.startsWith("POSTGRES_PASSWORD="));
    if (!line)
        throw new Error("E_PG_PASSWORD: POSTGRES_PASSWORD not present on the isolated container");
    return line.slice("POSTGRES_PASSWORD=".length).trim();
}

/**
 * 找出 runner 实际启动 CP 用的 jar。owned 运行由 runner 写
 * `<hostRoot>/logs/artifacts.json`（scripts/e2e-host.mjs:845-898），其中
 * `control-plane-jar` 带 project-relative path —— 用它而不是猜路径。
 */
export function resolveCpJar(): string {
    const manifestPath = path.join(HOST_ROOT, "logs", "artifacts.json");
    if (!existsSync(manifestPath)) {
        throw new Error(
            `E_CP_JAR: artifacts manifest missing (${manifestPath}); boot with --jar-mode=use`,
        );
    }
    const manifest = JSON.parse(readFileSync(manifestPath, "utf8")) as {
        artifacts?: Array<{ name?: string; path?: string }>;
    };
    const entry = manifest.artifacts?.find((artifact) => artifact.name === "control-plane-jar");
    if (!entry?.path) {
        throw new Error(
            "E_CP_JAR: this run booted CP without a jar (mvn/native); restart semantics are only defined for the jar lane",
        );
    }
    const projectDir = path.resolve(process.cwd(), "../..");
    const jar = path.isAbsolute(entry.path) ? entry.path : path.join(projectDir, entry.path);
    if (!existsSync(jar)) throw new Error(`E_CP_JAR: manifest path does not exist: ${jar}`);
    return jar;
}

export function cpRestartEnv(): CpRestartEnv {
    return { datasourcePassword: pgPasswordFromContainer(), jar: resolveCpJar() };
}

/** 用 runner 启动 CP 时的同一语义（scripts/e2e-host.mjs:3201-3226）拉起并等 readiness。 */
export async function restartCp(env: CpRestartEnv): Promise<{ pid: number; readyMs: number }> {
    assertE2ePort(CP_PORT);
    const logDir = path.join(HOST_ROOT, "logs");
    mkdirSync(logDir, { recursive: true });
    const out = openSync(path.join(logDir, "team-c-cp-restart.log"), "a");
    const child = spawn("java", ["-jar", env.jar, "--spring.profiles.active=e2e"], {
        cwd: path.resolve(process.cwd(), "../../packages/control-plane"),
        detached: true,
        windowsHide: true,
        stdio: ["ignore", out, out],
        env: {
            ...process.env,
            XIHE_ENV: "dev",
            XIHE_CP_PORT: String(CP_PORT),
            XIHE_CP_DATASOURCE_URL: `jdbc:postgresql://localhost:${process.env.XIHE_E2E_PG_PORT}/${PG_DATABASE}`,
            XIHE_PG_PORT: String(process.env.XIHE_E2E_PG_PORT ?? ""),
            XIHE_CP_DATASOURCE_USERNAME: PG_USER,
            XIHE_CP_DATASOURCE_PASSWORD: env.datasourcePassword,
            // scripts/e2e-host.mjs:3207 —— 同值才能让重启前签发的 access token 继续有效。
            XIHE_CP_JWT_SECRET: `e2e-${RUN_ID}-jwt-secret`,
            XIHE_AGENT_URL: `http://127.0.0.1:${process.env.XIHE_AGENT_PORT}/internal/v1/agent/chat`,
            XIHE_AGENT_BASE_URL: `http://127.0.0.1:${process.env.XIHE_AGENT_PORT}`,
            XIHE_RUNTIME_URL: `http://127.0.0.1:${process.env.XIHE_RUNTIME_PORT}`,
            XIHE_DEV_ADMIN_PASSWORD: process.env.XIHE_E2E_ADMIN_PASSWORD ?? "",
            XIHE_AUTH_REGISTRATION_POLICY: process.env.XIHE_E2E_REGISTRATION_POLICY ?? "open",
            XIHE_CP_AUTH_LOGIN_REGISTER_MAX_ATTEMPTS: "0",
            XIHE_E2E_RUN_ID: RUN_ID,
            XIHE_E2E_CHECKPOINT_PROBE: "0",
            XIHE_WORKSPACE_DOCKER_BACKEND: "disabled",
            XIHE_CHANNEL_ENABLED: "true",
            // CP reads exactly these directional keys (application.properties:140-144,
            // SecurityDefaultsValidator.java:94-114); the retired shared token was never read.
            XIHE_AGENT_API_TOKEN: process.env.XIHE_AGENT_API_TOKEN ?? "",
            XIHE_RUNTIME_INBOUND_TOKEN: process.env.XIHE_RUNTIME_INBOUND_TOKEN ?? "",
            XIHE_RUNTIME_SERVICE_TOKEN: process.env.XIHE_RUNTIME_SERVICE_TOKEN ?? "",
            XIHE_SEED_ADMIN: "true",
            XIHE_LOAD_DOTENV: "0",
            XIHE_LOG_DIR: logDir,
        } as Record<string, string>,
    });
    child.unref();
    closeSync(out);
    const ready = await waitForCpHealth((status) => status === 200, BUDGET.boot);
    if (!ready.ok) throw new Error(`CP did not reach /actuator/health=200 within ${BUDGET.boot}ms`);
    return { pid: child.pid ?? -1, readyMs: ready.waitedMs };
}
