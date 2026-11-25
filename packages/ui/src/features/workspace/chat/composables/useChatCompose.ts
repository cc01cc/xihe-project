import type { Ref } from "vue";
import { useComposeDeeplink } from "./useComposeDeeplink";

type ComposeInput = {
    prefillDraft?: (payload: {
        text: string;
        to: string[];
        cc: string[];
    }) => "applied" | "blocked_unsat" | string;
    recipientsReady?: boolean;
    insertMention?: (name: string) => void;
};

/**
 * `?compose=` 深链预填 + 提及转交（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>三态语义（task-113 B 步）：**只有 `applied`/`blocked_unsat` 算已消费**；
 * `idle` 覆盖「名册还没回来 ⇒ to/cc 被过滤一空」，把它当已消费会让收件人永久不可恢复。</p>
 */
export function useChatCompose(opts: { sessionId: () => string; inputComponent: Ref<unknown> }) {
    const input = opts.inputComponent as Ref<ComposeInput | null>;
    useComposeDeeplink({
        sessionId: opts.sessionId,
        ready: () => Boolean(input.value?.prefillDraft),
        // A 步：名册到达（null → 已加载）后重试一次 —— 不能靠定时器。
        retryKey: () => input.value?.recipientsReady ?? false,
        apply: (payload) => {
            const result = input.value?.prefillDraft?.({
                text: payload.text,
                to: payload.to ?? [],
                cc: payload.cc ?? [],
            });
            // task-126 F3：`blocked_unsat` 也要**消费**参数（不可满足），否则 URL 永久带
            // `?compose=` 并每次重试刷 warn。用户可见提示由 InputArea 自己渲染。
            return result === "applied" || result === "blocked_unsat";
        },
    });

    /**
     * PLAN-0623：把「提及」转交给输入框（`@displayName` 插入草稿，不发送）。
     * 由 WorkspaceView 通过 ref 调用，dock 里的参与者面板不直接持有 composer。
     */
    function insertMention(name: string): void {
        input.value?.insertMention?.(name);
    }

    return { insertMention };
}
