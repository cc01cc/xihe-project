#!/usr/bin/env node
/**
 * oxlint warnings ratchet 门：按 rule 族拦，不拦总数。
 *
 * <p>判据：
 * <b>任一 rule 族的计数超过基线 ⇒ exit 1</b>；总数只打印、不拦。</p>
 *
 * <p>为什么不拦总数：总数会被「A 族 +2、B 族 −2」互相抵消而掩盖漂移 —— 实测
 * `consistent-type-imports` +3 恰好有别的族 −3，只看总数看不出来。errors 恒为硬失败（基线只放宽 warnings）。</p>
 *
 * <p><b>默认 report-only</b>（exit 0，除非 errors &gt; 0）；`--enforce` 才按族 exit 1。
 * 接线在 `mise.toml`（`check:lint-warnings` 与 `lint` 聚合）。</p>
 *
 * 用法：
 *   node scripts/check-lint-warnings.mjs                     # 只报（report-only）
 *   node scripts/check-lint-warnings.mjs --enforce           # 任一族超基线即 exit 1（新语义）
 *   node scripts/check-lint-warnings.mjs --enforce-total     # 旧语义（总数超基线即 exit 1），仅供对照
 *   node scripts/check-lint-warnings.mjs --write-baseline    # 生成/收缩基线（脚本写，勿手改；errors>0 时拒绝写盘）
 *   node scripts/check-lint-warnings.mjs --write-baseline --scope <前缀> [--scope …]
 *                                                            # 收账边界：只吸收 scope 内的新增
 *   node scripts/check-lint-warnings.mjs --write-baseline --allow-foreign
 *                                                            # 明确放行边界外新增（打印 + 基线留痕）
 *   node scripts/check-lint-warnings.mjs --list <rule>       # 打印该族当前所有 file:line
 *   node scripts/check-lint-warnings.mjs --from-json <path>  # 用已存盘的 oxlint JSON 代替现跑
 *   node scripts/check-lint-warnings.mjs --selftest          # 九例自检（退出码 0 = 全部与预期一致）
 *
 * 基线只许变小；变大必须在提交说明里写原因。**自愈单命令**见每次失败时的提示行。
 */
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { runBasicCases } from "./lib/lint-warnings/selftest-basic.mjs";
import { runScopeChecks } from "./lib/lint-warnings/selftest-scope.mjs";
import { runAreaChecks } from "./lib/lint-warnings/selftest-area.mjs";
import * as LWCore from "./lib/lint-warnings/core.mjs";
import * as LWAreas from "./lib/lint-warnings/areas.mjs";

const {
    BASELINE,
    deepEqual,
    has,
    optionValue,
    optionValues,
    parseOxlintJson,
    runOxlint,
    writeBaseline,
} = LWCore;
const {
    AREAS,
    areasOf,
    baselineAreaLocations,
    foreignGrowth,
    foreignHint,
    grownFamiliesInArea,
    renderReportArea,
    resolveArea,
    selfHealHint,
    splitByArea,
    summarize,
} = LWAreas;

function selftest() {
    const report = {
        log: (message) => console.log(message),
        error: (message) => console.error(message),
    };
    const dir = mkdtempSync(join(tmpdir(), "lint-warnings-selftest-"));
    try {
        const basic = runBasicCases(dir, report);
        const scope = runScopeChecks(dir, report);
        const area = runAreaChecks(report);
        const checked = basic.checked + scope.checked + area.checked;
        const failed = basic.failed + scope.failed + area.failed;
        console.log(
            "SELFTEST " + (checked - failed) + "/" + checked + (failed ? " ⇒ FAIL" : " ⇒ OK"),
        );
        process.exit(failed ? 1 : 0);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
}

// ── 主流程 ───────────────────────────────────────────────────────────────────

function main() {
    if (has("--selftest")) {
        selftest();
        return;
    }

    const fromJson = optionValue("--from-json");
    const parsed = fromJson
        ? parseOxlintJson(readFileSync(fromJson, "utf8"), fromJson)
        : parseOxlintJson(runOxlint().stdout, "oxlint 输出");
    const now = summarize(parsed.diagnostics);
    now.files = parsed.number_of_files;

    if (has("--write-baseline")) {
        // 收账要按区域记（--scope 前缀落在测试目录 ⇒ 记 tests 区），
        // 但**边界语义不变**：foreignGrowth 仍只看 (族, 文件) 计数差与 --scope 前缀。
        const nowAreasForBaseline = splitByArea(now);
        const previous = (() => {
            try {
                return JSON.parse(readFileSync(BASELINE, "utf8"));
            } catch {
                return null;
            }
        })();
        // 收账边界 —— 不吸收「别人在途」的新增（判据与边界说明见 foreignGrowth）。
        const scopes = optionValues("--scope").map((scope) => scope.replace(/\\/g, "/"));
        const foreign = foreignGrowth(now, previous, scopes);
        if (foreign.length && !has("--allow-foreign")) {
            console.error(
                "FAIL 拒绝收账：有 " +
                    foreign.length +
                    " 处新增落在收账边界外" +
                    (scopes.length ? "（--scope " + scopes.join("、") + "）" : "（未给 --scope）") +
                    "：",
            );
            for (const entry of foreign) {
                console.error(
                    "  +" + (entry.to - entry.from) + "  " + entry.rule + "  " + entry.file,
                );
                for (const at of entry.at.slice(0, 5)) console.error("        " + at);
                if (entry.at.length > 5)
                    console.error("        …另 " + (entry.at.length - 5) + " 处");
            }
            console.error("  " + BASELINE + " 保持原样（未写盘）。");
            console.error(foreignHint(scopes));
            process.exit(3);
        }
        if (foreign.length) {
            console.log("WARN --allow-foreign 放行 " + foreign.length + " 处边界外新增（留痕）：");
            for (const entry of foreign) {
                console.log(
                    "  +" + (entry.to - entry.from) + "  " + entry.rule + "  " + entry.file,
                );
            }
        }
        let payload = {
            $comment:
                "oxlint warnings 基线（按 rule 族拦的 ratchet 门）。只能由 node scripts/check-lint-warnings.mjs --write-baseline 生成/收缩，勿手改；基线只许变小，变大须在提交说明里写明原因。",
            total: now.total,
            errors: now.errors,
            files: now.files,
            // 棘轮分区域 —— 两区各自一份 byRule + total（规范 SSOT §3）。
            // 顶层 total/byRule 保留：它们是「全量读数」，供人读与旧消费者；门的判据改为按区域。
            byArea: Object.fromEntries(
                AREAS.map((area) => [
                    area,
                    {
                        total: nowAreasForBaseline[area].total,
                        byRule: Object.fromEntries(
                            Object.entries(nowAreasForBaseline[area].byRule).sort(
                                (a, b) => b[1] - a[1] || a[0].localeCompare(b[0]),
                            ),
                        ),
                        locations: Object.fromEntries(
                            Object.entries(nowAreasForBaseline[area].locations).sort((a, b) =>
                                a[0].localeCompare(b[0]),
                            ),
                        ),
                    },
                ]),
            ),
            // 计数降序；同计数按族名升序 —— 否则并列族的先后取决于 oxlint 扫描顺序，
            // 跨机器/跨版本就可能翻序，把「重复生成两次 git diff 为空」这条幂等判据变成偶然成立。
            byRule: Object.fromEntries(
                Object.entries(now.byRule).sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])),
            ),
            locations: Object.fromEntries(
                Object.entries(now.locations).sort((a, b) => a[0].localeCompare(b[0])),
            ),
            // 只有真的用 --allow-foreign 吸收了边界外新增才写这个键（否则省略）——
            // 既让「谁放行了什么」在 diff 里可复核，也不破坏「同样内容再跑一次逐字节不变」。
            ...(foreign.length
                ? { foreignAbsorbed: foreign.map((entry) => entry.rule + " " + entry.file) }
                : {}),
            generatedAt: new Date().toISOString(),
        };
        // ① 缩进 4（.oxfmtrc.jsonc 的 tabWidth: 4），随后由 formatBaseline() 交给 oxfmt 收口；
        // ② generatedAt 只在**内容真变**时刷新 —— 同一棵树连跑两次必须逐字节相同，否则
        // 「重复生成两次 git diff 为空」这条幂等判据永远不成立（时间戳每次都变）。
        const core = Object.fromEntries(
            Object.entries(payload).filter(([key]) => key !== "generatedAt"),
        );
        const previousCore =
            previous && typeof previous === "object"
                ? Object.fromEntries(
                      Object.entries(previous).filter(([key]) => key !== "generatedAt"),
                  )
                : null;
        const keepTimestamp =
            previousCore !== null &&
            deepEqual(previousCore, core) &&
            typeof previous.generatedAt === "string";
        payload = {
            ...core,
            generatedAt: keepTimestamp ? previous.generatedAt : new Date().toISOString(),
        };
        const writeExit = writeBaseline({ baselinePath: BASELINE, payload, errors: now.errors });
        if (writeExit !== 0) process.exit(writeExit);
        console.log("WROTE 基线 total=" + now.total + "（errors=" + now.errors + "）⇒ " + BASELINE);
        process.exit(0);
    }

    const listRule = optionValue("--list");
    if (listRule) {
        const hits = now.locations[listRule] ?? [];
        console.log("族 " + listRule + "：" + hits.length + " 处");
        for (const at of hits) console.log("  " + at);
        process.exit(now.errors === 0 ? 0 : 1);
    }

    // 零容忍终态：基线文件缺失 ⇒ 空基线，任何 warning 都算新增，--enforce 直接红。
    // 文件缺失与「读不懂」必须分开：JSON 损坏是硬失败，不能当空表（那会让门静默失明）。
    let baseline;
    try {
        baseline = JSON.parse(readFileSync(BASELINE, "utf8"));
    } catch (error) {
        if (error?.code !== "ENOENT") {
            console.error(
                "E_BASELINE_UNREADABLE 基线文件损坏（" + BASELINE + "）：" + error.message,
            );
            process.exit(2);
        }
        baseline = {
            byRule: {},
            locations: {},
            byArea: {
                src: { total: 0, byRule: {}, locations: {} },
                tests: { total: 0, byRule: {}, locations: {} },
            },
            total: 0,
        };
        console.log(
            "ZERO-BASELINE 基线文件不存在（" +
                BASELINE +
                "）⇒ 按空基线判：任何警告都记新增（warnings=" +
                now.total +
                "）",
        );
    }

    // 按区域判（--area src|tests|all，默认 src = 产品门）
    const areaSel = resolveArea(optionValue("--area"));
    const nowAreas = splitByArea(now);
    const baseAreas = areasOf(baseline);
    // 区域链也要拿到**基线侧坐标**才点得出新增（areasOf 只回 byRule/total，坐标落在它返回值外面）。
    const baseLocsByArea = baselineAreaLocations(baseline);
    const legacyBaseline = !baseline.byArea && Object.keys(baseline.locations ?? {}).length === 0;
    const grownByArea = {};
    for (const area of areaSel.areas) {
        grownByArea[area] = grownFamiliesInArea(
            nowAreas[area],
            baseAreas[area],
            baseLocsByArea[area],
        );
    }
    const lines = renderReportArea({
        now,
        nowAreas,
        baseAreas,
        grownByArea,
        areaSel,
        legacyBaseline,
    });
    for (const line of lines) console.log(line);

    // errors 也按 --area 判：产品门的红不该由测试区一个半成品引起（同「测试债≠产品债」的病）。
    const selErrors = areaSel.areas.reduce((s, a) => s + nowAreas[a].errors, 0);
    const otherErrors = AREAS.filter((a) => !areaSel.areas.includes(a)).reduce(
        (s, a) => s + nowAreas[a].errors,
        0,
    );
    if (selErrors > 0) {
        console.error(
            "FAIL [" +
                areaSel.label +
                "] errors=" +
                selErrors +
                "（ratchet 只放宽 warnings，errors 在**被判区域**内恒为硬失败）",
        );
        process.exit(1);
    }
    if (otherErrors > 0) {
        // 不判的区域有 error ⇒ 只说清，不阻断（否则测试区半成品又能顶红产品门）。
        console.log(
            "（注意：未判区域有 " + otherErrors + " 个 error，本门不管；要看就加对应 --area）",
        );
    }
    if (legacyBaseline) {
        console.log(
            "WARN 基线既无 byArea 也无 locations（极旧格式）⇒ 本次不按族阻断；下次 --write-baseline 会补齐",
        );
        process.exit(0);
    }
    // 不用 map 里的对象展开：oxc(no-map-spread) 会报「在 map 里展开改属性效率低」——
    // 那是对我自己的门里新增的一条警告，按纪律**先修掉而不是收账**。
    const grownAll = areaSel.areas.flatMap((area) =>
        grownByArea[area].map((g) => ({
            area,
            rule: g.rule,
            count: g.count,
            before: g.before,
            diff: g.diff,
        })),
    );
    if (!grownAll.length) process.exit(0);

    const hint = selfHealHint();
    if (has("--enforce")) {
        console.error(
            "FAIL [" +
                areaSel.label +
                "] 有 " +
                grownAll.length +
                " 个族的 warnings 超基线（按族+按区域拦；该区读数 " +
                areaSel.areas.map((a) => a + "=" + nowAreas[a].total).join(" ") +
                "，不做总数判断）：" +
                grownAll.map((g) => g.area + "/" + g.rule + " +" + g.diff).join("、"),
        );
        console.error(hint);
        process.exit(1);
    }
    if (has("--enforce-total")) {
        const delta = areaSel.areas.reduce(
            (sum, a) => sum + (nowAreas[a].total - baseAreas[a].total),
            0,
        );
        if (delta > 0) {
            console.error(
                "FAIL 总数超出基线 " + delta + " 条（--enforce-total 旧语义，按 --area 求和）",
            );
            console.error(hint);
            process.exit(1);
        }
    }
    console.log("REPORT-ONLY 有族增长但未 --enforce ⇒ exit 0");
    console.log(hint);
    process.exit(0);
}

main();
