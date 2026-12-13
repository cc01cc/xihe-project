<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { commandReasonKey, type SlashCommand } from "../../composables/useSessionCommands";
import type { MenuGroup, TriggerKind } from "./useTriggerMenu";

/**
 * `/` 命令与 `@` 提及的统一候选面（help panel + listbox）。
 * 触发器菜单（从 InputArea 拆出，模板与 aria/testid 不变）。
 */
defineProps<{
    menuId: string;
    menuOpen: boolean;
    menuGroups: MenuGroup[];
    triggerKind: TriggerKind | null;
    triggerIndex: number;
    showHelpPanel: boolean;
    slashCommands: SlashCommand[];
}>();

const emit = defineEmits<{
    pick: [index: number];
}>();

const t = useT();
const runtimeT = useRuntimeT();
</script>

<template>
    <div class="relative">
        <div
            v-if="showHelpPanel"
            class="absolute bottom-full left-0 mb-2 w-full overflow-hidden rounded-lg border bg-popover p-3 shadow-lg"
            role="status"
            data-testid="chat-input-help"
        >
            <p class="mb-1 text-xs font-medium">{{ t("chat.input.helpTitle") }}</p>
            <ul class="space-y-1">
                <li
                    v-for="cmd in slashCommands"
                    :key="cmd.key"
                    class="text-xs"
                    :data-testid="`slash-command-${cmd.key.slice(1)}`"
                >
                    <span class="font-medium" :class="cmd.disabled ? 'opacity-60' : ''">{{
                        cmd.key
                    }}</span>
                    <span
                        class="ml-2 text-muted-foreground"
                        :class="cmd.disabled ? 'opacity-60' : ''"
                        >{{ runtimeT(cmd.descriptionKey) }}</span
                    >
                    <span
                        v-if="cmd.disabled"
                        class="ml-2 text-destructive/80"
                        :data-testid="`slash-command-reason-${cmd.key.slice(1)}`"
                    >
                        {{ runtimeT(commandReasonKey(cmd.reason)) }}
                    </span>
                </li>
            </ul>
            <p class="mt-2 text-xs text-muted-foreground">{{ t("chat.input.helpHint") }}</p>
        </div>
        <div
            v-if="menuOpen"
            :id="menuId"
            class="absolute bottom-full left-0 mb-2 max-h-72 w-72 overflow-y-auto rounded-lg border bg-popover shadow-lg"
            role="listbox"
            :aria-label="
                triggerKind === 'mention'
                    ? t('chat.input.mentionsTitle')
                    : t('chat.input.commandsTitle')
            "
            data-testid="chat-input-trigger-menu"
        >
            <template v-for="group in menuGroups" :key="group.id">
                <div
                    class="border-b bg-muted/40 px-2 py-1 text-xs font-medium text-muted-foreground"
                    role="presentation"
                    :data-testid="`chat-input-group-${group.id}`"
                >
                    {{ runtimeT(group.titleKey) }}
                </div>
                <button
                    v-for="item in group.items"
                    :id="item.id"
                    :key="item.id"
                    role="option"
                    :aria-selected="item.flatIndex === triggerIndex"
                    :aria-disabled="item.disabled ? 'true' : undefined"
                    class="flex w-full items-center gap-2 px-3 py-2 text-left text-sm transition-colors hover:bg-accent"
                    :class="[
                        item.flatIndex === triggerIndex ? 'bg-accent' : '',
                        item.disabled ? 'opacity-50' : '',
                    ]"
                    @mousedown.prevent
                    @click="emit('pick', item.flatIndex)"
                >
                    <span class="truncate font-medium">{{ item.label }}</span>
                    <span class="ml-auto shrink-0 text-xs text-muted-foreground">{{
                        item.hint
                    }}</span>
                </button>
                <slot />
            </template>
        </div>
    </div>
</template>
