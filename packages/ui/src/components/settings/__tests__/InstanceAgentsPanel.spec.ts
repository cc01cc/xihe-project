import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

/**
 * task-1471 retired the settings-hosted instance-agent panel. Its CRUD assertions moved to
 * the organization member surfaces; keeping a spec that imports the deleted component only
 * proves the test tree can fail at import time. This guard pins the retirement boundary.
 */
describe("retired instance-agent settings panel (task-1471)", () => {
    it("does not resurrect the deleted panel component", () => {
        expect(
            existsSync(resolve(process.cwd(), "src/components/settings/InstanceAgentsPanel.vue")),
        ).toBe(false);
    });

    it("keeps the shipped organization-member surface as the destination", () => {
        const router = readFileSync(resolve(process.cwd(), "src/router/index.ts"), "utf8");
        expect(router).toContain('path: "/members"');
        expect(router).toContain('name: "org-members"');
        expect(router).not.toContain('path: "/settings/instance/agent-principals"');
    });
});
