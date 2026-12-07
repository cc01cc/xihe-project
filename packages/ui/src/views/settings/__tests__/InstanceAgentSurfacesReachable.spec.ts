import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

describe("retired instance-agent route reachability (task-1471)", () => {
    it("routes INSTANCE-layer entry to the organization member page, not the retired host", () => {
        const router = readFileSync(resolve(process.cwd(), "src/router/index.ts"), "utf8");
        expect(router).toContain(
            'if (raw === "INSTANCE") return { name: "org-members", query: {} };',
        );
        expect(router).not.toContain('path: "/settings/instance/agent-principals"');
    });
});
