import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join, resolve } from "node:path";
import { describe, expect, it } from "vitest";

/**
 *  retired the settings-hosted instance-agent panel. Its CRUD assertions moved to
 * the organization member surfaces; keeping a spec that imports the deleted component only
 * proves the test tree can fail at import time. This guard pins the retirement boundary.
 */
describe("retired instance-agent settings panel", () => {
    it("does not resurrect the deleted panel component", () => {
        expect(
            existsSync(resolve(process.cwd(), "src/components/settings/InstanceAgentsPanel.vue")),
        ).toBe(false);
    });

    it("keeps the shipped organization-member surface as the destination", () => {
        const router = routerSource();
        expect(router).toContain('path: "/members"');
        expect(router).toContain('name: "org-members"');
        expect(router).not.toContain('path: "/settings/instance/agent-principals"');
    });
});

/** 路由表已按域拆成多个模块（`src/router/index.ts` 只做装配）⇒ 判据读整目录，不钉单个文件名。 */
function routerSource(): string {
    const dir = resolve(process.cwd(), "src/router");
    return readdirSync(dir)
        .filter((name) => name.endsWith(".ts"))
        .sort()
        .map((name) => readFileSync(join(dir, name), "utf8"))
        .join("\n");
}
