import { errorCopyKey } from "../../../lib/errorMessages";

/**
 * task-1512: chat-only copy for the two business refusals that must never surface as a raw CP code.
 *
 * <p>`lib/errorMessages` is outside this card's write scope, so the chat surface owns the mapping
 * and falls back to the shared table for every other code.</p>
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
