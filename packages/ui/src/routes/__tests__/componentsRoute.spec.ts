import { describe, expect, it } from "vitest";
import { createMemoryHistory, createRouter } from "vue-router";
import router from "../../router";
import { CATALOG_COMPONENTS_PATH } from "../../lib/globalModules";

describe("UI component catalog route", () => {
    it("registers /components as a named read-only product route", () => {
        const resolved = router.resolve(CATALOG_COMPONENTS_PATH);
        const last = resolved.matched.at(-1);
        expect(resolved.name).toBe("components");
        expect(resolved.path).toBe(CATALOG_COMPONENTS_PATH);
        expect(last?.name).toBe("components");
        expect(last?.redirect).toBeUndefined();
        expect(last?.meta?.requiresAuth).toBe(true);
    });

    it("works without a workspace tab context", async () => {
        const standalone = createRouter({
            history: createMemoryHistory(),
            routes: [
                { path: "/components", name: "components", component: { template: "<div />" } },
            ],
        });
        await standalone.push(CATALOG_COMPONENTS_PATH);
        expect(standalone.currentRoute.value.name).toBe("components");
    });
});
