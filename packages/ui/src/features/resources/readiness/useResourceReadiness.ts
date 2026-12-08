import { ref } from "vue";
import { ApiError, api, request } from "../../../composables/api";
import { listInstanceMcpServers } from "../../../services/instanceResources";

/**
 * task-2134/task-2135: read-only projection of the resources a fresh instance actually has.
 *
 * <p>Every section is sourced from an existing read face — no new catalog or seed model:</p>
 * <ul>
 *   <li>agents: `GET /workspaces/{id}/agents` (`isDefault` is server-derived).</li>
 *   <li>skills: `GET /skills` (instance definitions) plus the default agent's bindings.</li>
 *   <li>mcp: `GET /instance/mcp/catalog` and `GET /instance/mcp` (instance-admin only).</li>
 * </ul>
 *
 * <p>A failed read must stay visible as a state; it must never be collapsed into
 * "not installed", because that would turn a permission or outage problem into a false
 * product claim.</p>
 */

export type ResourceReadinessState = "ready" | "empty" | "unavailable" | "unreadable";

export interface SkillReadinessItem {
    skillId: string;
    name: string;
    bound: boolean;
}

export interface ResourceReadinessSnapshot {
    agents: {
        state: ResourceReadinessState;
        total: number;
        defaultAgentName: string | null;
        errorCode: string | null;
    };
    skills: {
        state: ResourceReadinessState;
        available: number;
        items: SkillReadinessItem[];
        boundKnown: boolean;
        boundCount: number;
        errorCode: string | null;
    };
    mcp: {
        state: ResourceReadinessState;
        catalog: number;
        installed: number;
        enabled: number;
        errorCode: string | null;
    };
}

interface CatalogPayload {
    entries?: unknown;
}

export interface ResourceReadinessOptions {
    workspaceId: string | null;
    canManageInstance: boolean;
}

type Settled<T> = { ok: true; value: T } | { ok: false; cause: unknown };

async function settle<T>(promise: Promise<T>): Promise<Settled<T>> {
    try {
        return { ok: true, value: await promise };
    } catch (cause) {
        return { ok: false, cause };
    }
}

export const WORKSPACE_UNAVAILABLE_CODE = "WORKSPACE_REQUIRED";
export const PERMISSION_UNAVAILABLE_CODE = "PERMISSION_REQUIRED";

function errorCodeOf(cause: unknown): string {
    if (cause instanceof ApiError) return cause.problem.code || `HTTP_${cause.problem.status}`;
    return "READ_FAILED";
}

function stateOfFailure(cause: unknown): ResourceReadinessState {
    if (
        cause instanceof ApiError &&
        (cause.problem.status === 401 || cause.problem.status === 403)
    ) {
        return "unavailable";
    }
    return "unreadable";
}

export function emptySnapshot(): ResourceReadinessSnapshot {
    return {
        agents: { state: "empty", total: 0, defaultAgentName: null, errorCode: null },
        skills: {
            state: "empty",
            available: 0,
            items: [],
            boundKnown: false,
            boundCount: 0,
            errorCode: null,
        },
        mcp: { state: "empty", catalog: 0, installed: 0, enabled: 0, errorCode: null },
    };
}

export function useResourceReadiness() {
    const snapshot = ref<ResourceReadinessSnapshot>(emptySnapshot());
    const loading = ref(false);
    let sequence = 0;

    async function load(options: ResourceReadinessOptions): Promise<void> {
        const current = ++sequence;
        loading.value = true;
        const next = emptySnapshot();
        try {
            const [agentsResult, skillsResult, catalogResult, serversResult] = await Promise.all([
                options.workspaceId
                    ? settle(api.getWorkspaceAgents(options.workspaceId))
                    : Promise.resolve<Settled<Awaited<ReturnType<typeof api.getWorkspaceAgents>>>>({
                          ok: false,
                          cause: new ApiError({
                              code: WORKSPACE_UNAVAILABLE_CODE,
                              status: 409,
                              requestId: "",
                          }),
                      }),
                settle(api.listSkillDefinitions("instance")),
                options.canManageInstance
                    ? settle(request<CatalogPayload>("/instance/mcp/catalog"))
                    : Promise.resolve<Settled<CatalogPayload>>({
                          ok: false,
                          cause: new ApiError({
                              code: PERMISSION_UNAVAILABLE_CODE,
                              status: 403,
                              requestId: "",
                          }),
                      }),
                options.canManageInstance
                    ? settle(listInstanceMcpServers())
                    : Promise.resolve<Settled<Awaited<ReturnType<typeof listInstanceMcpServers>>>>({
                          ok: false,
                          cause: new ApiError({
                              code: PERMISSION_UNAVAILABLE_CODE,
                              status: 403,
                              requestId: "",
                          }),
                      }),
            ]);

            if (current !== sequence) return;

            if (agentsResult.ok) {
                const agents = agentsResult.value;
                const defaultAgent = agents.find((agent) => agent.isDefault) ?? null;
                next.agents = {
                    state: defaultAgent ? "ready" : "empty",
                    total: agents.length,
                    defaultAgentName: defaultAgent?.name ?? null,
                    errorCode: null,
                };
            } else {
                next.agents = {
                    state: stateOfFailure(agentsResult.cause),
                    total: 0,
                    defaultAgentName: null,
                    errorCode: errorCodeOf(agentsResult.cause),
                };
            }

            if (skillsResult.ok) {
                const definitions = skillsResult.value;
                next.skills = {
                    state: definitions.length > 0 ? "ready" : "empty",
                    available: definitions.length,
                    items: definitions.map((definition) => ({
                        skillId: definition.skillId,
                        name: definition.name,
                        bound: false,
                    })),
                    boundKnown: false,
                    boundCount: 0,
                    errorCode: null,
                };
            } else {
                next.skills = {
                    state: stateOfFailure(skillsResult.cause),
                    available: 0,
                    items: [],
                    boundKnown: false,
                    boundCount: 0,
                    errorCode: errorCodeOf(skillsResult.cause),
                };
            }

            const catalogCount =
                catalogResult.ok && Array.isArray(catalogResult.value.entries)
                    ? catalogResult.value.entries.length
                    : 0;
            const servers = serversResult.ok ? serversResult.value.servers : [];
            const mcpFailures: unknown[] = [];
            if (!catalogResult.ok) mcpFailures.push(catalogResult.cause);
            if (!serversResult.ok) mcpFailures.push(serversResult.cause);
            if (mcpFailures.length > 0) {
                const unavailable = mcpFailures.every(
                    (cause) => stateOfFailure(cause) === "unavailable",
                );
                next.mcp = {
                    state: unavailable ? "unavailable" : "unreadable",
                    catalog: catalogCount,
                    installed: servers.length,
                    enabled: servers.filter((server) => server.enabled).length,
                    errorCode: errorCodeOf(mcpFailures[0]),
                };
            } else {
                next.mcp = {
                    state: catalogCount > 0 || servers.length > 0 ? "ready" : "empty",
                    catalog: catalogCount,
                    installed: servers.length,
                    enabled: servers.filter((server) => server.enabled).length,
                    errorCode: null,
                };
            }

            if (
                agentsResult.ok &&
                next.agents.defaultAgentName &&
                options.workspaceId &&
                skillsResult.ok
            ) {
                const defaultAgent = agentsResult.value.find((agent) => agent.isDefault);
                if (defaultAgent) {
                    const bindings = await settle(
                        api.getAgentSkills(options.workspaceId, defaultAgent.principalId),
                    );
                    if (current === sequence && bindings.ok) {
                        const boundIds = new Set(bindings.value.map((binding) => binding.skillId));
                        const items = next.skills.items.map((item) => ({
                            ...item,
                            bound: boundIds.has(item.skillId),
                        }));
                        next.skills = {
                            ...next.skills,
                            items,
                            boundKnown: true,
                            boundCount: items.filter((item) => item.bound).length,
                        };
                    }
                }
            }

            snapshot.value = next;
        } finally {
            if (current === sequence) loading.value = false;
        }
    }

    return { snapshot, loading, load };
}
