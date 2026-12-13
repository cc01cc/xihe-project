/**
 * 模型层：会话模型绑定、工作区主体默认模型、运行期模型来源判定。
 *
 * <p>从 `stores/config.ts` 抽出：只经 ctx 读写三个 ref（modelCache / mergedConfig /
 * sessionModels），内部自建「主体默认」的两份状态；判据与注释原样搬家。</p>
 */
import { ref } from "vue";
import type { Ref } from "vue";
import type { ModelCache } from "../types/provider";
import type { SessionModelBinding } from "../types";
import type { ChatModelSourceResolution } from "./configDomains";
import { api } from "../composables/api";
import { parseLlmProfileValue } from "../services/llmProviderProfile";
import { logger } from "../lib/logger";
import { readActiveWorkspaceId, readTabWorkspaceId } from "../lib/workspaceContext";
import {
    defaultAgentPrincipalId,
    resolveChatModelSource,
} from "../features/workspace/chat/modelDisplay";
import { useSessionParticipantsStore } from "../features/workspace/stores/sessionParticipants";
import { useSessionStore } from "./session";

interface ConfigModelLayerContext {
    modelCache: Ref<ModelCache>;
    mergedConfig: Ref<Record<string, Record<string, string>>>;
    sessionModels: Ref<Record<string, SessionModelBinding>>;
}

export function useConfigModelLayer(ctx: ConfigModelLayerContext) {
    const { modelCache, mergedConfig, sessionModels } = ctx;

    const workspaceAgentDefaults = ref<
        Record<string, Record<string, { provider: string; model: string } | null>>
    >({});
    const workspaceAgentDefaultsInflight = new Map<string, Promise<void>>();
    /**
     * 按 workspaceId 记"这份主体默认读失败了"。
     *
     * 为什么需要它：`ensureWorkspaceAgentDefaults` 失败时把该工作区写成 `{}`（与"读到但没有默认"
     * 同形），于是 `getChatModelSource` 会把「没读到」判成「主体没有默认」再回落到 profile，
     * 最后甚至可能落在 `none` 显示"未绑定模型" —— 取不到来源时不许猜。
     * 失败面单独记，展示层据此画「来源未知」而不是「没有来源」。
     */
    const workspaceAgentDefaultsFailed = ref<Record<string, boolean>>({});

    function getActiveModel(sessionId: string): SessionModelBinding | undefined {
        return sessionModels.value[sessionId];
    }

    function isChatModelAvailable(provider: string, model: string, connectionId?: string): boolean {
        return getChatModels(provider, connectionId).includes(model);
    }

    /**
     * Ready + chat-capable models for a provider. An empty
     * `provider` returns the union across providers (config-page candidates
     * when no provider is selected yet).
     */
    function getChatModels(provider: string, connectionId?: string): string[] {
        const entries = connectionId
            ? ([[connectionId, modelCache.value.providers?.[connectionId]]] as const)
            : Object.entries(modelCache.value.providers ?? {});
        return [
            ...new Set(
                entries.flatMap(([catalogKey, catalog]) => {
                    // Provider-keyed catalogs omit providerId; the map key IS the
                    // provider id for that shape. Scoped catalogs carry providerId explicitly.
                    const catalogProvider = catalog?.providerId ?? catalogKey;
                    if (!catalog || catalog.status !== "ready") {
                        return [];
                    }
                    if (provider && catalogProvider !== provider) {
                        return [];
                    }
                    return catalog.models
                        .filter((entry) => entry.capabilities.chat)
                        .map((entry) => entry.name);
                }),
            ),
        ];
    }

    function setSessionModel(
        sessionId: string,
        binding: {
            provider: string;
            model: string;
            connectionId?: string;
            connectionRevision?: number;
        },
    ) {
        sessionModels.value = {
            ...sessionModels.value,
            [sessionId]: {
                provider: binding.provider,
                model: binding.model,
                connectionId: binding.connectionId,
                connectionRevision: binding.connectionRevision,
            },
        };
    }

    /** 读一次工作区智能体默认模型（幂等；失败只记日志 ⇒ 来源回落 profile，不阻塞发送）。 */
    async function ensureWorkspaceAgentDefaults(workspaceId: string | null): Promise<void> {
        if (!workspaceId) return;
        if (workspaceAgentDefaults.value[workspaceId]) return;
        const inflight = workspaceAgentDefaultsInflight.get(workspaceId);
        if (inflight) return inflight;
        const task = (async () => {
            try {
                const agents = await api.getWorkspaceAgents(workspaceId);
                const defaults: Record<string, { provider: string; model: string } | null> = {};
                for (const agent of agents) {
                    const provider = (agent.defaultModelProvider ?? "").trim();
                    const model = (agent.defaultModelName ?? "").trim();
                    defaults[agent.principalId] = provider && model ? { provider, model } : null;
                }
                workspaceAgentDefaults.value = {
                    ...workspaceAgentDefaults.value,
                    [workspaceId]: defaults,
                };
            } catch (cause) {
                // 读面失败 ≠ 主体没有默认：宁可回落 profile 并把失败留在日志里，
                // 也不要把"没读到"渲染成"未绑定"（那类假否定）。
                logger.warn(
                    "workspace agent defaults read failed; model source falls back to the profile layer",
                    cause,
                );
                workspaceAgentDefaults.value = {
                    ...workspaceAgentDefaults.value,
                    [workspaceId]: {},
                };
                // 读失败要和"读到但没有默认"分开记，否则下一句就变成猜。
                workspaceAgentDefaultsFailed.value = {
                    ...workspaceAgentDefaultsFailed.value,
                    [workspaceId]: true,
                };
            } finally {
                workspaceAgentDefaultsInflight.delete(workspaceId);
            }
        })();
        workspaceAgentDefaultsInflight.set(workspaceId, task);
        return task;
    }

    /** 主体默认模型被改过后失效（抽屉保存时调用；不传 = 全部失效）。 */
    function invalidateWorkspaceAgentDefaults(workspaceId?: string): void {
        if (!workspaceId) {
            workspaceAgentDefaults.value = {};
            // 失效即作废失败标记：下次 ensure 是一条新的读取，成败都重新记。
            workspaceAgentDefaultsFailed.value = {};
            return;
        }
        const next = { ...workspaceAgentDefaults.value };
        delete next[workspaceId];
        workspaceAgentDefaults.value = next;
        if (workspaceAgentDefaultsFailed.value[workspaceId]) {
            const failedNext = { ...workspaceAgentDefaultsFailed.value };
            delete failedNext[workspaceId];
            workspaceAgentDefaultsFailed.value = failedNext;
        }
    }

    function discoveredChatModels(provider: string | null): string[] | null {
        // 清单未就绪（没有任何 provider catalog）⇒ `null` = 角标未知。
        // 绝不能把"清单还没拉到"当成"清单里没有它"（那会把角标变成假否定）。
        if (!provider || Object.keys(modelCache.value.providers ?? {}).length === 0) return null;
        return getChatModels(provider);
    }

    /**
     * **运行期模型来源**的唯一判定入口。
     *
     * 三个消费方（composer chip / SSEStream 发送 / ChatPanel 幂等签名）都读这一份，
     * 解析本身在 `chat/modelDisplay.ts` 的 `resolveChatModelSource`（与 CP 同构）。
     * 这里只做"数据够不够"的判断：名册没到 / 主体默认没读到 ⇒ `loading`，
     * 让调用方知道"现在还不知道"，而不是显示成"没有来源"。
     */
    function getChatModelSource(
        sessionId: string,
        workspaceId: string | null,
    ): ChatModelSourceResolution {
        const roster = useSessionParticipantsStore();
        const participants = roster.participants;
        const principalId = defaultAgentPrincipalId(participants);
        // 第 1 层的数据源顺序：本地镜像（手选/自动回填，含连接与修订号）→ 会话行四列（CP dispatch 的真源）。
        const mirror = sessionModels.value[sessionId];
        const mirrorBound = Boolean(
            (mirror?.provider ?? "").trim() && (mirror?.model ?? "").trim(),
        );
        const row = mirrorBound ? { complete: null, partial: false } : sessionRowBinding(sessionId);
        const sessionBinding = mirrorBound ? mirror : (row.complete ?? mirror);
        const sessionBound = Boolean(
            (sessionBinding?.provider ?? "").trim() && (sessionBinding?.model ?? "").trim(),
        );
        const profile = parseLlmProfileValue(mergedConfig.value["model-config"]?.profile);
        const pending = (): ChatModelSourceResolution => ({
            status: "loading",
            provider: null,
            model: null,
            source: "none",
            inDiscoveredList: null,
        });
        // 读失败 = 仍然不知道，**不等于**没有来源。provider/model 一律 null，
        // 由展示层画「来源未知」并指向 explain 面，绝不回落到下一层去猜。
        const unreadable = (): ChatModelSourceResolution => ({
            status: "unavailable",
            provider: null,
            model: null,
            source: "none",
            inDiscoveredList: null,
        });

        // 会话覆盖优先 ⇒ 名册还没到也不影响答案（它只会影响第 2 步）。
        if (!sessionBound) {
            // 会话行半绑（CP 409 partial_binding）：既不是"没绑"，也不能替 CP 看下一层。
            if (row.partial) return unreadable();
            if (participants === null) {
                // 名册 403/失败 ⇒ To 主体是谁都不知道，第二步无从判定。
                if (roster.forbidden || roster.error) return unreadable();
                return pending();
            }
            if (principalId && workspaceId) {
                // 主体默认模型读失败（不是"读到但没有默认"）⇒ 第二步同样无从判定。
                if (workspaceAgentDefaultsFailed.value[workspaceId]) return unreadable();
                if (!workspaceAgentDefaults.value[workspaceId]) return pending();
            }
        }

        const defaults = workspaceId ? workspaceAgentDefaults.value[workspaceId] : undefined;
        const principalDefault = principalId ? (defaults?.[principalId] ?? null) : null;
        const base = resolveChatModelSource({ sessionBinding, principalDefault, profile });
        const resolved = resolveChatModelSource({
            sessionBinding,
            principalDefault,
            profile,
            discoveredModels: discoveredChatModels(base.provider),
        });
        return { status: "ready", ...resolved };
    }

    /**
     * 会话行模型绑定是会话覆盖层的唯一真源；列表只用 provider/model/providerConnectionId 三列，
     * 部分有值判 partial，不回落到主体默认/profile 猜测。
     */
    function sessionRowBinding(sessionId: string): {
        complete: { provider: string; model: string } | null;
        partial: boolean;
    } {
        const row = useSessionStore().sessions.find((item) => item.id === sessionId);
        if (!row) return { complete: null, partial: false };
        const provider = (row.modelProvider ?? "").trim();
        const model = (row.modelName ?? "").trim();
        const connectionId = (row.providerConnectionId ?? "").trim();
        const complete = Boolean(provider && model && connectionId);
        return {
            complete: complete ? { provider, model } : null,
            partial: !complete && Boolean(provider || model || connectionId),
        };
    }

    /** 幂等补齐 `getChatModelSource` 需要的数据（名册 + 工作区主体默认）。 */
    async function ensureChatModelSource(
        sessionId: string,
        workspaceId: string | null,
    ): Promise<void> {
        if (!sessionId) return;
        const roster = useSessionParticipantsStore();
        await roster.ensureLoaded(sessionId);
        // 调用方可能在 roster await 前仍持有旧 auth id。请求路径与请求头必须
        // 指向同一个工作区；tab 和已提交路由任一未收敛到该 id 时，宁可这次不读主体默认，
        // 也不让 `GET /workspaces/A/agents` 带着 B 的 `X-Workspace-Id` 发出去。
        const settledWorkspaceId =
            workspaceId &&
            workspaceId === readTabWorkspaceId() &&
            workspaceId === readActiveWorkspaceId()
                ? workspaceId
                : null;
        if (settledWorkspaceId && defaultAgentPrincipalId(roster.participants)) {
            await ensureWorkspaceAgentDefaults(settledWorkspaceId);
        }
    }

    return {
        discoveredChatModels,
        ensureChatModelSource,
        ensureWorkspaceAgentDefaults,
        getActiveModel,
        getChatModels,
        getChatModelSource,
        invalidateWorkspaceAgentDefaults,
        isChatModelAvailable,
        sessionRowBinding,
        setSessionModel,
        workspaceAgentDefaults,
        workspaceAgentDefaultsFailed,
        workspaceAgentDefaultsInflight,
    };
}
