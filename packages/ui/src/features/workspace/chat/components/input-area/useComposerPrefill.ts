/**
 * 深链预填（不代发）：正文 + to/cc 的四态判定（applied / idle / blocked / blocked_unsat）。
 * 来源：InputArea.vue（task-1584 结构拆分，全有或全无语义与 warn 文案原样搬迁，无行为变更）。
 */
import type { ComputedRef, Ref } from "vue";
import type { SessionParticipantView } from "../../../../../types/participant";
import { logger } from "../../../../../lib/logger";

export function useComposerPrefill(deps: {
    input: Ref<string>;
    toTargetIds: Ref<string[]>;
    toTargetCandidates: ComputedRef<SessionParticipantView[]>;
    ccIds: Ref<string[]>;
    ccCandidates: ComputedRef<SessionParticipantView[]>;
    unsatRecipients: Ref<string[]>;
    participants: () => SessionParticipantView[] | null;
    unsuppressCc: (ids: string[]) => void;
}) {
    /**
     * task-113 B 步（BL-339）：**丢弃必须可观测，且必须能区分两种完全不同的原因**。
     *
     * <p>「候选数 0」读作「名册里确实没有这些人」（真·未知 id），「状态 null」读作
     * 「名册**还没回来**」。同一行 warn 若不带这个区分，下一个人看到它仍然不知道该去查名册
     * 请求还是去查 id 拼写 —— 那这条 warn 就只是把静默换成了噪音。</p>
     */
    function warnDroppedRecipients(
        field: "to" | "cc",
        dropped: string[],
        candidateCount: number,
    ): void {
        if (dropped.length === 0) return;
        const roster = deps.participants();
        const state =
            roster === null
                ? "名册尚未加载 participants === null（不是「名册里没这些人」）"
                : `名册已加载：${roster.length} 行 / 可用候选 ${candidateCount} 个`;
        logger.warn(
            `[compose-deeplink] ${field} 丢弃 ${dropped.length} 个 id（${state}）：${dropped.join(", ")}`,
        );
    }

    /**
     * task-113 A 步：名册**还没到**不是「丢弃」，是「还没轮到」—— 单独一条 warn，别和「名册里没这人」混。
     */
    function warnRosterNotReady(field: "to" | "cc", wanted: string[]): void {
        logger.warn(
            `[compose-deeplink] ${field} 暂不写入：名册尚未加载（participants === null）⇒ 保留深链参数，名册到达后重试。目标 ${wanted.length} 个 id：${wanted.join(", ")}`,
        );
    }

    /**
     * task-113 A 步（BL-339）：单个收件人栏的预填判定 —— **全有或全无**。
     *
     * <p>为什么不按「命中的先填、漏掉的记 warn」：那样会在界面上留下一个「似乎填好了」的状态，
     * 而漏掉的人**不会**因为再等一会儿就出现（retry 时 `current` 非空 ⇒ 只能判"用户已选"）⇒ 用户
     * 看到 2 个 chip 就以为通知了 3 个人。全有或全无 ⇒ 要么如实填满，要么什么都不填。</p>
     *
     * <p>task-126 F3：`blocked` 必须拆两态 —— `blocked`（名册**未到**，可满足 ⇒ 保留参数等 retryKey）
     * 与 `blocked_unsat`（有 id **不在本会话名册**，不可满足 ⇒ 由调用方消费参数 + 给用户可见提示）。</p>
     */
    function prefillRecipientField(prefill: {
        field: "to" | "cc";
        wanted: string[];
        candidates: SessionParticipantView[];
        current: string[];
    }): {
        state: "applied" | "blocked" | "blocked_unsat" | "empty";
        ids: string[];
        unsat: string[];
    } {
        const { field, wanted, candidates, current } = prefill;
        const allowed = new Set(candidates.map((item) => item.participantId));
        const ids = wanted.filter((id) => allowed.has(id));
        const dropped = wanted.filter((id) => !allowed.has(id));
        if (current.length > 0) {
            const same = current.length === ids.length && ids.every((id) => current.includes(id));
            if (same && dropped.length === 0) return { state: "applied", ids, unsat: [] };
            return { state: dropped.length > 0 ? "blocked_unsat" : "blocked", ids, unsat: dropped };
        }
        if (deps.participants() === null) {
            warnRosterNotReady(field, wanted);
            return { state: "blocked", ids, unsat: [] };
        }
        if (dropped.length > 0) {
            warnDroppedRecipients(field, dropped, candidates.length);
            return { state: "blocked_unsat", ids, unsat: dropped };
        }
        return { state: ids.length > 0 ? "applied" : "empty", ids, unsat: [] };
    }

    /**
     * BL-339：深链预填（不代发）。只填空位、不覆盖用户已有输入与已选收件人，
     * 收件人按本会话候选过滤（未知 id 直接丢弃，不做"猜一个"）。
     *
     * <p>task-113 A 步：`participants === null` 与「部分/全部 id 不在册」一律**不写任何收件人**；
     * task-126 F3：两者**出口不同** —— 前者可重试，后者不可满足（清参 + 提示），否则参数永久滞留。</p>
     */
    function prefillDraft(next: {
        text: string;
        to?: string[];
        cc?: string[];
    }): "applied" | "idle" | "blocked" | "blocked_unsat" {
        let applied = false;
        let blocked = false;
        const unsat: string[] = [];
        if (next.text) {
            if (deps.input.value === next.text) {
                // 重试路径：正文早前已写入，幂等承认，否则 retry 永远卡在「用户已输入」。
                applied = true;
            } else if (deps.input.value.trim()) {
                blocked = true;
            } else {
                deps.input.value = next.text;
                applied = true;
            }
        }
        if (next.to?.length) {
            const outcome = prefillRecipientField({
                field: "to",
                wanted: next.to,
                candidates: deps.toTargetCandidates.value,
                current: deps.toTargetIds.value,
            });
            unsat.push(...outcome.unsat);
            if (outcome.state === "applied") {
                deps.toTargetIds.value = outcome.ids;
                applied = true;
            } else if (outcome.state !== "empty") {
                blocked = true;
            }
        }
        if (next.cc?.length) {
            const outcome = prefillRecipientField({
                field: "cc",
                wanted: next.cc,
                candidates: deps.ccCandidates.value,
                current: deps.ccIds.value,
            });
            unsat.push(...outcome.unsat);
            if (outcome.state === "applied") {
                deps.ccIds.value = outcome.ids;
                deps.unsuppressCc(outcome.ids);
                applied = true;
            } else if (outcome.state !== "empty") {
                blocked = true;
            }
        }
        if (unsat.length > 0) {
            // 不可满足：**只提示一次** —— 调用方消费参数后不会再进来重试，所以不会每次路由变化都刷。
            deps.unsatRecipients.value = [...new Set(unsat)];
            return "blocked_unsat";
        }
        if (applied) deps.unsatRecipients.value = [];
        if (blocked) return "blocked";
        return applied ? "applied" : "idle";
    }

    return { prefillDraft };
}
