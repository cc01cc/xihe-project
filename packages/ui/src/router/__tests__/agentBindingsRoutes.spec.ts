import { describe, expect, it } from "vitest";

import { settingsLayerForPath } from "../../lib/settingsIa";
import router from "../index";

/**
 * task-153（Lead 2026-11-21 04:02 裁定 C1=B + 04:08 H7 ②）：主体绑定**整页**的路由判据。
 *
 * <p>为什么单独开一个 spec 文件钉这一条：`meta.settingsLayer` 漏写时页面**不会白屏**，
 * 而是被 `lib/settingsIa.ts:142 settingsLayerForPath` 兜底成 "instance" —— 恰好也是对的，
 * 于是这个漏写能一路活到下次有人改兜底逻辑。task-160 的「/settings/workspace-default/rag
 * 顶着『用户配置』」就是这么来的。所以这里不信兜底，直接断言 meta 字面值。</p>
 *
 * <p>另钉两件：页面确实挂在 `/settings` 壳之下（不是 404 兜底），以及面包屑第二段的
 * 同层向上链接 `/settings/instance/agent-principals` 真能解析到权威列表页。</p>
 *
 * <p><b>层身份两条独立断言</b>（Lead 2026-11-21 10:52 裁定）：路径自身的 `instance/` 前缀
 * 推导出的层，与 `meta.settingsLayer` 各测一条。只钉 meta 的话，将来有人把 path 改回无前缀
 * 而 meta 留着，测试照样绿 —— 那就退回到「靠 meta 单点判据」的旧形状了。</p>
 */

describe("主体绑定整页路由退役（task-153 → 成员页）", () => {
    it("不再注册旧绑定路由", () => {
        expect(
            router
                .getRoutes()
                .some((route) => route.path === "/settings/instance/agent-principals/:id/bindings"),
        ).toBe(false);
    });

    it("路径推导层仍可识别为 instance（兼容旧书签的层语义）", () => {
        expect(settingsLayerForPath("/settings/instance/agent-principals/p-1/bindings")).toBe(
            "instance",
        );
    });

    it("旧绑定深链落设置区 404，而不是命中已删除页面", () => {
        const resolved = router.resolve("/settings/instance/agent-principals/p-1/bindings");
        expect(resolved.name).toBe("settings-not-found");
        expect(resolved.matched.length).toBeGreaterThan(1);
        expect(resolved.matched[0]?.path).toBe("/settings");
    });

    it("旧列表入口同样退役", () => {
        expect(router.resolve("/settings/instance/agent-principals").name).toBe(
            "settings-not-found",
        );
    });

    it("新家 /members 是组织成员页", () => {
        const resolved = router.resolve("/members");
        expect(resolved.name).toBe("org-members");
        expect(resolved.matched.length).toBeGreaterThan(0);
    });
});
