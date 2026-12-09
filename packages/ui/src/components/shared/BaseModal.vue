<script lang="ts">
/**
 * Module-scope layer state shared by every `BaseModal` instance.
 *
 * The card content is teleported to `<body>`, so nested modals have no common component
 * ancestor to provide/inject through — the arbitration has to live at module scope.
 *
 * - `openStack`: innermost-first Escape arbitration (BL-477). Before this, every open
 *   instance listened on `document` and all of them closed on one Escape — an enclosing
 *   `Sheet` plus a teleported modal closed in the same keypress.
 *
 * The body-scroll counter that used to live here moved to `composables/useScrollLock` so
 * that overlays which are not `BaseModal` (and not a reka `Dialog`) can share the same
 * counter instead of keeping a second one (BL-477).
 */
const openModalStack: symbol[] = [];
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from "vue";
import { X } from "@lucide/vue";
import { FocusScope } from "reka-ui";
import { useI18n } from "vue-i18n";
import { useScrollLock } from "@/composables/useScrollLock";
import { dialogWidthClass, type DialogWidthTier } from "@/components/ui/dialog/dialogWidths";
import { Button } from "@/components/ui/button";

const { t } = useI18n();

const props = withDefaults(
    defineProps<{
        title?: string;
        show: boolean;
        /**
         * 宽度档位（task-1576）：**必填，无默认值**，值只能来自 `dialogWidths.ts` 的
         * `DIALOG_WIDTH_TIERS`（confirm / form / config / workbench）。
         *
         * <p>为什么不给默认档：`BaseModal` 过去自带 448px 裸宽，落在两档之间，等于绕开这张 SSOT；
         * 而给它一个隐式默认档，会让「调用点没写宽度」重新变成合法存量，并把非确认框的调用方静默压到
         * 384px。必填让 `vue-tsc` 直接报出每一个漏选档的调用点。</p>
         */
        width: DialogWidthTier;
        /**
         * Accessible name for dialogs that pass no `title`: with no visible heading there
         * is nothing to point `aria-labelledby` at, and a labelled dialog beats an
         * unnamed one. Callers can localise this; the default keeps the element from
         * ever shipping an empty accessible name.
         */
        ariaLabel?: string;
        /**
         * Opt-in focus trap for dialogs that own form input. Besides keeping Tab inside
         * the card, joining reka's focus-scope stack **pauses** an enclosing dialog
         * scope (mobile chat is a `Sheet`): a modal teleported to `<body>` is otherwise
         * "outside" that scope, so the sheet's trap pulled focus back on every focusin
         * and text fields in this dialog could not be typed into.
         */
        trapFocus?: boolean;
        /**
         * Explicit initial focus entry point for dialogs that own interaction.
         *
         * <p>Default stays `none`: existing callers choose focus themselves. A dialog
         * opened from a trigger otherwise leaves focus on the trigger, so its Tab
         * sequence can walk the page behind the backdrop even though the focus scope
         * is trapped. `first` moves focus to the first focusable control inside the
         * card after the open transition has rendered.</p>
         */
        initialFocus?: "none" | "first" | "container";
    }>(),
    { trapFocus: false, initialFocus: "none", ariaLabel: "Dialog" },
);

const emit = defineEmits<{
    close: [];
}>();

/** Names the dialog card through its own heading (unique per instance). */
const titleId = `base-modal-title-${useId()}`;
const labelledBy = computed(() => (props.title ? titleId : undefined));
const labelFallback = computed(() => (props.title ? undefined : props.ariaLabel));

const contentRef = ref<HTMLElement | null>(null);
const instanceId = Symbol("base-modal");
const isOpen = ref(false);
/** Shared, counted body-scroll lock (see `composables/useScrollLock`). */
const scrollLock = useScrollLock();
/** Element that owned focus before opening, restored on close for keyboard users. */
let focusBeforeOpen: HTMLElement | null = null;

/**
 * Escape belongs to the innermost layer. The listener runs in the **capture** phase so
 * it can stop the event before document-level listeners registered by reka's
 * `DismissableLayer` (an enclosing `Sheet`) see it; `stopImmediatePropagation` is what
 * keeps those same-target listeners from also closing.
 *
 * A reka dialog opened *on top* of this modal (for example an AlertDialog confirm) owns
 * Escape instead — it is not part of this module's stack, so it is detected by checking
 * whether the key event originates inside another `role="dialog"` subtree.
 */
function onDocumentKeydown(event: KeyboardEvent): void {
    if (!props.show || event.key !== "Escape") return;
    if (openModalStack[openModalStack.length - 1] !== instanceId) return;

    const target = event.target instanceof Element ? event.target : null;
    const content = contentRef.value;
    const targetInside = target !== null && content !== null ? content.contains(target) : false;
    const activeElement = document.activeElement;
    const focusInside =
        activeElement instanceof Node && content !== null ? content.contains(activeElement) : false;
    if (!targetInside && !focusInside && isOwnedByAnotherDialog(target ?? activeElement)) return;

    event.preventDefault();
    event.stopImmediatePropagation();
    emit("close");
}

function isOwnedByAnotherDialog(element: Element | null): boolean {
    if (element === null) return false;
    const owner = element.closest('[role="dialog"], [aria-modal="true"]');
    if (owner === null) return false;
    return contentRef.value === null || !contentRef.value.contains(owner);
}

function registerOpen(): void {
    if (openModalStack.includes(instanceId)) return;
    const active = document.activeElement;
    focusBeforeOpen = active instanceof HTMLElement && active !== document.body ? active : null;
    openModalStack.push(instanceId);
    scrollLock.lock();
    document.addEventListener("keydown", onDocumentKeydown, true);
}

function registerClose(): void {
    const stackIndex = openModalStack.indexOf(instanceId);
    if (stackIndex !== -1) openModalStack.splice(stackIndex, 1);
    document.removeEventListener("keydown", onDocumentKeydown, true);
    scrollLock.unlock();
    const target = focusBeforeOpen;
    focusBeforeOpen = null;
    if (target?.isConnected) {
        void nextTick(() => target.focus({ preventScroll: true }));
    }
}

function syncOpenState(show: boolean): void {
    if (show === isOpen.value) return;
    isOpen.value = show;
    if (show) registerOpen();
    else registerClose();
}

watch(
    () => props.show,
    async (show) => {
        syncOpenState(show);
        if (show) await focusInitialEntry();
    },
    { immediate: true },
);
onBeforeUnmount(() => syncOpenState(false));

const FOCUSABLE_SELECTOR = [
    "a[href]",
    "button:not([disabled])",
    "input:not([disabled]):not([type='hidden'])",
    "select:not([disabled])",
    "textarea:not([disabled])",
    "[tabindex]:not([tabindex='-1'])",
].join(",");

async function focusInitialEntry(): Promise<void> {
    if (props.initialFocus === "none") return;
    await nextTick();
    if (!isOpen.value || contentRef.value === null) return;
    if (props.initialFocus === "container") {
        contentRef.value.focus({ preventScroll: true });
        return;
    }
    const first = contentRef.value.querySelector<HTMLElement>(FOCUSABLE_SELECTOR);
    (first ?? contentRef.value).focus({ preventScroll: true });
}

/** Callers opt in through `initialFocus`; focus is never stolen implicitly. */
function preventMountAutoFocus(event: Event) {
    event.preventDefault();
}
</script>

<template>
    <Teleport to="body">
        <Transition name="modal">
            <div
                v-if="show"
                data-testid="modal-backdrop"
                class="pointer-events-auto fixed inset-0 z-[var(--z-modal-backdrop)] flex items-center justify-center"
                @click.self="emit('close')"
            >
                <div data-testid="modal-overlay" class="fixed inset-0 bg-black/50" />
                <FocusScope
                    as-child
                    :present="trapFocus"
                    :trapped="trapFocus"
                    :loop="trapFocus"
                    @mount-auto-focus="preventMountAutoFocus"
                >
                    <div
                        ref="contentRef"
                        data-testid="modal-content"
                        role="dialog"
                        aria-modal="true"
                        :aria-labelledby="labelledBy"
                        :aria-label="labelFallback"
                        tabindex="-1"
                        class="relative z-10 max-h-[85vh] w-full overflow-y-auto rounded-xl border bg-card p-6 shadow-lg"
                        :class="dialogWidthClass(width)"
                    >
                        <div v-if="title" class="flex items-center justify-between mb-4">
                            <h2 :id="titleId" class="text-lg font-semibold">{{ title }}</h2>
                            <Button
                                type="button"
                                variant="ghost"
                                size="icon-sm"
                                class="shrink-0"
                                :aria-label="t('common.close')"
                                data-testid="modal-close"
                                @click="emit('close')"
                            >
                                <X class="size-4" aria-hidden="true" />
                            </Button>
                        </div>
                        <slot />
                    </div>
                </FocusScope>
            </div>
        </Transition>
    </Teleport>
</template>

<style scoped>
.modal-enter-active {
    transition: all 0.2s ease-out;
}
.modal-leave-active {
    transition: all 0.15s ease-in;
}
.modal-enter-from {
    opacity: 0;
}
.modal-enter-from > .relative {
    transform: scale(0.95);
}
.modal-leave-to {
    opacity: 0;
}
.modal-leave-to > .relative {
    transform: scale(0.95);
}
</style>
