import { errorCopyKey } from "../../../lib/errorMessages";

/**
 * Chat-only copy for the two business refusals that must never surface as a raw CP code.
 *
 * Every other code resolves through the shared table in `lib/errorMessages`, so the chat surface
 * only owns the keys whose wording is specific to the composer.
 */
export function chatErrorCopyKey(code: string | null | undefined): string | null {
    switch ((code ?? "").trim()) {
        case "NO_RECIPIENT":
            return "chat.noRecipientToast";
        case "API_TYPE_REBIND_REQUIRED":
            return "chat.rebindRequiredToast";
        default:
            return errorCopyKey(code);
    }
}
