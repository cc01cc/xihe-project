import { beforeEach, describe, expect, it, vi } from "vitest";
import {
    createInstanceAgent,
    deleteInstanceAgent,
    listInstanceAgents,
    updateInstanceAgent,
} from "../instanceResources";

const api = vi.hoisted(() => ({
    request: vi.fn<(path: string, init?: RequestInit) => Promise<unknown>>(),
}));

vi.mock("../../composables/api", () => ({ request: api.request }));

beforeEach(() => {
    vi.clearAllMocks();
});

describe("Agent principal client uses the organization-member contract", () => {
    it("lists GET /agent-principals and reads disabledAt instead of a boolean", async () => {
        api.request.mockResolvedValue({
            principals: [
                {
                    principalId: "p-1",
                    name: "Guard",
                    templateName: "Guard preset",
                    origin: "SYSTEM_PRESET",
                    defaultModelProvider: null,
                    defaultModelName: null,
                    allowedModels: null,
                    disabledAt: null,
                },
                {
                    principalId: "p-2",
                    name: "Retired",
                    templateName: null,
                    origin: "USER",
                    defaultModelProvider: "openai",
                    defaultModelName: "gpt-5.1",
                    allowedModels: [{ provider: "openai", model: "gpt-5.1" }],
                    disabledAt: "2026-12-02T00:00:00Z",
                },
            ],
        });

        const result = await listInstanceAgents();

        expect(api.request).toHaveBeenCalledWith("/agent-principals");
        expect(result.count).toBe(2);
        expect(result.agents[0]).toMatchObject({
            id: "p-1",
            name: "Guard",
            disabled: false,
        });
        expect(result.agents[0]?.states.disabled).toBe("empty");
        expect(result.agents[1]).toMatchObject({
            id: "p-2",
            modelProvider: "openai",
            modelName: "gpt-5.1",
            disabled: true,
        });
        expect(result.agents[1]?.states.disabled).toBe("value");
    });

    it("does not accept the retired agents envelope or a bare array", async () => {
        api.request.mockResolvedValue({
            agents: [{ id: "legacy-id", name: "Legacy" }],
        });

        const result = await listInstanceAgents();

        expect(result).toEqual({ agents: [], count: 0 });
    });

    it("carries target-side delegation consent when the list projection provides it", async () => {
        api.request.mockResolvedValue({
            principals: [
                { principalId: "p-1", name: "NoSpawn", acceptsDelegation: false },
                { principalId: "p-2", name: "Spawnable", acceptsDelegation: true },
            ],
        });

        const result = await listInstanceAgents();

        expect(result.agents[0]?.acceptsDelegation).toBe(false);
        expect(result.agents[1]?.acceptsDelegation).toBe(true);
    });

    it("creates through POST /agent-principals and returns AgentPrincipalCreateView", async () => {
        const input = {
            name: "审计员",
            templateId: "template-1",
            defaultModelProvider: "openai",
            defaultModelName: "gpt-5.1",
            allowedModels: [{ provider: "openai", model: "gpt-5.1" }],
            hooks: null,
            presetIds: ["preset-1"],
        };
        api.request.mockResolvedValue({
            principalId: "p-new",
            templateId: "template-1",
            templateName: "Auditor",
            createdAt: "2026-12-02T00:00:00Z",
            origin: "USER",
            defaultModelProvider: "openai",
            defaultModelName: "gpt-5.1",
            allowedModels: [{ provider: "openai", model: "gpt-5.1" }],
            hooks: null,
            contextPolicy: null,
            systemPrompt: "Evidence first",
            presetIds: ["preset-1"],
        });

        const result = await createInstanceAgent(input);

        expect(api.request).toHaveBeenCalledWith("/agent-principals", {
            method: "POST",
            body: JSON.stringify(input),
        });
        expect(result).toMatchObject({
            principalId: "p-new",
            templateId: "template-1",
            origin: "USER",
            systemPrompt: "Evidence first",
            presetIds: ["preset-1"],
        });
    });

    it("updates through PATCH /agent-principals/{principalId}", async () => {
        const input = {
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: { advisors: [] },
            contextPolicy: null,
            delegationPolicy: null,
            systemPrompt: "Evidence first",
        };
        api.request.mockResolvedValue({
            principalId: "p/1",
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: { advisors: [] },
            contextPolicy: null,
            delegationPolicy: null,
            systemPrompt: "Evidence first",
        });

        const result = await updateInstanceAgent("p/1", input);

        expect(api.request).toHaveBeenCalledWith("/agent-principals/p%2F1", {
            method: "PATCH",
            body: JSON.stringify(input),
        });
        expect(result).toMatchObject({
            principalId: "p/1",
            hooks: { advisors: [] },
            systemPrompt: "Evidence first",
        });
    });

    it("retires through POST /agent-principals/{principalId}/disable", async () => {
        api.request.mockResolvedValue(undefined);

        await deleteInstanceAgent("p/1");

        expect(api.request).toHaveBeenCalledWith("/agent-principals/p%2F1/disable", {
            method: "POST",
        });
    });
});
