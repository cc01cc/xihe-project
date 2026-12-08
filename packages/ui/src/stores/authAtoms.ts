/** task-758：认证面稳定错误码 → 本地化文案。 */
export const AUTH_ERROR_KEYS: Record<string, string> = {
    INVALID_CREDENTIALS: "authErrors.invalidCredentials",
    AUTH_RATE_LIMITED: "authErrors.rateLimited",
    USERNAME_INVALID: "authErrors.usernameInvalid",
    USERNAME_TAKEN: "authErrors.usernameTaken",
    EMAIL_TAKEN: "authErrors.emailTaken",
    INVALID_REQUEST: "authErrors.invalidRequest",
    VALIDATION_FAILED: "authErrors.invalidRequest",
    FIRST_RUN_ACCOUNT_UNAVAILABLE: "authErrors.firstRunUnavailable",
    FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED: "authErrors.firstRunDisclosed",
};

/**
 * task-902：CP 的 canonical atom 名（action: / cap:）在读取边界归一化一次。
 * body action 比较只认裸名；cap: 不参与 action 比较。
 */
export function bareAtom(value: string | null | undefined): string | null {
    if (typeof value !== "string" || value === "") return null;
    if (value.startsWith("cap:")) return null;
    return value.startsWith("action:") ? value.slice("action:".length) : value;
}

export function bareAtoms(values: readonly string[]): Set<string> {
    return new Set(
        values.map((value) => bareAtom(value)).filter((value): value is string => value !== null),
    );
}
