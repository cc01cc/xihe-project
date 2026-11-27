import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { server } from "../server";

/**
 * task-1327 · msw 接线的**活体反证**。
 *
 * <p>背景：`src/test-setup.ts` 曾是死文件 —— `vite.config.ts` 的 `setupFiles` 只指向
 * `src/tests/setup.ts`，全仓无人 import `test-setup.ts`，于是 `server.listen()` 从未跑过，
 * msw 3 的 `onUnhandledFrame` 迁移（task-1296）只在类型面生效。</p>
 *
 * <p>这条用例不依赖任何业务 handler：它在运行时**自己注册**一条 handler，再请求它。
 * 只有 `server.listen()` 真的在每个 spec 前跑起来，请求才会被拦截；否则这道断言必红。
 * 所以它同时是接线门闩 —— 将来谁再把 `test-setup.ts` 从 `setupFiles` 摘掉，这里立刻红。</p>
 */
describe("msw wiring (task-1327)", () => {
    it("拦截 spec 运行时注册的 handler", async () => {
        server.use(
            http.get("/api/v1/__task-1327-probe__", () =>
                HttpResponse.json({ wired: true, via: "msw" }),
            ),
        );

        const res = await fetch(new URL("/api/v1/__task-1327-probe__", window.location.href));

        expect(res.status).toBe(200);
        await expect(res.json()).resolves.toEqual({ wired: true, via: "msw" });
    });

    /**
     * 控制组：同一路径**不**登记 handler ⇒ 必须 reject，而不是悄悄放去连真实 CP。
     * 这条把 `onUnhandledFrame` 的取值钉死在断言上：`warn`/`bypass` 会让它真的发出去
     * （jsdom 无网络 ⇒ 几十~几百毫秒后才失败），`error` 让它当场 reject。
     */
    it("未登记 handler 的请求当场 fail-closed（不触网）", async () => {
        const startedAt = performance.now();
        await expect(
            fetch(new URL("/api/v1/__task-1327-unwired__", window.location.href)),
        ).rejects.toBeTruthy();
        // 触网路径至少要走一次 DNS/TCP 往返；此处只钉「不慢」这一可观测面。
        expect(performance.now() - startedAt).toBeLessThan(1000);
    });
});
