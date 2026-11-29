/**
 * task-1580（D-1966）：会话模型覆盖的纯数据逻辑。
 *
 * <p>把「草稿形状 / 三键完整性 / 候选连接与模型 / 不可见连接」收敛到这里，Vue 组件只负责
 * 状态编排与渲染。候选清单一律读 `configStore` 的连接与模型目录，不建第二份。</p>
 */
import type { ProviderConnection } from "../../../../types/providerConnection";
import type { Session } from "../../../../types";
import type { ModelBindingDraft } from "../../../../components/settings/instance-agents/binding";
import { bindingComplete } from "../../../../components/settings/instance-agents/binding";
import { chatModelNamesOf } from "../../../../services/providerConnectionService";
import type { ModelCache } from "../../../../types/provider";

export interface SessionModelDraft {
    provider: string;
    connectionId: string;
    model: string;
    connectionRevision: number | null;
}

export interface SessionModelState {
    provider: string;
    model: string;
    connectionId: string;
    revision: number | null;
    complete: boolean;
}

export function sessionModelStateOf(row: Session | undefined | null): SessionModelState {
    const provider = (row?.modelProvider ?? "").trim(),
        model = (row?.modelName ?? "").trim(),
        connectionId = (row?.providerConnectionId ?? "").trim(),
        revision = typeof row?.connectionRevision === "number" ? row.connectionRevision : null;
    return {
        provider,
        model,
        connectionId,
        revision,
        complete: Boolean(provider && model && connectionId && revision !== null),
    };
}

export function draftFromSession(row: Session | undefined | null): SessionModelDraft {
    const state = sessionModelStateOf(row);
    return {
        provider: state.provider,
        connectionId: state.connectionId,
        model: state.model,
        connectionRevision: state.revision,
    };
}

export function draftBinding(draft: SessionModelDraft): ModelBindingDraft {
    return {
        provider: draft.provider,
        connectionId: draft.connectionId,
        model: draft.model,
        restrict: false,
    };
}

export function draftComplete(draft: SessionModelDraft): boolean {
    return bindingComplete(draftBinding(draft));
}

export function draftPartial(draft: SessionModelDraft): boolean {
    const picked = [draft.provider, draft.connectionId, draft.model].filter(Boolean);
    return picked.length > 0 && picked.length < 3;
}

export function chatConnectionsOf(connections: ProviderConnection[]): ProviderConnection[] {
    return connections.filter((item) => item.operation === "chat" && item.enabled);
}

export function providerIdsOf(connections: ProviderConnection[], current: string): string[] {
    const ids = [...new Set(connections.map((item) => item.providerId))];
    if (current && !ids.includes(current)) ids.push(current);
    return ids;
}

export function connectionOptionsOf(
    connections: ProviderConnection[],
    provider: string,
): ProviderConnection[] {
    return connections.filter((item) => item.providerId === provider);
}

export function connectionModelsOf(
    connection: ProviderConnection | null | undefined,
    catalogs: ModelCache["providers"],
    currentModel: string,
): string[] {
    const names = connection ? chatModelNamesOf(connection, catalogs) : [];
    return currentModel && !names.includes(currentModel) ? [currentModel, ...names] : names;
}

export function connectionInvisible(
    connectionId: string,
    connections: ProviderConnection[],
    connectionsLoaded: boolean,
): boolean {
    if (!connectionId || !connectionsLoaded) return false;
    return !connections.some((item) => item.id === connectionId);
}

/**
 * 白名单只提示不拦（D-1966 Q3）。会话参与者投影不带主体 `allowedModels`，本卡也拿不到
 * 另一条读面 ⇒ 返回 null =「无读面」，绝不把未知当成违规，也不伪装合规。
 */
export function whitelistNoticeOf(
    _selected: Pick<SessionModelDraft, "provider" | "model">,
): string | null {
    return null;
}
