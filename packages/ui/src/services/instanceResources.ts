/**
 * 实例资源服务（凭据 / 代理 / MCP）—— **再导出枢纽**。
 *
 * <p>实现按域拆到同目录子模块（shared / credentials / agents / mcp）；本文件只保留对外
 * 导出面，所有原导出名逐字保留，消费方零改动。</p>
 */

/** 共用底座（BASE / 类型 / 工具） */
export { BASE, wireStateOf } from "./instanceResourceShared";
export type {
    InstanceCredential,
    InstanceCredentialListResponse,
    InstanceCredentialCreateRequest,
    InstanceCredentialRevealResponse,
    InstanceCredentialField,
    InstanceMcpCreateRequest,
    InstanceMcpField,
    InstanceMcpListResponse,
    InstanceMcpProbeResult,
    InstanceMcpProbeState,
    InstanceMcpServer,
    InstanceMcpUpdateRequest,
    FieldState,
    FieldStates,
} from "./instanceResourceShared";

/** 凭据 */
export {
    listInstanceCredentials,
    createInstanceCredential,
    updateInstanceCredential,
    deleteInstanceCredential,
    revealInstanceCredential,
} from "./instanceResourceCredentials";

/** 代理 */
export {
    normalizeModelWhitelist,
    sameModelWhitelist,
    listInstanceAgents,
    createInstanceAgent,
    updateInstanceAgent,
    deleteInstanceAgent,
} from "./instanceResourceAgents";
export type {
    InstanceAgent,
    InstanceAgentListResponse,
    InstanceAgentCreateRequest,
    InstanceAgentCreateView,
    InstanceAgentUpdateRequest,
    InstanceAgentUpdateView,
    InstanceAgentField,
    ModelWhitelist,
} from "./instanceResourceAgents";

/** MCP */
export {
    listInstanceMcpServers,
    createInstanceMcpServer,
    updateInstanceMcpServer,
    deleteInstanceMcpServer,
    probeInstanceMcpServer,
} from "./instanceResourceMcp";
