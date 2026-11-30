#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-ui-four-dimensions.mjs
// sha256: e7f6e3dd2e3ee6c0af5fa3f51939254d51c411cb5abc640830c1b3a2d15c70a6  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-ui-four-dimensions.mjs —— UI 四维判据的可执行版本（task-129，裁定 DSD-1506）
 *
 * ## 它解决的问题
 * register P-3 记的是「UI 判据集合缺项：信息密度 / 布局 / 可发现性 / 焦点一致性 四维从未被覆盖」。
 * 四条用户现场抱怨（Q-35）里，「顶栏两行」「说明占行」「抄送看不见」「输入框粗边框」都能落到这四维上，
 * 但**没有任何一条能自己变红的判据**去覆盖它们 —— 按判据跑的自审因此恒绿（D-1871）。
 * 本脚本 = 那四维的**执行者**：一条可红判据 + 一条反例锚点（防恒真）各一。
 *
 * ## 判据（四维，每条都带反例锚点，缺一即红）
 * D1 **信息密度**：聊天列内「文本被截断」的叶子元素（scrollWidth > clientWidth + 1）必须只在白名单里
 *    （现状仅 run-checkpoint-slice-ref，且**必须带 title 全文**）。反例锚点 = 白名单条目必须**仍然真的被截断**：
 *    若它变成未截断 ⇒ 白名单 stale ⇒ 红（否则白名单会变成永久免死金牌）。
 * D2 **布局**（DSD-1506 口径）：页面级导航带条数 == 1（会话页 = 会话头；容器页签条属容器内容区不计入），
 *    会话头高 <= 32px，composer 块高 / 视口高 <= 15%（1440x900 是绑定档）。
 *    反例锚点 = 会话页上 workspace-secondary-nav 必须为 0（挂回来就变 2 条带 ⇒ 红）。
 * D3 **可发现性**：首屏（不滚动）抄送入口（cc-expand 或 cc-expand-empty）rect 非 0、右边界在视口内、
 *    底边不越过 composer 底边。反例锚点 = 入口不得退化成「零尺寸/被裁掉」（rect 宽高 0 即红）。
 * D4 **焦点一致性**：聚焦 chat-input 后，composer 子树内可见焦点指示（真实 ring 层或非 none outline）
 *    计数 == 1；textarea 自身 outlineStyle === "none" 且 boxShadow 全透明；容器 borderWidth == 0。
 *    --ring === --primary 不是待修债：DSD-1462 已裁定该状态成立，焦点可辨性由几何（ring 位移/厚度）承担，
 *    token 变更不在本门范围（**本脚本不改 token**，token 取舍归影响面评估）。
 *
 * ## 栈口径（读数可信度）
 * 真栈读数依赖 CP 构建产物；dev-stack.mjs status --json 的 cpBuild.dirty = true 时，读数只作参考
 * （构建树不等于 HEAD）。脚本把 stackId / runningCommit / headCommit / behind / stale / dirty / verdict
 * 一并打进输出，避免「拿脏树读数当基线」。
 *
 * ## 用法
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs              # 真栈跑四维（report-only）
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs --json       # 机读
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs --enforce    # 有红点则 exit 1
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs --selftest   # 无栈自检：判据逻辑本身（正/反例）
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs --stack 3 --base-url http://127.0.0.1:12650
 * node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs --session <id> --workspace <id>
 *
 * ## 退出码（fail-closed）
 * 0 = 四维全过；或 report-only 模式下有红点（红点逐条打印，门不阻断）
 * 1 = --enforce 时有红点
 * 2 = 用法 / 环境错误（栈没起、登录失败、Playwright 不可用）—— **判不了不许当全绿**
 *
 * ## 接线
 * A03-xihe/mise.toml 的 check:ui-four-dimensions（**report-only；需要真栈；不接 validate、不进 lint 数组**）。
 *
 * ## 已知盲区（写在脚本里，不靠记忆）
 * - 抄送「空候选」分支（cc-expand-empty）在真栈造不出数据（19 条会话里 ccCandidates 恒非空）；
 *   该分支的判据在单测 InputAreaWorkspaceLess.spec.ts:188-197（渲染 + aria-disabled + sr-only 说明），
 *   本脚本**不重复判**，只在读数里标 blind。
 * - tooltip 键盘可达性：仅在触发元素存在且有可见文案时能测；取不到就记 blind，不写成绿。
 *
 * @module check-ui-four-dimensions
 */
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
/** one 根（本文件在 internal/A03-xihe/scripts/ 下）。 */
const ONE = resolve(HERE, "..", "..", "..");
const A03 = join(ONE, "A03-xihe");

export const EXIT = Object.freeze({ OK: 0, RED: 1, USAGE: 2 });

/** D2：页面级导航带条数（DSD-1506：容器页签条**不计入**）。 */
export const PAGE_NAV_BAND_COUNT = 1;
/** D2：页面级导航带高度上限（xs 行 32px）。 */
export const PAGE_NAV_BAND_MAX_PX = 32;
/** D2：composer 块高 / 视口高上限（沿用 ui-baseline ② 口径，1440x900 是绑定档）。 */
export const COMPOSER_MAX_VIEWPORT_RATIO = 0.15;
/** D1：允许截断的叶子元素白名单（每条必须**仍被截断**，否则 stale ⇒ 红）。 */
export const TRUNCATION_ALLOWLIST = Object.freeze([
    {
        tid: "run-checkpoint-slice-ref",
        requireTitle: true,
        why: "run checkpoint 的 slice ref 是 64 字符 sha 串，整串显示无信息增益；带 title 给全文，属有意截断（task-129 现场实测 sw 468 / cw 192）",
    },
]);
/** D1：条件字段（仅在数据就绪时渲染：缺了记 note 不记红；一旦渲染就必须不截断）。 */
export const CONDITIONAL_KEY_FIELDS = Object.freeze(["composer-meta-tokens", "composer-meta-cache"]);
/** D1：关键字段（必须存在且不截断）。 */
export const KEY_FIELDS = Object.freeze([
    "workspace-session-title",
    "message-responder",
    "message-responder-role",
    "tool-card",
    "composer-meta-tokens",
    "composer-meta-cache",
    "composer-model-chip",
    "run-header-run-id",
    "run-header-principal",
    "message-delivery-to",
]);
/** D3：抄送入口的两种形态（满足其一即可）。 */
export const CC_ENTRY_TIDS = Object.freeze(["cc-expand", "cc-expand-empty"]);

// ── 纯判据（可单测 / 可 --selftest，不碰浏览器） ────────────────────────────────

function find(list, predicate) {
    for (let i = 0; i < list.length; i += 1) if (predicate(list[i])) return list[i];
    return null;
}

/**
 * D1 信息密度。
 * @param {{keyFields: Array<{tid: string, missing?: boolean, sw: number, cw: number, title: string|null}>,
 *          truncationHits: Array<{tid: string|null, sw: number, cw: number, title: string|null}>,
 *          allowlist?: typeof TRUNCATION_ALLOWLIST}} input
 */
export function judgeDensity(input) {
    const findings = [];
    const notes = [];
    const allowlist = input.allowlist || TRUNCATION_ALLOWLIST;
    for (const field of input.keyFields) {
        if (field.missing) {
            // 条件字段不渲染 = 没数据可显示，不是「字段被藏了」；但出现了就必须完整。
            if (CONDITIONAL_KEY_FIELDS.indexOf(field.tid) >= 0) {
                notes.push("D1 " + field.tid + " 本轮未渲染（条件字段：仅在 token/缓存用量就绪时出现）");
                continue;
            }
            findings.push("D1 关键字段缺失：" + field.tid + "（页面没有这个字段，等于判据看不见它）");
            continue;
        }
        if (field.sw > field.cw + 1) {
            findings.push(
                "D1 关键字段被截断：" + field.tid + "（scrollWidth " + field.sw + " > clientWidth " + field.cw +
                    "，关键字段必须完整显示；要截断得先进 TRUNCATION_ALLOWLIST 并说明理由）",
            );
        }
    }
    for (const hit of input.truncationHits) {
        const allowed = find(allowlist, (entry) => entry.tid === hit.tid);
        if (!allowed) {
            findings.push(
                "D1 出现未登记的截断：" + String(hit.tid) + "（sw " + hit.sw + " / cw " + hit.cw +
                    "；新增截断必须登记白名单并给出理由，否则等于允许无限截断）",
            );
            continue;
        }
        if (allowed.requireTitle && !hit.title) {
            findings.push("D1 白名单条目 " + hit.tid + " 没有 title 全文（截断且无全文 = 信息丢失）");
        }
    }
    for (const entry of allowlist) {
        const present = find(input.truncationHits, (hit) => hit.tid === entry.tid);
        if (!present) {
            findings.push(
                "D1 白名单 stale：" + entry.tid + " 本轮没有被截断（白名单只在「确实截断」时才有意义；" +
                    "元素改名/尺寸变了就该撤白名单，否则它成了永久免死金牌）",
            );
        }
    }
    return { id: "d1", name: "信息密度", pass: findings.length === 0, findings, notes };
}

/**
 * D2 布局（DSD-1506）。
 * @param {{pageNavBandCount: number, sessionHeaderHeightPx: number|null, composerHeightPx: number|null,
 *          viewportHeightPx: number, secondaryNavCount: number}} input
 */
export function judgeLayout(input) {
    const findings = [];
    if (input.pageNavBandCount !== PAGE_NAV_BAND_COUNT) {
        findings.push(
            "D2 页面级导航带 " + input.pageNavBandCount + " 条（DSD-1506 口径期望 " + PAGE_NAV_BAND_COUNT +
                "；容器页签条属容器内容区不计入。视觉单层若要做，属设计取舍，须另记 D 号）",
        );
    }
    if (input.secondaryNavCount > 0) {
        findings.push("D2 会话页出现 workspace-secondary-nav " + input.secondaryNavCount + " 个（task-118/D-1907 rev7 已移除；挂回来即 2 条带）");
    }
    if (input.sessionHeaderHeightPx === null) {
        findings.push("D2 找不到会话头（workspace-session-title 的 h-8 祖先）—— 判据看不见它");
    } else if (input.sessionHeaderHeightPx > PAGE_NAV_BAND_MAX_PX) {
        findings.push("D2 会话头高 " + input.sessionHeaderHeightPx + "px > " + PAGE_NAV_BAND_MAX_PX + "px");
    }
    if (typeof input.paragraphCount === "number" && input.paragraphCount > 0) {
        findings.push(
            "D2 composer 子树出现 " + input.paragraphCount + " 行可见说明（DSD-1506 ②：说明只允许进 tooltip / sr-only，占行即用户抱怨的那一条）",
        );
    }
    if (input.composerHeightPx === null) {
        findings.push("D2 找不到 composer（chat-composer）");
    } else {
        const ratio = input.composerHeightPx / input.viewportHeightPx;
        if (ratio > COMPOSER_MAX_VIEWPORT_RATIO) {
            findings.push(
                "D2 composer 块高 " + input.composerHeightPx + "px / 视口 " + input.viewportHeightPx + "px = " +
                    (Math.round(ratio * 1000) / 10) + "% > " + COMPOSER_MAX_VIEWPORT_RATIO * 100 + "%",
            );
        }
    }
    return { id: "d2", name: "布局", pass: findings.length === 0, findings };
}

/**
 * D3 可发现性。
 * @param {{composer: {x: number, y: number, w: number, h: number}|null,
 *          entry: {tid: string, x: number, y: number, w: number, h: number}|null,
 *          viewportWidthPx: number}} input
 */
export function judgeDiscoverability(input) {
    const findings = [];
    if (!input.composer) {
        findings.push("D3 找不到 composer，无法判「入口在首屏内」");
        return { id: "d3", name: "可发现性", pass: false, findings };
    }
    if (!input.entry) {
        findings.push("D3 首屏没有抄送入口（cc-expand / cc-expand-empty 都不在；入口不许静默消失，空候选也要常驻禁用入口）");
        return { id: "d3", name: "可发现性", pass: false, findings };
    }
    if (input.entry.w <= 0 || input.entry.h <= 0) {
        findings.push("D3 抄送入口退化成零尺寸（" + input.entry.w + "x" + input.entry.h + "）");
    }
    if (input.entry.x + input.entry.w > input.viewportWidthPx + 1) {
        findings.push(
            "D3 抄送入口右边界 " + Math.round(input.entry.x + input.entry.w) + " 越出视口 " + input.viewportWidthPx,
        );
    }
    const entryBottom = input.entry.y + input.entry.h;
    const composerBottom = input.composer.y + input.composer.h;
    if (entryBottom > composerBottom + 1) {
        findings.push(
            "D3 抄送入口底边 " + Math.round(entryBottom) + " 越过 composer 底边 " + Math.round(composerBottom) + "（首屏被裁）",
        );
    }
    if (input.entry.y < input.composer.y - 1) {
        findings.push("D3 抄送入口顶边 " + Math.round(input.entry.y) + " 在 composer 之上（不在输入区内，用户找不到它）");
    }
    return { id: "d3", name: "可发现性", pass: findings.length === 0, findings };
}

/**
 * D4 焦点一致性。
 * @param {{visibleRingCount: number, textareaOutlineStyle: string, textareaShadow: string,
 *          containerBorderPx: number, ringToken: string, primaryToken: string}} input
 */
export function judgeFocus(input) {
    const findings = [];
    const breaklines = [];
    if (input.visibleRingCount !== 1) {
        findings.push(
            "D4 composer 子树可见焦点指示 " + input.visibleRingCount + " 处（期望 1；>1 是双指示，0 是焦点不可见）",
        );
    }
    if (input.textareaOutlineStyle !== "none") {
        findings.push("D4 textarea 自绘 outline（outlineStyle " + input.textareaOutlineStyle + "；焦点指示只由容器画）");
    }
    const strippedShadow = String(input.textareaShadow).replace(/rgba\(\s*0,\s*0,\s*0,\s*0\s*\)/g, "");
    const shadowVisible = Boolean(strippedShadow) && strippedShadow !== "none" && /oklab|oklch|rgb/.test(strippedShadow);
    if (shadowVisible) {
        findings.push("D4 textarea 带可见 box-shadow：" + String(input.textareaShadow).slice(0, 120));
    }
    if (input.containerBorderPx > 0.5) {
        findings.push("D4 composer 容器同时带 " + input.containerBorderPx + "px 边框（ring 之外再加边框 = 观感变粗）");
    }
    if (!input.ringToken || !input.primaryToken) {
        findings.push("D4 --ring / --primary 读不到值（ring " + JSON.stringify(input.ringToken) + " / primary " + JSON.stringify(input.primaryToken) + "）");
    } else if (input.ringToken === input.primaryToken) {
        breaklines.push(
            "D4B2（report-only）--ring 与 --primary 同值（" + input.ringToken + "）：DSD-1462 已裁定该状态成立，" +
                "焦点环=近黑 primary，可辨性由 ring 位移/厚度等几何承担；token 变更仍归影响面评估，本脚本只报不改",
        );
    }
    return { id: "d4", name: "焦点一致性", pass: findings.length === 0, findings, breaklines };
}

export function judgeAll(reading) {
    return [
        judgeDensity({ keyFields: reading.keyFields, truncationHits: reading.truncationHits }),
        judgeLayout({
            pageNavBandCount: reading.layout.pageNavBandCount,
            sessionHeaderHeightPx: reading.layout.sessionHeaderHeightPx,
            composerHeightPx: reading.layout.composerHeightPx,
            viewportHeightPx: reading.layout.viewportHeightPx,
            secondaryNavCount: reading.layout.secondaryNavCount,
            paragraphCount: reading.counts ? reading.counts.paragraphs : null,
        }),
        judgeDiscoverability({
            composer: reading.layout.composer,
            entry: reading.discoverability.entry,
            viewportWidthPx: reading.discoverability.viewportWidthPx,
        }),
        judgeFocus({
            visibleRingCount: reading.focus.visibleRingCount,
            textareaOutlineStyle: reading.focus.textareaOutlineStyle,
            textareaShadow: reading.focus.textareaShadow,
            containerBorderPx: reading.focus.containerBorderPx,
            ringToken: reading.focus.ringToken,
            primaryToken: reading.focus.primaryToken,
        }),
    ];
}

// ── 自检（无栈可跑：验判据逻辑本身，正例 + 反例） ─────────────────────────────

function baseReading() {
    return {
        keyFields: KEY_FIELDS.map((tid) => ({ tid, sw: 120, cw: 120, title: null })),
        truncationHits: [{ tid: "run-checkpoint-slice-ref", sw: 468, cw: 192, title: "sha256:0123…" }],
        layout: {
            pageNavBandCount: 1,
            sessionHeaderHeightPx: 32,
            composerHeightPx: 133,
            viewportHeightPx: 900,
            secondaryNavCount: 0,
            composer: { x: 392, y: 740, w: 1006, h: 133 },
        },
        counts: { paragraphs: 0 },
        discoverability: {
            entry: { tid: "cc-expand", x: 1358, y: 753, w: 56, h: 23 },
            viewportWidthPx: 1440,
        },
        focus: {
            visibleRingCount: 1,
            textareaOutlineStyle: "none",
            textareaShadow: "none",
            containerBorderPx: 0,
            ringToken: "oklch(0.708 0 0)",
            primaryToken: "oklch(0.205 0 0)",
        },
    };
}

export function selftest() {
    const results = [];

    function check(name, expectedPass, mutator) {
        const reading = baseReading();
        if (mutator) mutator(reading);
        const dims = judgeAll(reading);
        const failing = dims.filter((dim) => dim.pass !== true);
        const pass = expectedPass ? failing.length === 0 : failing.length > 0;
        results.push({
            name,
            ok: pass,
            detail: dims.map((dim) => dim.id + "=" + (dim.pass ? "PASS" : "FAIL(" + dim.findings.length + ")")).join(" "),
            findings: dims.flatMap((dim) => dim.findings.map((f) => dim.id + ": " + f)),
        });
    }

    // 正例：干净读数四维全过。
    check("clean reading passes all four dimensions", true, null);

    // D1 正例锚点：白名单条目仍被截断（若它不截断 ⇒ 下面 stale 用例必须红）。
    check("density: key field truncated -> red", false, (r) => {
        r.keyFields[0].sw = 200;
    });
    check("density: key field missing -> red", false, (r) => {
        r.keyFields[1].missing = true;
    });
    check("density: conditional field missing -> note, stays green", true, (r) => {
        r.keyFields[4].missing = true;
    });
    check("density: conditional field present but truncated -> red", false, (r) => {
        r.keyFields[4].sw = 300;
    });
    check("density: unregistered truncation -> red", false, (r) => {
        r.truncationHits.push({ tid: "message-responder", sw: 200, cw: 100, title: null });
    });
    check("density: allowlisted truncation without title -> red", false, (r) => {
        r.truncationHits[0].title = null;
    });
    check("density: allowlist stale (no longer truncated) -> red", false, (r) => {
        r.truncationHits = [];
    });
    check("density: unknown tid inside allowlist slot does not pass", false, (r) => {
        r.truncationHits.push({ tid: null, sw: 300, cw: 100, title: null });
    });

    // D2：三条可红 + 一条反例锚点（secondary-nav 挂回来）。
    check("layout: two page nav bands -> red", false, (r) => {
        r.layout.pageNavBandCount = 2;
    });
    check("layout: secondary nav present on session page -> red", false, (r) => {
        r.layout.secondaryNavCount = 1;
    });
    check("layout: session header taller than 32px -> red", false, (r) => {
        r.layout.sessionHeaderHeightPx = 64;
    });
    check("layout: composer ratio above 15% -> red", false, (r) => {
        r.layout.composerHeightPx = 140;
    });
    check("layout: composer exactly at 15% passes (boundary)", true, (r) => {
        r.layout.composerHeightPx = 135;
    });
    check("layout: composer hint paragraph occupies a line -> red", false, (r) => {
        r.counts.paragraphs = 1;
    });
    check("layout: session header missing -> red", false, (r) => {
        r.layout.sessionHeaderHeightPx = null;
    });

    // D3：入口退化 / 越界 / 消失。
    check("discoverability: zero-size entry -> red", false, (r) => {
        r.discoverability.entry = { tid: "cc-expand", x: 1358, y: 753, w: 0, h: 0 };
    });
    check("discoverability: entry below composer bottom -> red", false, (r) => {
        r.discoverability.entry = { tid: "cc-expand", x: 1358, y: 860, w: 56, h: 23 };
    });
    check("discoverability: entry missing -> red", false, (r) => {
        r.discoverability.entry = null;
    });
    check("discoverability: entry beyond viewport -> red", false, (r) => {
        r.discoverability.entry = { tid: "cc-expand", x: 1410, y: 753, w: 56, h: 23 };
    });
    check("discoverability: empty-state entry counts as entry", true, (r) => {
        r.discoverability.entry = { tid: "cc-expand-empty", x: 1358, y: 753, w: 56, h: 23 };
    });

    // D4：双指示 / textarea 自绘 / 边框 / token 同值断线。
    check("focus: two indicators -> red", false, (r) => {
        r.focus.visibleRingCount = 2;
    });
    check("focus: textarea draws its own outline -> red", false, (r) => {
        r.focus.textareaOutlineStyle = "solid";
    });
    check("focus: textarea has visible shadow -> red", false, (r) => {
        r.focus.textareaShadow = "oklab(0.205 0 0 / 0.5) 0px 0px 0px 2px";
    });
    check("focus: transparent shadow string is not counted", true, (r) => {
        r.focus.textareaShadow = "rgba(0, 0, 0, 0) 0px 0px 0px 2px";
    });
    check("focus: container border adds width -> red", false, (r) => {
        r.focus.containerBorderPx = 1;
    });
    check("focus: ring token missing -> red", false, (r) => {
        r.focus.ringToken = "";
    });
    check("focus: ring differs from primary -> clean", true, (r) => {
        r.focus.ringToken = "oklch(0.708 0 0)";
    });

    // D4B2 断线：--ring === --primary 必须被报出来，但**不阻断** D4 的 pass（token 归 task-131）。
    {
        const reading = baseReading();
        reading.focus.ringToken = reading.focus.primaryToken;
        const dims = judgeAll(reading);
        const d4 = dims[3];
        const breakline = (d4.breaklines || []).find((line) => line.indexOf("D4B2") >= 0);
        results.push({
            name: "focus: ring equals primary -> breakline reported, pass kept",
            ok: Boolean(breakline) && d4.pass === true,
            detail: "d4 pass=" + d4.pass + " breaklines=" + (d4.breaklines || []).length,
            findings: [],
        });
    }

    const failed = results.filter((row) => !row.ok);
    for (const row of results) {
        console.log((row.ok ? "PASS  " : "FAIL  ") + row.name + "  [" + row.detail + "]");
        if (!row.ok) for (const finding of row.findings) console.log("      finding: " + finding);
    }
    console.log("");
    console.log("[selftest] " + (results.length - failed.length) + "/" + results.length + " cases as expected");
    if (failed.length > 0) {
        console.log("[selftest] 判据逻辑本身坏了 ⇒ exit 2（不许把自检失败当绿）");
        return EXIT.USAGE;
    }
    console.log("[selftest] OK：四维判据的正例与反例都按设计判定");
    return EXIT.OK;
}

// ── 栈口径与运行环境 ────────────────────────────────────────────────────────

export function parseArgs(argv) {
    const options = {
        json: false,
        enforce: false,
        selftest: false,
        help: false,
        stack: process.env.XIHE_STACK_ID || "2",
        baseUrl: null,
        session: null,
        workspace: null,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--json") options.json = true;
        else if (arg === "--enforce") options.enforce = true;
        else if (arg === "--selftest") options.selftest = true;
        else if (arg === "--help" || arg === "-h") options.help = true;
        else if (arg === "--stack") {
            i += 1;
            options.stack = argv[i];
        } else if (arg === "--base-url") {
            i += 1;
            options.baseUrl = argv[i];
        } else if (arg === "--session") {
            i += 1;
            options.session = argv[i];
        } else if (arg === "--workspace") {
            i += 1;
            options.workspace = argv[i];
        } else {
            throw new Error("E_USAGE: 未知参数 " + arg);
        }
    }
    return options;
}

export function readStackStatus(stackId) {
    const stdout = execFileSync(process.execPath, [join(A03, "packages", "xhkit", "src", "dev-stack.mts"), "status", "--stack", String(stackId), "--json"], {
        cwd: A03,
        encoding: "utf8",
        maxBuffer: 32 * 1024 * 1024,
    });
    return JSON.parse(stdout);
}

export function stackCaliber(status, stackId) {
    const services = Array.isArray(status.services) ? status.services : [];
    const ui = find(services, (service) => service.service === "ui");
    const cpBuild = status.cpBuild || {};
    return {
        stackId: String(stackId),
        verdict: status.verdict,
        ok: status.ok === true,
        uiPort: ui ? ui.port : null,
        uiReady: Boolean(ui && ui.ready),
        runningCommit: cpBuild.runningCommit || null,
        headCommit: cpBuild.headCommit || null,
        behind: typeof cpBuild.behind === "number" ? cpBuild.behind : null,
        stale: cpBuild.stale === true,
        dirty: cpBuild.dirty === true,
        builtAt: cpBuild.builtAt || null,
    };
}

export function loadChromium() {
    const requireFromUi = createRequire(join(A03, "packages", "ui", "package.json"));
    const playwright = requireFromUi("@playwright/test");
    if (!playwright || !playwright.chromium) throw new Error("E_ENV: @playwright/test 里没有 chromium（依赖缺失或版本不符）");
    return playwright.chromium;
}

export function readAdminPassword(status) {
    const fromStatus = status && status.devAdmin && status.devAdmin.persistedPath ? status.devAdmin.persistedPath : null;
    const candidates = [];
    if (fromStatus) candidates.push(resolve(A03, fromStatus));
    candidates.push(join(A03, ".local", "dev", "admin-password"));
    for (const candidate of candidates) {
        if (existsSync(candidate)) {
            const text = readFileSync(candidate, "utf8").trim();
            if (text) return { password: text, file: candidate };
        }
    }
    throw new Error("E_ENV: 读不到 dev admin 密码（试过 " + candidates.join(" | ") + "）");
}

// ── 真栈采集 ────────────────────────────────────────────────────────────────

async function login(page, admin, baseUrl) {
    await page.goto(baseUrl + "/login", { waitUntil: "domcontentloaded" });
    await page.waitForSelector("#identifier", { timeout: 30000 });
    await page.fill("#identifier", admin.user || "admin@xihe.local");
    await page.fill("#password", admin.password);
    const loginResponse = page.waitForResponse(
        (response) => response.url().includes("/api/v1/auth/login") && response.request().method() === "POST",
        { timeout: 60000 },
    );
    await page.click('button[type="submit"]');
    const response = await loginResponse;
    if (!response.ok()) throw new Error("E_ENV: 登录失败 HTTP " + response.status());
    await page.waitForFunction(() => Boolean(window.localStorage.getItem("xihe-token")), null, { timeout: 30000 });
}

async function listSessionCandidates(page) {
    return page.evaluate(async () => {
        const token = window.localStorage.getItem("xihe-token");
        const response = await fetch("/api/v1/sessions", { headers: { Authorization: "Bearer " + token } });
        if (!response.ok) return { status: response.status, sessions: [] };
        const body = await response.json();
        const sessions = body.sessions || body.items || body || [];
        return { status: response.status, sessions };
    });
}

async function openSession(page, baseUrl, candidate, options) {
    const workspaceId = options.workspace || candidate.workspaceId || candidate.workspace_id;
    const sessionId = options.session || candidate.id;
    const url = baseUrl + "/workspace/" + workspaceId + "/session/" + sessionId;
    await page.goto(url, { waitUntil: "domcontentloaded" });
    await page.waitForSelector('[data-testid="chat-composer"]', { timeout: 60000 });
    // composer 出现 ≠ 内容渲染完；消息行/会话头晚于它挂载，量之前必须等到其中之一。
    await page
        .waitForFunction(
            () =>
                document.querySelectorAll('[data-testid="message-item"]').length > 0 ||
                Boolean(document.querySelector('[data-testid="workspace-session-title"]')),
            null,
            { timeout: 20000 },
        )
        .catch(() => {});
    await page.waitForTimeout(300);
    return { workspaceId, sessionId, url };
}

async function sessionRichness(page) {
    return page.evaluate(() => {
        const count = (tid) => document.querySelectorAll('[data-testid="' + tid + '"]').length;
        const toolCards = count("tool-card");
        const runHeaders = count("run-header-run-id");
        const messageItems = count("message-item");
        const responders = count("message-responder");
        const hasTitle = Boolean(document.querySelector('[data-testid="workspace-session-title"]'));
        return {
            responders,
            toolCards,
            runHeaders,
            messageItems,
            hasTitle,
            score: responders + toolCards * 2 + runHeaders * 2 + messageItems + (hasTitle ? 1 : 0),
        };
    });
}

async function measureLayout(page) {
    return page.evaluate(() => {
        const rect = (el) => {
            if (!el) return null;
            const box = el.getBoundingClientRect();
            return { x: box.x, y: box.y, w: box.width, h: box.height };
        };
        const visible = (el) => {
            if (!el) return false;
            const box = el.getBoundingClientRect();
            const style = window.getComputedStyle(el);
            return box.width > 0 && box.height > 0 && style.visibility !== "hidden" && style.display !== "none";
        };
        const one = (tid) => {
            const all = Array.from(document.querySelectorAll('[data-testid="' + tid + '"]'));
            for (const el of all) if (visible(el)) return el;
            return null;
        };
        const count = (tid) => document.querySelectorAll('[data-testid="' + tid + '"]').length;

        // D2：会话头 = workspace-session-title 最近的 .h-8 祖先（tailwind 编译后就是 h-8 这个类名）。
        const title = one("workspace-session-title");
        let header = null;
        const headerSeeds = [title, one("workspace-event-status"), one("session-sandbox-enforcement")].filter(Boolean);
        for (const seed of headerSeeds) {
            let node = seed.parentElement || seed;
            while (node && node !== document.body) {
                if (node.classList.contains("h-8")) {
                    header = node;
                    break;
                }
                node = node.parentElement;
            }
            if (header) break;
        }
        const composer = visible(document.querySelector('[data-testid="chat-composer"]'))
            ? document.querySelector('[data-testid="chat-composer"]')
            : null;

        // D3：抄送入口（两种形态取可见的那个）。
        let entry = null;
        for (const tid of ["cc-expand", "cc-expand-empty"]) {
            const el = one(tid);
            if (el) {
                entry = { tid: tid, rect: rect(el) };
                break;
            }
        }

        // D1：**聊天列内**被截断的叶子元素。范围 = 消息滚动容器 + composer 块；
        // 容器页签条属容器 chrome（DSD-1506 口径下不算页面级信息密度），不纳入 —— 否则它的
        // 有意省略号会把判据淹掉，等于让判据永远红（噪声型恒红与恒绿一样没用）。
        const firstMessage = document.querySelector('[data-testid="message-item"]');
        let scroller = null;
        if (firstMessage) {
            let node = firstMessage.parentElement;
            while (node && node !== document.body) {
                const style = window.getComputedStyle(node);
                if ((style.overflowY === "auto" || style.overflowY === "scroll") && node.scrollHeight > node.clientHeight) {
                    scroller = node;
                    break;
                }
                node = node.parentElement;
            }
        }
        const scopes = [scroller, composer].filter(Boolean);
        const d1Scope = (scroller ? "scroller" : "no-scroller") + "+" + (composer ? "composer" : "no-composer");
        const truncationHits = [];
        const nodes = [];
        for (const scope of scopes) for (const el of scope.querySelectorAll("*")) nodes.push(el);
        for (const el of nodes) {
            if (el.children.length > 0) continue;
            const text = (el.textContent || "").trim();
            if (!text) continue;
            if (!visible(el)) continue;
            if (el.scrollWidth <= el.clientWidth + 1) continue;
            const style = window.getComputedStyle(el);
            // sr-only 之类 1px 宽元素不是「文本被截断」，是无障碍隐藏；只认真正按 ellipsis/hidden 裁的文本。
            if (el.clientWidth < 8) continue;
            if (String(el.className).includes("sr-only")) continue;
            if (style.textOverflow !== "ellipsis" && style.overflow !== "hidden" && style.overflowX !== "hidden") continue;
            let tid = el.getAttribute("data-testid");
            let node = el;
            while (!tid && node && node !== document.body) {
                node = node.parentElement;
                if (node) tid = node.getAttribute("data-testid");
            }
            truncationHits.push({
                tid: tid,
                tag: el.tagName.toLowerCase(),
                cls: String(el.className).slice(0, 120),
                sw: el.scrollWidth,
                cw: el.clientWidth,
                title: el.getAttribute("title"),
                sample: text.slice(0, 60),
            });
        }

        const keyFieldTids = [
            "workspace-session-title",
            "message-responder",
            "message-responder-role",
            "tool-card",
            "composer-meta-tokens",
            "composer-meta-cache",
            "composer-model-chip",
            "run-header-run-id",
            "run-header-principal",
            "message-delivery-to",
        ];
        const keyFields = keyFieldTids.map((tid) => {
            const el = one(tid);
            if (!el) return { tid: tid, missing: true, sw: 0, cw: 0, title: null };
            return {
                tid: tid,
                missing: false,
                sw: el.scrollWidth,
                cw: el.clientWidth,
                title: el.getAttribute("title"),
            };
        });

        const rootStyle = window.getComputedStyle(document.documentElement);
        const textarea = document.querySelector('[data-testid="chat-input"]');
        let container = null;
        if (textarea) {
            let node = textarea.parentElement;
            while (node && node !== document.body) {
                if (String(node.className).includes("ring-1")) {
                    container = node;
                    break;
                }
                node = node.parentElement;
            }
            if (!container) container = textarea.parentElement;
        }
        const textareaStyle = textarea ? window.getComputedStyle(textarea) : null;
        const containerStyle = container ? window.getComputedStyle(container) : null;

        return {
            layout: {
                pageNavBandCount: (count("workspace-secondary-nav") > 0 ? 1 : 0) + (header ? 1 : 0),
                sessionHeaderHeightPx: header ? header.getBoundingClientRect().height : null,
                sessionHeaderText: title ? (title.textContent || "").trim() : null,
                composerHeightPx: composer ? composer.getBoundingClientRect().height : null,
                viewportHeightPx: window.innerHeight,
                viewportWidthPx: window.innerWidth,
                secondaryNavCount: count("workspace-secondary-nav"),
                containerTabCount: document.querySelectorAll('[data-testid^="workspace-container-tab"]').length,
                composer: composer ? rect(composer) : null,
            },
            discoverability: {
                entry: entry ? { tid: entry.tid, x: entry.rect.x, y: entry.rect.y, w: entry.rect.w, h: entry.rect.h } : null,
                viewportWidthPx: window.innerWidth,
                composerBottomPx: composer ? composer.getBoundingClientRect().bottom : null,
            },
            truncationHits: truncationHits,
            d1Scope: d1Scope,
            keyFields: keyFields,
            focusBase: {
                textareaOutlineStyle: textareaStyle ? textareaStyle.outlineStyle : null,
                textareaShadow: textareaStyle ? textareaStyle.boxShadow : null,
                containerBorderPx: containerStyle ? parseFloat(containerStyle.borderTopWidth) : null,
                containerBoxShadow: containerStyle ? containerStyle.boxShadow : null,
                ringToken: (rootStyle.getPropertyValue("--ring") || "").trim(),
                primaryToken: (rootStyle.getPropertyValue("--primary") || "").trim(),
            },
            counts: {
                messageItems: count("message-item"),
                toolCards: count("tool-card"),
                paragraphs: composer ? composer.querySelectorAll("p").length : null,
            },
        };
    });
}

async function measureFocus(page) {
    await page.click('[data-testid="chat-input"]');
    await page.waitForTimeout(220);
    return page.evaluate(() => {
        const composer = document.querySelector('[data-testid="chat-composer"]');
        const textarea = document.querySelector('[data-testid="chat-input"]');
        if (!composer || !textarea) return { visibleRingCount: null, indicators: [], activeTestId: null };
        // 只认「真正的焦点环」：颜色 alpha > 0、blur 0、spread > 0、偏移 0 的阴影层。
        // 否则 tailwind 的 shadow-xs（rgba(0,0,0,0.05) 0 1px 2px 0）和全透明占位层都会被数成「指示」。
        const splitLayers = (shadow) => {
            const layers = [];
            let depth = 0;
            let current = "";
            for (const ch of shadow) {
                if (ch === "(") depth += 1;
                if (ch === ")") depth -= 1;
                if (ch === "," && depth === 0) {
                    layers.push(current.trim());
                    current = "";
                } else {
                    current += ch;
                }
            }
            if (current.trim()) layers.push(current.trim());
            return layers;
        };
        const countRingLayers = (shadow) => {
            if (!shadow || shadow === "none") return 0;
            let count = 0;
            for (const layer of splitLayers(shadow)) {
                const parts = layer.match(/-?[\d.]+px/g) || [];
                if (parts.length < 4) continue;
                const nums = parts.slice(-4).map((value) => parseFloat(value));
                const offsetX = nums[0];
                const offsetY = nums[1];
                const blur = nums[2];
                const spread = nums[3];
                if (blur !== 0 || spread <= 0 || offsetX !== 0 || offsetY !== 0) continue;
                const alphaMatch = layer.match(/\/\s*([\d.]+)\s*\)/) || layer.match(/rgba?\([^)]*,\s*([\d.]+)\s*\)/);
                const alpha = alphaMatch ? parseFloat(alphaMatch[1]) : 1;
                if (alpha <= 0.01) continue;
                count += 1;
            }
            return count;
        };
        const indicators = [];
        const nodes = composer.querySelectorAll("*");
        for (const el of nodes) {
            const style = window.getComputedStyle(el);
            const box = el.getBoundingClientRect();
            if (box.width <= 0 || box.height <= 0) continue;
            const rings = countRingLayers(String(style.boxShadow || ""));
            const outlineVisible = style.outlineStyle !== "none" && parseFloat(style.outlineWidth) > 0;
            if (rings > 0 || outlineVisible) {
                indicators.push({
                    tag: el.tagName.toLowerCase(),
                    testid: el.getAttribute("data-testid"),
                    cls: String(el.className).slice(0, 90),
                    rings: rings,
                    outlineStyle: style.outlineStyle,
                    outlineWidth: style.outlineWidth,
                    shadow: String(style.boxShadow || "").slice(0, 160),
                    isTextarea: el === textarea,
                });
            }
        }
        const active = document.activeElement;
        return {
            paragraphCount: composer.querySelectorAll("p").length,
            visibleRingCount: indicators.reduce((sum, row) => sum + Math.max(row.rings, row.outlineStyle !== "none" ? 1 : 0), 0),
            indicatorCount: indicators.length,
            indicators: indicators,
            activeTestId: active ? active.getAttribute("data-testid") : null,
            textareaOutlineStyle: window.getComputedStyle(textarea).outlineStyle,
            textareaShadow: window.getComputedStyle(textarea).boxShadow,
        };
    });
}

async function probeTooltip(page) {
    // DSD-1506 ②：tooltip 键盘可达按放宽口径测 —— 任意一个带可见文案的 tooltip，
    // 焦点进入触发元素后挂载即可，不必是空态那个；取不到就记 blind（不许把没量到写成绿）。
    const candidates = await page.evaluate(() => {
        const visible = (el) => {
            const box = el.getBoundingClientRect();
            const style = window.getComputedStyle(el);
            return box.width > 0 && box.height > 0 && style.visibility !== "hidden" && style.display !== "none";
        };
        const composer = document.querySelector('[data-testid="chat-composer"]');
        const seen = [];
        const push = (el) => {
            const tid = el.getAttribute("data-testid");
            if (tid && seen.indexOf(tid) < 0 && visible(el)) seen.push(tid);
        };
        if (composer) for (const el of composer.querySelectorAll("[data-testid]")) push(el);
        for (const tid of ["cc-expand", "cc-expand-empty", "session-sandbox-enforcement", "workspace-event-status"]) {
            const el = document.querySelector('[data-testid="' + tid + '"]');
            if (el) push(el);
        }
        return seen.slice(0, 10);
    });
    const attempts = [];
    const probes = ["focus", "hover"];
    for (const tid of candidates) {
        const handle = page.locator('[data-testid="' + tid + '"]').first();
        if ((await handle.count()) === 0) continue;
        for (const mode of probes) {
            try {
                if (mode === "focus") await handle.focus({ timeout: 4000 });
                else await handle.hover({ timeout: 4000 });
            } catch (error) {
                attempts.push(tid + ":" + mode + "=error");
                continue;
            }
            await page.waitForTimeout(mode === "focus" ? 1100 : 900);
            const tooltip = page.locator('[role="tooltip"]:visible').first();
            const count = await page.locator('[role="tooltip"]:visible').count();
            if (count > 0) {
                const text = await tooltip.innerText().catch(() => "");
                return {
                    seen: true,
                    trigger: tid,
                    mode: mode,
                    tooltipCount: count,
                    text: String(text).replace(/\s+/g, " ").trim().slice(0, 140),
                    attempts: attempts,
                };
            }
            attempts.push(tid + ":" + mode + "=no-tooltip");
            await page.keyboard.press("Escape").catch(() => {});
            await page.waitForTimeout(120);
        }
        if (attempts.length >= 12) break;
    }
    return { seen: false, trigger: null, mode: null, tooltipCount: 0, text: "", attempts: attempts };
}

function printReport(report, options) {
    const caliber = report.caliber;
    console.log("[ui-four-dimensions] 栈口径：stack " + caliber.stackId + " | verdict " + caliber.verdict + " | ui " + caliber.uiPort + " ready=" + caliber.uiReady);
    console.log(
        "[ui-four-dimensions] 构建口径：running " + String(caliber.runningCommit).slice(0, 9) + " | head " +
            String(caliber.headCommit).slice(0, 9) + " | behind " + caliber.behind + " | stale " + caliber.stale +
            " | dirty " + caliber.dirty + " ⇒ " + (caliber.dirty ? "**读数只作参考（构建树 ≠ HEAD）**" : "读数可作基线"),
    );
    console.log("[ui-four-dimensions] 会话：" + report.target.url + "（" + report.target.workspaceId + " / " + report.target.sessionId + "）");
    console.log("");
    for (const dim of report.dimensions) {
        console.log((dim.pass ? "PASS " : "FAIL ") + dim.id.toUpperCase() + " " + dim.name + (dim.pass ? "" : " —— " + dim.findings.length + " 条红点"));
        for (const finding of dim.findings) console.log("      - " + finding);
        for (const line of dim.notes || []) console.log("      附注：" + line);
        for (const line of dim.breaklines || []) console.log("      断线（report-only，不阻断）：" + line);
    }
    console.log("");
    console.log("[ui-four-dimensions] 附读数：");
    console.log("  D2 顶栏：页面级导航带 " + report.reading.layout.pageNavBandCount + " 条 | 会话头 " + report.reading.layout.sessionHeaderHeightPx + "px | secondaryNav " + report.reading.layout.secondaryNavCount + " | 容器页签 " + report.reading.layout.containerTabCount + " 个（不计入）");
    console.log("  D2 composer：" + report.reading.layout.composerHeightPx + "px / 视口 " + report.reading.layout.viewportHeightPx + "px = " + (Math.round((report.reading.layout.composerHeightPx / report.reading.layout.viewportHeightPx) * 1000) / 10) + "% | composer 子树可见 <p> " + report.reading.counts.paragraphs + " 个");
    console.log("  D3 抄送入口：" + JSON.stringify(report.reading.discoverability.entry));
    console.log("  D1 扫描范围：" + String(report.reading.d1Scope) + " | 截断命中：" + (report.reading.truncationHits.length === 0 ? "无" : report.reading.truncationHits.map((hit) => (hit.tid || hit.tag) + "(" + hit.sw + "/" + hit.cw + ")").join(" ")));
    console.log("  D4 焦点：可见指示 " + report.focus.visibleRingCount + " 处（元素 " + report.focus.indicatorCount + " 个）| textarea outline " + report.focus.textareaOutlineStyle + " | --ring " + report.reading.focusBase.ringToken + " | --primary " + report.reading.focusBase.primaryToken);
    console.log(
        "  D2 tooltip 键盘可达（放宽口径，DSD-1506 ②）：" +
            (report.tooltip.seen
                ? "命中 " + report.tooltip.trigger + " / " + report.tooltip.mode + " tooltip=" + JSON.stringify(report.tooltip.text) +
                  "（尝试 " + report.tooltip.attempts.length + " 次）"
                : "blind（尝试 " + report.tooltip.attempts.length + " 次仍无可见 tooltip：[" + report.tooltip.attempts.join(", ") + "]）"),
    );
    console.log("");
    const red = report.dimensions.filter((dim) => !dim.pass).length;
    if (options.enforce) {
        console.log("[ui-four-dimensions] enforce：红维 " + red + " / 4 ⇒ " + (red === 0 ? "exit 0" : "exit 1"));
        return red === 0 ? EXIT.OK : EXIT.RED;
    }
    console.log("[ui-four-dimensions] report-only：红维 " + red + " / 4（不阻断；--enforce 才 exit 1）");
    return EXIT.OK;
}

async function collect(options) {
    const status = readStackStatus(options.stack);
    const caliber = stackCaliber(status, options.stack);
    if (!caliber.ok || !caliber.uiReady) {
        throw new Error("E_ENV: 栈 " + options.stack + " 未就绪（verdict " + caliber.verdict + " / ui ready " + caliber.uiReady + "）—— 先 dev-stack.mjs start --stack " + options.stack);
    }
    const baseUrl = options.baseUrl || "http://127.0.0.1:" + caliber.uiPort;
    const admin = readAdminPassword(status);
    const chromium = loadChromium();
    const browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, locale: "zh-CN" });
    const page = await context.newPage();
    const pageErrors = [];
    page.on("pageerror", (error) => pageErrors.push(String(error && error.message ? error.message : error)));
    try {
        await login(page, { user: status.devAdmin ? status.devAdmin.user : "admin@xihe.local", password: admin.password }, baseUrl);
        const listed = await listSessionCandidates(page);
        const candidates = (listed.sessions || []).filter((row) => row && (options.session || row.workspaceId || row.workspace_id));
        if (candidates.length === 0) throw new Error("E_ENV: 栈里没有带 workspaceId 的会话可测（GET /api/v1/sessions status " + listed.status + "）");
        let chosen = null;
        let richest = null;
        let triedCandidateCount = 0;
        const scan = [];
        for (const candidate of candidates) {
            triedCandidateCount += 1;
            const target = await openSession(page, baseUrl, candidate, options);
            const richness = await sessionRichness(page);
            // 「最富」必须同时具备会话头与消息行：缺会话头的页面量不出 D2，缺消息行量不出 D1；
            // 再富一层（带 responder / tool-card）才量得出 D1 的关键字段，命中即早停。
            const usable = richness.hasTitle && richness.messageItems > 0;
            scan.push({
                sessionId: target.sessionId,
                score: richness.score,
                messageItems: richness.messageItems,
                toolCards: richness.toolCards,
                responders: richness.responders,
                hasTitle: richness.hasTitle,
                usable: usable,
            });
            if (usable && (!chosen || richness.score > chosen.richness.score)) chosen = { target, richness };
            if (!richest || richness.score > richest.score) richest = { target, richness };
            // 不早停：候选页面状态差异大，早停会让读数随列表顺序漂（同一栈两次跑出不同红点 = 判据不可信）。
        }
        if (!chosen) chosen = richest;
        if (!chosen) throw new Error("E_ENV: 没能打开任何会话");
        const reading = await measureLayout(page);
        const focus = await measureFocus(page);
        const tooltip = await probeTooltip(page);
        const merged = Object.assign({}, reading, {
            focus: {
                paragraphsAfterFocus: focus.paragraphCount,
                visibleRingCount: focus.indicatorCount,
                textareaOutlineStyle: focus.textareaOutlineStyle,
                textareaShadow: focus.textareaShadow,
                containerBorderPx: reading.focusBase.containerBorderPx,
                ringToken: reading.focusBase.ringToken,
                primaryToken: reading.focusBase.primaryToken,
            },
        });
        const report = {
            caliber: caliber,
            baseUrl: baseUrl,
            target: { url: chosen.target.url, workspaceId: chosen.target.workspaceId, sessionId: chosen.target.sessionId },
            richness: chosen.richness,
            triedCandidateCount: triedCandidateCount,
            scan: scan,
            reading: merged,
            focus: focus,
            tooltip: tooltip,
            pageErrors: pageErrors,
            dimensions: judgeAll(merged),
            dataSparse: chosen.richness.score < 4,
        };
        return report;
    } finally {
        await context.close();
        await browser.close();
    }
}

const USAGE = [
    "用法：node internal/A03-xihe/scripts/check-ui-four-dimensions.mjs [--json] [--enforce] [--selftest]",
    "      [--stack N] [--base-url URL] [--session ID] [--workspace ID]",
    "判据：D1 信息密度（截断白名单 + 关键字段） / D2 布局（页面级导航带 1 条 + composer <=15%）",
    "      / D3 可发现性（抄送入口首屏 rect） / D4 焦点一致性（单指示 + --ring === --primary 记 report-only 断线）",
].join("\n");

async function main(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error(String(error.message || error));
        console.error(USAGE);
        return EXIT.USAGE;
    }
    if (options.help) {
        console.log(USAGE);
        return EXIT.OK;
    }
    if (options.selftest) return selftest();
    try {
        const report = await collect(options);
        if (options.json) {
            console.log(JSON.stringify(report, null, 2));
            const red = report.dimensions.filter((dim) => !dim.pass).length;
            return options.enforce && red > 0 ? EXIT.RED : EXIT.OK;
        }
        return printReport(report, options);
    } catch (error) {
        console.error("[ui-four-dimensions] " + String(error && error.message ? error.message : error));
        return EXIT.USAGE;
    }
}

const invokedDirectly = process.argv[1] ? resolve(process.argv[1]) === fileURLToPath(import.meta.url) : false;
if (invokedDirectly) {
    main(process.argv.slice(2)).then((code) => {
        process.exitCode = code;
    });
}

export { collect, measureLayout, measureFocus, probeTooltip, selftest as runSelftest };
