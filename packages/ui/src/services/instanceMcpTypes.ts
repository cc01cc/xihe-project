import type { FieldStates } from "./fieldState";

/** 实例级 MCP 注册表字段（唯一标识是 name）。 */
export type InstanceMcpField =
    | "name"
    | "transport"
    | "url"
    | "command"
    | "args"
    | "enabled"
    | "toolAllowlist"
    | "credentialId"
    | "credentialScope"
    | "packageId"
    | "catalogId"
    | "createdAt";

export interface InstanceMcpServer {
    id: string;
    name: string;
    transport: string;
    url: string | null;
    command: string | null;
    args: string[] | null;
    cwd: string | null;
    enabled: boolean;
    /** `null` = 不限制工具；有值 = 只暴露名单内的工具。 */
    toolAllowlist: string[] | null;
    credentialId: string | null;
    credentialScope: string;
    packageId: string | null;
    packageVersion: string | null;
    catalogId: string | null;
    createdAt: string | null;
    updatedAt: string | null;
    states: FieldStates<InstanceMcpField>;
}

export interface InstanceMcpListResponse {
    servers: InstanceMcpServer[];
    count: number;
}

export interface InstanceMcpCreateRequest {
    name: string;
    transport: string;
    url?: string;
    command?: string;
    args?: string[];
    cwd?: string;
    enabled?: boolean;
    toolAllowlist?: string[];
    credentialId?: string;
}

/** PATCH 语义：出现的键才替换；`credentialId: ""` 解绑，`toolAllowlist: []` 清白名单。 */
export type InstanceMcpUpdateRequest = Omit<Partial<InstanceMcpCreateRequest>, "name">;

export type InstanceMcpProbeState = "ready" | "credential_required" | "unreachable";

export interface InstanceMcpProbeResult {
    name: string;
    result: InstanceMcpProbeState;
    status: number | null;
    detail: string | null;
    checkedAt: string | null;
}
