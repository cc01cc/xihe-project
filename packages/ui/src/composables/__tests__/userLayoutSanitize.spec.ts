import { describe, expect, it } from "vitest";
import { sanitizeSessionOrder } from "../useWorkspaceLayout";

/**
 * task-1867 moved the standalone session order from `xihe-layout-global` to CP
 * `user_layout_preferences.sessionOrder`. The browser-key round-trip no longer exists;
 * the only logic still worth pinning here is the payload sanitizer shared with the
 * `useUserLayout` PATCH path.
 */
describe("standaloneSessionOrder sanitizer (task-1867 CP payload)", () => {
    it("keeps only non-empty unique strings", () => {
        expect(sanitizeSessionOrder(["a", 3, "", null, "b", "a"])).toEqual(["a", "b"]);
    });

    it("treats a non-array payload as an empty order", () => {
        expect(sanitizeSessionOrder("nope")).toEqual([]);
        expect(sanitizeSessionOrder(null)).toEqual([]);
    });
});
