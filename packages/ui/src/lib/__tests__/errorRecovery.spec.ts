import { describe, expect, it } from "vitest";
import { i18n } from "../../i18n";
import {
    errorRecoveryActionsForCode,
    errorRecoveryForCode,
    errorRecoveryWireGaps,
} from "../errorRecovery";

const t = (key: string) => i18n.global.t(key) as string;

describe("errorRecovery (task-2284)", () => {
    it.each([
        ["PROVIDER_REQUIRED", "provider"],
        ["LLM_NOT_CONFIGURED", "model"],
        ["AGENT_PRINCIPAL_MISSING", "agent-principal"],
        ["TOOL_GRANT_DENIED", "tool-grant"],
    ] as const)("%s has a repair action and a replay path", (code, kind) => {
        const definition = errorRecoveryForCode(code);
        expect(definition).toMatchObject({ code, kind });
        const actions = errorRecoveryActionsForCode(code, t);
        expect(actions.map((action) => action.id)).toEqual(
            kind === "tool-grant" ? ["repair", "new-session"] : ["repair", "retry"],
        );
        expect(actions[0]!.label).not.toBe(definition!.repairLabelKey);
    });

    it("keeps first-screen recovery copy free of wire vocabulary", () => {
        for (const code of [
            "PROVIDER_REQUIRED",
            "LLM_NOT_CONFIGURED",
            "AGENT_PRINCIPAL_MISSING",
            "TOOL_GRANT_DENIED",
        ]) {
            const copy = t(errorRecoveryForCode(code)!.copyKey);
            expect(copy).not.toMatch(/principal|grant|provider|CP|权限码|主体/iu);
        }
    });

    it("reports the missing wire targets instead of guessing them", () => {
        expect(errorRecoveryWireGaps("PROVIDER_REQUIRED")).toContain("agentPrincipalId");
        expect(errorRecoveryWireGaps("AGENT_PRINCIPAL_MISSING")).toContain("bindingTargetId");
        expect(errorRecoveryWireGaps("TOOL_GRANT_DENIED")).toEqual([
            "agentPrincipalId",
            "grantId",
            "capabilityAtom",
        ]);
        expect(errorRecoveryWireGaps("SOMETHING_ELSE")).toEqual([]);
    });
});
