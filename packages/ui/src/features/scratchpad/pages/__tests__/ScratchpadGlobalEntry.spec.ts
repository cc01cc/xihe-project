import { describe, expect, it } from "vitest";
import router from "../../../../router";
import { RESOURCE_DEFS, resourcePath } from "../../../../lib/settingsIa";

describe("Scratchpad global entry", () => {
    it("is reachable only from Resources > Personal resources", () => {
        const resource = RESOURCE_DEFS.find((candidate) => candidate.id === "scratchpad");

        expect(resource).toMatchObject({
            navGroup: "personal",
            layerRules: [{ layer: "USER" }],
            defaultLayer: "USER",
        });
        const route = router.resolve(resourcePath("scratchpad"));
        expect(route.name).toBe("resources-scratchpad");
        expect(route.query).toEqual({});
    });

    it("is not a global rail module or workspace page", () => {
        expect(router.resolve("/workbench/workspace-a/scratchpad").name).not.toBe(
            "workspace-scratchpad",
        );
        expect(router.resolve("/scratchpad").name).toBe("not-found");
    });
});
