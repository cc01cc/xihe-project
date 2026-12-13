/**
 * 实例 MCP 节点的读 / 建 / 改 / 删与探测。
 *
 * 从 `instanceResources.ts` 整段外移，引用共享底座。
 */
import { request } from "../composables/api";
import {
    BASE,
    asRecord,
    nullableStr,
    num,
    str,
    wireStateOf,
    withId,
} from "./instanceResourceShared";
import type {
    InstanceMcpCreateRequest,
    InstanceMcpListResponse,
    InstanceMcpProbeResult,
    InstanceMcpServer,
    InstanceMcpUpdateRequest,
} from "./instanceResourceShared";
/* ------------------------------------------------------------------ */
/* mcp（实例级 MCP 注册表）                                             */
/* ------------------------------------------------------------------ */

/**
 * 实例级 MCP：实例注册表 + 与工作区级「继承 + 工作区可覆盖同名」；
 * 唯一标识用 name；五个操作都要求 cap:instance:admin。
 */

function normalizeMcpServer(value: unknown): InstanceMcpServer {
    const raw = asRecord(value);
    return {
        id: str(raw.id) || str(raw.serverId) || str(raw.name),
        name: str(raw.name),
        transport: str(raw.transport) || str(raw.type) || "http",
        url: nullableStr(raw.url),
        command: nullableStr(raw.command),
        args: Array.isArray(raw.args)
            ? raw.args.filter((arg): arg is string => typeof arg === "string")
            : null,
        cwd: nullableStr(raw.cwd),
        enabled: raw.enabled !== false,
        toolAllowlist: Array.isArray(raw.toolAllowlist)
            ? raw.toolAllowlist.filter((tool): tool is string => typeof tool === "string")
            : null,
        credentialId: nullableStr(raw.credentialId),
        credentialScope: str(raw.credentialScope, "instance"),
        packageId: nullableStr(raw.packageId),
        packageVersion: nullableStr(raw.packageVersion),
        catalogId: nullableStr(raw.catalogId),
        createdAt: nullableStr(raw.createdAt),
        updatedAt: nullableStr(raw.updatedAt),
        states: {
            name: wireStateOf(raw, ["name"]),
            transport: wireStateOf(raw, ["transport", "type"]),
            url: wireStateOf(raw, ["url"]),
            command: wireStateOf(raw, ["command"]),
            args: wireStateOf(raw, ["args"]),
            enabled: wireStateOf(raw, ["enabled"]),
            toolAllowlist: wireStateOf(raw, ["toolAllowlist"]),
            credentialId: wireStateOf(raw, ["credentialId"]),
            credentialScope: wireStateOf(raw, ["credentialScope"]),
            packageId: wireStateOf(raw, ["packageId"]),
            catalogId: wireStateOf(raw, ["catalogId"]),
            createdAt: wireStateOf(raw, ["createdAt"]),
        },
    };
}

export function listInstanceMcpServers(): Promise<InstanceMcpListResponse> {
    return request<unknown>(BASE.mcp).then((payload) => {
        const raw = asRecord(payload);
        const rows = Array.isArray(raw.servers)
            ? raw.servers
            : Array.isArray(raw.items)
              ? raw.items
              : Array.isArray(payload)
                ? payload
                : [];
        return { servers: rows.map(normalizeMcpServer), count: num(raw.count, rows.length) };
    });
}

export function createInstanceMcpServer(
    input: InstanceMcpCreateRequest,
): Promise<InstanceMcpServer> {
    return request<unknown>(BASE.mcp, {
        method: "POST",
        body: JSON.stringify(input),
    }).then(normalizeMcpServer);
}

export function updateInstanceMcpServer(
    nameOrId: string,
    input: InstanceMcpUpdateRequest,
): Promise<InstanceMcpServer> {
    return request<unknown>(withId(BASE.mcp, nameOrId), {
        method: "PATCH",
        body: JSON.stringify(input),
    }).then(normalizeMcpServer);
}

export function deleteInstanceMcpServer(nameOrId: string): Promise<void> {
    return request<void>(withId(BASE.mcp, nameOrId), { method: "DELETE" });
}

export function probeInstanceMcpServer(nameOrId: string): Promise<InstanceMcpProbeResult> {
    // 路径是 `/{name}/probe`：只编码 name 段；把 `/probe` 一起 encode 会变成 %2F 并 404。
    return request<unknown>(`${BASE.mcp}/${encodeURIComponent(nameOrId)}/probe`, {
        method: "POST",
    }).then((payload) => {
        const raw = asRecord(payload);
        const result = raw.result;
        return {
            name: str(raw.name) || nameOrId,
            result: result === "ready" || result === "credential_required" ? result : "unreachable",
            status: typeof raw.status === "number" ? raw.status : null,
            detail: nullableStr(raw.detail),
            checkedAt: nullableStr(raw.checkedAt),
        };
    });
}
