/**
 * `/` 命令与 `@` 提及的**统一触发器菜单**（同一份候选、同一套键盘与 aria）。
 * 来源：InputArea.vue（task-1584 结构拆分，候选派生与注释原样搬迁，无行为变更）。
 */
import { computed, ref, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import {
    commandReasonKey,
    useSessionCommands,
    type SlashCommand,
} from "../../composables/useSessionCommands";
import type { FileNode } from "../../../../../types";
import type { SessionParticipantView } from "../../../../../types/participant";

/**
 * PLAN-0635 M2: the `@` menu carries **two groups in one listbox** (D35-01/03) — session
 * members and workspace files/directories. Two separate menus would duplicate the keyboard and
 * aria contract, so the grouping lives in the data (`group`) and is only a rendering concern.
 */
type TriggerGroup = "command" | "member" | "file";

/** One row of the unified trigger menu (`/` command, `@` member or `@` file). */
interface TriggerItem {
    /** Unique per menu — the textarea's `aria-activedescendant` points at it. */
    id: string;
    label: string;
    hint: string;
    group: TriggerGroup;
    /** Slash options only: server says the command may not run (kept visible, greyed out). */
    disabled?: boolean;
}

/** A rendered group: a heading plus its options carrying their flat index in the menu. */
export interface MenuGroup {
    id: TriggerGroup;
    titleKey: string;
    items: (TriggerItem & { flatIndex: number })[];
}

/** Upper bound on file candidates in the menu — path matching is cheap but the list is long. */
const MAX_FILE_CANDIDATES = 8;

export type TriggerKind = "slash" | "mention";

/** Depth-first walk of the already-loaded workspace tree (no request is made here). */
function flattenFileTree(nodes: FileNode[], out: FileNode[] = []): FileNode[] {
    for (const node of nodes) {
        out.push(node);
        if (node.children?.length) flattenFileTree(node.children, out);
    }
    return out;
}

export function useTriggerMenu(deps: {
    sessionId: () => string;
    participants: Ref<SessionParticipantView[] | null>;
    fileTree: Ref<FileNode[] | null | undefined>;
}) {
    const { t } = useI18n();

    const TRIGGER_MENU_ID = "chat-input-trigger-menu";
    const triggerKind = ref<TriggerKind | null>(null);
    const triggerFilter = ref("");
    const triggerIndex = ref(0);
    /** Index of the `@` that opened the mention menu (the replace range on insert). */
    const mentionAnchor = ref(-1);
    const showHelpPanel = ref(false);
    const textareaRef = ref<HTMLTextAreaElement | null>(null);
    const isUploading = ref(false);

    const { commands: slashCommands } = useSessionCommands(computed(() => deps.sessionId()));

    const slashItems = computed<TriggerItem[]>(() => {
        const filter = triggerFilter.value.toLowerCase();
        // One row per command name: aria ids and keyboard indices are derived from this list, so a
        // duplicate name would make two options share an id. (The composable already merges; this is
        // the menu's own guarantee.)
        const byName = new Map<string, SlashCommand>();
        for (const cmd of slashCommands.value) {
            if (filter && !cmd.key.toLowerCase().includes(filter)) continue;
            if (!byName.has(cmd.key)) byName.set(cmd.key, cmd);
        }
        return [...byName.values()].map((cmd) => ({
            id: `xihe-slash-${cmd.key.slice(1)}`,
            label: cmd.key,
            hint: cmd.disabled
                ? `${t(cmd.descriptionKey)} · ${t(commandReasonKey(cmd.reason))}`
                : t(cmd.descriptionKey),
            group: "command" as const,
            disabled: cmd.disabled,
        }));
    });

    /**
     * Candidates come from the **existing** participant store (same single source as the members
     * panel and the speak-as dropdown) — no endpoint, no second fetch.
     * Disabled participants are invisible here for the same reason `MentionParser` skips them.
     */
    const memberItems = computed<TriggerItem[]>(() => {
        const filter = triggerFilter.value.toLowerCase();
        const items: TriggerItem[] = [];
        if ("all".startsWith(filter)) {
            items.push({
                id: "xihe-mention-all",
                label: "@all",
                hint: t("chat.input.mentionAll"),
                group: "member",
            });
        }
        for (const participant of deps.participants.value ?? []) {
            const name = participant.displayName ?? "";
            if (!name || participant.disabledAt) continue;
            if (!name.toLowerCase().includes(filter)) continue;
            items.push({
                id: `xihe-mention-${participant.participantId}`,
                label: `@${name}`,
                hint:
                    participant.principalKind === "AGENT"
                        ? t("chat.input.mentionAgent")
                        : t("chat.input.mentionHuman"),
                group: "member",
            });
        }
        return items;
    });

    /**
     * PLAN-0635 M2: `@文件/目录` candidates come from the **already-loaded** `workspace.fileTree`
     * (filled by the view through `api.listDirectory`) — no new endpoint, no extra fetch (D35-03).
     *
     * Two deliberate rules:
     * <ul>
     *   <li>an <b>empty</b> filter lists nothing: otherwise every file in the workspace would flood
     *       the menu the moment the user types `@` and bury the member candidates;</li>
     *   <li>basename matches rank before deeper path matches, so typing `@input` offers
     *       `chat/components/InputArea.vue` instead of an arbitrary deep path containing "input".</li>
     * </ul>
     */
    const fileItems = computed<TriggerItem[]>(() => {
        const filter = triggerFilter.value.toLowerCase();
        if (!filter) return [];
        const matched = flattenFileTree(deps.fileTree.value ?? []).filter((node) =>
            node.path.toLowerCase().includes(filter),
        );
        matched.sort((left, right) => {
            const leftName = left.name.toLowerCase().includes(filter) ? 0 : 1,
                rightName = right.name.toLowerCase().includes(filter) ? 0 : 1;
            if (leftName !== rightName) return leftName - rightName;
            return left.path.length - right.path.length;
        });
        return matched.slice(0, MAX_FILE_CANDIDATES).map((node, index) => ({
            // Index-based id keeps `aria-activedescendant` valid: a raw path can contain characters
            // that are not allowed in an IDREF.
            id: `xihe-file-${index}`,
            label: `@${node.path}`,
            hint:
                node.type === "directory"
                    ? t("chat.input.mentionDirectory")
                    : t("chat.input.mentionFile"),
            group: "file",
        }));
    });

    /** Member group first (existing behaviour), file group second — one listbox, two headings. */
    const mentionGroups = computed<{ id: TriggerGroup; titleKey: string; items: TriggerItem[] }[]>(
        () => {
            const groups: { id: TriggerGroup; titleKey: string; items: TriggerItem[] }[] = [];
            if (memberItems.value.length) {
                groups.push({
                    id: "member",
                    titleKey: "chat.input.mentionsTitle",
                    items: memberItems.value,
                });
            }
            if (fileItems.value.length) {
                groups.push({
                    id: "file",
                    titleKey: "chat.input.filesTitle",
                    items: fileItems.value,
                });
            }
            return groups;
        },
    );

    const activeItems = computed<TriggerItem[]>(() => {
        if (triggerKind.value === "slash") return slashItems.value;
        if (triggerKind.value === "mention")
            return mentionGroups.value.flatMap((group) => group.items);
        return [];
    });

    /** What the template renders: headings + options with their flat index for `aria`/keyboard. */
    function withFlatIndex(
        item: TriggerItem,
        flatIndex: number,
    ): TriggerItem & { flatIndex: number } {
        return { ...item, flatIndex };
    }

    const menuGroups = computed<MenuGroup[]>(() => {
        if (triggerKind.value === "slash") {
            return slashItems.value.length
                ? [
                      {
                          id: "command",
                          titleKey: "chat.input.commandsTitle",
                          items: slashItems.value.map(withFlatIndex),
                      },
                  ]
                : [];
        }
        if (triggerKind.value !== "mention") return [];
        let flatIndex = 0;
        return mentionGroups.value.map((group) => ({
            id: group.id,
            titleKey: group.titleKey,
            items: group.items.map((item) => ({ ...item, flatIndex: flatIndex++ })),
        }));
    });

    const menuOpen = computed(() => triggerKind.value !== null && activeItems.value.length > 0);
    const activeItemId = computed(() => activeItems.value[triggerIndex.value]?.id ?? "");

    function isWordStart(value: string, index: number): boolean {
        return index === 0 || /\s/.test(value[index - 1] ?? "");
    }

    /**
     * Anchor of the `@` that should open the mention menu, or -1 when there is none.
     *
     * Boundary rule mirrors `MentionParser` (a `@` glued to a preceding word, e.g. an email address,
     * is not a token), and a whitespace after `@` ends the token — so `@al ice` never opens a menu.
     */
    function findMentionAnchor(value: string, caret: number): number {
        const upto = value.slice(0, caret),
            at = upto.lastIndexOf("@");
        if (at < 0 || !isWordStart(upto, at)) return -1;
        return /\s/.test(upto.slice(at + 1)) ? -1 : at;
    }

    return {
        TRIGGER_MENU_ID,
        triggerKind,
        triggerFilter,
        triggerIndex,
        mentionAnchor,
        showHelpPanel,
        textareaRef,
        isUploading,
        slashCommands,
        menuGroups,
        menuOpen,
        activeItemId,
        activeItems,
        findMentionAnchor,
    };
}
