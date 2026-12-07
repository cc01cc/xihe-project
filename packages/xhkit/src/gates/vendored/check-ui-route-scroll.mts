#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-ui-route-scroll.mjs
// sha256: bd0f02146529cdf2500cfec0e9508bbe5bd3b9e3997b0d471d84b1ed3a5b1a8e  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-ui-route-scroll.mjs —— **report-only 结构门**：清单里的页面自己扛不扛滚动。
 *
 * 报告口径（task-135 J2）：列出「**router 直挂 ModuleStage、页面根却没有自持滚动**」的组件。
 *
 * 为什么需要这道门（真实事故，不是假想）：
 *   `App.vue:70-72` 的 `router-view` 是**唯一** outlet，它被包在
 *   `layouts/ModuleStage.vue:14` 的 `overflow-hidden` 里。于是任何**不套 AppLayout /
 *   SettingsLayout 的顶层路由页**（例如 `/members`）都住在一个裁剪盒里：
 *   页面自己不声明滚动，内容超出视口就是**被裁掉 + 滚不动**——而 DOM 上没有任何一个
 *   元素"报错"，类型检查、单测、既有 e2e 全绿。2026-11-20 用户截图报障的 `/members`
 *   正是这个形态（改前实测：main 高 1080 / 内容 4123 / overflowY=visible，可滚的是外层
 *   `module-stage`，而它是 `overflow:hidden` ⇒ 滚轮无效）。
 *
 * 判据（三段，静态可判，故不需要活栈）：
 *   ① 路由层：`src/router/index.ts` 里**顶层、无 children、component 指向 .vue** 的记录
 *      —— 这些页面没有 layout 兜底（带 children 的是壳路由，滚动由壳负责）。
 *   ② 组件层：读该 SFC，取 `<template>` 的第一个元素（页面根），看它的 class。
 *   ③ 判定：
 *      `PASS` = 根元素带自持滚动（`overflow-y-auto` / `overflow-auto` / `overflow-y-scroll` / `overflow-scroll`）；
 *      `FLAG` = 没有自持滚动 —— 无论它有没有 `h-full`（`h-full` 只声明了高度契约，
 *      内容超了照样裁）。报告里会区分 `FLAG(height-only)` 与 `FLAG(no-contract)`。
 *
 * **report-only**：本门默认 **恒 exit 0**（findings 只打印），因为它是"清点 + 防复发"的静态
 * 仪器，不是红绿门；要让它在 CI 变红，用 `--strict`（findings 且未登记 ⇒ exit 1）。
 * 登记豁免写在本文件的 `REGISTERED` 里（逐条写理由，**不许写"暂不修"**）。
 *
 * 用法（cwd 任意；UI 目录自动从脚本位置解析，或 `XH_UI_DIR` 覆盖）：
 *   node internal/A03-xihe/scripts/check-ui-route-scroll.mjs
 *   node internal/A03-xihe/scripts/check-ui-route-scroll.mjs --json
 *   node internal/A03-xihe/scripts/check-ui-route-scroll.mjs --strict     # 未登记 findings ⇒ exit 1
 *
 * 退出码：0 = 报告已出（含 findings）；1 = `--strict` 下有未登记 findings；2 = 输入问题（fail-closed，
 * 读不到 router / 解析不出路由 ⇒ 不当"没有 findings"）。
 *
 * @module check-ui-route-scroll
 */
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { UI_ROOT } from "../../paths.mts";

const HERE = dirname(fileURLToPath(import.meta.url));
const DEFAULT_UI_DIR = UI_ROOT;

export const EXIT = Object.freeze({ REPORT: 0, RED: 1, BAD_INPUT: 2 });

/** 自持滚动：页面根自己声明了滚动容器。 */
const SELF_SCROLL = /(?:^|\s)(?:overflow-y-auto|overflow-auto|overflow-y-scroll|overflow-scroll)(?=\s|$)/;
/** 高度契约：声明"我占满舞台"，但**不等于**能滚（内容超出仍会被裁）。 */
const HEIGHT_CONTRACT = /(?:^|\s)(?:h-full|flex-1)(?=\s|$)/;

/**
 * 已登记的"顶层路由页 + 无自持滚动"例外。
 *
 * **写进来的条件**：真机读数证明**它不会溢出**（内容高度 < 最小视口的可视高度），
 * 或它的溢出由页面内部的某个明确容器承担（此时要写清是哪个容器）。
 * 不许写"暂不修 / 以后再说"——那不是登记，是欠账。
 */
export const REGISTERED = Object.freeze([
    {
        route: '/members',
        component: 'src/features/org-members/pages/OrgMembersView.vue',
        reason:
            'task-1488 工作台式双列：页面根固定页头与两列，组织树和成员表分别由内部滚动容器承担溢出，' +
            '根节点 overflow-hidden 是有意为之，不再由 main 自身滚动。',
    },
    {
        route: '/login',
        component: 'src/views/auth/LoginView.vue',
        reason:
            '登录是「居中一张固定尺寸表单卡」（根 main.min-h-screen 里套 max-w-md 卡），没有可增长的长列表，' +
            '内容高度 426px（task-135 真机实测，headless chromium 走 stack-2）：1920×1080 / 1440×900 / 1280×720 / ' +
            '900×600 四档 cardBottomClipped 全 false ⇒ 舞台的 overflow-hidden 裁不到它。' +
            '读数：internal/A03-xihe/evidence/2026-11-20-org-members-layout/measure-auth.json。' +
            '若将来加条款/长文案，必须重新实测再判。',
    },
    {
        route: '/register',
        component: 'src/views/auth/RegisterView.vue',
        reason:
            '同上（同一套 auth 卡片壳），卡片实测 629px：1920×1080 / 1440×900 / 1280×720 三档 cardBottomClipped=false。' +
            '**边界已实测**：900×600 下卡片 top=-15 bottom=615 ⇒ 被裁（视口高 < 629 必然裁）。' +
            '项目自查门基线视口是 1280×800（check-ui-overflow.mjs parseViewports 默认 1280x800），故在基线以上成立；' +
            '低于 640px 高的视口属已知欠账，已在 task-135 证据 README 记为建议另立卡（不在本卡 write_scopes）。',
    },
    {
        route: '/onboarding',
        component: 'src/views/auth/OnboardingView.vue',
        reason:
            '同上，卡片实测 472px；四档视口（含 900×600）cardBottomClipped 全 false。' +
            '读数同 measure-auth.json。',
    },
    {
        route: '/:pathMatch(.*)*',
        component: 'src/views/NotFoundView.vue',
        reason:
            'D-02 顶层 404 兜底页：独立全屏居中卡片（min-h-dvh），内容只有短说明与两个按钮，' +
            '没有可增长的长列表；它不挂在 AppLayout 的工作台舞台内，外层没有会裁剪内容的滚动容器。' +
            '若将来加入长内容，必须重新实测再判。',
    },
]);

export function resolveUiDir(env = process.env) {
    if (env.XH_UI_DIR) return resolve(env.XH_UI_DIR);
    return DEFAULT_UI_DIR;
}

/**
 * 路由文件的 import 表：`import X from "…"/` 与 `const X = () => import("…")` 两种形态。
 * 只取路径，**不求值**——本门要能在没有 TS 运行时的环境里跑。
 */
export function parseImportMap(source) {
    const map = new Map();
    const named = /import\s+([A-Za-z_$][\w$]*)\s+from\s+["']([^"']+\.vue)["']/g;
    for (const m of source.matchAll(named)) map.set(m[1], m[2]);
    const lazy = /(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*\(\)\s*=>\s*import\(\s*["']([^"']+\.vue)["']\s*\)/g;
    for (const m of source.matchAll(lazy)) map.set(m[1], m[2]);
    return map;
}

/** 从 `[` 起按括号深度切出**深度 1** 的对象字面量片段（路由记录）。 */
export function sliceTopLevelObjects(arrayBody) {
    const out = [];
    let depth = 0;
    let start = -1;
    for (let i = 0; i < arrayBody.length; i += 1) {
        const ch = arrayBody[i];
        if (ch === '{') {
            if (depth === 0) start = i;
            depth += 1;
        } else if (ch === '}') {
            depth -= 1;
            if (depth === 0 && start >= 0) {
                out.push(arrayBody.slice(start, i + 1));
                start = -1;
            }
            if (depth < 0) break;
        }
    }
    return out;
}

/** 取 `routes` 数组的正文（不含外层方括号）。 */
export function sliceRoutesArray(source) {
    // 三种真实形态都要吃得下：const routes = [ / createRouter({ routes: [ / routes: [
    const anchor = /\broutes\s*:\s*\[/.exec(source) ?? /\broutes\s*=\s*\[/.exec(source);
    if (!anchor) return null;
    const open = source.indexOf('[', anchor.index);
    let depth = 0;
    for (let i = open; i < source.length; i += 1) {
        const ch = source[i];
        if (ch === '[') depth += 1;
        else if (ch === ']') {
            depth -= 1;
            if (depth === 0) return source.slice(open + 1, i);
        }
    }
    return null;
}

/** 单条路由记录：path / name / component 标识符 / 是否有 children。 */
export function parseRouteRecord(recordText) {
    const path = /\bpath:\s*["'`]([^"'`]*)["'`]/.exec(recordText)?.[1] ?? null;
    const name = /\bname:\s*["'`]([^"'`]*)["'`]/.exec(recordText)?.[1] ?? null;
    const hasChildren = /\bchildren\s*:/.test(recordText);
    let component = null;
    const direct = /\bcomponent:\s*\(\)\s*=>\s*import\(\s*["']([^"']+\.vue)["']\s*\)/.exec(recordText);
    if (direct) component = direct[1];
    else {
        const ident = /\bcomponent:\s*([A-Za-z_$][\w$]*)/.exec(recordText);
        if (ident) component = ident[1];
    }
    return { path, name, component, hasChildren };
}

/** SFC 的页面根：`<template>` 后第一个元素（跳过注释/空白的开标签文本）。 */
export function extractRootTag(source) {
    const tpl = source.indexOf('<template>');
    if (tpl < 0) return null;
    let i = tpl + '<template>'.length;
    for (; i < source.length; i += 1) {
        if (source.startsWith('<!--', i)) {
            const end = source.indexOf('-->', i);
            if (end < 0) return null;
            i = end + 2;
            continue;
        }
        if (/\s/.test(source[i])) continue;
        if (source[i] === '<') {
            const end = source.indexOf('>', i);
            if (end < 0) return null;
            return source.slice(i, end + 1);
        }
        return null; // 根不是元素（纯文本/插值）⇒ 交给调用方判 BAD_INPUT
    }
    return null;
}

export function classAttrOf(tagText) {
    const m = /\bclass\s*=\s*"([^"]*)"/.exec(tagText) ?? /\bclass\s*=\s*'([^']*)'/.exec(tagText);
    return m ? m[1] : '';
}

/**
 * 单页判定（纯函数，单测直接喂夹具）。
 * @returns {{status:'PASS'|'FLAG', kind:string, classAttr:string}}
 */
export function judgeRoot(classAttr) {
    if (SELF_SCROLL.test(classAttr)) return { status: 'PASS', kind: 'self-scroll', classAttr };
    if (HEIGHT_CONTRACT.test(classAttr)) return { status: 'FLAG', kind: 'height-only', classAttr };
    return { status: 'FLAG', kind: 'no-contract', classAttr };
}

/** 路由页清单：顶层、无 children、component 能解析到 .vue 的记录。 */
export function collectRoutePages(source, uiDir) {
    const arrayBody = sliceRoutesArray(source);
    if (arrayBody === null) return { error: '解析不出 routes 数组（找不到 routes = [ … ]）' };
    const imports = parseImportMap(source);
    const pages = [];
    for (const record of sliceTopLevelObjects(arrayBody)) {
        const rec = parseRouteRecord(record);
        if (rec.hasChildren || !rec.path || !rec.component) continue;
        const spec = rec.component.startsWith('.') || rec.component.startsWith('/')
            ? rec.component
            : imports.get(rec.component);
        if (!spec) continue;
        const rel = relative(uiDir, resolve(uiDir, 'src', 'router', spec)).replace(/\\/g, '/');
        pages.push({ route: rec.path, name: rec.name, component: rel });
    }
    return { pages };
}

export function buildReport(uiDir) {
    const routerFile = join(uiDir, 'src', 'router', 'index.ts');
    if (!existsSync(routerFile)) return { error: '找不到 ' + routerFile };
    const source = readFileSync(routerFile, 'utf8');
    const collected = collectRoutePages(source, uiDir);
    if (collected.error) return { error: collected.error };
    const registered = new Set(REGISTERED.map((r) => r.route + ' ' + r.component));
    const rows = [];
    for (const page of collected.pages) {
        const file = join(uiDir, page.component);
        if (!existsSync(file)) {
            rows.push({ ...page, status: 'FLAG', kind: 'missing-file', registered: false });
            continue;
        }
        const rootTag = extractRootTag(readFileSync(file, 'utf8'));
        if (!rootTag) {
            rows.push({ ...page, status: 'FLAG', kind: 'unparsable-root', registered: false, classAttr: '' });
            continue;
        }
        const judged = judgeRoot(classAttrOf(rootTag));
        rows.push({
            ...page,
            status: judged.status,
            kind: judged.kind,
            classAttr: judged.classAttr,
            registered: registered.has(page.route + ' ' + page.component),
        });
    }
    return { uiDir, rows };
}

function main(argv) {
    const uiDir = resolveUiDir();
    const json = argv.includes('--json');
    const strict = argv.includes('--strict');
    const report = buildReport(uiDir);
    if (report.error) {
        process.stderr.write('[route-scroll] exit 2（fail-closed）：' + report.error + '\n');
        process.exit(EXIT.BAD_INPUT);
    }
    const findings = report.rows.filter((r) => r.status === 'FLAG');
    const live = findings.filter((r) => !r.registered);
    if (json) {
        process.stdout.write(
            JSON.stringify({ ok: live.length === 0, strict, pages: report.rows.length, findings, live }, null, 2) + '\n',
        );
    } else {
        process.stdout.write(
            '[route-scroll] report-only：顶层路由页 ' + report.rows.length + ' 个，无自持滚动 ' + findings.length +
                ' 个（未登记 ' + live.length + ' 个）\n',
        );
        for (const row of report.rows) {
            const mark = row.status === 'PASS' ? '✓' : row.registered ? '◌ 已登记' : '✗ 未登记';
            process.stdout.write('  ' + mark.padEnd(9) + row.route.padEnd(18) + row.component + ' [' + row.kind + ']\n');
        }
        for (const row of live) {
            process.stdout.write(
                '  ↳ 修法：页面根 class 补自持滚动（如 flex min-h-0 flex-1 flex-col overflow-y-auto），或按本文件 REGISTERED 逐条登记理由\n',
            );
            break;
        }
    }
    if (strict && live.length) process.exit(EXIT.RED);
    process.exit(EXIT.REPORT);
}

const invokedDirectly = (() => {
    try {
        return Boolean(process.argv[1]) && fileURLToPath(import.meta.url) === resolve(process.argv[1]);
    } catch {
        return false;
    }
})();
if (invokedDirectly) main(process.argv.slice(2));
