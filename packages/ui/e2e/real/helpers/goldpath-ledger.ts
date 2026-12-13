/**
 * goldpath 夹具的脱敏台账、账号注册与登录头。
 *
 * <p>由 `goldpath.ts` 拆分而来。
 */
import {
    expect,
    type APIRequestContext,
    type Page,
    type Response,
    type TestInfo,
} from "@playwright/test";
import { generateE2EPassword } from "./password";

export const GOLDPATH_CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

export const MAX_SUMMARY_CHARS = 600;
export const SENSITIVE_KEY = /access.?token|refresh.?token|password|secret|api.?key|authorization/i;

export type GoldPathAccount = {
    email: string;
    password: string;
    accessToken: string;
    userId: string;
};

export type ResponseRecord = {
    step: string;
    method: string;
    path: string;
    status: number;
    body: string;
};

export function redact(value: unknown): unknown {
    if (Array.isArray(value)) return value.map(redact);
    if (!value || typeof value !== "object") return value;
    return Object.fromEntries(
        Object.entries(value).map(([key, entry]) => [
            key,
            SENSITIVE_KEY.test(key) ? "[REDACTED]" : redact(entry),
        ]),
    );
}

export function summarizeBody(raw: string): string {
    if (!raw) return "";
    try {
        return JSON.stringify(redact(JSON.parse(raw))).slice(0, MAX_SUMMARY_CHARS);
    } catch {
        return raw
            .replace(
                /(accessToken|refreshToken|password|apiKey)"?\s*:\s*"[^"]*"/gi,
                "$1=[REDACTED]",
            )
            .replace(/\s+/g, " ")
            .slice(0, MAX_SUMMARY_CHARS);
    }
}

export class GoldPathLedger {
    private readonly records: ResponseRecord[] = [];

    async record(
        step: string,
        response: Response,
        options: { includeBody?: boolean } = {},
    ): Promise<void> {
        const request = response.request();
        const path = new URL(response.url()).pathname;
        let body = "";
        if (options.includeBody !== false) {
            try {
                body = summarizeBody(await response.text());
            } catch (cause) {
                body = `body unavailable: ${cause instanceof Error ? cause.message : String(cause)}`;
            }
        }
        this.records.push({
            step,
            method: request.method(),
            path,
            status: response.status(),
            body,
        });
        if (this.records.length > 20) this.records.shift();
    }

    describe(step: string): string {
        const last = this.records.at(-1);
        if (!last) return `${step}; no HTTP response recorded yet`;
        return [
            step,
            `last=${last.status} ${last.method} ${last.path}`,
            last.body ? `body=${last.body}` : "",
        ]
            .filter(Boolean)
            .join("; ");
    }

    async attachOnFailure(testInfo: TestInfo, page: Page, cause: unknown): Promise<void> {
        const payload = {
            url: page.url(),
            failure: summarizeBody(cause instanceof Error ? cause.message : String(cause)),
            responses: this.records,
        };
        await testInfo.attach("goldpath-failure-summary.json", {
            body: JSON.stringify(payload, null, 2),
            contentType: "application/json",
        });
    }
}

export async function registerGoldPathAccount(
    request: APIRequestContext,
    tag: string,
): Promise<GoldPathAccount> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const email = `${tag}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}@test.local`;
    const response = await request.post(`${GOLDPATH_CP_URL}/api/v1/auth/register`, {
        data: { email, password, name: `GoldPath ${tag}` },
    });
    const body = await response.text();
    expect([200, 201], `register ${response.status()}: ${body}`).toContain(response.status());
    const payload = JSON.parse(body) as {
        accessToken?: string;
        user?: { id?: string };
    };
    expect(payload.accessToken, "register must issue an access token").toBeTruthy();
    expect(payload.user?.id, "register must return the user id").toBeTruthy();
    return {
        email,
        password,
        accessToken: payload.accessToken!,
        userId: payload.user!.id!,
    };
}

export function goldPathHeaders(account: GoldPathAccount, workspaceId?: string) {
    return {
        Authorization: `Bearer ${account.accessToken}`,
        "Content-Type": "application/json",
        ...(workspaceId ? { "X-Workspace-Id": workspaceId } : {}),
    };
}
