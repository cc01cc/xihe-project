import { describe, expect, it } from "vitest";
import { harnessHistoryRoute } from "../index";

describe("harness history route", () => {
    it("is an independent entry, not a native session or workspace page", () => {
        expect(harnessHistoryRoute.path).toBe("/harness/history");
        expect(harnessHistoryRoute.name).toBe("harness-history");
        expect(harnessHistoryRoute.path).not.toContain("/workbench");
        expect(harnessHistoryRoute.path).not.toContain("/session/");
    });
});
