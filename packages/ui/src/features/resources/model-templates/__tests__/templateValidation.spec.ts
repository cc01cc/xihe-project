import { beforeEach, describe, expect, it, vi } from "vitest";
import { validateTemplateForPublish } from "../templateValidation";

const mocks = vi.hoisted(() => ({
    validateTemplate: vi.fn<
        () => Promise<{
            valid: boolean;
            diagnostics: Array<{ code: string; path: string; message: string }>;
        }>
    >(),
}));

vi.mock("../../../../services/apiRequestTemplates", () => ({
    validateTemplate: mocks.validateTemplate,
}));

function template(bodySource: string) {
    return {
        id: "t1",
        version: 1,
        name: "Template",
        apiTypeId: "openai-embeddings",
        apiTypeVersion: 1,
        bodySource,
        status: "published" as const,
    };
}

beforeEach(() => {
    mocks.validateTemplate.mockReset();
});

describe("validateTemplateForPublish", () => {
    it("keeps the chat-shape diagnostics for chat templates", async () => {
        mocks.validateTemplate.mockResolvedValue({
            valid: false,
            diagnostics: [
                { code: "INVALID_REQUEST_SHAPE", path: "$.messages", message: "must be array" },
            ],
        });

        await expect(validateTemplateForPublish(template("{}"))).resolves.toMatchObject({
            valid: false,
        });
    });

    it("treats a non-chat JSON object as publishable", async () => {
        mocks.validateTemplate.mockResolvedValue({
            valid: false,
            diagnostics: [
                {
                    code: "API_TYPE_OPERATION_MISMATCH",
                    path: "$",
                    message: "A Chat API Type is required",
                },
            ],
        });

        await expect(validateTemplateForPublish(template('{"input":"hello"}'))).resolves.toEqual({
            valid: true,
            diagnostics: [],
        });
    });

    it("still rejects a non-chat body that is not a JSON object", async () => {
        mocks.validateTemplate.mockResolvedValue({
            valid: false,
            diagnostics: [
                {
                    code: "API_TYPE_OPERATION_MISMATCH",
                    path: "$",
                    message: "A Chat API Type is required",
                },
            ],
        });

        await expect(validateTemplateForPublish(template("[]"))).resolves.toMatchObject({
            valid: false,
        });
        await expect(validateTemplateForPublish(template("{"))).resolves.toMatchObject({
            valid: false,
        });
    });
});
