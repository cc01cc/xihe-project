<script setup lang="ts">
import { useToolDescriptorPresentation } from "./toolDescriptorPresentation";
import { Badge } from "../../components/ui/badge";
import { Input } from "../../components/ui/input";
import type {
    ToolDescriptorView,
    ToolLayer,
    ToolParameterProperty,
} from "../../services/toolDescriptors";

/**
 * One schema-declared parameter row. The parent owns draft state; this component is presentation
 * plus two-way field bindings. Bounds are never rendered at session scope.
 */
const props = defineProps<{
    descriptor: ToolDescriptorView;
    property: ToolParameterProperty;
    layer: ToolLayer;
    writeAllowed: boolean;
    saving: boolean;
    value: string;
    bound: { min: string; max: string };
}>();

const emit = defineEmits<{
    (event: "update:value", value: string): void;
    (event: "update:bound", bound: { min: string; max: string }): void;
}>();

const {
    t,
    parameterName,
    parameterLabel,
    parameterDescription,
    sourceLabel,
    boundLabel,
    hardBound,
    effectiveLabel,
    effectiveSource,
} = useToolDescriptorPresentation();

function updateMin(raw: string): void {
    emit("update:bound", { ...props.bound, min: raw });
}

function updateMax(raw: string): void {
    emit("update:bound", { ...props.bound, max: raw });
}
</script>

<template>
    <div class="space-y-2 rounded-md border p-3">
        <div class="flex flex-wrap items-center justify-between gap-2">
            <div>
                <p class="text-sm font-medium">{{ parameterLabel(property) }}</p>
                <p class="text-xs text-muted-foreground">{{ parameterDescription(property) }}</p>
            </div>
            <code class="text-[11px] text-muted-foreground">{{ property.type }}</code>
        </div>
        <div class="flex flex-wrap items-center gap-2 text-xs">
            <label class="flex items-center gap-1">
                <span class="text-muted-foreground">
                    {{ t("resources.toolDescriptors.effective") }}:
                </span>
                <code>{{ effectiveLabel(descriptor, property) }}</code>
            </label>
            <Badge
                v-if="effectiveSource(descriptor, property)"
                variant="secondary"
                :data-testid="`tool-descriptor-source-${parameterName(property)}`"
            >
                {{ sourceLabel(effectiveSource(descriptor, property) ?? "") }}
            </Badge>
            <span class="text-muted-foreground">
                {{ boundLabel(hardBound(descriptor, parameterName(property))) }}
            </span>
        </div>
        <div class="grid gap-2 sm:grid-cols-2">
            <div class="space-y-1">
                <label class="text-xs text-muted-foreground">
                    {{ t("resources.toolDescriptors.value") }}
                </label>
                <Input
                    :model-value="value"
                    :disabled="!writeAllowed || saving"
                    :data-testid="`tool-descriptor-value-${parameterName(property)}`"
                    @update:model-value="
                        (next: string | number) => emit('update:value', String(next))
                    "
                />
            </div>
        </div>
        <div v-if="layer !== 'session'" class="grid gap-2 sm:grid-cols-2">
            <div class="space-y-1">
                <label class="text-xs text-muted-foreground">min</label>
                <Input
                    :model-value="bound.min"
                    type="number"
                    :disabled="!writeAllowed || saving"
                    @update:model-value="(next: string | number) => updateMin(String(next))"
                />
            </div>
            <div class="space-y-1">
                <label class="text-xs text-muted-foreground">max</label>
                <Input
                    :model-value="bound.max"
                    type="number"
                    :disabled="!writeAllowed || saving"
                    @update:model-value="(next: string | number) => updateMax(String(next))"
                />
            </div>
        </div>
    </div>
</template>
