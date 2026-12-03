import { describe, expect, it } from "vitest";

import { entityRoute } from "../entityRoutes";

describe("entityRoute URL encoding", () => {
    it("keeps the focus separator and leaves ids safely encoded through the browser", () => {
        const route = entityRoute({
            kind: "task",
            id: "task id/with?reserved",
            workspaceId: "ws-1",
        });
        expect(route).toContain("focus=task:");
        expect(route).not.toContain("?reserved");
    });
});
