import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as apiModule from "../../composables/api";
import { request } from "../../composables/api";
import { readTemplateConfig } from "../apiRequestTemplates";

vi.mock("../../composables/api", () => ({
    request: vi.fn<typeof apiModule.request>(),
}));

const mockedRequest = vi.mocked(request);

describe("API request template config boundary", () => {
    beforeEach(() => {
        mockedRequest.mockReset();
    });

    it("reads entries only from the validated model-config envelope", async () => {
        mockedRequest.mockResolvedValue({
            domain: "model-config",
            entries: { templates: "[]" },
            envOverridden: {},
        });

        await expect(readTemplateConfig("user")).resolves.toEqual({ templates: "[]" });
        expect(mockedRequest).toHaveBeenCalledWith(
            "/config/model-config?layer=user&includeMeta=true",
        );
    });

    it.each([
        {},
        { domain: "model-config", entries: [] },
        { domain: "model-config", entries: { templates: 1 } },
    ])("fails closed on malformed config payload %#", async (payload) => {
        mockedRequest.mockResolvedValue(payload);

        await expect(readTemplateConfig("instance")).rejects.toMatchObject({
            name: "ApiPayloadValidationError",
            code: "API_PAYLOAD_INVALID",
            boundary: "config",
        });
    });
});
