// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-ui-route-scroll.test.mjs
// sha256: 74443c05aa64bb073392c59c3b61768145f2158ecb8fc53e97cb0d96f7702d14  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-ui-route-scroll 的自测（node:test）。
 *
 * 本文件的立场：**门的判据本身也要有判据**。所以除了纯函数夹具，最后三条绑真树：
 * ① /members 现在是 self-scroll（回归到「无自持滚动」会红）；② 三条登记豁免的文件真的存在
 * （改路径不许悄悄失效）；③ 真树 live findings 为空（而不是靠 report-only 恒 0 蒙过去）。
 *
 * 跑法：node --test internal/A03-xihe/scripts/check-ui-route-scroll.test.mjs
 * （仓内 check-script-tests.mjs 用 readdirSync 自动发现 *.test.mjs，无需登记。）
 */
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

import {
    REGISTERED,
    buildReport,
    classAttrOf,
    collectRoutePages,
    extractRootTag,
    judgeRoot,
    parseRouteRecord,
    resolveUiDir,
    sliceRoutesArray,
} from './check-ui-route-scroll.mts';

const HERE = dirname(fileURLToPath(import.meta.url));

test('judgeRoot：自持滚动 PASS，高度契约/什么都没有 FLAG', () => {
    assert.equal(judgeRoot('flex min-h-0 flex-1 flex-col overflow-y-auto bg-card').kind, 'self-scroll');
    assert.equal(judgeRoot('overflow-auto').status, 'PASS');
    // 高度契约**不等于**能滚：h-full 只是占满舞台，内容超出照样被 ModuleStage 裁掉。
    const heightOnly = judgeRoot('min-h-full h-full flex flex-col');
    assert.equal(heightOnly.status, 'FLAG');
    assert.equal(heightOnly.kind, 'height-only');
    assert.equal(judgeRoot('min-h-full bg-card').kind, 'no-contract');
    // 词边界：overflow-y-autofoo 不是 overflow-y-auto（避免子串误判放行）。
    assert.equal(judgeRoot('overflow-y-autofoo').status, 'FLAG');
    // overflow-x-auto 不能顶替纵向滚动。
    assert.equal(judgeRoot('overflow-x-auto').status, 'FLAG');
});

test('extractRootTag：跳过 template 前的注释与空白，取第一个元素', () => {
    const source = [
        '<script setup lang="ts">const a = 1;</scr' + 'ipt>',
        '<template>',
        '    <!-- 注释里的 <div class="overflow-y-auto"> 不算 -->',
        '    <main id="main-content" class="min-h-full">',
        '        <div />',
        '    </main>',
        '</template>',
    ].join('\n');
    const tag = extractRootTag(source);
    assert.ok(tag);
    assert.match(tag, /^<main\b/);
    assert.equal(classAttrOf(tag), 'min-h-full');
    // 双引号与单引号两种 class 写法都要认。
    assert.equal(classAttrOf("<main class='p-0'>"), 'p-0');
    assert.equal(classAttrOf('<main id="x">'), '');
});

test('sliceRoutesArray：吃得下 createRouter({ routes: [ }) 与 const routes = [ 两种真实形态', () => {
    const createRouterForm = 'const router = createRouter({ history: x, routes: [ { path: "/a" } ] });';
    assert.equal(sliceRoutesArray(createRouterForm).trim(), '{ path: "/a" }');
    const constForm = 'const routes = [ { path: "/b" } ];';
    assert.equal(sliceRoutesArray(constForm).trim(), '{ path: "/b" }');
    assert.equal(sliceRoutesArray('const router = createRouter({ history: x });'), null);
    // 括号深度：数组里嵌套数组不能提前收尾。
    assert.equal(sliceRoutesArray('routes: [ { path: "/c", meta: { x: [1, 2] } } ]').trim(), '{ path: "/c", meta: { x: [1, 2] } }');
});

test('parseRouteRecord：children / 懒加载 / 裸标识符 / 无 component 四种', () => {
    const withChildren = parseRouteRecord('{ path: "/", component: AppLayout, children: [ { path: "" } ] }');
    assert.equal(withChildren.hasChildren, true);
    assert.equal(withChildren.component, 'AppLayout');

    const lazy = parseRouteRecord('{ path: "/members", name: "org-members", component: () => import("../features/org-members/pages/OrgMembersView.vue") }');
    assert.equal(lazy.component, '../features/org-members/pages/OrgMembersView.vue');
    assert.equal(lazy.name, 'org-members');
    assert.equal(lazy.hasChildren, false);

    const redirectOnly = parseRouteRecord('{ path: "/", redirect: "/workbench" }');
    assert.equal(redirectOnly.component, null);
});

test('collectRoutePages：只收「顶层 + 无 children + 能解析到 .vue」的记录', () => {
    const router = [
        'import AppLayout from "../layouts/AppLayout.vue";',
        'import OrgMembersView from "../features/org-members/pages/OrgMembersView.vue";',
        'const router = createRouter({ routes: [',
        '    { path: "/", redirect: "/workbench" },',
        '    { path: "/workbench", component: AppLayout, children: [ { path: "", component: () => import("../x.vue") } ] },',
        '    { path: "/members", name: "org-members", component: OrgMembersView },',
        '] });',
    ].join('\n');
    const out = collectRoutePages(router, '/ui');
    assert.deepEqual(out.pages.map((p) => p.route), ['/members']);
    assert.equal(out.pages[0].component, 'src/features/org-members/pages/OrgMembersView.vue');
});

test('REGISTERED：每条都要有理由、路径必须真实存在（改路径不许悄悄失效）', () => {
    assert.ok(REGISTERED.length >= 3);
    const uiDir = resolveUiDir();
    for (const entry of REGISTERED) {
        assert.ok(entry.route.startsWith('/'), 'route 要以 / 开头：' + entry.route);
        assert.ok(entry.component.endsWith('.vue'), 'component 要是 .vue：' + entry.component);
        assert.ok(typeof entry.reason === 'string' && entry.reason.length > 40, '登记必须有真理由：' + entry.route);
        assert.ok(existsSync(join(uiDir, entry.component)), '登记的组件不存在：' + entry.component);
        // 「暂不修 / 以后再说」不是登记。
        assert.doesNotMatch(entry.reason, /暂不修|以后再说|以后修/);
    }
});

test('真树：/members 由内部容器滚动且已登记，未登记 findings 为空（回归即红）', () => {
    const report = buildReport(resolveUiDir());
    assert.equal(report.error, undefined);
    const members = report.rows.find((r) => r.route === '/members');
    assert.ok(members, '真树上找不到 /members 路由页');
    assert.equal(members.kind, 'height-only');
    assert.equal(members.status, 'FLAG');
    assert.equal(members.registered, true);
    const live = report.rows.filter((r) => r.status === 'FLAG' && !r.registered);
    assert.deepEqual(live.map((r) => r.route), [], '有未登记的「无自持滚动」页面：' + JSON.stringify(live));
});
