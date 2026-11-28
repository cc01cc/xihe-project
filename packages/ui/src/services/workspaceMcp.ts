import { request, workspaceHeaders } from "../composables/api";

/**
 * task-1505 · 工作区 MCP 开关的服务层（task-1504 的 CP 端点）。
 *
 * <p>两个面各管一件事：`mcp-effective` = 成员可读的有效清单（只含展示字段与启用态），
 * `mcp-settings` = `workspace:admin` 读写的关闭清单（**实例管理员不自动放行**）。UI 不新建/编辑/删除服务器 ——
 * 注册面只在实例资源区的「工具 → MCP」。</p>
 *
 * <p><b>wire 对齐</b>：task-1504 的 CP 代码开工期间出现在工作树（`WorkspaceMcpScopeService`），
 * 这里的形状按它的真实 DTO 对齐 ——
 * `mcp-effective` → `{ servers: [{ name, transport, label, enabled }], count }`；
 * `mcp-settings` → `{ disabled: string[], count }`（PUT body 同形）。
 * 归一化仍接受常见别名（`items`/`tools`、`providerLabel`/`provider`/`source`、
 * `disabledServers`），CP 字段改名时不要求调用方跟着改。</p>
 *
 * <p><b>注意</b>：CP 的 effective 只返回「实例已启用 ∩ 未被本工作区关闭」的条目 ——
 * 已关闭的 server 不在里面。owner 需要重新打开时，UI 必须并上 `mcp-settings.disabled`
 * 里缺失的名字（见 `WorkspaceMcpPanel#toRows`），不能假设 effective 自带已关闭行。</p>
 */

export interface WorkspaceMcpTool {
    name: string;
    transport: string;
    providerLabel: string;
    /** 未给出时由关闭清单 / 默认 true 派生，调用方不要把它当「wire 一定有」。 */
    enabled: boolean;
}

type JsonObject = Record<string, unknown>;

function effectivePath(workspaceId: string): string {
    return `/workspaces/${encodeURIComponent(workspaceId)}/mcp-effective`;
}

function settingsPath(workspaceId: string): string {
    return `/workspaces/${encodeURIComponent(workspaceId)}/mcp-settings`;
}

function asObject(value: unknown): JsonObject | null {
    return typeof value === "object" && value !== null && !Array.isArray(value)
        ? (value as JsonObject)
        : null;
}

function readString(record: JsonObject, keys: readonly string[]): string {
    for (const key of keys) {
        const value = record[key];
        if (typeof value === "string" && value.trim().length > 0) return value.trim();
    }
    return "";
}

function readBoolean(record: JsonObject, keys: readonly string[]): boolean | null {
    for (const key of keys) {
        const value = record[key];
        if (typeof value === "boolean") return value;
    }
    return null;
}

function readList(payload: unknown, keys: readonly string[]): unknown[] {
    if (Array.isArray(payload)) return payload;
    const record = asObject(payload);
    if (record === null) return [];
    for (const key of keys) {
        const value = record[key];
        if (Array.isArray(value)) return value;
    }
    return [];
}

function normalizeTool(value: unknown): WorkspaceMcpTool | null {
    const record = asObject(value);
    if (record === null) return null;
    const name = readString(record, ["name", "serverName", "server", "id"]);
    if (name.length === 0) return null;
    return {
        name,
        transport: readString(record, ["transport", "type", "protocol"]),
        providerLabel: readString(record, [
            "providerLabel",
            "providerName",
            "provider",
            "label",
            "sourceLabel",
            "source",
        ]),
        enabled: readBoolean(record, ["enabled", "active", "isEnabled"]) ?? true,
    };
}

function normalizeDisabled(payload: unknown): string[] {
    const list = readList(payload, ["disabled", "disabledServers", "mcpDisabled", "servers"]);
    return list.filter((item): item is string => typeof item === "string" && item.length > 0);
}

/** `GET /workspaces/{id}/mcp-effective` —— 成员可读；不返回任何凭据或出口地址原始值。 */
export async function fetchWorkspaceMcpEffective(workspaceId: string): Promise<WorkspaceMcpTool[]> {
    const payload = await request<unknown>(effectivePath(workspaceId), {
        headers: workspaceHeaders(workspaceId),
    });
    return readList(payload, ["items", "tools", "servers", "effective"])
        .map(normalizeTool)
        .filter((tool): tool is WorkspaceMcpTool => tool !== null);
}

/** `GET /workspaces/{id}/mcp-settings` —— 只有工作区 owner（或等价能力位）可读。 */
export async function fetchWorkspaceMcpDisabled(workspaceId: string): Promise<string[]> {
    const payload = await request<unknown>(settingsPath(workspaceId), {
        headers: workspaceHeaders(workspaceId),
    });
    return normalizeDisabled(payload);
}

/** `PUT /workspaces/{id}/mcp-settings` —— 整体替换关闭清单。 */
export async function saveWorkspaceMcpDisabled(
    workspaceId: string,
    disabled: readonly string[],
): Promise<void> {
    await request<unknown>(settingsPath(workspaceId), {
        method: "PUT",
        headers: workspaceHeaders(workspaceId),
        body: JSON.stringify({ disabled: [...disabled] }),
    });
}
