/**
 * route registry 检查的 jsdom 装载与自检用例。
 *
 * <p>由 `check-route-registry.mjs` 拆分而来。
 */
import { resolve } from "node:path";
import { EXIT, classify, checkEntryContracts } from "./core.mjs";
/** jsdom 提供 `createWebHistory()` 需要的最小 DOM；`navigator` 在 Node 里只有 getter，不覆盖。 */
export async function installDom() {
    const { JSDOM } = await import("jsdom");
    const dom = new JSDOM("<!doctype html><html><body></body></html>", {
        url: "http://localhost/",
    });
    globalThis.window = dom.window;
    globalThis.document = dom.window.document;
    globalThis.location = dom.window.location;
    globalThis.history = dom.window.history;
    return dom;
}

export async function loadRegistry(uiDir) {
    const dom = await installDom();
    const { createServer } = await import("vite");
    const server = await createServer({
        root: uiDir,
        configFile: resolve(uiDir, "vite.config.ts"),
        server: { middlewareMode: true },
        appType: "custom",
        logLevel: "error",
    });
    try {
        const routerModule = await server.ssrLoadModule("/src/router/index.ts");
        const modulesModule = await server.ssrLoadModule("/src/lib/globalModules.ts");
        if (!Array.isArray(modulesModule.GLOBAL_MODULES)) {
            throw new Error("/src/lib/globalModules.ts 没有导出 GLOBAL_MODULES 数组");
        }
        if (!routerModule.default?.resolve) {
            throw new Error("/src/router/index.ts 没有默认导出可 resolve 的 router");
        }
        return { router: routerModule.default, globalModules: modulesModule.GLOBAL_MODULES };
    } finally {
        await server.close();
        dom.window.close();
    }
}

/**
 * 自检：用内存夹具证明判据能分辨活/死（不是「跑通了所以对」）。
 * 四条都是**本门真会遇到的形态**，其中 `empty-table` 就是「路由记录被删掉」的样子。
 */
export function selftest() {
    const named = (path, name) => ({
        name,
        path,
        matched: [{ path, name, redirect: undefined }],
    });
    const redirected = (path) => ({
        name: undefined,
        path,
        matched: [{ path, meta: { entryFromHome: true }, redirect: () => path }],
    });
    const entries = [{ module: "demo", kind: "module.path", path: "/demo" }];
    const routingCases = [
        {
            name: "live route passes",
            resolveFn: () => named("/demo", "demo"),
            expected: 0,
        },
        {
            name: "catch-all (no name) fails",
            resolveFn: () => ({
                name: undefined,
                path: "/demo",
                matched: [{ path: "/:pathMatch(.*)*" }],
            }),
            expected: 1,
        },
        {
            name: "redirect record fails",
            resolveFn: () => ({
                name: "demo",
                path: "/other",
                matched: [{ path: "/demo", name: "demo", redirect: "/other" }],
            }),
            expected: 1,
        },
        {
            name: "empty route table fails",
            resolveFn: () => {
                throw new Error("No route matched");
            },
            expected: 1,
        },
    ];
    const landingEntries = [
        {
            module: "demo",
            kind: "module.path",
            path: "/demo",
            behavior: "default-landing",
        },
        {
            module: "demo",
            kind: "entryFromHome.targets[0]",
            path: "/demo/default",
            behavior: "direct",
        },
    ];
    const landingCases = [
        {
            name: "default landing root redirect passes",
            resolveFn: (path) =>
                path === "/demo" ? redirected("/demo") : named("/demo/default", "demo-default"),
            expected: 0,
        },
        {
            name: "default landing root without redirect fails",
            resolveFn: (path) =>
                path === "/demo" ? named("/demo", "demo") : named("/demo/default", "demo-default"),
            expected: 1,
        },
        {
            name: "default target resolving to another redirect fails",
            resolveFn: (path) =>
                path === "/demo" ? redirected("/demo") : redirected("/demo/default"),
            expected: 1,
        },
    ];
    const contractCases = [
        {
            name: "valid default landing contract passes",
            modules: [
                {
                    id: "demo",
                    path: "/demo",
                    basePath: "/demo",
                    entryFromHome: { root: "/demo", targets: ["/demo/default"] },
                },
            ],
            expected: 0,
        },
        {
            name: "root drift fails with entry-contract",
            modules: [
                {
                    id: "demo",
                    path: "/demo",
                    basePath: "/other",
                    entryFromHome: { root: "/demo", targets: ["/demo/default"] },
                },
            ],
            expected: 1,
        },
        {
            name: "target outside root fails with entry-target",
            modules: [
                {
                    id: "demo",
                    path: "/demo",
                    basePath: "/demo",
                    entryFromHome: { root: "/demo", targets: ["/elsewhere"] },
                },
            ],
            expected: 1,
        },
    ];
    // 逐个用例只保留下游真正读取的三个字段（name/expected/failures）；
    // 不用 `{ ...testCase, failures }` 的展开式改写（oxc(no-map-spread)）。
    const routingResults = routingCases.map((testCase) => {
        return {
            name: testCase.name,
            expected: testCase.expected,
            failures: classify(entries, testCase.resolveFn),
        };
    });
    const landingResults = landingCases.map((testCase) => {
        return {
            name: testCase.name,
            expected: testCase.expected,
            failures: classify(landingEntries, testCase.resolveFn),
        };
    });
    const contractResults = contractCases.map((testCase) => {
        return {
            name: testCase.name,
            expected: testCase.expected,
            failures: checkEntryContracts(testCase.modules),
        };
    });
    const results = [...routingResults, ...landingResults, ...contractResults];
    const failed = results.filter((result) => result.failures.length !== result.expected);
    const lines = results.map(
        (result) =>
            `${result.failures.length === result.expected ? "PASS" : "FAIL"} selftest: ${result.name} ` +
            `(failures=${result.failures.length}, expected=${result.expected})`,
    );
    for (const line of lines) console.log(line);
    return failed.length === 0 ? EXIT.PASS : EXIT.FAIL;
}
