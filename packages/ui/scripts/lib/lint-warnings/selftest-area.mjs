/**
 * lint-warnings 自检 ⑮–㉒（分区判定与区域链点名）。
 *
 * <p>由 `check-lint-warnings.mjs` 拆分而来。
 */
import {
    AREAS,
    areasOf,
    baselineAreaLocations,
    grownFamiliesInArea,
    renderReportArea,
    splitByArea,
} from "./areas.mjs";

export function runAreaChecks(report) {
    let failed = 0;
    let checked = 0;
    // ⑮–⑱ 棘轮分区域（byArea / --area 三态 / 旧基线无损迁移 / 产品门不放松）。
    // 这四条与 ⑩–⑭ 是**两件事**：⑩–⑭ 锁「收账边界」（--scope），⑮–⑱ 锁「判据分区」（--area）。
    {
        const shapeNow = (locationsByRule) => {
            const locations = {};
            const byRule = {};
            for (const [rule, ats] of Object.entries(locationsByRule)) {
                locations[rule] = [...ats].sort();
                byRule[rule] = ats.length;
            }
            return {
                total: Object.values(byRule).reduce((s, n) => s + n, 0),
                errors: 0,
                byRule,
                locations,
            };
        };
        // 样本必须同时覆盖四类边界路径，否则「某一类判错」不会红：
        // src 产品 / src 内 __tests__ / src 内 .spec.ts / src/test-utils（测试夹具）/ e2e。
        const nowMixed = shapeNow({
            "import(first)": ["src/a.ts:1", "src/features/x.ts:2", "src/a.spec.ts:3"],
            "unicorn(no-null)": ["e2e/mock/y.spec.ts:4", "src/test-utils/fixture.ts:5"],
        });
        const split = splitByArea(nowMixed);
        const legacyBaseline = shapeNow({ "import(first)": ["src/a.ts:1", "src/features/x.ts:2"] });
        const areaCases = [
            {
                name: "⑮ 区域归属：src 与 tests 各归各（e2e / src 内 .spec.ts / test-utils 都归 tests）",
                got: split,
                want: (s) => s.src.total === 2 && s.tests.total === 3,
                detail: "src=2 tests=3（含 test-utils 那条）",
            },
            {
                name: "⑯ 旧基线（只有 locations）⇒ 按路径无损推回 byArea（不是第二套口径）",
                got: areasOf(legacyBaseline),
                want: (a) =>
                    a.src.total === 2 && a.tests.total === 0 && a.src.byRule["import(first)"] === 2,
                detail: "src=2 tests=0",
            },
            {
                name: "⑰ 新基线（byArea）⇒ 原样读出，不被 locations 二次推导",
                got: areasOf({
                    byArea: {
                        src: { total: 7, byRule: { "x(y)": 7 } },
                        tests: { total: 3, byRule: { "x(y)": 3 } },
                    },
                    locations: { "x(y)": ["src/a.ts:1"] },
                }),
                want: (a) => a.src.total === 7 && a.tests.total === 3,
                detail: "src=7 tests=3（以 byArea 为准）",
            },
            {
                name: "⑱ 产品门不放松：正例（src 真增长必须报出）+ 反例（测试新增不进 src 门）",
                // 只测反例的话「恒返回空」的实现也绿 —— 第一次写这条用例时就假绿过，
                // 所以必须同时钉正例：src 区真涨 1 条要能报出来。
                got: {
                    // 注意取 .src：grownFamiliesInArea 收的是**区域切片**，不是 splitByArea 的整包
                    // （第一次写成整包时 byRule 不存在 ⇒ 恒空 ⇒ 正例假绿，已修）。
                    grow: grownFamiliesInArea(
                        splitByArea(
                            shapeNow({
                                "import(first)": [
                                    "src/a.ts:1",
                                    "src/features/x.ts:2",
                                    "src/b.ts:5",
                                ],
                            }),
                        ).src,
                        areasOf(
                            shapeNow({ "import(first)": ["src/a.ts:1", "src/features/x.ts:2"] }),
                        ).src,
                    ),
                    quiet: grownFamiliesInArea(
                        splitByArea(
                            shapeNow({
                                "import(first)": [
                                    "src/a.ts:1",
                                    "src/features/x.ts:2",
                                    "src/x.spec.ts:9",
                                ],
                            }),
                        ).src,
                        areasOf(
                            shapeNow({ "import(first)": ["src/a.ts:1", "src/features/x.ts:2"] }),
                        ).src,
                    ),
                },
                want: (g) => g.grow.length === 1 && g.grow[0].diff === 1 && g.quiet.length === 0,
                detail: "src 新增 1 条 ⇒ 报 1 族；新增落在 .spec.ts ⇒ src 门静默",
            },
        ];
        for (const testCase of areaCases) {
            checked += 1;
            if (!testCase.want(testCase.got)) {
                failed += 1;
                report.error(
                    "FAIL " +
                        testCase.name +
                        "（期望 " +
                        testCase.detail +
                        "，实得 " +
                        JSON.stringify(testCase.got).slice(0, 160) +
                        "）",
                );
            } else {
                report.log("PASS " + testCase.name);
            }
        }
    }
    // ⑲–㉒ **区域链的点名能力**。
    // 此前 18 例全走旧链（grownFamilies + renderReport），而分区域后生产路径只有区域链
    // ⇒ 区域链**零覆盖**，「点名能力丢了」这件事没有任何用例会红 —— 这才是这次回归真正的病根。
    // 这四条把区域链的产出、文案、无坐标降级提示、以及「added 不参与判定」的红线一起钉住。
    {
        const shapeFlat = (locationsByRule) => {
            const locations = {};
            const byRule = {};
            for (const [rule, ats] of Object.entries(locationsByRule)) {
                locations[rule] = [...ats].sort();
                byRule[rule] = ats.length;
            }
            return {
                total: Object.values(byRule).reduce((s, n) => s + n, 0),
                errors: 0,
                byRule,
                locations,
            };
        };
        const packArea = (locs) => {
            const byRule = {};
            for (const [rule, ats] of Object.entries(locs)) byRule[rule] = ats.length;
            return {
                total: Object.values(byRule).reduce((s, n) => s + n, 0),
                byRule,
                locations: locs,
            };
        };
        const pickFields = (x) => [x.rule, x.count, x.before, x.diff];
        // 把 main 的接线复刻一遍（splitByArea / areasOf / baselineAreaLocations / 渲染 / 逐字段判定）。
        const runArea = (flatNow, baseSrc, area) => {
            const baseline = {
                total: 0,
                byArea: { src: baseSrc, tests: { total: 0, byRule: {}, locations: {} } },
            };
            const nowAreas = splitByArea(flatNow);
            const baseAreas = areasOf(baseline);
            const baseLocs = baselineAreaLocations(baseline);
            const grownByArea = {};
            for (const a of AREAS) {
                grownByArea[a] = grownFamiliesInArea(nowAreas[a], baseAreas[a], baseLocs[a]);
            }
            const lines = renderReportArea({
                now: flatNow,
                nowAreas,
                baseAreas,
                grownByArea,
                areaSel: { areas: [area], label: area },
                legacyBaseline: false,
            });
            const grownAll = [area].flatMap((a) =>
                grownByArea[a].map((g) => ({
                    area: a,
                    rule: g.rule,
                    count: g.count,
                    before: g.before,
                    diff: g.diff,
                })),
            );
            return { grownByArea, text: lines.join("\n"), verdict: grownAll.length };
        };
        const nowGrow = shapeFlat({
            "import(first)": ["src/a.ts:1", "src/b.ts:2", "src/new.ts:7"],
        });
        const baseGrow = packArea({ "import(first)": ["src/a.ts:1", "src/b.ts:2"] });
        const namingCases = [
            {
                name: "⑲ 区域链点名新增：src 真新增一个文件 ⇒ added 给出 file:line 且文案指 --list",
                got: runArea(nowGrow, baseGrow, "src"),
                want: (g) =>
                    g.grownByArea.src[0].added.join(",") === "src/new.ts:7" &&
                    g.text.includes("新增文件（1）：src/new.ts:7") &&
                    g.text.includes("--list") &&
                    g.verdict === 1,
                detail: "added=[src/new.ts:7]、文案点名、判定 1 族",
            },
            {
                name: "⑳ 区域链不制造噪音：行号整体平移且同文件多一处 ⇒ 计数仍红但不出现新增文件",
                got: runArea(
                    shapeFlat({
                        "import(first)": ["src/a.ts:101", "src/b.ts:201", "src/b.ts:202"],
                    }),
                    packArea({ "import(first)": ["src/a.ts:1", "src/b.ts:1"] }),
                    "src",
                ),
                want: (g) =>
                    g.grownByArea.src[0].diff === 1 &&
                    g.grownByArea.src[0].added.length === 0 &&
                    !g.text.includes("新增文件") &&
                    g.verdict === 1,
                detail: "与旧链 ⑧ 同判据：行号漂移不算新增（按 file 前缀）",
            },
            {
                name: "㉑ 基线该侧无坐标 ⇒ 不猜新文件，但必须出声（提示 --list），判定条数不变",
                got: (() => {
                    const withLocs = runArea(nowGrow, baseGrow, "src");
                    const noLocs = runArea(
                        nowGrow,
                        { total: 2, byRule: { "import(first)": 2 } },
                        "src",
                    );
                    return {
                        hinted: noLocs.text.includes("无坐标") && noLocs.text.includes("--list"),
                        noGuess: noLocs.grownByArea.src[0].added.length === 0,
                        sameVerdict: noLocs.verdict === withLocs.verdict,
                    };
                })(),
                want: (o) => o.hinted && o.noGuess && o.sameVerdict,
                detail: "无坐标 ⇒ 打提示而非装干净；判定与有坐标时同",
            },
            {
                name: "㉒ 红线：added 从不参与 exit 判定 —— 把它灌成垃圾，逐字段判定完全不变",
                got: (() => {
                    const g = runArea(nowGrow, baseGrow, "src");
                    const poison = [];
                    for (const e of g.grownByArea.src) {
                        poison.push({
                            rule: e.rule,
                            count: e.count,
                            before: e.before,
                            diff: e.diff,
                            added: ["bogus.ts:99"],
                            hasBaseLocations: false,
                        });
                    }
                    return {
                        samePick:
                            JSON.stringify(g.grownByArea.src.map(pickFields)) ===
                            JSON.stringify(poison.map(pickFields)),
                        verdictEqualsPoison: g.verdict === poison.length,
                        realAddedKept: g.grownByArea.src[0].added.length === 1,
                    };
                })(),
                want: (o) => o.samePick && o.verdictEqualsPoison && o.realAddedKept,
                detail: "判定只看 {rule,count,before,diff}；added 加不进判定（main 逐字段挑）",
            },
        ];
        for (const testCase of namingCases) {
            checked += 1;
            if (!testCase.want(testCase.got)) {
                failed += 1;
                report.error(
                    "FAIL " +
                        testCase.name +
                        "（期望 " +
                        testCase.detail +
                        "，实得 " +
                        JSON.stringify(testCase.got).slice(0, 220) +
                        "）",
                );
            } else {
                report.log("PASS " + testCase.name);
            }
        }
    }
    return { checked, failed };
}
