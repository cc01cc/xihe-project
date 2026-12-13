#!/usr/bin/env node
/**
 * check-gate-health —— 元门：每道 lint 门必须证明它**真的检查了东西**。
 *
 * <p>要防的具体形态（实测）：`write-invalidate` 的方法名提取式命中 0 个，
 * `catch {}` 静默退化成空集合 ⇒ 19 条真缺陷被读成 STALE，而「门失明」与「门通过」
 * 在读数上同形。固化通则 = **空集合必须 exit≠0，且门要在输出行自报判据强度**。</p>
 *
 * <p>本门做两件事：
 * ① 逐门跑一遍，从各自输出里解析「本次实际检查了多少个对象」（`scanned=N` / `files=N` /
 *    `domains=N` / `methods=N` …），**缺失或为 0 ⇒ exit 1 并点名**；
 * ② 断言 `package.json` 的 `scripts.lint` 链与本门注册表**逐项一致**——门清单是本门表里
 *    抄来的一份会漂，注册表漏登记新门就没人检查它。</p>
 *
 * <p>豁免（写在门本体，不散落到文档）：`oxfmt` / `oxlint` 的输入面由 CLI 决定，
 * 没有「扫描集」语义（`oxlint` 空输入本身 exit 1），本门不重复判定；
 * `file-size` 与 `hardcoded-aria` 两门已随实现下线（`4c67bbb2a` 删了 xhkit 的
 * `file-size-shared.mts` 与 `vendored/check-hardcoded-aria.mts`，UI 侧同批摘链），
 * 因此不再出现在下面的注册表里——注册表与 `package.json` 的链必须逐项一致。</p>
 *
 * <p>为什么元门不判其它门的 exit：lint 链本身就是 keep-going 跑全部门，红门各有归属卡；
 * 本门只判「规模读数」这一轴，否则它会因为别人的在办红而永久红、失去区分力。</p>
 *
 * 用法：
 *   node scripts/check-gate-health.mjs            # 判定（lint 链最后一位）
 *   node scripts/check-gate-health.mjs --json     # 机读
 *   node scripts/check-gate-health.mjs --selftest # 离线反证（0 / 缺失 / 正常三种读数）
 *
 * 退出码：0 全部门规模读数 > 0 且链与注册表一致；1 有门报 0 / 缺失 / 注册表漂移；
 *        2 环境错误（package.json 读不到等）；selftest 不符 1。
 */
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
export const UI_ROOT = resolve(HERE, "..");
export const PACKAGE_JSON = join(UI_ROOT, "package.json");

export const EXIT = Object.freeze({ PASS: 0, FAIL: 1, BAD_INPUT: 2 });

/**
 * 门清单 + 本元门自身的注册表（id 必须与 `package.json` 的 `--gate "id=…"` 逐字相同）。
 *
 * `scanned` = 从输出里解析「本次检查了多少个对象」的正则（第一个捕获组必须是数字）。
 * `exempt`  = 无法定义扫描集时写理由（门本体登记，不散落文档）。
 * `extra`   = 同一行还要一起满足的下限（例如 `methods` 必须 > 0）。
 */
export const GATE_REGISTRY = Object.freeze([
    {
        id: "oxfmt",
        exempt: "全仓格式化差异门，输入面由 CLI 决定（`oxfmt --check .`），没有「扫描集为空」语义",
    },
    {
        id: "oxlint",
        exempt: "空输入本身 exit 1（`No files found to lint`），本门不重复判定",
    },
    { id: "value-namespace", scanned: /scanned=(\d+)/ },
    { id: "e2e-time-named-dirs", scanned: /scanned=(\d+)/ },
    { id: "agents-md-budget", scanned: /scanned=(\d+) bytes=/ },
    { id: "i18n-hardcoded", scanned: /scanned=(\d+) hits=/ },
    { id: "i18n-key-invariant", scanned: /domains=(\d+) total=/, extra: /total=(\d+)/ },
    { id: "no-internal-terms", scanned: /strings=(\d+) locales=/ },
    { id: "ui-locale", scanned: /scanned=(\d+) files/ },
    { id: "vue-block", scanned: /scanned=(\d+) files/ },
    { id: "form-validation", scanned: /files=(\d+) controlled=/ },
    { id: "atom-display", scanned: /scanned=(\d+) raw atom/ },
    { id: "filetree-ia", scanned: /domains=(\d+) roots=/ },
    { id: "route-registry", scanned: /(\d+) 个导航路径/ },
    { id: "select-hygiene", scanned: /scanned (\d+) files/ },
    { id: "session-shell", scanned: /scanned=(\d+)/ },
    { id: "write-invalidate", scanned: /files=(\d+)/, extra: /methods=(\d+)/ },
    { id: "typecheck-spec", scanned: /files=(\d+) errors=/ },
    { id: "gate-docs-sync", scanned: /docs=(\d+)/ },
]);

/** 从 `package.json` 的 `scripts.lint` 解析门清单（`--gate "id=cmd"` 两种写法都认）。 */
export function parseLintChain(lintScript) {
    const gates = [];
    for (const match of String(lintScript).matchAll(/--gate\s+"([^"]+)"/g)) {
        const id = match[1].slice(0, match[1].indexOf("="));
        gates.push(id.trim());
    }
    return gates;
}

/** 链与注册表逐项比对；返回漂移清单（顺序不敏感，只认集合）。 */
export function compareChain(chainIds, registryIds) {
    const chain = new Set(chainIds);
    const registry = new Set(registryIds);
    return {
        missingInRegistry: [...chain].filter((id) => !registry.has(id)),
        missingInChain: [...registry].filter((id) => !chain.has(id)),
        duplicates: chainIds.filter((id, i) => chainIds.indexOf(id) !== i),
    };
}

/**
 * 纯函数：把每门的输出判成规模读数。**不跑命令**，便于 selftest 反证。
 * @param {Array<{id:string,scanned:RegExp|null,extra?:RegExp|null,exempt?:string,output:string}>} results
 */
export function evaluateReadings(results) {
    const rows = [];
    for (const result of results) {
        if (result.exempt) {
            rows.push({ id: result.id, status: "exempt", scanned: null, reason: result.exempt });
            continue;
        }
        const match = result.scanned ? result.output.match(result.scanned) : null;
        const scanned = match ? Number(match[1]) : null;
        const extra = result.extra ? result.output.match(result.extra) : null;
        const extraValue = extra ? Number(extra[1]) : null;
        if (scanned === null) {
            rows.push({
                id: result.id,
                status: "missing",
                scanned: null,
                reason: "输出里没有自报规模（门失明与门通过在读数上同形）",
            });
            continue;
        }
        if (scanned <= 0) {
            rows.push({
                id: result.id,
                status: "zero",
                scanned,
                reason: "自报 scanned=0 ⇒ 什么都没检查到，不等于绿",
            });
            continue;
        }
        if (result.extra && (extraValue === null || extraValue <= 0)) {
            rows.push({
                id: result.id,
                status: "zero",
                scanned,
                reason: "附加判据强度为 0 / 缺失（" + (extraValue === null ? "缺失" : "0") + "）",
            });
            continue;
        }
        rows.push({ id: result.id, status: "ok", scanned, extra: extraValue });
    }
    const failures = rows.filter((row) => row.status === "missing" || row.status === "zero");
    return { rows, failures, ok: failures.length === 0 };
}

/**
 * 隐含输入契约：会 `import()` 源码的门，隐含要求「被 import 的模块
 * 必须可独立解析」。这条契约此前从未被写下来，直到 `messages/chat.ts` 加了
 * `import "./chat/part1"` 才以 `ERR_MODULE_NOT_FOUND` + libuv 断言噪声的形式暴露。
 *
 * 这里不给每门重复实现，而是直接对**契约源**做一次解析：
 *   ① 每个 `src/i18n/messages/*.ts` 都能被独立 `import()`（失败点名文件与 specifier）；
 *   ② `flatten-keys.ts` 仍导出 `flattenI18nKeys`、`shard-merge.ts` 仍导出 `mergeMessages`
 *      （两个消费方复用同一实现，任一消失 = 读法已分叉）。
 */
export async function checkDynamicImportContract() {
    const messagesDir = join(UI_ROOT, "src", "i18n", "messages");
    const findings = [];
    const files = [];
    if (!existsSync(messagesDir)) {
        return {
            findings: [
                {
                    code: "E_CONTRACT_NO_MESSAGES_DIR",
                    detail: "找不到 " + messagesDir + " ⇒ 输入面契约无从判定，不等于通过",
                },
            ],
            checked: 0,
            specifiers: 0,
        };
    }
    for (const entry of readdirSync(messagesDir)) {
        if (!entry.endsWith(".ts") || entry.endsWith(".d.ts")) continue;
        files.push(entry);
    }
    let specifiers = 0;
    for (const name of files) {
        const target = join(messagesDir, name);
        const source = readFileSync(target, "utf8");
        for (const match of source.matchAll(/from\s+"([^"]*)"|import\s+"([^"]*)"/g)) {
            const specifier = match[1] ?? match[2];
            if (specifier.startsWith("node:")) continue;
            specifiers += 1;
            if (!specifier.startsWith(".")) continue;
            const resolved = resolve(dirname(target), specifier);
            const candidates = [resolved, resolved + ".ts", join(resolved, "index.ts")];
            if (!candidates.some((candidate) => existsSync(candidate))) {
                findings.push({
                    code: "E_CONTRACT_SPECIFIER_UNRESOLVED",
                    detail: name + " 里的相对 import 解析不到：" + specifier,
                    file: name,
                    specifier,
                });
            }
        }
        try {
            await import(pathToFileURL(target).href);
        } catch (cause) {
            findings.push({
                code: "E_CONTRACT_MODULE_NOT_RESOLVABLE",
                detail:
                    name +
                    " 不能独立 import（" +
                    (cause?.code ?? "") +
                    "）：" +
                    (cause?.message ?? cause),
                file: name,
            });
        }
    }
    const flattenKeys = join(UI_ROOT, "src", "i18n", "flatten-keys.ts");
    const shardMerge = join(UI_ROOT, "src", "i18n", "shard-merge.ts");
    for (const [modulePath, expected] of [
        [flattenKeys, "flattenI18nKeys"],
        [shardMerge, "mergeMessages"],
    ]) {
        try {
            const mod = await import(pathToFileURL(modulePath).href);
            if (typeof mod[expected] !== "function") {
                findings.push({
                    code: "E_CONTRACT_EXPORT_MISSING",
                    detail: modulePath + " 不再导出 " + expected + " ⇒ 读法已分叉",
                });
            }
        } catch (cause) {
            findings.push({
                code: "E_CONTRACT_EXPORT_MISSING",
                detail: modulePath + " 加载失败：" + (cause?.message ?? cause),
            });
        }
    }
    return { findings, checked: files.length, specifiers };
}

function runGate(gate) {
    const started = Date.now();
    const result = spawnSync(gate.command, {
        cwd: UI_ROOT,
        shell: true,
        encoding: "utf8",
        windowsHide: true,
        timeout: 300_000,
        maxBuffer: 32 * 1024 * 1024,
        // 子进程默认拿不到 pnpm 注入的 PATH，直起 oxfmt/oxlint 会报 "不是内部或外部命令"；
        // 显式补 node_modules/.bin，否则这两道门的读数只是"命令找不到"，不是真实判定。
        env: {
            ...process.env,
            PATH: join(UI_ROOT, "node_modules", ".bin") + ";" + (process.env.PATH ?? ""),
        },
    });
    return {
        exit: result.status,
        ms: Date.now() - started,
        output: `${result.stdout ?? ""}${result.stderr ?? ""}`,
    };
}

export function loadChain() {
    return loadChainFrom(PACKAGE_JSON);
}

/** 从给定 package.json 路径解析链。**只读 `scripts.lint`**。 */
export function loadChainFrom(pkgPath) {
    const pkg = JSON.parse(readFileSync(pkgPath, "utf8"));
    const lintScript = pkg?.scripts?.lint;
    if (typeof lintScript !== "string" || lintScript.length === 0) {
        return { error: "package.json 没有 scripts.lint" };
    }
    // 曾经把 `scripts["lint:hygiene"]` 也并进来再比对：两组子集合并后正好凑满注册表，
    // 于是 7 道只存在于 lint:hygiene 的门被读成「已在链上」，元门照样 PASS —— 这正是
    // 「3 道红门在 CI 路径上静默不跑」的同形缺陷。比对对象只能是真正要跑的那条链，
    // `lint:hygiene` 保留为单跑子集，不参与链/注册表比对。
    const chainIds = parseLintChain(lintScript);
    // 门命令行从链里取（而不是在注册表里再抄一份），保证「跑的」与「登记的」是同一份。
    const commands = new Map();
    for (const match of lintScript.matchAll(/--gate\s+"([^"]+)"/g)) {
        const raw = match[1];
        const i = raw.indexOf("=");
        commands.set(raw.slice(0, i).trim(), raw.slice(i + 1).trim());
    }
    if (chainIds.length === 0) return { error: "scripts.lint 里解析不到任何 --gate" };
    return { chainIds, commands };
}

/** 离线反证：三种读数必须分别判成 ok / zero / missing。 */
function selftest() {
    const probe = (output) => ({
        id: "probe",
        scanned: /scanned=(\d+)/,
        extra: null,
        output,
    });
    const cases = [
        ["正常读数 ⇒ ok", "scanned=42 hits=0", "ok"],
        ["scanned=0 ⇒ zero（空集合不是绿）", "scanned=0 hits=0", "zero"],
        ["规模缺失 ⇒ missing", "PASS（没有任何规模数字）", "missing"],
        ["行了但范围是 0 ⇒ zero", "scanned=3 files=0", "zero"],
    ];
    let bad = 0;
    for (const [name, output, want] of cases) {
        const entry = probe(output);
        if (name.includes("范围是 0")) entry.extra = /files=(\d+)/;
        const result = evaluateReadings([entry]);
        const got = result.rows[0].status;
        const ok = got === want;
        if (!ok) bad += 1;
        console.log(`  ${ok ? "PASS" : "FAIL"} ${name}  expect=${want} got=${got}`);
    }
    const drift = compareChain(["a", "b"], ["a", "c"]);
    const driftOk =
        drift.missingInRegistry.length === 1 &&
        drift.missingInRegistry[0] === "b" &&
        drift.missingInChain.length === 1 &&
        drift.missingInChain[0] === "c";
    if (!driftOk) bad += 1;
    console.log(
        `  ${driftOk ? "PASS" : "FAIL"} 链/注册表漂移必须双向点名  ` +
            `链多=${drift.missingInRegistry.join(",")} 表多=${drift.missingInChain.join(",")}`,
    );
    console.log(`SELFTEST ${bad === 0 ? "OK" : "FAIL"}（${cases.length + 1} 例）`);
    return bad === 0 ? EXIT.PASS : EXIT.FAIL;
}

async function main(argv) {
    const pkgFlag = argv.indexOf("--package");
    const pkgPath = pkgFlag >= 0 ? resolve(argv[pkgFlag + 1] ?? "") : PACKAGE_JSON;
    const onlyFlag = argv.indexOf("--only");
    const only = onlyFlag >= 0 ? argv[onlyFlag + 1] : undefined;
    if (argv.includes("--help") || argv.includes("-h")) {
        console.log(
            "用法: node scripts/check-gate-health.mjs [--json] [--selftest] [--package <a package.json>] [--only <gate id>]\n" +
                "  逐门解析「本次实际检查了多少个对象」，缺失或为 0 ⇒ exit 1 并点名。",
        );
        return 0;
    }
    if (argv.includes("--selftest")) return selftest();

    const csv = argv.includes("--json");
    if (!existsSync(pkgPath)) {
        console.error("gate-health: 读不到 " + pkgPath);
        return EXIT.BAD_INPUT;
    }
    const loaded = loadChainFrom(pkgPath);
    if (loaded.error) {
        console.error("gate-health: " + loaded.error);
        return EXIT.BAD_INPUT;
    }
    // `--only` 是反证用的窄通道：只跑一门，不做链/注册表比对（比对需要完整清单）。
    const scoped = only ? GATE_REGISTRY.filter((entry) => entry.id === only) : GATE_REGISTRY;
    if (only && scoped.length === 0) {
        console.error("gate-health: --only " + only + " 不在注册表里");
        return EXIT.BAD_INPUT;
    }
    const drift = only
        ? { missingInRegistry: [], missingInChain: [], duplicates: [] }
        : compareChain(
              loaded.chainIds,
              GATE_REGISTRY.map((entry) => entry.id),
          );
    const driftLines = [];
    for (const id of drift.missingInRegistry) {
        driftLines.push(
            "E_GATE_REGISTRY_DRIFT: lint 链有门 `" +
                id +
                "` 但元门注册表没登记 ⇒ 没人检查它的规模读数",
        );
    }
    for (const id of drift.missingInChain) {
        driftLines.push(
            "E_GATE_REGISTRY_DRIFT: 元门登记了 `" + id + "` 但 lint 链里没有它 ⇒ 注册表是陈旧副本",
        );
    }
    for (const id of drift.duplicates) {
        driftLines.push("E_GATE_REGISTRY_DRIFT: lint 链里 `" + id + "` 出现多次");
    }

    const results = [];
    for (const gate of scoped) {
        // 自指：元门跑自己会无限递归 ⇒ 只登记、不执行（注册表漂移检查仍然覆盖它）。
        if (gate.id === "gate-health") {
            results.push({ ...gate, output: "SELF", exit: null, ms: 0 });
            if (!csv) console.log("  SELF    gate-health（元门自身不重复执行）");
            continue;
        }
        const command = loaded.commands.get(gate.id);
        if (!command) {
            results.push({ ...gate, output: "", exit: null, ms: 0 });
            continue;
        }
        const run = runGate({ id: gate.id, command });
        if (!csv) {
            console.log(
                `  ${gate.exempt ? "EXEMPT" : run.exit === 0 ? "PASS" : "RED"}  ` +
                    gate.id.padEnd(22) +
                    ` exit=${run.exit ?? "?"}  ${Math.round(run.ms)}ms`,
            );
        }
        results.push({ ...gate, ...run });
    }
    const evaluated = evaluateReadings(results);
    for (const row of evaluated.rows) {
        if (row.status === "exempt") {
            console.log(`gate-health: EXEMPT ${row.id} — ${row.reason}`);
        } else if (row.status === "ok") {
            console.log(`gate-health: OK ${row.id} scanned=${row.scanned}`);
        } else {
            console.error(
                `gate-health: ${row.status === "zero" ? "E_GATE_ZERO" : "E_GATE_UNMEASURED"} ${row.id} — ${row.reason}`,
            );
        }
    }
    if (driftLines.length > 0) for (const line of driftLines) console.error(line);

    // 隐含输入契约：会动态 import 源码的门，隐含要求被 import 的模块可独立解析。
    const contract = await checkDynamicImportContract();
    for (const finding of contract.findings) {
        console.error("gate-health: " + finding.code + " " + finding.detail);
    }
    console.log(
        `gate-health: contract 动态 import 面 ${contract.checked} 个模块 / ${contract.specifiers} 个 specifier` +
            (contract.findings.length === 0
                ? "（全部可独立解析）"
                : `（${contract.findings.length} 处失败）`),
    );

    const payload = {
        ok: evaluated.ok && driftLines.length === 0 && contract.findings.length === 0,
        gates: scoped.length,
        rows: evaluated.rows,
        drift,
        contract,
    };
    if (csv) console.log(JSON.stringify(payload, null, 2));
    if (!payload.ok) {
        const failed = evaluated.failures.map((row) => row.id);
        console.error(
            "gate-health: FAIL " +
                failed.length +
                " 门规模读数不合格" +
                (failed.length ? "（" + failed.join(", ") + "）" : "") +
                (driftLines.length ? " + 注册表漂移 " + driftLines.length + " 处" : "") +
                " ⇒ 「什么都没检查到」不等于绿",
        );
        return EXIT.FAIL;
    }
    console.log(
        "gate-health: PASS " +
            scoped.length +
            " 门均有规模自报（豁免 " +
            evaluated.rows.filter((row) => row.status === "exempt").length +
            " 门，理由写在门本体）",
    );
    return EXIT.PASS;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;

if (invokedDirectly) {
    main(process.argv.slice(2)).then(
        (code) => process.exit(code),
        (error) => {
            console.error("gate-health: 未捕获错误 " + (error?.message ?? error));
            process.exit(EXIT.BAD_INPUT);
        },
    );
}
