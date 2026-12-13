/**
 * 共享事件 leader 的**频道线材**：广播发送、序号去重/缺口、上游落地、leader 家族判定。
 *
 * <p>从 `useSharedEventLeader.ts` 的控制器体内整段外移。**不放任何模块级状态**：频道句柄、
 * 对端序号、缺口计数都由控制器持有，经 getter/setter 注入，保证锁与水位的身份仍是同一个
 * 控制器实例。</p>
 */
import type { Ref } from "vue";
import type { SharedEventLeaderOptions, SharedLeaderRole } from "./useSharedEventLeader";

/** 频道句柄的最小结构（与控制器内 `ChannelLike` 同形，结构类型兼容）。 */
export interface ChannelLike {
    postMessage: (message: unknown) => void;
    onmessage: ((event: { data: unknown }) => void) | null;
    close: () => void;
}

interface WireContext<T> {
    log: SharedEventLeaderOptions<T>["log"] & { warn: (message: string, meta?: unknown) => void };
    tag: string;
    options: SharedEventLeaderOptions<T>;
    lastSeq: Ref<number>;
    role: Ref<SharedLeaderRole>;
    getChannel: () => ChannelLike | null;
    getPeerSeqMax: () => number;
    setPeerSeqMax: (value: number) => void;
    incGapEpisodes: () => number;
}

export function useSharedEventLeaderWire<T>(ctx: WireContext<T>) {
    const {
        log,
        tag,
        options,
        lastSeq,
        role,
        getChannel,
        getPeerSeqMax,
        setPeerSeqMax,
        incGapEpisodes,
    } = ctx;

    function post(message: unknown) {
        try {
            getChannel()?.postMessage(message);
        } catch (error) {
            log.warn(`${tag}_post_failed`, { error });
        }
    }

    function sequenceOf(event: T): number | undefined {
        return options.sequenceOf?.(event);
    }

    /** 单调去重 + 缺口检测（缺口语义：要求上层拉一次全量，绝不从 0 重放）。 */
    function accept(event: T): { apply: boolean } {
        const seq = sequenceOf(event);
        if (seq === undefined) {
            return { apply: true };
        }
        if (seq <= lastSeq.value) {
            return { apply: false };
        }
        if (lastSeq.value > 0 && seq > lastSeq.value + 1 && incGapEpisodes() === 0) {
            options.onResync?.("gap");
        }
        if (seq > getPeerSeqMax()) {
            setPeerSeqMax(seq);
        }
        lastSeq.value = seq;
        return { apply: true };
    }

    function applyUpstream(event: T) {
        if (!accept(event).apply) {
            return;
        }
        options.onEvent?.(event, { source: "upstream" });
        post({ type: "event", seq: lastSeq.value, payload: event });
    }

    /** leader 家族：三者都"自己持有上游"，其余（follower/acquiring/idle）不是。 */
    function leaderLike(): boolean {
        return (
            role.value === "leader" ||
            role.value === "storage-leader" ||
            role.value === "degraded-local"
        );
    }

    return { accept, applyUpstream, leaderLike, post, sequenceOf };
}
