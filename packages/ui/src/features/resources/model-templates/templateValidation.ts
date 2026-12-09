import {
    validateTemplate as validateViaApi,
    type ApiRequestTemplate,
    type TemplateDiagnostic,
} from "../../../services/apiRequestTemplates";

export interface TemplateValidationResult {
    valid: boolean;
    diagnostics: TemplateDiagnostic[];
}

/**
 * task-2199 / WUI-014: the CP validate endpoint is still chat-only. A published non-chat
 * template must not be dead just because the chat shape does not apply. Until CP grows an
 * operation-specific validator, a non-chat body only needs to be one strict JSON object;
 * CP repeats the same check before persisting a published revision.
 */
export async function validateTemplateForPublish(
    template: ApiRequestTemplate,
): Promise<TemplateValidationResult> {
    const result = await validateViaApi(template);
    const chatOnly =
        result.diagnostics.length > 0 &&
        result.diagnostics.every((item) => item.code === "API_TYPE_OPERATION_MISMATCH");
    if (!result.valid && chatOnly) {
        try {
            const body: unknown = JSON.parse(template.bodySource);
            if (body !== null && typeof body === "object" && !Array.isArray(body)) {
                return { valid: true, diagnostics: [] };
            }
        } catch {
            // Keep the original diagnostics when the body is not JSON.
        }
    }
    return result;
}
