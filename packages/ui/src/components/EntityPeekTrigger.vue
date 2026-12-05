<script setup lang="ts">
import { computed, onBeforeUnmount, ref, useSlots, useTemplateRef } from "vue";
import EntityPeek from "./EntityPeek.vue";
import EntityLink from "./EntityLink.vue";
import type { EntityRef } from "../lib/entityRoutes";
import type { EntityPeekProjection } from "../lib/entityPeek";
import { Popover, PopoverContent, PopoverTrigger } from "./ui/popover";

defineOptions({ inheritAttrs: false });

const props = withDefaults(
    defineProps<{
        refValue: EntityRef;
        projection?: EntityPeekProjection | null;
        label?: string;
        triggerClass?: string;
        showOpenLink?: boolean;
    }>(),
    {
        projection: null,
        label: undefined,
        triggerClass: "",
        showOpenLink: true,
    },
);

const text = computed(
    () => props.label ?? props.projection?.title ?? `${props.refValue.kind}:${props.refValue.id}`,
);
const slots = useSlots();

type OpenSource = "focus" | "pointer" | "click" | null;
type CloseReason = "escape" | "focus-leave" | "pointer-leave" | "dismiss";

const open = ref(false);
const pointerWithin = ref(false);
const focusWithin = ref(false);
const previewPanel = useTemplateRef<HTMLDivElement>("previewPanel");
let triggerElement: HTMLElement | null = null;
let openSource: OpenSource = null;
let closeReason: CloseReason | null = null;
let suppressNextTriggerFocus = false;
let closeTimer: ReturnType<typeof setTimeout> | null = null;

function clearCloseTimer(): void {
    if (closeTimer === null) return;
    clearTimeout(closeTimer);
    closeTimer = null;
}

function isInsidePreviewRegion(target: EventTarget | null): boolean {
    if (!(target instanceof Node)) return false;
    return Boolean(previewPanel.value?.contains(target) || triggerElement?.contains(target));
}

function closeIfInactive(reason: "focus-leave" | "pointer-leave"): void {
    clearCloseTimer();
    if (pointerWithin.value || focusWithin.value) return;
    closeReason = reason;
    open.value = false;
    openSource = null;
}

function schedulePointerClose(): void {
    clearCloseTimer();
    closeTimer = setTimeout(() => {
        closeTimer = null;
        closeIfInactive("pointer-leave");
    }, 150);
}

function onTriggerPointerEnter(event: PointerEvent): void {
    triggerElement = event.currentTarget as HTMLElement;
    onPointerEnter(event);
}

function onPointerEnter(event: PointerEvent): void {
    if (event.pointerType === "touch") return;
    pointerWithin.value = true;
    clearCloseTimer();
    if (!open.value) openSource = "pointer";
    open.value = true;
}

function onPointerLeave(event: PointerEvent): void {
    if (isInsidePreviewRegion(event.relatedTarget)) return;
    pointerWithin.value = false;
    schedulePointerClose();
}

function onTriggerFocus(event: FocusEvent): void {
    triggerElement = event.currentTarget as HTMLElement;
    onFocusEnter();
}

function onFocusEnter(): void {
    focusWithin.value = true;
    clearCloseTimer();
    if (suppressNextTriggerFocus) {
        suppressNextTriggerFocus = false;
        return;
    }
    if (!open.value) openSource = "focus";
    open.value = true;
}

function onFocusLeave(event: FocusEvent): void {
    if (isInsidePreviewRegion(event.relatedTarget)) {
        focusWithin.value = true;
        return;
    }
    focusWithin.value = false;
    closeIfInactive("focus-leave");
}

function onOpenChange(next: boolean): void {
    clearCloseTimer();
    if (next) {
        if (!open.value && openSource === null) openSource = "click";
        open.value = true;
        return;
    }
    if (closeReason === null) closeReason = "dismiss";
    open.value = false;
    openSource = null;
}

function onOpenAutoFocus(event: Event): void {
    if (openSource === "pointer") event.preventDefault();
}

function onEscapeKeyDown(): void {
    closeReason = "escape";
    suppressNextTriggerFocus = true;
}

function onTriggerClick(): void {
    if (!slots.trigger) return;
    // Caller-owned triggers already own the click action; close the preview in
    // the same event so the caller handler and preview state stay consistent.
    closeReason = "dismiss";
    suppressNextTriggerFocus = true;
    open.value = false;
    openSource = null;
}

function onCloseAutoFocus(event: Event): void {
    if (closeReason === "focus-leave" || closeReason === "pointer-leave") {
        event.preventDefault();
    }
    closeReason = null;
}

onBeforeUnmount(clearCloseTimer);
</script>

<template>
    <Popover :open="open" @update:open="onOpenChange">
        <PopoverTrigger
            as-child
            @pointerenter="onTriggerPointerEnter"
            @pointerleave="onPointerLeave"
            @focus="onTriggerFocus"
            @focusout="onFocusLeave"
            @click="onTriggerClick"
        >
            <slot v-if="$slots.trigger" name="trigger" />
            <EntityLink
                v-else
                :refValue="props.refValue"
                :class="triggerClass"
                v-bind="$attrs"
                data-entity-peek-trigger
            >
                <slot>{{ text }}</slot>
            </EntityLink>
        </PopoverTrigger>
        <PopoverContent
            class="w-80 p-0"
            data-testid="entity-peek-popover"
            @open-auto-focus="onOpenAutoFocus"
            @close-auto-focus="onCloseAutoFocus"
            @escape-key-down="onEscapeKeyDown"
        >
            <div
                ref="previewPanel"
                @pointerenter="onPointerEnter"
                @pointerleave="onPointerLeave"
                @focusin="onFocusEnter"
                @focusout="onFocusLeave"
            >
                <EntityPeek
                    :ref-value="props.refValue"
                    :projection="props.projection"
                    :show-open-link="props.showOpenLink"
                />
            </div>
        </PopoverContent>
    </Popover>
</template>
