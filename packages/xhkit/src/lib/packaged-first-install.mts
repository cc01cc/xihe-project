import { createHash } from "node:crypto";
import { existsSync, readFileSync } from "node:fs";
import { isAbsolute, relative, resolve } from "node:path";

export const PACKAGED_PORT_KEYS = ["ui", "cp", "agent", "runtime", "postgres"] as const;
export type PackagedPortKey = (typeof PACKAGED_PORT_KEYS)[number];
export type PackagedPorts = Record<PackagedPortKey, number>;

export const DEFAULT_INSTANCE_NAME = "default";
export const E2E_PORT_MIN = 27_000;
export const E2E_PORT_MAX = 29_999;
export const PACKAGED_PORT_WIDTH = PACKAGED_PORT_KEYS.length;
export const DEV_STACK_PORT_MIN = 12_630;
export const DEV_STACK_PORT_MAX = 12_654;

const INSTANCE_NAME = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;

export function normalizeInstanceName(value?: string): string {
    const instance = value ?? DEFAULT_INSTANCE_NAME;
    if (instance.trim() !== instance || instance.includes("..") || !INSTANCE_NAME.test(instance)) {
        throw new Error(
            "--instance must use 1-128 letters, digits, dots, underscores or hyphens; " +
                "start with a letter or digit and contain no path separators or '..'",
        );
    }
    return instance;
}

export function launcherInstanceArgs(instance?: string): string[] {
    return ["--instance", normalizeInstanceName(instance)];
}

export function instanceRunRoot(baseRoot: string, instance?: string): string {
    const name = normalizeInstanceName(instance);
    const root = resolve(baseRoot);
    return name === DEFAULT_INSTANCE_NAME ? root : resolve(root, "instances", name);
}

export function instanceDataRoot(localAppData: string, instance?: string): string {
    return resolve(localAppData, "Xihe", "instances", normalizeInstanceName(instance));
}

export function packagedPortSeed(runId: string, instance?: string): string {
    const name = normalizeInstanceName(instance);
    return name === DEFAULT_INSTANCE_NAME ? runId : `${runId}:${name}`;
}

export interface PackagedPortsDocument {
    stackId?: string;
    ports: PackagedPorts;
}

export interface PackagedLaneOptions {
    instance: string;
    root: string;
    dataRoot?: string;
    stage: string;
    portBase: number;
    build: boolean;
    spec: boolean;
    headless: boolean;
    installPlaywright: boolean;
    allowMissingProviderKey: boolean;
    viewports: string[];
    locales: string[];
    cpJar?: string;
    agentDir?: string;
    runtimeExe?: string;
    uiDist?: string;
    pgvector?: string;
    empiricalPgvector?: string;
    skipJre: boolean;
    allowStaleCpJar: boolean;
}

export function parsePackagedPorts(text: string): PackagedPortsDocument {
    const document = JSON.parse(text) as { stackId?: unknown; ports?: Record<string, unknown> };
    if (
        !document ||
        typeof document !== "object" ||
        !document.ports ||
        typeof document.ports !== "object"
    ) {
        throw new Error("ports.json: missing ports object");
    }
    const ports = {} as PackagedPorts;
    for (const key of PACKAGED_PORT_KEYS) {
        const value = document.ports[key];
        if (!Number.isInteger(value) || Number(value) < 1 || Number(value) > 65_535) {
            throw new Error(`ports.json: ${key} must be an integer port in 1..65535`);
        }
        ports[key] = Number(value);
    }
    const extra = Object.keys(document.ports).filter(
        (key) => !PACKAGED_PORT_KEYS.includes(key as PackagedPortKey),
    );
    if (extra.length > 0) {
        throw new Error(`ports.json: unexpected keys ${JSON.stringify(extra)}`);
    }
    return {
        ...(typeof document.stackId === "string" ? { stackId: document.stackId } : {}),
        ports,
    };
}

export function assertIsolatedPorts(ports: PackagedPorts): void {
    const values = PACKAGED_PORT_KEYS.map((key) => ports[key]);
    for (const port of values) {
        if (port < E2E_PORT_MIN || port > E2E_PORT_MAX) {
            throw new Error(
                `packaged lane refused port ${port}: every port must stay in ${E2E_PORT_MIN}-${E2E_PORT_MAX}`,
            );
        }
        if (port >= DEV_STACK_PORT_MIN && port <= DEV_STACK_PORT_MAX) {
            throw new Error(`packaged lane refused shared dev-stack port ${port}`);
        }
    }
    for (let index = 1; index < values.length; index += 1) {
        if (values[index] !== values[0]! + index) {
            throw new Error(`packaged ports are not contiguous: ${values.join(",")}`);
        }
    }
}

export function isInside(parent: string, child: string): boolean {
    const rel = relative(resolve(parent), resolve(child));
    return rel === "" || (!rel.startsWith("..") && !isAbsolute(rel));
}

export function assertOutsideCheckout(
    checkoutRoot: string,
    candidate: string,
    label: string,
): void {
    if (isInside(checkoutRoot, candidate)) {
        throw new Error(
            `${label} must be outside the checkout; use G:/zeotmp/<task> for an isolated run`,
        );
    }
}

export function candidatePortBases(seed: string): number[] {
    const span = E2E_PORT_MAX - PACKAGED_PORT_WIDTH + 1 - E2E_PORT_MIN;
    const hash = createHash("sha256").update(seed).digest().readUInt32BE(0);
    const first = E2E_PORT_MIN + (hash % (span + 1));
    const bases: number[] = [];
    for (let offset = 0; offset <= span; offset += 1) {
        bases.push(E2E_PORT_MIN + ((first - E2E_PORT_MIN + offset) % (span + 1)));
    }
    return bases;
}

export async function choosePortBase(
    seed: string,
    isFree: (port: number) => Promise<boolean>,
): Promise<number> {
    for (const base of candidatePortBases(seed)) {
        const checks = await Promise.all(
            Array.from({ length: PACKAGED_PORT_WIDTH }, (_, offset) => isFree(base + offset)),
        );
        if (checks.every(Boolean)) return base;
    }
    throw new Error(`no free ${PACKAGED_PORT_WIDTH}-port block in ${E2E_PORT_MIN}-${E2E_PORT_MAX}`);
}

export function buildStageArgs(options: PackagedLaneOptions, pkgRoot: string): string[] {
    const args = ["--stage-only", "--port-base", String(options.portBase), "--work-root", pkgRoot];
    const passthrough: Array<[string, string | undefined]> = [
        ["--cp-jar", options.cpJar],
        ["--agent-dir", options.agentDir],
        ["--runtime-exe", options.runtimeExe],
        ["--ui-dist", options.uiDist],
        ["--pgvector", options.pgvector],
        ["--empirical-pgvector", options.empiricalPgvector],
    ];
    for (const [flag, value] of passthrough) {
        if (value !== undefined) args.push(flag, value);
    }
    if (options.skipJre) args.push("--skip-jre");
    if (options.allowStaleCpJar) args.push("--allow-stale-cp-jar");
    return args;
}

export function firstInstallSpecEnv(
    ports: PackagedPorts,
    outputDir: string,
    options: {
        headless: boolean;
        installPlaywright: boolean;
        viewport?: string;
        locale?: string;
        shotDir?: string;
    },
): Record<string, string> {
    const env: Record<string, string> = {
        XIHE_E2E_EXTERNAL_SERVER: "1",
        XIHE_UI_PORT: String(ports.cp),
        XIHE_CP_PORT: String(ports.cp),
        XIHE_CP_BASE_URL: `http://127.0.0.1:${ports.cp}`,
        XIHE_E2E_PROFILE: "host",
        XIHE_E2E_HEADED: options.headless ? "0" : "1",
        XIHE_E2E_BROWSER_CHANNEL: "chrome-beta",
        XIHE_E2E_FIRST_INSTALL_UI: "1",
        XIHE_E2E_FIRST_INSTALL_MCP: options.installPlaywright ? "playwright" : "skip",
        XIHE_MOCK_OUTPUT_DIR: outputDir,
    };
    if (options.viewport !== undefined) env.XIHE_E2E_VIEWPORT = options.viewport;
    if (options.locale !== undefined) env.XIHE_E2E_LOCALE = options.locale;
    if (options.shotDir !== undefined) env.XIHE_E2E_FIRST_INSTALL_SHOTS = options.shotDir;
    return env;
}

export const DEFAULT_FIRST_INSTALL_VIEWPORTS = ["1440x900", "390x844"] as const;
export const DEFAULT_FIRST_INSTALL_LOCALES = ["zh-Hans", "en"] as const;

export interface FirstInstallSpecCoverage {
    locale: string;
    viewport: string;
}

export function firstInstallSpecCoverage(options: {
    viewports?: string[];
    locales?: string[];
}): FirstInstallSpecCoverage[] {
    const viewports = options.viewports?.length
        ? options.viewports
        : [...DEFAULT_FIRST_INSTALL_VIEWPORTS];
    const locales = options.locales?.length ? options.locales : [...DEFAULT_FIRST_INSTALL_LOCALES];
    for (const viewport of viewports) {
        if (!/^\d+x\d+$/.test(viewport)) {
            throw new Error(`viewport must be WIDTHxHEIGHT, got ${viewport}`);
        }
    }
    for (const locale of locales) {
        if (locale !== "zh-Hans" && locale !== "en") {
            throw new Error(`locale must be zh-Hans or en, got ${locale}`);
        }
    }
    return locales.flatMap((locale) => viewports.map((viewport) => ({ locale, viewport })));
}

export function launcherChildEnv(
    source: NodeJS.ProcessEnv,
    localAppData: string,
): NodeJS.ProcessEnv {
    const env: NodeJS.ProcessEnv = {};
    for (const [key, value] of Object.entries(source)) {
        const upper = key.toUpperCase();
        if (upper.startsWith("XIHE_") || upper === "XIHE_PG_DSN") continue;
        env[key] = value;
    }
    env.LOCALAPPDATA = localAppData;
    return env;
}

export function isFirstRunPending(payload: unknown): boolean {
    return (
        payload !== null &&
        typeof payload === "object" &&
        "pending" in payload &&
        (payload as { pending?: unknown }).pending === true
    );
}

/**
 * The packaged launcher writes credentials and the first-run marker under the resolved
 * instance directory (`instances/<slug>/secrets`), not the global LOCALAPPDATA/Xihe root.
 * Read the manifest so the lane proves the real write location instead of a stale path.
 */
export function resolveInstanceDataRoot(
    localAppData: string,
    instance?: string,
    explicitDataRoot?: string,
): string {
    const dataRoot =
        explicitDataRoot === undefined
            ? instanceDataRoot(localAppData, instance)
            : resolve(explicitDataRoot);
    const manifestPath = resolve(dataRoot, "instance.json");
    if (!existsSync(manifestPath)) {
        throw new Error(
            `instance manifest missing: ${manifestPath}` +
                (explicitDataRoot === undefined ? "" : " (from --data-root)"),
        );
    }
    return dataRoot;
}

export function instanceSecretPath(
    dataRoot: string,
    name: "first-run.pending" | "admin-credentials.json",
): string {
    const manifestPath = resolve(dataRoot, "instance.json");
    if (!existsSync(manifestPath)) {
        throw new Error(`instance manifest missing: ${manifestPath}`);
    }
    const manifest = JSON.parse(readFileSync(manifestPath, "utf8")) as { dataRoot?: unknown };
    if (typeof manifest.dataRoot !== "string" || manifest.dataRoot.trim() === "") {
        throw new Error(`instance manifest ${manifestPath} has no dataRoot`);
    }
    return resolve(manifest.dataRoot, "secrets", name);
}

export function coverageLocalAppData(root: string, coverage: FirstInstallSpecCoverage): string {
    const key = `${coverage.locale}-${coverage.viewport}`.replaceAll(/[^A-Za-z0-9._-]/g, "_");
    return resolve(root, "localappdata", key);
}
