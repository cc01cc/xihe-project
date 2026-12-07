<script setup lang="ts">
/**
 * task-1459：设置域统一分节外壳。
 *
 * <p>连接区 / 上下文策略 / 模型覆盖原先各自手写卡片：边框、阴影、头内距、标题字号与
 * 是否可折叠都不一致。这里收成一套：`bg-card` + `border` + `--shadow-card`，头部用
 * `bg-muted/40`（卡内第二级），标题 `text-sm font-semibold`，折叠箭头统一
 * `DisclosureChevron`。折叠性由 `collapsible` 决定，由调用方保证同页一致。</p>
 *
 * <p>task-1501：`variant="nested"` 给卡内二级分组用 —— 保留边框与头内距，但去掉阴影和
 * 卡片底色，全页底色只有 `bg-card` 与 `bg-muted/40` 两级。`headingLevel` 保住原页面的
 * 标题语义层级，`padded=false` 留给自带行内距的列表体。</p>
 *
 * <p>根节点透传 `data-testid` / 锚点属性；`toggleTestId` / `titleTestId` 保住既有可寻址性。</p>
 */
import { computed } from "vue";
import { Button } from "../ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "../ui/card";
import { DisclosureChevron } from "../ui/disclosure";

const props = withDefaults(
    defineProps<{
        title: string;
        description?: string;
        /** 标题上方的小字（如「模型提供方」），可选。 */
        kicker?: string;
        collapsible?: boolean;
        toggleTestId?: string;
        titleTestId?: string;
        /** 标题锚点（如 `aria-labelledby` 指向的 id）。 */
        titleId?: string;
        /** 保住原页面的标题语义层级，默认 h3。 */
        headingLevel?: 1 | 2 | 3 | 4 | 5 | 6;
        /** `nested` 是卡内二级分组：无阴影、无卡片底色。 */
        variant?: "card" | "nested";
        bodyClass?: string;
        /** `false` 时不加默认内距，交给列表行自己控制。 */
        padded?: boolean;
    }>(),
    {
        description: undefined,
        kicker: undefined,
        collapsible: false,
        toggleTestId: undefined,
        titleTestId: undefined,
        titleId: undefined,
        headingLevel: 3,
        variant: "card",
        bodyClass: undefined,
        padded: true,
    },
);

const open = defineModel<boolean>("open", { default: true });

const nested = computed(() => props.variant === "nested");
</script>

<template>
    <Card
        :class="[
            'gap-0 py-0',
            nested ? 'rounded-md shadow-none ring-1 ring-border' : 'mb-2',
        ]"
    >
        <CardHeader
            :class="[
                'flex items-start gap-2',
                nested ? 'px-3 py-2' : 'border-b border-border/60 bg-muted/40 px-4 py-3',
            ]"
        >
            <Button
                v-if="collapsible"
                type="button"
                variant="ghost"
                :data-testid="toggleTestId"
                :aria-expanded="open"
                class="h-auto w-full items-start justify-start whitespace-normal px-0 py-0 text-left hover:bg-transparent"
                @click="open = !open"
            >
                <DisclosureChevron :expanded="open" class="mt-0.5" />
                <span class="min-w-0 flex-1">
                    <span
                        v-if="kicker"
                        class="block text-xs font-medium tracking-wide text-muted-foreground"
                    >
                        {{ kicker }}
                    </span>
                    <span class="flex items-center gap-2">
                        <CardTitle class="truncate text-sm font-semibold text-card-foreground">
                            <component
                                :is="`h${headingLevel}`"
                                :data-testid="titleTestId"
                                class="truncate"
                            >
                                {{ title }}
                            </component>
                        </CardTitle>
                        <slot name="title-extra" />
                    </span>
                    <span v-if="description" class="mt-0.5 block text-xs text-muted-foreground">
                        {{ description }}
                    </span>
                    <slot name="subtitle" />
                </span>
            </Button>
            <div
                v-else
                class="flex min-w-0 flex-1 items-start gap-2 text-left"
            >
                <span class="min-w-0 flex-1">
                    <span
                        v-if="kicker"
                        class="block text-xs font-medium tracking-wide text-muted-foreground"
                    >
                        {{ kicker }}
                    </span>
                    <span class="flex items-center gap-2">
                        <CardTitle class="truncate text-sm font-semibold text-card-foreground">
                            <component
                                :is="`h${headingLevel}`"
                                :data-testid="titleTestId"
                                class="truncate"
                            >
                                {{ title }}
                            </component>
                        </CardTitle>
                        <slot name="title-extra" />
                    </span>
                    <span v-if="description" class="mt-0.5 block text-xs text-muted-foreground">
                        {{ description }}
                    </span>
                    <slot name="subtitle" />
                </span>
            </div>
            <div v-if="$slots.actions" class="shrink-0">
                <slot name="actions" />
            </div>
        </CardHeader>
        <CardContent
            v-if="!collapsible || open"
            :class="[padded ? (nested ? 'px-3 py-2' : 'px-4 py-3') : '', bodyClass]"
        >
            <slot />
        </CardContent>
        <div
            v-if="$slots.footer"
            :class="['border-t border-border/60', nested ? 'px-3 py-2' : 'px-4 py-2']"
        >
            <slot name="footer" />
        </div>
    </Card>
</template>
