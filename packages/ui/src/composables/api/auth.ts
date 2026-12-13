/* Auth API re-exported by composables/api.ts. */
import { request } from "./_core";
import type { ApiUserCapabilities, ApiWorkspace } from "./_types";

export interface ApiAuthUser {
    id: string;
    email: string | null;
    username?: string;
    name?: string;
    workspaceId?: string | null;
    capabilities?: ApiUserCapabilities;
}
export interface FirstRunAccountDisclosure {
    state: "generated-secret" | "operator-provided";
    account: { email: string; username: string };
    secret?: { value?: string; issuedAt?: string } | null;
    source?: "env" | null;
}

export const authApi = {
    discloseFirstRunAccount() {
        return request<FirstRunAccountDisclosure>("/bootstrap/first-run-account", {
            method: "POST",
            cache: "no-store",
        });
    },
    rewriteFirstRunAccount(password: string, username?: string) {
        return request<{ account: { email: string; username: string }; secretRevoked: boolean }>(
            "/bootstrap/first-run-account/rewrite",
            {
                method: "POST",
                cache: "no-store",
                body: JSON.stringify({ password, ...(username ? { username } : {}) }),
            },
        );
    },
    login(identifier: string, password: string) {
        return request<{
            accessToken: string;
            refreshToken: string;
            user: ApiAuthUser;
            // CP returns null when the account has no workspace (registration does not create one).

            workspaceId?: string | null;
            workspace?: ApiWorkspace | null;
        }>("/auth/login", {
            method: "POST",
            body: JSON.stringify({ identifier, password }),
        });
    },
    register(input: { email?: string; password: string; name: string; username?: string }) {
        const { email, password, name, username } = input;
        // Local mode may omit the password (server generates one).
        // Optional username; blank derives one from email.
        // email is optional; when blank the field is omitted entirely (the CP stores
        // NULL) instead of sending an empty string.
        const body: Record<string, string | undefined> = {
            email: email || undefined,
            password: password || undefined,
            name,
            username: username || undefined,
        };
        return request<{
            accessToken: string;
            refreshToken: string;
            user: ApiAuthUser;
            // CP returns null when the account has no workspace (registration does not create one).

            workspaceId?: string | null;
            workspace?: ApiWorkspace | null;
        }>("/auth/register", {
            method: "POST",
            body: JSON.stringify(body),
        });
    },
    me() {
        return request<ApiAuthUser>("/auth/me");
    },
    bootstrapStatus() {
        return request<{ initialized: boolean }>("/auth/bootstrap-status");
    },
};
