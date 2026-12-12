import { describe, expect, it } from "vitest";
import { sanitizeSessionOrder } from "../useWorkspaceLayout";

/**
 * The standalone session order lives on CP, not in `xihe-layout-global`.
 * `user_layout_preferences.sessionOrder`; there is no browser-key round-trip,
 * the only logic still worth pinning here is the payload sanitizer shared with the
 * `useUserLayout` PATCH path.
 */
describe("standaloneSessionOrder sanitizer (CP payload)", () => {
    it("keeps only non-empty unique strings", () => {
        expect(sanitizeSessionOrder(["a", 3, "", null, "b", "a"])).toEqual(["a", "b"]);
    });

    it("treats a non-array payload as an empty order", () => {
        expect(sanitizeSessionOrder("nope")).toEqual([]);
        expect(sanitizeSessionOrder(null)).toEqual([]);
    });
});
