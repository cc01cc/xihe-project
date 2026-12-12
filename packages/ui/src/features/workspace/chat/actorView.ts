import type { SessionParticipantView } from "../../../types/participant";
import { participantDisplayName, participantInitials } from "../components/participantInitials";
import type { ProcessRowActor } from "./components/ProcessRow.vue";

/**
 * actor 徽标的派生：过程行与消息身份行共用同一份结果。
 *
 * 规则：
 *  - 只从服务端归因派生：`message.participantId` 命中会话参与者花名册的那一行；
 *    没有归因就返回 `undefined`，不猜默认回答者，也不从 `role` 反推。
 *  - 颜色中立：不引入新色值，也不引入新设计 token；多主体靠首字母、显示名与 `kind`
 *    （HUMAN/AGENT 图标语义）区分。
 *  - `principalId` 只供 DOM 断言与排障（`data-actor-principal-id`）；名字才上屏，
 *    UUID 不上屏（`DEV-032`）。
 */
export function actorOf(
    participant: SessionParticipantView | undefined,
    unknownNameLabel: string,
): ProcessRowActor | undefined {
    if (!participant) return undefined;
    return {
        name: participantDisplayName(participant.displayName, unknownNameLabel),
        initials: participantInitials(participant.displayName, unknownNameLabel),
        kind: participant.principalKind,
        principalId: participant.participantId,
    };
}

/**
 * 线程是否**混主体**（出现 ≥2 个不同产出者）。
 *
 * 只在混主体线程挂过程行 actor 徽标：单主体线程里每个过程行都重复同一个人是纯噪音
 * （design 反证：单 run 不分组 / 单主体不刷身份同一口径）。
 */
export function hasMultipleActors(messages: readonly { participantId?: string | null }[]): boolean {
    const seen = new Set<string>();
    for (const message of messages) {
        if (!message.participantId) continue;
        seen.add(message.participantId);
        if (seen.size > 1) return true;
    }
    return false;
}
