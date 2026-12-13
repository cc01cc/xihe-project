#!/usr/bin/env node
// UI 单测增量入口：**选测交给 vitest 的模块图**，这里只保留本仓独有的策略层。
//
// 为什么不再自建导入图：
//   - 自建版（TS 编译器 API + `vue/compiler-sfc` + 反向 BFS）实测 2.57s；
//     `createVitest` + `getRelevantTestSpecifications()` 实测 1.35s（boot 280ms + 选择 1065ms），
//     而且走 Vite 真实解析（别名、扩展名、SFC、`?raw`），不必自己维护一套 parser。
//   - 自建版还有两个**假绿**漏洞：`src/mocks/server.ts`（`test-setup.ts` 的传递依赖）与
//     `src/i18n/flatten-keys.ts`（`vite.config.ts` 直接 import）在自建图里可达 spec = 0，
//     会走 `mode=none`；vitest 把它们正确判为「全量」（配置 / setup 依赖 ⇒ 全体受影响）。
//
// 策略判据（本仓独有知识，不外包）：
//   ① 配置/全局面（vite.config/tsconfig/package.json/setup.ts/main.ts/router 装配入口/i18n 聚合/main.css）⇒ 回退全量；
//   ② i18n 域文案（`src/i18n/messages/<域>.ts`）⇒ 选 i18n 文案门禁 spec，不沿聚合入口扇出；
//   ③ 同名共置 spec ⇒ 并入（新文件、改名、只有类型引用时模块图无边的兜底）；
//   ④ 扇出护栏：累计入选 > 40 或 > 25% ⇒ 回退全量；选择为空 ⇒ exit 2（零测试不得当绿）。
//
// 已知边界：模块图只跟**静态**导入。字面量 `import()` 在 transform 期被改写成运行时调用，
// 图里没有这条边，被动态 import 的模块只能靠规则 ③ 兜底。实测本仓 89% 的产品文件单独
// 可达 >158 spec（中位数 242），所以「命中护栏即全量」是常态。
//
// 用法：
//       node scripts/test-ui-changed.mjs                 # 按改动面选测并跑
//       node scripts/test-ui-changed.mjs --print-only    # 只列选择不自跑
//       node scripts/test-ui-changed.mjs --full          # 强制全量
//       node scripts/test-ui-changed.mjs --base develop  # 对基线比较（默认 HEAD）
//       node scripts/test-ui-changed.mjs --json          # 机读选择结果
//       node scripts/test-ui-changed.mjs --staged        # 只看已暂存改动
//       node scripts/test-ui-changed.mjs --threshold 80  # 放宽扇出阈值
//       node scripts/test-ui-changed.mjs --max-fraction 0.4
//       node scripts/test-ui-changed.mjs --allow-empty   # 显式接受“改动面无 spec”（默认 exit 2）

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath, pathToFileURL } from "node:url";

const UI = fileURLToPath(new URL("..", import.meta.url));
const SRC = path.join(UI, "src");
const HUB_THRESHOLD = 40;
const TOTAL_FRACTION = 0.25;
const I18N_MESSAGES_PREFIX = "src/i18n/messages/";
const I18N_COPY_TESTS = "src/i18n/__tests__/";

// 配置/全局面：改动任一 ⇒ 增量无意义，回退全量（规则①）。
const GLOBAL_PATTERNS = [
    /^vite\.config\./,
    /^tsconfig.*\.json$/,
    /^package\.json$/,
    /^pnpm-workspace\.yaml$/,
    /^src\/tests\/setup\.ts$/,
    /^src\/test-setup\.ts$/,
    /^src\/main\.ts$/,
    // 路由表已按域拆成 routes*/routeHelpers 等模块，index.ts 只做装配。
    /^src\/router\/index\.ts$/,
    // i18n 聚合入口与 locale 运行时：单域文案不走这里（见规则②）。
    /^src\/i18n\/index\.ts$/,
    /^src\/i18n\/locale\.ts$/,
    /^src\/styles\/main\.css$/,
];

const rel = (abs) => path.relative(UI, abs).replaceAll("\\", "/");

function git(args) {
    const r = spawnSync("git", args, { cwd: UI, encoding: "utf8", windowsHide: true });
    if (r.status !== 0)
        throw new Error("git " + args.join(" ") + " failed: " + (r.stderr ?? "").trim());
    return (r.stdout ?? "").split(/\r?\n/).filter(Boolean);
}

function changedFiles(opts) {
    const range = opts.staged ? ["--staged"] : opts.base ? [opts.base] : ["HEAD"];
    const tracked = git(["diff", "--name-only", ...range]);
    const untracked = opts.staged ? [] : git(["ls-files", "--others", "--exclude-standard"]);
    const all = [...new Set([...tracked, ...untracked])];
    // 仓根相对路径 → 只留 packages/ui/ 下，转成相对 UI 包的路径
    return all
        .filter((f) => f.startsWith("packages/ui/"))
        .map((f) => f.slice("packages/ui/".length).replaceAll("\\", "/"));
}

function walk(dir, out) {
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
        const p = path.join(dir, ent.name);
        if (ent.isDirectory()) walk(p, out);
        else if (/\.(ts|vue)$/.test(ent.name)) out.push(p);
    }
    return out;
}

// Vite 在加载 config 时会刷一段 `configLoader: 'native'` 迁移告警（30+ 行，与本脚本选测无关）。
// 它自己的输出里给了开关，这里默认静默；需要看时外部环境变量置 0 即可。
if (!process.env.VITE_CONFIG_NATIVE_IGNORE_WARNING)
    process.env.VITE_CONFIG_NATIVE_IGNORE_WARNING = "true";

let vitestEntry;
/** 解析到包内那份 `vitest/node`，脚本本身不在 node_modules 搜索路径内。 */
async function loadVitest() {
    if (!vitestEntry) {
        const require = createRequire(path.join(UI, "package.json"));
        vitestEntry = await import(pathToFileURL(require.resolve("vitest/node")).href);
    }
    return vitestEntry;
}

/** 只解析不执行：vitest 用 Vite 模块图算出传递依赖这些文件的 spec。 */
async function relatedSpecs(modulePaths) {
    const { createVitest } = await loadVitest();
    const vitest = await createVitest(
        { root: UI, watch: false, related: modulePaths },
        { logLevel: "error" },
    );
    try {
        const specs = await vitest.getRelevantTestSpecifications();
        return specs.map((s) => rel(s.moduleId));
    } finally {
        await vitest.close();
    }
}

async function select(opts, changedOverride) {
    const hubThreshold = opts.threshold ?? HUB_THRESHOLD;
    const totalFraction = opts.maxFraction ?? TOTAL_FRACTION;
    const changed = changedOverride ?? changedFiles(opts);
    const allSpecs = walk(SRC, [])
        .filter((f) => f.endsWith(".spec.ts"))
        .map(rel);

    const full = (reason) => ({ mode: "full", reason, specs: allSpecs, changed });

    if (opts.full) return full("--full 强制全量");
    if (changed.length === 0)
        return { mode: "none", reason: "无 packages/ui 改动面", specs: [], changed };

    const globalHit = changed.filter((f) => GLOBAL_PATTERNS.some((re) => re.test(f)));
    if (globalHit.length) return full("配置/全局面改动: " + globalHit.join(", "));

    const changedSpecs = changed.filter((f) => f.startsWith("src/") && f.endsWith(".spec.ts"));
    const changedModules = changed.filter(
        (f) => f.startsWith("src/") && /\.(ts|vue)$/.test(f) && !f.endsWith(".spec.ts"),
    );

    const selected = new Map(); // relSpec → reason
    for (const s of changedSpecs) selected.set(s, "changed-spec");

    // 规则②：`messages/<域>.ts` 是纯文案数据叶，唯一消费者是聚合入口；沿入口扇出必然
    // 回退全量，这里改选真正断言键/文案的门禁 spec（产品 spec 断言键而非字面量）。
    for (const m of changedModules) {
        if (!m.startsWith(I18N_MESSAGES_PREFIX)) continue;
        for (const sp of allSpecs) {
            if (sp.startsWith(I18N_COPY_TESTS) && !selected.has(sp))
                selected.set(sp, "i18n-copy-guard:" + m);
        }
    }

    // 规则③：同名共置。模块图看不到新文件/改名/仅类型引用，但同名 spec 往往就是判据。
    for (const m of changedModules) {
        const base = path.basename(m).replace(/\.(ts|vue)$/, "");
        for (const sp of allSpecs) {
            if (path.basename(sp).replace(/\.spec\.ts$/, "") !== base) continue;
            if (!selected.has(sp)) selected.set(sp, "colocated:" + m);
        }
    }

    // 规则④前半：模块图给出的传递依赖 spec（i18n 文案域已按规则②处理，不再入图）。
    const probe = changedModules.filter((m) => !m.startsWith(I18N_MESSAGES_PREFIX));
    if (probe.length) {
        let related;
        try {
            related = await relatedSpecs(probe.map((m) => path.join(UI, m).replaceAll("\\", "/")));
        } catch (err) {
            return full(
                "模块图不可用，回退全量: " + (err instanceof Error ? err.message : String(err)),
            );
        }
        for (const sp of related) {
            if (!selected.has(sp)) selected.set(sp, "related");
            if (selected.size > hubThreshold) {
                return full("扇出护栏: 入选 " + selected.size + " spec > " + hubThreshold);
            }
        }
    }

    // 规则④后半：总选择占比。
    if (selected.size > allSpecs.length * totalFraction)
        return full(
            "扇出护栏: 总选择 " +
                selected.size +
                " > " +
                Math.round(totalFraction * 100) +
                "% (" +
                Math.floor(allSpecs.length * totalFraction) +
                ")",
        );
    if (selected.size === 0)
        return {
            mode: "none",
            reason: "改动模块无共置/可达 spec（可能纯类型/工具）；不放心用 --full",
            specs: [],
            changed,
        };

    return {
        mode: "incremental",
        reason: "保守并集（共置 ∪ 模块图）",
        specs: [...selected.keys()].sort(),
        reasons: Object.fromEntries(selected),
        changed,
    };
}

async function main(argv) {
    const opts = {
        full: argv.includes("--full"),
        printOnly: argv.includes("--print-only"),
        staged: argv.includes("--staged"),
        json: argv.includes("--json"),
        base: argv.includes("--base") ? argv[argv.indexOf("--base") + 1] : null,
        threshold: argv.includes("--threshold")
            ? Number(argv[argv.indexOf("--threshold") + 1])
            : null,
        maxFraction: argv.includes("--max-fraction")
            ? Number(argv[argv.indexOf("--max-fraction") + 1])
            : null,
        allowEmpty: argv.includes("--allow-empty"),
    };
    const result = await select(opts);
    if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
    } else {
        console.log("[test:ui:changed] mode=" + result.mode + " — " + result.reason);
        console.log(
            "  改动面 " + result.changed.length + " 文件；入选 " + result.specs.length + " spec",
        );
        if (result.mode === "incremental")
            for (const s of result.specs)
                console.log("    " + s + "  [" + (result.reasons?.[s] ?? "") + "]");
        else if (result.mode === "full")
            console.log("    （全量 " + result.specs.length + " spec）");
    }
    if (result.mode === "none") {
        if (opts.printOnly) process.exit(0);
        if (!opts.allowEmpty) {
            console.error(
                "[test:ui:changed] 选择为空，退出 2（零测试不得当绿）。" +
                    " 用 --allow-empty 显式放行，或 --full 跑全量。",
            );
            process.exit(2);
        }
        process.exit(0);
    }
    if (opts.printOnly) process.exit(0);
    const args =
        result.mode === "full"
            ? ["exec", "vitest", "run"]
            : ["exec", "vitest", "run", ...result.specs];
    const r = spawnSync("pnpm", args, {
        cwd: UI,
        stdio: "inherit",
        shell: true,
        windowsHide: true,
    });
    process.exit(r.status ?? 2);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    await main(process.argv.slice(2));
}
