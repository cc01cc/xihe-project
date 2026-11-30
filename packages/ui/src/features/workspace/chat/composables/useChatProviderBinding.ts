import { ref, type Ref } from "vue";
import { useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { useConfigStore } from "../../../../stores/config";
import { useSessionStore } from "../../../../stores/session";
import { useAuthStore } from "../../../../stores/auth";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { settingsDomainPath } from "../../../../lib/settingsIa";
import type { AttachmentFile } from "../../../../types";
import { chatErrorToastText } from "../../../../lib/errorMessages";
import { chatErrorCopyKey } from "../chatErrorCopy";
import { ensureProviderBinding, type ProviderBindingGuideReason } from "./ensureProviderBinding";

/**
 * C1 发送前的 provider 绑定守卫（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>「拦下 → 自动绑定 → 原样重发 / 关窗还草稿」三段共用同一份 pending 槽，
 * 所以状态与处理必须留在同一个 composable 内（拆两处会让重发读不到槽）。</p>
 */
type ChatSend = (
    ...args: [
        content: string,
        attachments?: AttachmentFile[],
        branchIdOverride?: string,
        speakAsParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
    ]
) => Promise<void>;

export function useChatProviderBinding(opts: {
    sessionId: () => string;
    inputComponent: Ref<unknown>;
    send: ChatSend;
}) {
    const { t } = useI18n();
    const router = useRouter();
    const sessionStore = useSessionStore();
    const configStore = useConfigStore();
    const authStore = useAuthStore();
    const input = opts.inputComponent as Ref<{ setDraft?: (text: string) => void } | null>;

    /** C1：守卫拦下时暂存这次发送，「自动绑定」成功后原样重发、关闭弹窗时把草稿还给输入框。 */
    const pendingProviderBindingSend = ref<
        [string, AttachmentFile[]?, string?, string?, string[]?, string[]?] | null
    >(null);

    /** C1（2026-11-04 用户裁定）：发送前的 provider 绑定守卫 —— 裸会话不静默失败。 */
    const providerBindingGuide = ref<{
        reason: ProviderBindingGuideReason;
        detail: string | null;
    } | null>(null);

    function modelSourceHint(id: string): string {
        const source = configStore.getChatModelSource(id, authStore.currentWorkspaceId ?? null);
        if (source.status === "loading") return t("chat.modelSourceResolving");
        if (source.status === "unavailable") return t("chat.modelSourceUnknown");
        if (!source.provider || !source.model) return t("chat.modelSourceNone");
        const sourceKey =
            source.source === "session"
                ? "chat.modelSourceSession"
                : source.source === "agent-principal"
                  ? "chat.modelSourcePrincipal"
                  : source.source === "llm-profile"
                    ? "chat.modelSourceProfile"
                    : "chat.modelSourceNone";
        return t("chat.modelSourceHint", {
            source: t(sourceKey),
            model: `${source.provider} · ${source.model}`,
        });
    }

    async function guardProviderBinding(id: string): Promise<boolean> {
        const session = sessionStore.sessions.find((item) => item.id === id);
        // BL-270 (P1): `hasBinding` reads the session row (C1), so a list projection that omits
        // `providerConnectionId` looks unbound even when the session is bound — the send then re-runs
        // bind-defaults and toasts on every message. Warn here (no extra request) so the next projection
        // gap shows up in the console instead of hiding behind a "successful" bind.
        if (!session?.providerConnectionId) {
            logger.warn(
                "session list projection has no providerConnectionId; falling back to bind-defaults",
                { sessionId: id },
            );
        }
        return ensureProviderBinding({
            hasBinding: Boolean(session?.providerConnectionId),
            bindDefaults: () => api.bindSessionDefaults(id),
            onAutoBound: (bound) => {
                sessionStore.applySessionRecord(bound);
                if (bound.modelProvider && bound.modelName) {
                    configStore.setSessionModel(
                        id,
                        bound.modelProvider,
                        bound.modelName,
                        bound.providerConnectionId ?? undefined,
                        bound.connectionRevision ?? undefined,
                    );
                }
                const label = [bound.modelProvider, bound.modelName].filter(Boolean).join(" · ");
                toast.success(
                    label ? `${t("chat.providerAutoBound")} ${label}` : t("chat.providerAutoBound"),
                );
            },
            onGuide: (reason, detail) => {
                const sourceHint = modelSourceHint(id);
                providerBindingGuide.value = {
                    reason,
                    detail: [sourceHint, detail].filter(Boolean).join(" · "),
                };
            },
            onBlocked: (code, detail) => {
                // PLAN-0750 V10 (A1-lite): the principal codes carry an i18n key so this toast follows
                // the active locale (mappedErrorCopy is deliberately hardcoded Chinese — BL-563).
                // Every other code keeps the byte-identical legacy path.
                const key = chatErrorCopyKey(code);
                toast.error(key ? t(key) : chatErrorToastText(code, detail));
            },
        });
    }

    async function retryProviderBindingGuide(): Promise<void> {
        providerBindingGuide.value = null;
        const bound = await guardProviderBinding(opts.sessionId());
        const pending = pendingProviderBindingSend.value;
        pendingProviderBindingSend.value = null;
        // 绑定成功 ⇒ 把刚才被拦下的消息原样发出去（用户点一次「自动绑定」就能继续）。
        if (bound && pending) await opts.send(...pending);
    }

    function closeProviderBindingGuide(): void {
        providerBindingGuide.value = null;
        const pending = pendingProviderBindingSend.value;
        pendingProviderBindingSend.value = null;
        // 关闭引导 = 放弃本次发送，把草稿还给输入框，不丢用户写的内容。
        if (pending?.[0]) input.value?.setDraft?.(pending[0]);
    }

    /**
     * 「去设置」：落**用户层 model-config 域页**（连接建在用户层；实例层只提供通往用户层的入口）。
     *
     * 路径必须由 `settingsIa.settingsDomainPath()` 构造 —— 旧实现写的是路由名 `settings-config`，
     * 该 name 在 `6002ea603`（task-253/PLAN-0752 设置区收敛两层）删路由后就不存在了，于是
     * 「去设置」变成**点了没反应的按钮**（task-153 审出、task-154 修）。手写路由名/手写路径
     * 正是它静默失效的机制，别再写回来；路由表变了应当由 helper 跟着变。
     *
     * `await` + `catch` 同样是为了不再静默：旧代码 `void router.push(...)` 把 rejected promise
     * 直接丢弃（`push` 对未知 name 是**同步 throw**，`void` 连 catch 都挂不上），连一行日志都没有。
     */
    async function openProviderSettings(): Promise<void> {
        providerBindingGuide.value = null;
        try {
            await router.push(settingsDomainPath("user", "model-config"));
        } catch (cause) {
            // 导航失败（守卫抛错/路由表再次漂移）必须留痕，否则下一次同样是"弹窗关了、什么都没发生"。
            logger.error("Failed to open provider settings", cause);
        }
    }

    return {
        pendingProviderBindingSend,
        providerBindingGuide,
        guardProviderBinding,
        retryProviderBindingGuide,
        closeProviderBindingGuide,
        openProviderSettings,
    };
}
