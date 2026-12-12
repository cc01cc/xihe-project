import type { Message } from "../../types";
import type { SessionParticipantView } from "../../types/participant";

/**
 * 审计行需要的 run 侧上下文：执行者与 TO/CC。
 *
 * <p>审计读面只返回 `runId`，不返回 actor / delivery；这两项已经在会话消息里。</p>
 * `Message.participantId` 与 `Message.delivery`），这里只做**按 run 归并的纯派生**。
 * 消息未加载时返回 `hasMessages=false`，调用方必须显示「未采集」，不能猜一个默认主体。</p>
 */
export interface AuditRunContext {
    hasMessages: boolean;
    actorName?: string;
    to: string[];
    cc: string[];
}

function displayNameOf(
    roster: readonly SessionParticipantView[],
    participantId: string | null | undefined,
): string | undefined {
    if (!participantId) return undefined;
    const row = roster.find((item) => item.participantId === participantId);
    const name = row?.displayName?.trim();
    return name && name.length > 0 ? name : undefined;
}

function addUnique(target: string[], name: string | undefined): void {
    if (!name || target.includes(name)) return;
    target.push(name);
}

/**
 * 把一个会话的消息归并成 `runId → 审计上下文`。
 *
 * <p>actor 优先取 assistant 消息的 `participantId`（真正的执行主体）；只有没有 assistant
 * 归因时才回退到任意已归因消息。TO/CC 只读 user 消息的 durable `delivery`，空集合保持空，
 * 不伪造默认接收人。</p>
 */
export function buildAuditRunContexts(
    messages: readonly Message[],
    roster: readonly SessionParticipantView[],
): Map<string, AuditRunContext> {
    const contexts = new Map<string, AuditRunContext>();
    for (const message of messages) {
        const runId = message.runId;
        if (!runId) continue;

        const context = contexts.get(runId) ?? { hasMessages: false, to: [], cc: [] };
        context.hasMessages = true;

        const actorId = message.participantId;
        if (message.role === "assistant") {
            const actor = displayNameOf(roster, actorId);
            if (actor) context.actorName = actor;
        } else if (!context.actorName) {
            const actor = displayNameOf(roster, actorId);
            if (actor) context.actorName = actor;
        }

        if (message.role === "user" && message.delivery) {
            const toIds = Array.isArray(message.delivery.to) ? message.delivery.to : [];
            const ccIds = Array.isArray(message.delivery.cc) ? message.delivery.cc : [];
            for (const id of toIds) addUnique(context.to, displayNameOf(roster, id));
            for (const id of ccIds) {
                if (toIds.includes(id)) continue;
                addUnique(context.cc, displayNameOf(roster, id));
            }
        }

        contexts.set(runId, context);
    }
    return contexts;
}
