import { existsSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

describe("retired instance-agent settings host (task-1471)", () => {
    it("keeps the old host view and its dedicated panel deleted", () => {
        expect(
            existsSync(resolve(process.cwd(), "src/views/settings/InstanceAgentsView.vue")),
        ).toBe(false);
        expect(
            existsSync(resolve(process.cwd(), "src/components/settings/InstanceAgentsPanel.vue")),
        ).toBe(false);
    });
});
