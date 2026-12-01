/**
 * composer 工具条动作表（左：附件/权限/模型，右：发送/停止）。
 * 来源：InputArea.vue（task-1584 结构拆分，动作定义与注释原样搬迁，无行为变更）。
 */
import { computed, markRaw, type ComputedRef, type Ref } from "vue";
import { CornerUpRight, Send, Square } from "@lucide/vue";
import ImageUpload from "../../../../../components/multimodal/ImageUpload.vue";
import FileUpload from "../../../../../components/multimodal/FileUpload.vue";
import ScreenshotCapture from "../../../../../components/multimodal/ScreenshotCapture.vue";
import VoiceInput from "../../../../../components/multimodal/VoiceInput.vue";
import ComposerModelChip from "../ComposerModelChip.vue";
import type { ToolbarAction } from "../InputToolbar.vue";

export function useToolbarActions(deps: {
    sessionId: string;
    isStreaming: () => boolean | undefined;
    queueMode: () => boolean | undefined;
    attachmentLocked: ComputedRef<boolean>;
    sendDisabled: ComputedRef<boolean>;
    noAgentRecipient: ComputedRef<boolean>;
    activeToTargetNames: ComputedRef<(string | undefined)[]>;
    activeToTargetIds: ComputedRef<string[]>;
    delegationCanDelegate: Ref<boolean>;
    delegationReason: () => string;
    openDelegation: () => void;
    openModelSettings: () => void;
    stopInput: () => void;
    handleSend: () => void;
    addAttachment: (files: File[]) => void;
    addAttachmentBlob: (blob: Blob) => void;
    handleTranscript: (text: string) => void;
    t: (key: string) => string;
}): ComputedRef<ToolbarAction[]> {
    return computed<ToolbarAction[]>(() => {
        const streaming = Boolean(deps.isStreaming()),
            queueMode = Boolean(deps.queueMode());
        return [
            {
                key: "image",
                position: "left",
                // task-555：独立会话没有附件通道 ⇒ 入口整个不渲染（与 F-A 移除定向/代发两栏同一口径：
                // 「移除 + 可见原因」比「保留但禁用」更少歧义——用户看不到一个永远点不动的按钮）。
                visible: () => !deps.attachmentLocked.value,
                component: markRaw(ImageUpload),
                props: { onUpload: deps.addAttachment },
            },
            {
                key: "file",
                position: "left",
                // task-555：独立会话没有附件通道 ⇒ 入口整个不渲染（与 F-A 移除定向/代发两栏同一口径：
                // 「移除 + 可见原因」比「保留但禁用」更少歧义——用户看不到一个永远点不动的按钮）。
                visible: () => !deps.attachmentLocked.value,
                component: markRaw(FileUpload),
                props: { onUpload: deps.addAttachment },
            },
            {
                key: "screenshot",
                position: "left",
                visible: () => !deps.attachmentLocked.value,
                component: markRaw(ScreenshotCapture),
                props: { onCapture: deps.addAttachmentBlob },
            },
            {
                key: "voice",
                position: "left",
                component: markRaw(VoiceInput),
                props: { onTranscript: deps.handleTranscript },
            },
            {
                key: "delegate",
                position: "right",
                component: "button",
                props: {
                    class: "shrink-0 h-8 px-2 inline-flex items-center gap-1 rounded-lg border border-primary bg-primary text-primary-foreground hover:bg-primary/90 disabled:opacity-50 disabled:cursor-not-allowed transition-colors",
                    disabled: !deps.delegationCanDelegate.value,
                    title: deps.delegationReason(),
                    "data-testid": "chat-delegate-button",
                    "aria-label": deps.t("chat.delegation.button"),
                    onClick: () => void deps.openDelegation(),
                },
                icon: markRaw(CornerUpRight),
                // task-936（R71）：委派是能力入口，缺 `SPAWN_AGENT` 时禁用会让人以为「坏了」；
                // composer 发送区不再承载它。保留动作定义与对话框供右侧面板复用，但入口不渲染。
                visible: false,
            },
            {
                // task-1161（F23）：chip 与会话级来源说明封装在 `ComposerModelChip.vue`；
                // 导航仍交回宿主页（`onOpenSettings` → emit "settings"）。
                key: "model",
                position: "left",
                component: markRaw(ComposerModelChip),
                props: {
                    sessionId: deps.sessionId,
                    responderNames: deps.activeToTargetNames.value,
                    responderIds: deps.activeToTargetIds.value,
                    onOpenSettings: deps.openModelSettings,
                },
            },
            {
                key: streaming ? "stop" : "send",
                position: "right",
                component: "button",
                props: {
                    class: "shrink-0 size-9 inline-flex items-center justify-center rounded-full bg-primary text-primary-foreground hover:opacity-90 disabled:opacity-50 transition-opacity",
                    disabled: streaming ? false : deps.sendDisabled.value,
                    "data-testid": streaming ? "chat-stop-button" : "chat-send-button",
                    "aria-label": streaming ? deps.t("chat.stop") : deps.t("chat.send"),
                    "aria-describedby": deps.noAgentRecipient.value
                        ? "composer-no-agent"
                        : undefined,
                    title:
                        !streaming && deps.noAgentRecipient.value
                            ? deps.t("chat.input.noAgentSendHint")
                            : undefined,
                    onClick: streaming ? deps.stopInput : deps.handleSend,
                },
                icon: markRaw(streaming ? Square : Send),
                visible: streaming || !queueMode,
            },
        ];
    });
}
