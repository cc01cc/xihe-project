/**
 * 会话授权（grant）与审计流水（audit/entries）的公共桩。
 *
 * <p>**为什么单独成族**：工作台/聊天一进来就会读这两条，而它们在 mock 车道此前没有桩 ⇒
 * 请求落到 `/api/v1/**` 的 404 兜底路由，`page-failures` 三通道门把整条用例判红，正文断言往往全过
 * （实测 70 条残留失败里这两条占绝大多数）。判据是**缺夹具**，不是产品故障。</p>
 *
 * <p>**形状出处**：grant 照 `sessionAgentGrantModel.ts:88-103` 的 `isSessionGrantView`
 * （revision / 四数组 / sources / available / fileRoot / toolMode / diagnostics 缺一即判
 * 「Invalid session grant response」）；审计照 `composables/api/misc.ts:181-193` 的分页信封
 * （`{entries, page, size, total}`）。审计给**合法空集**——预览账号确实没有流水，编行会把空态抹掉。</p>
 *
 * <p>**revision 语义**：GET 读当前 revision（默认 1）；PUT 校验 If-Match 后 +1，便于
 * 「保存 → 重载 → 一致」这条链路在 mock 车道可验。</p>
 */
import { type Page } from "@playwright/test";

interface GrantView {
    sessionId: string;
    revision: number;
    mcpServers: string[];
    toolNames: string[] | null;
    skillIds: string[];
    credentialIds: string[] | null;
    sources: Record<"mcpServers" | "toolNames" | "skillIds" | "credentialIds", string>;
    available: { mcpServers: string[]; skillIds: string[]; credentialIds: string[] };
    fileRoot: { rootId: string; source: string };
    toolMode: "none" | "workspace";
    diagnostics: unknown[];
}

/** 默认形状 = CP 对「没配过授权的会话」给出的真实投影（全部继承工作区）。 */
function grantView(sessionId: string, revision = 1): GrantView {
    return {
        sessionId,
        revision,
        mcpServers: [],
        toolNames: null,
        skillIds: [],
        credentialIds: null,
        sources: {
            mcpServers: "workspace",
            toolNames: "workspace",
            skillIds: "workspace",
            credentialIds: "workspace",
        },
        available: { mcpServers: [], skillIds: [], credentialIds: [] },
        fileRoot: { rootId: "", source: "workspace" },
        toolMode: "workspace",
        diagnostics: [],
    };
}

export async function installSessionGrantAndAuditStubs(page: Page): Promise<void> {
    const grants = new Map<string, GrantView>();

    await page.route("**/api/v1/sessions/*/grant", async (route) => {
        const request = route.request();
        const method = request.method();
        const sessionId = new URL(request.url()).pathname.split("/").slice(-2)[0] ?? "";
        const current = grants.get(sessionId) ?? grantView(sessionId);
        if (method === "GET") {
            grants.set(sessionId, current);
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(current),
            });
            return;
        }
        if (method === "PUT" || method === "PATCH") {
            const ifMatch = request.headers()["if-match"];
            if (typeof ifMatch === "string" && ifMatch.trim() !== String(current.revision)) {
                await route.fulfill({
                    status: 409,
                    contentType: "application/json",
                    body: JSON.stringify({ code: "SESSION_GRANT_STALE" }),
                });
                return;
            }
            let body: Record<string, unknown> = {};
            try {
                body = JSON.parse(request.postData() ?? "{}") as Record<string, unknown>;
            } catch {
                await route.fulfill({
                    status: 400,
                    contentType: "application/json",
                    body: JSON.stringify({ code: "INVALID_REQUEST" }),
                });
                return;
            }
            const field = (key: string, fallback: string[] | null) => {
                if (body[key] === null) return null;
                return Array.isArray(body[key]) ? (body[key] as string[]) : fallback;
            };
            const next: GrantView = {
                ...current,
                revision: current.revision + 1,
                mcpServers: field("mcpServers", current.mcpServers) ?? [],
                toolNames: field("toolNames", current.toolNames),
                skillIds: field("skillIds", current.skillIds) ?? [],
                credentialIds: field("credentialIds", current.credentialIds),
                sources: {
                    mcpServers: body.mcpServers === null ? "workspace" : "session",
                    toolNames: body.toolNames === null ? "workspace" : "session",
                    skillIds: body.skillIds === null ? "workspace" : "session",
                    credentialIds: body.credentialIds === null ? "workspace" : "session",
                },
            };
            grants.set(sessionId, next);
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(next),
            });
            return;
        }
        await route.fulfill({
            status: 405,
            contentType: "application/json",
            body: JSON.stringify({ code: "METHOD_NOT_ALLOWED" }),
        });
    });

    await page.route("**/api/v1/audit/entries**", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const rawPage = Number(url.searchParams.get("page") ?? 0);
        const rawSize = Number(url.searchParams.get("size") ?? 20);
        const pageNo = Number.isFinite(rawPage) ? Math.max(Math.trunc(rawPage), 0) : 0;
        const size = Number.isFinite(rawSize)
            ? Math.min(Math.max(Math.trunc(rawSize), 1), 200)
            : 20;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ entries: [], page: pageNo, size, total: 0 }),
        });
    });
}
