import { describe, expect, it } from "vitest";
import { shortOpaqueId } from "../settingsDisplayLabels";

describe("shortOpaqueId", () => {
    it("keeps the UUID tail", () => {
        expect(shortOpaqueId("8f4e2c1a-1111-4222-8333-944455556666")).toBe("…55556666");
    });

    it("never slices a readable slug in the middle of a word", () => {
        expect(shortOpaqueId("proxy_run_freeze_connection")).toBe("proxy_run_freeze_connection");
        expect(shortOpaqueId("a".repeat(40))).toBe(`${"a".repeat(28)}…`);
    });

    it("leaves short values and blanks alone", () => {
        expect(shortOpaqueId("run_1")).toBe("run_1");
        expect(shortOpaqueId(null)).toBe("");
    });
});
