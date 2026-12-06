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

type CloseReason = "escape" | "focus-leave" | "pointer-leave" | "dismiss" | "tab-out";

/** Interactive preview descendants, in document (and therefore Tab) order. */
const PREVIEW_TABBABLE_SELECTOR =
    "a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), " +
    'textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

const open = ref(false);
const pointerWithin = ref(false);
const previewPanel = useTemplateRef<HTMLDivElement>("previewPanel");
let triggerElement: HTMLElement | null = null;
let closeReason: CloseReason | null = null;
let previewHadFocus = false;
let escapeFocusWasInside = false;
let focusReturnPending = false;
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

function previewTabbables(): HTMLElement[] {
    const panel = previewPanel.value;
    if (panel === null) return [];
    return Array.from(panel.querySelectorAll<HTMLElement>(PREVIEW_TABBABLE_SELECTOR));
}

function openPreview(): void {
    if (open.value) return;
    closeReason = null;
    escapeFocusWasInside = false;
    previewHadFocus = false;
    open.value = true;
}

function closePreview(reason: CloseReason): void {
    clearCloseTimer();
    if (!open.value) return;
    closeReason = reason;
    open.value = false;
}

function closeIfInactive(reason: "focus-leave" | "pointer-leave"): void {
    clearCloseTimer();
    if (pointerWithin.value || hasFocusInside()) return;
    if (!open.value) return;
    closeReason = reason;
    open.value = false;
}

function hasFocusInside(): boolean {
    const active = document.activeElement;
    return active === triggerElement || Boolean(previewPanel.value?.contains(active));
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
    openPreview();
}

function onPointerLeave(event: PointerEvent): void {
    if (isInsidePreviewRegion(event.relatedTarget)) return;
    pointerWithin.value = false;
    schedulePointerClose();
}

function onTriggerFocus(event: FocusEvent): void {
    triggerElement = event.currentTarget as HTMLElement;
    clearCloseTimer();
    if (focusReturnPending) {
        focusReturnPending = false;
        return;
    }
    openPreview();
}

function onPreviewFocusIn(): void {
    previewHadFocus = true;
    clearCloseTimer();
}

function onFocusLeave(event: FocusEvent): void {
    if (event.relatedTarget instanceof Node && isInsidePreviewRegion(event.relatedTarget)) return;
    closeIfInactive("focus-leave");
}

function onOpenChange(next: boolean): void {
    clearCloseTimer();
    if (next) {
        openPreview();
        return;
    }
    if (!open.value) return;
    if (closeReason === null) closeReason = "dismiss";
    open.value = false;
}

function onOpenAutoFocus(event: Event): void {
    // Keep focus where the user left it (trigger or caller-owned button).
    // Tab moves into the preview explicitly, so native Enter/Space on the
    // trigger keeps its normal meaning.
    event.preventDefault();
}

function onEscapeKeyDown(): void {
    const active = document.activeElement;
    escapeFocusWasInside =
        active === triggerElement || Boolean(previewPanel.value?.contains(active));
    closeReason = "escape";
}

function onTriggerKeydown(event: KeyboardEvent): void {
    if (event.key !== "Tab" || event.shiftKey) return;
    if (event.altKey || event.ctrlKey || event.metaKey) return;
    if (!open.value) return;
    const tabbables = previewTabbables();
    if (tabbables.length === 0) return;
    event.preventDefault();
    tabbables[0]?.focus();
}

function isTabStop(element: HTMLElement, ownPopoverRoot: Element | null): boolean {
    if (ownPopoverRoot?.contains(element)) return false;
    // Reka inserts invisible focus sentinels at the edges of the body; they
    // are guards, not user-reachable Tab stops.
    if (element.hasAttribute("data-reka-focus-guard")) return false;
    if (!element.isConnected || element.hidden) return false;
    if (element.getAttribute("aria-hidden") === "true") return false;
    const style = element.ownerDocument.defaultView?.getComputedStyle(element);
    if (style === undefined) return false;
    return style.visibility !== "hidden" && style.display !== "none";
}

/**
 * Focus the next Tab stop after the trigger in document order. The preview
 * content is portalled outside the trigger's ancestor chain and filtered out
 * above, so the adjacent control resolves without geometry.
 */
function focusNextAfterTrigger(): boolean {
    const trigger = triggerElement;
    if (trigger === null) return false;
    const ownPopoverRoot =
        previewPanel.value?.closest('[data-testid="entity-peek-popover"]') ?? null;
    const stops = Array.from(
        trigger.ownerDocument.querySelectorAll<HTMLElement>(PREVIEW_TABBABLE_SELECTOR),
    ).filter((element) => isTabStop(element, ownPopoverRoot));
    const index = stops.indexOf(trigger);
    if (index === -1) return false;
    const target = stops[index + 1];
    if (!target) return false;
    target.focus();
    return trigger.ownerDocument.activeElement === target;
}

function onPreviewKeydown(event: KeyboardEvent): void {
    if (event.key !== "Tab" || event.altKey || event.ctrlKey || event.metaKey) return;
    const tabbables = previewTabbables();
    if (tabbables.length === 0) return;
    // The preview is a Reka FocusScope loop; own Tab so the order is explicit,
    // never wraps inside the preview, and the edges move focus out.
    event.preventDefault();
    event.stopPropagation();
    const active = document.activeElement;
    const index = active instanceof HTMLElement ? tabbables.indexOf(active) : -1;
    if (index === -1) {
        (event.shiftKey ? tabbables[tabbables.length - 1] : tabbables[0])?.focus();
        return;
    }
    const next = tabbables[index + (event.shiftKey ? -1 : 1)];
    if (next) {
        next.focus();
        return;
    }
    // Resolve the exit target before closing: the portal unmounts in this tick.
    if (event.shiftKey || !focusNextAfterTrigger()) focusTriggerWithoutOpening();
    closePreview("tab-out");
}

function onTriggerClick(): void {
    if (!slots.trigger || !open.value) return;
    // Caller-owned triggers already own the click action; close before Reka's
    // own trigger toggle has a chance to reopen the same preview.
    closePreview("dismiss");
}

function isDocumentBodyFocused(): boolean {
    const active = document.activeElement;
    return active === null || active === document.body;
}

function focusTriggerWithoutOpening(): void {
    const trigger = triggerElement;
    if (trigger === null || !trigger.isConnected) return;
    if (document.activeElement === trigger) return;
    focusReturnPending = true;
    trigger.focus();
    if (document.activeElement !== trigger) focusReturnPending = false;
}

function onCloseAutoFocus(event: Event): void {
    const reason = closeReason;
    const escapeInside = escapeFocusWasInside;
    closeReason = null;
    escapeFocusWasInside = false;
    // Reka's FocusScope would otherwise restore focus to a stale element and
    // can land on document.body when the preview content unmounts.
    event.preventDefault();
    if (reason === "escape") {
        if (escapeInside) focusTriggerWithoutOpening();
        return;
    }
    if (reason === "focus-leave" || reason === "tab-out") return;
    // A dismiss/pointer close after keyboard use must not drop focus to body.
    if (previewHadFocus && isDocumentBodyFocused()) focusTriggerWithoutOpening();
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
            @keydown="onTriggerKeydown"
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
                @focusin="onPreviewFocusIn"
                @focusout="onFocusLeave"
                @keydown="onPreviewKeydown"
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
