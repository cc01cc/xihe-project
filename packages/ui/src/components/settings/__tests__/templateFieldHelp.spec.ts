import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
    TEMPLATE_FIELD_HELP_KEYS,
    XH_VARIABLE_HELP,
    variableHelpDescriptionKey,
} from "../templateFieldHelp";

describe("template field help", () => {
    it("keeps the xh slot names and types equal to the shared fixture", () => {
        const fixture = JSON.parse(
            readFileSync("../../spec/fixtures/xh-variables.json", "utf8"),
        ) as { slots: Array<{ name: string; type: string; cpClass: string }> };

        expect(XH_VARIABLE_HELP.map((entry) => entry.name).sort()).toEqual(
            fixture.slots.map((slot) => slot.name).sort(),
        );
        for (const entry of XH_VARIABLE_HELP) {
            const slot = fixture.slots.find((candidate) => candidate.name === entry.name);
            expect(slot?.type).toBe(entry.type);
            expect(slot?.cpClass).toBe(entry.cpClass);
        }
    });

    it("covers every request-template field and exposes variable descriptions", () => {
        expect(TEMPLATE_FIELD_HELP_KEYS).toEqual([
            "id",
            "version",
            "name",
            "description",
            "apiTypeId",
            "apiTypeVersion",
            "bodySource",
            "status",
        ]);
        expect(variableHelpDescriptionKey("user_input")).toContain("user_input");
        expect(variableHelpDescriptionKey("not_a_slot")).toBeNull();
    });
});
