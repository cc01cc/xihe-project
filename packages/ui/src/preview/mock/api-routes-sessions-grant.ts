/**
 * 会话级授权（session grant）的预览实现：GET 读投影、PUT 带 If-Match 写。
 *
 * <p>**为什么单独一个文件**：宿主文件 `api-routes-sessions.ts` 的行数已经贴到 oxlint
 * `max-lines` 的 500 上限；grant 自成一体的读/写面（自己的夹具 + 假 revision 推进），
 * 拆出来不改变路由顺序，也不再挤占宿主预算。</p>
 *
 * <p>**形状判据**：`sessionAgentGrantModel.ts:88-103` 的 `isSessionGrantView` 要求
 * revision / 四个数组 / sources / available / fileRoot / toolMode 齐全，缺一即成
 * 「Invalid session grant response」。revision 由 If-Match 校验，不匹配回 409
 * `SESSION_GRANT_STALE`（前端据此显示「已被他人修改」）。</p>
 */
import { type MockRouteContext } from "./api-server-support";
import { mockSessions } from "./data/sessions";

/**
 * 会话授权的预览态：默认全部「继承工作区」（sources 全 workspace、四字段空集），
 * 这是 CP 对一个没配过授权的会话给出的真实形状 —— 不编造已授权数据。
 * 写面（PUT）在内存里推进 revision，让「保存 → 重载 → 一致」这条链路在预览车道可验。
 */
interface SessionGrantPreview {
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

const mockSessionGrants: Record<string, SessionGrantPreview> = {};

function sessionGrantView(sessionId: string): SessionGrantPreview {
    return {
        sessionId,
        revision: 1,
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
        available: {
            mcpServers: [],
            skillIds: [],
            credentialIds: [],
        },
        fileRoot: { rootId: "", source: "workspace" },
        toolMode: "workspace",
        diagnostics: [],
    };
}

/**
 * 会话级授权（`SessionAgentGrantPanel.vue:353-418`）：GET 读投影、PUT 带 If-Match 写。
 *
 * <p>返回 `true` = 本路由已接管（包括 404/405 这类明确的错误响应）；`false` = 不是 grant 路由，
 * 交给宿主继续匹配。</p>
 */
export function handleSessionGrantRoute(ctx: MockRouteContext): boolean {
    const { path, req, respond } = ctx;
    const grantMatch = path.match(/^\/sessions\/([^/]+)\/grant$/);
    if (!grantMatch) return false;
    const sessionId = grantMatch[1];
    if (!mockSessions.some((item) => item.id === sessionId)) {
        respond(404, { code: "SESSION_NOT_FOUND" });
        return true;
    }
    const method = req.method ?? "GET";
    if (method === "GET") {
        if (!mockSessionGrants[sessionId]) {
            mockSessionGrants[sessionId] = sessionGrantView(sessionId);
        }
        respond(200, mockSessionGrants[sessionId]);
        return true;
    }
    if (method === "PUT") {
        if (!mockSessionGrants[sessionId]) {
            mockSessionGrants[sessionId] = sessionGrantView(sessionId);
        }
        const current = mockSessionGrants[sessionId];
        const ifMatch = req.headers["if-match"];
        if (typeof ifMatch === "string" && ifMatch.trim() !== String(current.revision)) {
            respond(409, { code: "SESSION_GRANT_STALE" });
            return true;
        }
        let raw = "";
        req.on("data", (chunk) => {
            raw += String(chunk);
        });
        req.on("end", () => {
            let body: Record<string, unknown> = {};
            try {
                body = JSON.parse(raw || "{}") as Record<string, unknown>;
            } catch {
                respond(400, { code: "INVALID_REQUEST", detail: "grant body is not JSON" });
                return;
            }
            const field = (key: string, fallback: string[] | null) => {
                if (body[key] === null) return null;
                return Array.isArray(body[key]) ? (body[key] as string[]) : fallback;
            };
            const next = {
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
            mockSessionGrants[sessionId] = next;
            respond(200, next);
        });
        return true;
    }
    respond(405, { code: "METHOD_NOT_ALLOWED" });
    return true;
}
