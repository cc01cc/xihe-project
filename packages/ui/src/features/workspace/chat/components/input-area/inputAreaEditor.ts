import { nextTick } from "vue";
import { mentionDraftFor, mentionTokenInsertion } from "./inputAreaEditing";

interface TextState {
    value: string;
}

interface ComposerEditorDeps {
    input: TextState;
    textarea: { value: HTMLTextAreaElement | null };
    mentionAnchor: { value: number };
    closeTriggerMenu: () => void;
    revokeAllAttachmentUrls: () => void;
    clearAttachments: () => void;
    resetUploadedByFile: () => void;
    resetAttachmentErrors: () => void;
    resetCc: () => void;
}

/**
 * composer 的编辑动作（清空草稿 / 提及插入 / 焦点恢复）。
 *
 * <p>草稿仍属于调用方（ChatStore 的会话级状态），这里只通过传入的 ref 读写，不另存副本。</p>
 */
export function composerEditor(deps: ComposerEditorDeps) {
    function focusInput(): void {
        const element = document.querySelector<HTMLTextAreaElement>('[data-testid="chat-input"]');
        element?.focus();
    }

    function clearDraft(): void {
        deps.input.value = "";
        deps.revokeAllAttachmentUrls();
        deps.clearAttachments();
        deps.resetUploadedByFile();
        deps.resetAttachmentErrors();
        // cc 随本条消息发出后即清空，不带到下一条。
        deps.resetCc();
    }

    /** 守卫把发送拦下时，ChatPanel 用它把草稿还给用户（不丢消息）。 */
    function setDraft(text: string): void {
        deps.input.value = text;
    }

    /** 把草稿还给用户并把焦点放回收件人输入框（TO）或正文输入框。 */
    function recoverForRecipients(content: string): void {
        deps.input.value = content;
        void nextTick(() => {
            const target =
                document.querySelector<HTMLInputElement>(
                    '[data-testid="chat-composer"] [data-testid="to-targets-input"]',
                ) ?? document.querySelector<HTMLTextAreaElement>('[data-testid="chat-input"]');
            target?.focus();
        });
    }

    /**
     * 把 `@displayName` 插入草稿（参与者面板的「提及」）。
     * 只改本地草稿，不发消息 —— 发送仍走用户自己的发送动作。
     */
    function insertMention(name: string): void {
        deps.input.value = mentionDraftFor(deps.input.value, name);
        focusInput();
    }

    /**
     * 在触发锚点插入 `@displayName `。尾部空格是 wire 契约：`MentionParser` 要求名字后有空白
     * 边界，否则 token 保持字面、参与者不会被唤醒。与成员面板的 `insertMention` 同一格式。
     */
    function insertMentionToken(name: string): void {
        const element = deps.textarea.value;
        const caret = element?.selectionStart ?? deps.input.value.length;
        const insertion = mentionTokenInsertion({
            value: deps.input.value,
            caret,
            anchor: deps.mentionAnchor.value,
            name,
        });
        deps.input.value = insertion.value;
        deps.closeTriggerMenu();
        void nextTick(() => {
            element?.setSelectionRange(insertion.position, insertion.position);
            element?.focus();
        });
    }

    return { clearDraft, insertMention, setDraft, recoverForRecipients, insertMentionToken };
}
