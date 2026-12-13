import { readFileSync, readdirSync } from "node:fs";
import { join, resolve } from "node:path";
import { describe, expect, it } from "vitest";

describe("retired instance-agent route reachability", () => {
    it("routes INSTANCE-layer entry to the organization member page, not the retired host", () => {
        const router = routerSource();
        expect(router).toContain(
            'if (raw === "INSTANCE") return { name: "org-members", query: {} };',
        );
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
