import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import { parseCliOptions } from "../src/first-install-packaged.mts";
import {
    assertIsolatedPorts,
    buildStageArgs,
    choosePortBase,
    coverageLocalAppData,
    DEFAULT_INSTANCE_NAME,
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
} from "../src/lib/packaged-first-install.mts";

const PORTS = { ui: 28_100, cp: 28_101, agent: 28_102, runtime: 28_103, postgres: 28_104 };

function options(overrides: Partial<PackagedLaneOptions> = {}): PackagedLaneOptions {
    return {
        instance: "default",
        root: "G:\\zeotmp\\first-install",
        stage: "G:\\zeotmp\\first-install\\pkg\\stage",
        portBase: PORTS.ui,
        build: true,
        spec: true,
        headless: false,
        installPlaywright: false,
        allowMissingProviderKey: false,
        skipJre: false,
        allowStaleCpJar: false,
        ...overrides,
    };
}

test("ports.json is parsed strictly", () => {
    assert.deepEqual(parsePackagedPorts(JSON.stringify({ stackId: "x", ports: PORTS })), {
        stackId: "x",
        ports: PORTS,
    });
    assert.throws(
        () => parsePackagedPorts(JSON.stringify({ ports: { ...PORTS, ui: "28100" } })),
        /ui must be an integer/,
    );
    assert.throws(
        () => parsePackagedPorts(JSON.stringify({ ports: { ...PORTS, extra: 1 } })),
        /unexpected keys/,
    );
});

test("packaged lane refuses dev-stack or non-contiguous ports", () => {
    assert.doesNotThrow(() => assertIsolatedPorts(PORTS));
    assert.throws(
        () => assertIsolatedPorts({ ...PORTS, ui: 12_630 }),
        /every port must stay in 27000-29999/,
    );
    assert.throws(() => assertIsolatedPorts({ ...PORTS, runtime: 28_200 }), /not contiguous/);
});

test("port selection skips occupied blocks and stays in the e2e range", async () => {
    const occupied = new Set([28_100, 28_101, 28_104]);
    const selected = await choosePortBase("seed", async (port) => !occupied.has(port));
    assert.ok(selected >= 27_000 && selected <= 29_995);
    for (let offset = 0; offset < 5; offset += 1) {
        assert.equal(occupied.has(selected + offset), false);
    }
});

test("stage build args carry the isolated root and five-port base", () => {
    const args = buildStageArgs(
        options({
            cpJar: "G:\\inputs\\cp.jar",
            empiricalPgvector: "G:\\inputs\\pgvector",
            skipJre: true,
        }),
        "G:\\zeotmp\\first-install\\pkg",
    );
    assert.deepEqual(args.slice(0, 6), [
        "--stage-only",
        "--port-base",
        "28100",
        "--work-root",
        "G:\\zeotmp\\first-install\\pkg",
        "--cp-jar",
    ]);
    assert.ok(args.includes("--empirical-pgvector"));
    assert.ok(args.includes("--skip-jre"));
});

test("Playwright env pins UI and CP to the packaged CP origin", () => {
    const env = firstInstallSpecEnv(PORTS, "G:\\run\\artifacts", {
        headless: true,
        installPlaywright: false,
    });
    assert.equal(env.XIHE_E2E_EXTERNAL_SERVER, "1");
    assert.equal(env.XIHE_UI_PORT, "28101");
    assert.equal(env.XIHE_CP_PORT, "28101");
    assert.equal(env.XIHE_CP_BASE_URL, "http://127.0.0.1:28101");
    assert.equal(env.XIHE_E2E_HEADED, "0");
    assert.equal(env.XIHE_E2E_FIRST_INSTALL_UI, "1");
});

test("spec coverage defaults to both viewports and locales", () => {
    assert.deepEqual(firstInstallSpecCoverage({}), [
        { locale: "zh-Hans", viewport: "1440x900" },
        { locale: "zh-Hans", viewport: "390x844" },
        { locale: "en", viewport: "1440x900" },
        { locale: "en", viewport: "390x844" },
    ]);
    assert.throws(() => firstInstallSpecCoverage({ viewports: ["1440"] }), /WIDTHxHEIGHT/);
    assert.throws(() => firstInstallSpecCoverage({ locales: ["zh-CN"] }), /zh-Hans or en/);
});

test("each coverage group gets its own Windows data root", () => {
    const root = "G:\\zeotmp\\first-install";
    const zhWide = coverageLocalAppData(root, { locale: "zh-Hans", viewport: "1440x900" });
    const zhNarrow = coverageLocalAppData(root, { locale: "zh-Hans", viewport: "390x844" });
    const enWide = coverageLocalAppData(root, { locale: "en", viewport: "1440x900" });
    assert.notEqual(zhWide, zhNarrow);
    assert.notEqual(zhWide, enWide);
    assert.ok(zhWide.startsWith(`${root}\\localappdata\\`));
    assert.ok(zhWide.endsWith("zh-Hans-1440x900"));
});

test("spec env carries the requested viewport and locale", () => {
    const env = firstInstallSpecEnv(PORTS, "G:\\run\\artifacts", {
        headless: true,
        installPlaywright: false,
        viewport: "390x844",
        locale: "en",
    });
    assert.equal(env.XIHE_E2E_VIEWPORT, "390x844");
    assert.equal(env.XIHE_E2E_LOCALE, "en");
});

test("launcher env points LOCALAPPDATA at the run and drops inherited XIHE_* state", () => {
    const env = launcherChildEnv(
        { PATH: "x", LOCALAPPDATA: "C:\\Users\\me\\AppData\\Local", XIHE_CP_PORT: "12631" },
        "G:\\run\\localappdata",
    );
    assert.equal(env.LOCALAPPDATA, "G:\\run\\localappdata");
    assert.equal(env.PATH, "x");
    assert.equal(env.XIHE_CP_PORT, undefined);
});

test("first-run status must be explicitly pending=true", () => {
    assert.equal(isFirstRunPending({ pending: true }), true);
    assert.equal(isFirstRunPending({ pending: false }), false);
    assert.equal(isFirstRunPending({}), false);
    assert.equal(isFirstRunPending(null), false);
});

test("instance data root and first-run secrets resolve from instance.json", (t) => {
    const localAppData = mkdtempSync(join(tmpdir(), "xh-instance-root-"));
    t.after(() => rmSync(localAppData, { recursive: true, force: true }));
    const instanceRoot = join(localAppData, "Xihe", "instances", "default");
    mkdirSync(instanceRoot, { recursive: true });
    writeFileSync(
        join(instanceRoot, "instance.json"),
        `${JSON.stringify({ dataRoot: instanceRoot }, null, 2)}\n`,
        { encoding: "utf8", flag: "w" },
    );

    assert.equal(resolveInstanceDataRoot(localAppData), instanceRoot);
    assert.equal(
        instanceSecretPath(instanceRoot, "first-run.pending"),
        join(instanceRoot, "secrets", "first-run.pending"),
    );
    assert.equal(
        instanceSecretPath(instanceRoot, "admin-credentials.json"),
        join(instanceRoot, "secrets", "admin-credentials.json"),
    );
});

test("CLI reuses a stage without inventing a new port base", () => {
    const parsed = parseCliOptions(
        [
            "--root",
            "G:\\zeotmp\\run",
            "--stage",
            "G:\\zeotmp\\run\\stage",
            "--reuse-stage",
            "--no-spec",
            "--headless",
        ],
        "unused",
    );
    assert.equal(parsed.build, false);
    assert.equal(parsed.spec, false);
    assert.equal(parsed.headless, true);
    assert.equal(parsed.portBase, 0);
});

test("CLI accepts repeatable viewport and locale coverage", () => {
    const parsed = parseCliOptions(
        ["--root", "G:\\zeotmp\\run", "--viewport", "1440x900", "--locale", "en"],
        "unused",
    );
    assert.deepEqual(parsed.viewports, ["1440x900"]);
    assert.deepEqual(parsed.locales, ["en"]);
});

test("instance names default, isolate paths, and reject traversal", () => {
    assert.equal(DEFAULT_INSTANCE_NAME, "default");
    assert.equal(normalizeInstanceName(), "default");
    assert.equal(normalizeInstanceName("alpha-2"), "alpha-2");
    assert.deepEqual(launcherInstanceArgs(), ["--instance", "default"]);
    assert.deepEqual(launcherInstanceArgs("alpha"), ["--instance", "alpha"]);
    assert.equal(instanceRunRoot("G:\\zeotmp\\run", "default"), "G:\\zeotmp\\run");
    assert.equal(
        instanceRunRoot("G:\\zeotmp\\run", "alpha"),
        "G:\\zeotmp\\run\\instances\\alpha",
    );
    assert.equal(
        instanceDataRoot("G:\\localappdata", "alpha"),
        "G:\\localappdata\\Xihe\\instances\\alpha",
    );
    assert.equal(packagedPortSeed("run-1", "default"), "run-1");
    assert.notEqual(packagedPortSeed("run-1", "alpha"), "run-1");
    for (const invalid of ["", "alpha/beta", "alpha\\beta", "..", "alpha..beta", ".hidden"]) {
        assert.throws(() => normalizeInstanceName(invalid), /--instance/);
    }
});

test("CLI keeps the default paths and isolates a custom instance lane", () => {
    const base = parseCliOptions(["--no-spec"], "run");
    assert.equal(base.instance, "default");
    assert.equal(base.root, "G:\\zeotmp\\xh-first-install\\run");
    assert.equal(base.stage, "G:\\zeotmp\\xh-first-install\\run\\pkg\\stage");
    assert.equal(base.dataRoot, undefined);

    const custom = parseCliOptions(["--instance", "alpha", "--no-spec"], "run");
    assert.equal(custom.instance, "alpha");
    assert.equal(custom.root, "G:\\zeotmp\\xh-first-install\\run\\instances\\alpha");
    assert.equal(custom.stage, `${custom.root}\\pkg\\stage`);
    assert.equal(custom.dataRoot, undefined);

    const explicit = parseCliOptions(
        ["--instance", "beta", "--data-root", "G:\\zeotmp\\beta-data", "--no-spec"],
        "run",
    );
    assert.equal(explicit.instance, "beta");
    assert.equal(explicit.dataRoot, "G:\\zeotmp\\beta-data");
    assert.notEqual(explicit.root, "G:\\zeotmp\\beta-data");
});

test("instance data root resolves only the requested manifest", (t) => {
    const localAppData = mkdtempSync(join(tmpdir(), "xh-instance-selection-"));
    t.after(() => rmSync(localAppData, { recursive: true, force: true }));
    for (const instance of ["default", "alpha"]) {
        const root = join(localAppData, "Xihe", "instances", instance);
        mkdirSync(root, { recursive: true });
        writeFileSync(
            join(root, "instance.json"),
            `${JSON.stringify({ dataRoot: root }, null, 2)}\n`,
            "utf8",
        );
    }
    assert.equal(
        resolveInstanceDataRoot(localAppData, "alpha"),
        join(localAppData, "Xihe", "instances", "alpha"),
    );
    assert.equal(
        resolveInstanceDataRoot(localAppData),
        join(localAppData, "Xihe", "instances", "default"),
    );
    assert.throws(
        () => resolveInstanceDataRoot(localAppData, "missing"),
        /instance manifest missing/,
    );
});

test("explicit --data-root selects the manifest instead of instances/default", (t) => {
    const localAppData = mkdtempSync(join(tmpdir(), "xh-instance-explicit-root-"));
    t.after(() => rmSync(localAppData, { recursive: true, force: true }));
    const explicit = join(localAppData, "Xihe", "instances", "alpha");
    mkdirSync(explicit, { recursive: true });
    writeFileSync(
        join(explicit, "instance.json"),
        `${JSON.stringify({ dataRoot: explicit }, null, 2)}\n`,
        "utf8",
    );
    assert.equal(resolveInstanceDataRoot(localAppData, "alpha", explicit), explicit);
    assert.equal(
        instanceDataRoot(localAppData, "default"),
        join(localAppData, "Xihe", "instances", "default"),
    );
    const missing = join(localAppData, "Xihe", "instances", "missing");
    assert.throws(
        () => resolveInstanceDataRoot(localAppData, "default", missing),
        /instance manifest missing: .*missing.*--data-root/,
    );
});
