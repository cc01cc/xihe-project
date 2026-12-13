/**
 * lint-warnings 的区域划分、增长判定与报告渲染。
 *
 * <p>由 `check-lint-warnings.mjs` 拆分而来。
 */

export function summarize(diagnostics) {
    const byRule = {};
    const locations = {};
    // errors 也要能按区域归属 —— 否则测试区一个半成品语法错就能把产品门顶红，
    // 那与「测试债不该算产品债」是同一个病。
    const errorLocations = [];
    let errors = 0;
    for (const d of diagnostics) {
        if (d.severity === "error") {
            errors += 1;
            const espan = d.labels?.[0]?.span;
            errorLocations.push(String(d.filename ?? "?") + ":" + (espan?.line ?? "?"));
            continue;
        }
        if (d.severity !== "warning") continue;
        const rule = String(d.code ?? "?");
        byRule[rule] = (byRule[rule] ?? 0) + 1;
        const span = d.labels?.[0]?.span;
        const at = String(d.filename ?? "?") + ":" + (span?.line ?? "?");
        (locations[rule] ??= []).push(at);
    }
    for (const rule of Object.keys(locations)) locations[rule].sort();
    errorLocations.sort();
    const total = Object.values(byRule).reduce((sum, n) => sum + n, 0);
    return { total, errors, byRule, locations, errorLocations };
}

// ── 区域（src / tests）───────────────────────────────────────────────────────

/**
 * 棘轮分区域。规范 SSOT：
 * .agents/skills/test/references/test-lint-area-separation.md 第 3 节。
 *
 * 为什么必须分：同一套门槛同时管测试与产品代码会让测试债被算成产品债 —— 实测
 * 432 条警告里 src 产品区 128 条、src 内测试 90 条、e2e 201 条、工具面 13 条；只要一条测试新增就能把
 * 产品门顶红，于是「产品债到底多少」这个问题永远答不出来。
 *
 * 分区域改的是「基线结构 + 判据分区」，不是收账边界：
 * --write-baseline 的 --scope 语义一字不变，越界仍 exit 3。两者是两件事：
 * --area 回答「这个门该管谁」，--scope 回答「这次收账我允许吸收谁的新增」。
 */
export const AREAS = Object.freeze(["src", "tests"]);

/**
 * 路径 -> 区域。判据是路径而不是「文件里有没有 test 字样」，因为门要能对任意输入复算。
 * e2e/** 归 tests（它是测试代码，只是不装 vitest 插件 —— 见规范 SSOT 2.1 的显式坑）。
 * 工具面（scripts/**、vite.config.ts）归 src：它们不是测试，也不该躲在测试区里被放宽。
 */
export function areaOfPath(file) {
    const p = String(file ?? "")
        .split(String.fromCharCode(92))
        .join("/");
    if (p.startsWith("e2e/")) return "tests";
    if (p.startsWith("src/")) {
        if (p.includes("__tests__")) return "tests";
        if (p.endsWith(".spec.ts") || p.endsWith(".test.ts")) return "tests";
        if (p.startsWith("src/test-utils/")) return "tests";
        return "src";
    }
    // 其余（scripts/**、vite.config.ts、根配置）算产品侧：宁可让工具面吃产品门的严格度，
    // 也不让任何非测试代码借「测试区宽」的通道溜走。
    return "src";
}

/** file:line -> 区域（只切最后一处冒号，与 fileOf 同口径）。无法解析 => null（不猜）。 */
export function areaOfLocation(at) {
    const cut = at.lastIndexOf(":");
    if (cut <= 0) return null;
    return areaOfPath(at.slice(0, cut));
}

/**
 * 从 byArea 形状或旧基线（只有 byRule+locations）推出两区的 {byRule, total}。
 *
 * 旧基线不需要额外迁移文件：它的 locations 天然带路径，按路径分桶即可无损还原
 * （实测旧基线 417 条 = src 141 + tests 276，完全覆盖 => 迁移零丢失）。这样「旧格式」
 * 不是第二套判决口径，只是同一口径的另一种存储（Lead 硬约束 (2)）。
 */
export function areasOf(baseline) {
    const out = {};
    for (const area of AREAS) out[area] = { byRule: {}, total: 0 };
    const byArea = baseline?.byArea;
    if (byArea && typeof byArea === "object") {
        for (const area of AREAS) {
            const a = byArea[area];
            if (!a) continue;
            out[area].byRule = { ...(a.byRule ?? {}) };
            out[area].total = Number.isFinite(a.total)
                ? Number(a.total)
                : Object.values(out[area].byRule).reduce((s, n) => s + n, 0);
        }
        return out;
    }
    // 旧格式：按 locations 的路径分桶（无 locations 的极旧基线 => 两区都空 => 调用方按「无族数据」处理）。
    for (const [rule, ats] of Object.entries(baseline?.locations ?? {})) {
        for (const at of ats) {
            const area = areaOfLocation(at);
            if (!area) continue;
            out[area].byRule[rule] = (out[area].byRule[rule] ?? 0) + 1;
            out[area].total += 1;
        }
    }
    return out;
}

/** 把 summarize 的扁平结果按区域再切一份（判据本体仍只有一份：summarize）。 */
export function splitByArea(now) {
    const out = {};
    for (const area of AREAS) out[area] = { byRule: {}, locations: {}, total: 0, errors: 0 };
    for (const [rule, ats] of Object.entries(now.locations ?? {})) {
        for (const at of ats) {
            const area = areaOfLocation(at);
            if (!area) continue;
            out[area].byRule[rule] = (out[area].byRule[rule] ?? 0) + 1;
            (out[area].locations[rule] ??= []).push(at);
            out[area].total += 1;
        }
    }
    for (const area of AREAS) {
        for (const rule of Object.keys(out[area].locations)) out[area].locations[rule].sort();
    }
    for (const at of now.errorLocations ?? []) {
        const area = areaOfLocation(at);
        if (area) out[area].errors += 1;
    }
    return out;
}

/** --area 取值校验：默认 src（产品门），见 Lead 硬约束 (3)。 */
export function resolveArea(raw) {
    if (raw === undefined) return { areas: ["src"], label: "src（默认）" };
    if (raw === "all") return { areas: AREAS.slice(), label: "all" };
    if (AREAS.includes(raw)) return { areas: [raw], label: raw };
    console.error("FAIL --area 只接受 src|tests|all，收到 " + JSON.stringify(raw));
    process.exit(2);
}

/**
 * 按区域比族：grownFamilies 的区域版（判据逻辑复用同一份，不新造一套）。
 *
 * <p><b>`added` 是后补的</b>：这里此前只回计数（{rule,count,before,diff}），
 * 所以区域路径丢了「点名新增 file:line」的能力 —— 门承诺的点名、以及 grownFamilies 注释里
 * 「基线无坐标就改用 --list 提示」的设计意图，都只活在旧链上。结果是分区域改造后，
 * 红门只报族与条数、不报是哪些文件，归因只能人肉（实测一轮 3 次探测才定位到 3 笔提交）。
 * </p>
 *
 * <p><b>红线不变</b>：added 与 hasBaseLocations 只供打印，**从不参与 exit code**
 * （同 grownFamilies 的既有口径）。判定侧在 main 里是逐字段挑出 {area,rule,count,before,diff}
 * （见文件尾的 grownAll 构造），多出来的键在结构上进不了判定；自检 ㉒ 钉住这条。</p>
 *
 * @param baseLocations 基线「该区域」的每族坐标；没有坐标 ⇒ 不猜，改为提示用 --list 看
 */
export function grownFamiliesInArea(nowArea, baseArea, baseLocations = {}) {
    const baseByRule = baseArea?.byRule ?? {};
    const hasBaseLocations = Object.keys(baseLocations ?? {}).length > 0;
    return Object.entries(nowArea.byRule ?? {})
        .map(([rule, count]) => {
            const before = baseByRule[rule] ?? 0;
            return {
                rule,
                count,
                before,
                diff: count - before,
                added: addedLocations(
                    nowArea.locations?.[rule],
                    baseLocations[rule],
                    hasBaseLocations,
                ),
                hasBaseLocations,
            };
        })
        .filter((entry) => entry.diff > 0)
        .sort((a, b) => b.diff - a.diff || a.rule.localeCompare(b.rule));
}

/** `file:line` → `file`（只切最后一处冒号：oxlint 的 filename 是相对路径，无盘符风险，也不依赖平台）。 */
export function fileOf(at) {
    const cut = at.lastIndexOf(":");
    return cut > 0 ? at.slice(0, cut) : at;
}

/**
 * 「新增文件」差集 —— 旧链 grownFamilies 与区域链 grownFamiliesInArea **共用这一份**。
 *
 * <p>为什么必须共用：曾查出的点名缺失，根因就是区域链当年另写了一套只回计数的
 * 比较函数；两套文案/两套判据迟早漂移。判据单位仍是 (族, 文件)：该文件在基线同族坐标里
 * 已出现 ⇒ 视为行号漂移/同文件新增，不列为新文件（否则一次注释重构会把整族报成新增）。</p>
 *
 * @param hasBaseLocations 基线该侧有没有坐标；没有 ⇒ 返回空（不猜），由调用方改为提示 --list
 */
export function addedLocations(nowLocations, baseLocations, hasBaseLocations) {
    if (!hasBaseLocations) return [];
    const baseFiles = new Set((baseLocations ?? []).map(fileOf));
    return [
        ...new Map(
            (nowLocations ?? [])
                .filter((at) => !baseFiles.has(fileOf(at)))
                .map((at) => [fileOf(at), at]),
        ).values(),
    ];
}

/**
 * 基线侧的「每区坐标」：新格式直接取 byArea[area].locations；
 * 旧格式（只有顶层 locations）按路径分桶推回 —— 与 areasOf 的旧格式分支同一口径、同一个 fallback。
 *
 * <p>为什么单独要这一份：areasOf 只回 {byRule,total}，把基线的坐标**丢在了函数返回值外面**，
 * 所以区域链当时**拿不到**基线坐标、也就算不了差集。这是点名断掉的第二半（第一半是没算 added）。
 * </p>
 */
export function baselineAreaLocations(baseline) {
    const out = {};
    for (const area of AREAS) out[area] = {};
    const byArea = baseline?.byArea;
    if (byArea && typeof byArea === "object") {
        for (const area of AREAS) {
            const locs = byArea[area]?.locations;
            if (locs && typeof locs === "object") out[area] = locs;
        }
        return out;
    }
    for (const [rule, ats] of Object.entries(baseline?.locations ?? {})) {
        for (const at of ats) {
            const area = areaOfLocation(at);
            if (!area) continue;
            (out[area][rule] ??= []).push(at);
        }
    }
    return out;
}

/**
 * `--write-baseline` 的**收账边界** —— 只许把「自己写面内」的新增写进基线。
 *
 * <p>为什么需要：ratchet 的基线一旦把**别人在途**的新警告收进去，那批 WIP 就永久变成"合法存量"，
 * 等它真正合入时门不会再响，等它被放弃时基线又白涨一次。分批清账期间已反复踩到
 * （A 批在修、B 批新增，谁跑一次 `--write-baseline` 就把 B 批的账收了）。</p>
 *
 * <p>判据单位是 **(族, 文件)** 而不是单条 file:line —— 与「行号漂移不算新增」的既有口径一致：
 * 只加注释让整族行号平移，不应把整族坐标都判成"别人的新增"。归属用**每文件计数差**：
 * 某文件在该族的条数比基线多 ⇒ 它是这族增长的贡献者；贡献者不在任何 `--scope` 前缀下 ⇒ 越界。</p>
 *
 * <p>为什么不管「族没长但换了文件」（A 文件修掉、B 文件新增，净零）：净零没有放宽 ratchet 的计数，
 * 而计数才是门的判据；这条边界只负责「别把增长收账」。</p>
 */
export function foreignGrowth(now, baseline, scopes) {
    const baseByRule = baseline?.byRule ?? {};
    const baseLocations = baseline?.locations ?? {};
    const hasLocations = Object.keys(baseLocations).length > 0;
    const inScope = (file) => scopes.some((prefix) => file.startsWith(prefix));
    const out = [];
    for (const rule of Object.keys(now.locations ?? {})) {
        const before = baseByRule[rule] ?? 0;
        const after = now.byRule?.[rule] ?? 0;
        if (after <= before) continue;
        if (!hasLocations) {
            // 旧格式基线没有坐标 ⇒ 无法归属任何人；宁可拒写，让调用方显式 --allow-foreign。
            out.push({ rule, file: "(基线无坐标，无法归属)", from: before, to: after, at: [] });
            continue;
        }
        const baseCountByFile = new Map();
        for (const at of baseLocations[rule] ?? []) {
            const key = fileOf(at);
            baseCountByFile.set(key, (baseCountByFile.get(key) ?? 0) + 1);
        }
        const nowCountByFile = new Map();
        for (const at of now.locations[rule] ?? []) {
            const key = fileOf(at);
            nowCountByFile.set(key, (nowCountByFile.get(key) ?? 0) + 1);
        }
        for (const [file, count] of nowCountByFile) {
            const from = baseCountByFile.get(file) ?? 0;
            if (count <= from) continue;
            if (inScope(file)) continue;
            out.push({
                rule,
                file,
                from,
                to: count,
                at: (now.locations[rule] ?? []).filter((at) => fileOf(at) === file),
            });
        }
    }
    return out.sort((a, b) => a.rule.localeCompare(b.rule) || a.file.localeCompare(b.file));
}

export function foreignHint(scopes) {
    return (
        "放行：确认是**你自己的**新增 ⇒ 加 `--scope <前缀>`（可重复，例 `--scope src/components/settings`）；" +
        "确属他人在途且必须收账 ⇒ `--allow-foreign`（会打印并在基线的 `foreignAbsorbed` 里留痕）。" +
        (scopes.length ? "" : "当前未给 --scope ⇒ 任何新增都算越界。")
    );
}

/**
 * 按族比较当前读数与基线：返回增长族（含**新文件**清单）。
 *
 * 判据量只有 `diff`（计数）；`added` 仅供打印，**从不参与 exit code**。
 * 新增判定按 **file 前缀**：该 file 在基线的同族坐标里已出现 ⇒ 视为行号漂移/同文件新增，
 * 不列为「新文件」（否则一次只加注释的重构会把整族坐标都报成新增，噪音淹没真信号）。
 */
export function grownFamilies(now, baseline) {
    const baseByRule = baseline?.byRule ?? {};
    const baseLocations = baseline?.locations ?? {};
    // 旧基线没有坐标 ⇒ 无法算差集，此处不逐条列（改为提示用 --list <族> 看），避免把整族都报成"新增"。
    const hasLocations = Object.keys(baseLocations).length > 0;
    return Object.entries(now.byRule)
        .map(([rule, count]) => {
            const before = baseByRule[rule] ?? 0;
            return {
                rule,
                count,
                before,
                diff: count - before,
                // 差集本体已抽到 addedLocations（区域链共用同一份）；此处判据逐字不变。
                added: addedLocations(now.locations?.[rule], baseLocations[rule], hasLocations),
            };
        })
        .filter((entry) => entry.diff > 0)
        .sort((a, b) => b.diff - a.diff || a.rule.localeCompare(b.rule));
}

/**
 * **按区域**渲染报告。与旧 renderReport 并存而不是替换它 ——
 * 旧函数被 --selftest 的 14 例直接调用（那些例锁的是收账边界语义，
 * 不能为了分区域去改动它们的调用形状，否则「边界语义有没有被改坏」就不再可证）。
 */
/**
 * 「新增文件」的打印文案 —— 旧链与区域链**共用这一份**（同一句话说两套迟早漂移）。
 *
 * <p>纯打印：不参与任何判定（红线见 grownFamilies 的注释与自检 ㉒）。</p>
 */
export function addedPrintLines(entry) {
    if (entry.added?.length) {
        return [
            "      新增文件（" +
                entry.added.length +
                "）：" +
                entry.added.slice(0, 10).join("、") +
                (entry.added.length > 10 ? " …另 " + (entry.added.length - 10) + " 个" : ""),
            "      行号见 --list <族>：行号漂移不算新增（按 file 前缀判定）",
        ];
    }
    // 基线该侧没有坐标 ⇒ 不是「没有新增」，是「算不出新增」—— 必须说出来（旧链注释里的设计意图）。
    if (entry.hasBaseLocations === false) {
        return ["      （基线该侧无坐标 ⇒ 无法点名新增文件；看全量坐标用 --list <族>）"];
    }
    return [];
}

export function renderReportArea({
    now,
    nowAreas,
    baseAreas,
    grownByArea,
    areaSel,
    legacyBaseline,
}) {
    const sel = areaSel.areas;
    const nowTotal = sel.reduce((s, a) => s + nowAreas[a].total, 0);
    const baseTotal = legacyBaseline ? "?" : sel.reduce((s, a) => s + baseAreas[a].total, 0);
    const delta = legacyBaseline ? "?" : nowTotal - baseTotal;
    const lines = [
        "oxlint warnings " +
            nowTotal +
            " / 基线 " +
            baseTotal +
            (legacyBaseline ? "" : "（Δ " + (delta >= 0 ? "+" : "") + delta + "）") +
            " | errors " +
            now.errors +
            " | 区域 " +
            sel.map((a) => a + "=" + nowAreas[a].total).join(" ") +
            " | 判据=按族·按区域",
    ];
    // 未选区域要显式报读数：否则读者以为「没提到就是 0」。
    const other = AREAS.filter((a) => !sel.includes(a));
    if (other.length) {
        lines.push(
            "（本次不判的区域：" +
                other.map((a) => a + "=" + nowAreas[a].total).join(" ") +
                " ⇒ 想看就加 --area tests 或 --area all）",
        );
    }
    const grownAll = sel.flatMap((area) => grownByArea[area].map((g) => ({ ...g, area })));
    if (!grownAll.length) {
        lines.push("无增长的族（区域 " + areaSel.label + "）。");
        return lines;
    }
    lines.push("超基线的族（" + grownAll.length + "）：");
    for (const entry of grownAll) {
        lines.push(
            "  +" +
                entry.diff +
                "  [" +
                entry.area +
                "] " +
                entry.rule +
                "（" +
                entry.before +
                " → " +
                entry.count +
                "）",
        );
        lines.push(...addedPrintLines(entry));
    }
    return lines;
}

export function renderReport(now, baseline, grown) {
    const delta = now.total - (baseline?.total ?? 0);
    const lines = [
        "oxlint warnings " +
            now.total +
            " / 基线 " +
            (baseline?.total ?? "?") +
            "（Δ " +
            (delta >= 0 ? "+" : "") +
            delta +
            "）" +
            " | errors " +
            now.errors +
            " | 族 " +
            Object.keys(now.byRule).length +
            " | 判据=按族",
    ];
    if (grown.length) {
        lines.push("超基线的族（" + grown.length + "）：");
        for (const entry of grown) {
            lines.push(
                "  +" +
                    entry.diff +
                    "  " +
                    entry.rule +
                    "（" +
                    entry.before +
                    " → " +
                    entry.count +
                    "）",
            );
            lines.push(...addedPrintLines(entry));
        }
    } else {
        lines.push("无增长的族。");
    }
    return lines;
}

export function selfHealHint() {
    return (
        "自愈：若新增系正当（例：新测试文件引入了同族新写法），先修掉；确属可接受则" +
        " `node packages/ui/scripts/check-lint-warnings.mjs --write-baseline` 收账" +
        "（基线只许因**已修**而变小，因新增而变大须在卡面写原因）。" +
        " 注意 task-36 起 `--write-baseline` 只吸收 `--scope` 内的新增，边界外会拒写（exit 3）。"
    );
}

// ── 自检 ─────────────────────────────────────────────────────────────────────

/**
 * 自检九例。夹具全部写进系统临时目录（不落仓库），跑完即删。
 * 退出码：0 = 六例全部与预期一致；1 = 有例与预期不符；2 = 环境问题。
 */
