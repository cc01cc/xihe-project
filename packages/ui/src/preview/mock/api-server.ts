/**
 * **真实 UI + mock 数据** —— 数据在**网络层** mock。
 *
 * 为什么放这里：mock UI 稿要等于真实的最终 UI，只是数据是 mock；预览页要渲染产品
 * 真页面（真 router / NavRail / SettingsSidebar / ConfigLayerPanels），不能有平行组件，也不能
 * 在产品代码里加 mock 分支。所以唯一合法位置是 vite dev server 中间件：只在
 * `XIHE_UI_MOCK_API=1` 且 command === "serve" 时挂载，正常 dev / build 完全不存在该插件。
 *
 * 端点集合按「设置区 5 个 SHOTS 域所需」收敛；缺端点时页面会显错误横幅 —— 先补端点再拍，
 * 不带着错误横幅出图。
 */
import type { Plugin } from "vite";
import { type MockRouteContext, sendJson } from "./api-server-support";
import { handleInstanceRoutes } from "./api-routes-instance";
import { handleSessionRoutes } from "./api-routes-sessions";
import { handleWorkspaceRoutes } from "./api-routes-workspace";
import { handleConfigReadRoutes } from "./api-routes-config";
import { handleConfigWriteRoutes } from "./api-routes-config-write";

export interface MockApiOptions {
    /** 便于测试/拍图时确认挂的是 mock lane。 */
    log?: (line: string) => void;
}

export function mockApiPlugin(options: MockApiOptions = {}): Plugin {
    return {
        name: "xihe-mock-api",
        apply: "serve",
        configureServer(server) {
            // 真路由可点开：mock lane 下 /settings/** 与 /workspace/** 的 HTML 入口一律回
            // preview-real.html（它只做「注入 mock 登录态」这一件 dev-only 的事）。
            // 只在 XIHE_UI_MOCK_API=1 时存在 ⇒ 正常 dev 的 index.html 行为逐字节不变。
            server.middlewares.use((req, _res, next) => {
                const url = req.url ?? "/";
                // 组织成员页（/members）也是真路由真组件，同一个 dev-only 入口；
                // 不加这一段它会被 Vite 兜底成 index.html，拿不到 mock 登录态与语言固定。
                if (
                    /^\/(settings|workspace|workbench|resources|members)(\/|$)/.test(url) &&
                    !url.includes(".")
                ) {
                    req.url = "/preview-real.html";
                }
                next();
            });
            server.middlewares.use("/api/v1", (req, res) => {
                const url = new URL(req.url ?? "/", "http://mock.local");
                const path = url.pathname.replace(/^\/api\/v1/, "") || "/";
                options.log?.(`[mock-api] ${req.method ?? "GET"} ${path}`);
                const ctx: MockRouteContext = {
                    url,
                    path,
                    req,
                    res,
                    respond: (status, body) => {
                        sendJson(res, status, body);
                        return true;
                    },
                    log: options.log,
                };

                if (handleInstanceRoutes(ctx)) return;
                if (handleSessionRoutes(ctx)) return;
                if (handleWorkspaceRoutes(ctx)) return;
                if (handleConfigReadRoutes(ctx)) return;
                if (handleConfigWriteRoutes(ctx)) return;

                options.log?.(`[mock-api] 未 mock 的端点：${path}`);
                ctx.respond(404, { code: "MOCK_ENDPOINT_MISSING", endpoint: path });
            });
        },
    };
}
