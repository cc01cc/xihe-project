<script setup lang="ts">
/**
 * task-1459：设置域统一分节外壳。
 *
 * <p>连接区 / 上下文策略 / 模型覆盖原先各自手写卡片：边框、阴影、头内距、标题字号与
 * 是否可折叠都不一致。这里收成一套：`bg-card` + `border` + `--shadow-card`，头部用
 * `bg-muted/40`（卡内第二级），标题 `text-sm font-semibold`，折叠箭头统一
 * `DisclosureChevron`。折叠性由 `collapsible` 决定，由调用方保证同页一致。</p>
 *
 * <p>根节点透传 `data-testid` / 锚点属性；`toggleTestId` / `titleTestId` 保住既有可寻址性。</p>
 */
import { DisclosureChevron } from "../ui/disclosure";

withDefaults(
    defineProps<{
        title: string;
        description?: string;
        /** 标题上方的小字（如「模型提供方」），可选。 */
        kicker?: string;
        collapsible?: boolean;
        toggleTestId?: string;
        titleTestId?: string;
        bodyClass?: string;
    }>(),
    {
        description: undefined,
        kicker: undefined,
        collapsible: false,
        toggleTestId: undefined,
        titleTestId: undefined,
        bodyClass: undefined,
    },
);

const open = defineModel<boolean>("open", { default: true });
</script>

<template>
    <section
        class="mb-2 overflow-hidden rounded-lg border border-border bg-card shadow-[var(--shadow-card)]"
    >
        <div class="flex items-start gap-2 border-b border-border/60 bg-muted/40 px-4 py-3">
            <component
                :is="collapsible ? 'button' : 'div'"
                :type="collapsible ? 'button' : undefined"
                :data-testid="collapsible ? toggleTestId : undefined"
                :aria-expanded="collapsible ? open : undefined"
                class="flex min-w-0 flex-1 items-start gap-2 text-left"
                :class="collapsible ? 'cursor-pointer' : ''"
                @click="collapsible && (open = !open)"
            >
                <DisclosureChevron v-if="collapsible" :expanded="open" class="mt-0.5" />
                <span class="min-w-0 flex-1">
                    <span
                        v-if="kicker"
                        class="block text-xs font-medium tracking-wide text-muted-foreground"
                    >
                        {{ kicker }}
                    </span>
                    <span class="flex items-center gap-2">
                        <h3
                            :data-testid="titleTestId"
                            class="truncate text-sm font-semibold text-card-foreground"
                        >
                            {{ title }}
                        </h3>
                        <slot name="title-extra" />
                    </span>
                    <span v-if="description" class="mt-0.5 block text-xs text-muted-foreground">
                        {{ description }}
                    </span>
                    <slot name="subtitle" />
                </span>
            </component>
            <div v-if="$slots.actions" class="shrink-0">
                <slot name="actions" />
            </div>
        </div>
        <div v-if="!collapsible || open" :class="['px-4 py-3', bodyClass]">
            <slot />
        </div>
        <div v-if="$slots.footer" class="border-t border-border/60 px-4 py-2">
            <slot name="footer" />
        </div>
    </section>
</template>
