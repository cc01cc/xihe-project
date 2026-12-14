import type { RuntimeTranslate, TypedTranslate } from "@/i18n/useT";

import { ApiError } from "../../../composables/api";

export function memberErrorCode(cause: unknown): string {
    return cause instanceof ApiError ? cause.problem.code : "";
}

export function memberMessage(cause: unknown, fallbackKey: string, t: RuntimeTranslate): string {
    const code = memberErrorCode(cause);
    if (code === "USER_NOT_FOUND") return t("workspace.membersUserNotFound");
    if (code === "MEMBER_ALREADY_EXISTS") return t("workspace.membersAlreadyExists");
    if (code === "LAST_OWNER") return t("workspace.membersLastOwner");
    if (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_READ_ONLY") {
        return t("workspace.membersForbidden");
    }
    return t(fallbackKey);
}

export function usernameMessage(
    error: "required" | "whitespace" | "length" | "pattern" | null,
    t: TypedTranslate,
): string {
    switch (error) {
        case "required":
            return t("validation.principalNameRequired");
        case "whitespace":
            return t("validation.principalNameWhitespace");
        case "length":
            return t("validation.usernameTooLong");
        case "pattern":
            return t("validation.principalNamePattern");
        default:
            return "";
    }
}
