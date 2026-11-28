<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import type { MemberKindFilter, MemberOwnershipFilter } from "../composables/useOrgMemberTable";

const props = defineProps<{
    search: string;
    kind: MemberKindFilter;
    unit: string;
    ownership: MemberOwnershipFilter;
    role: string;
    kindOptions: ReadonlyArray<{ value: string; label: string }>;
    unitOptions: ReadonlyArray<{ value: string; label: string }>;
    ownershipOptions: ReadonlyArray<{ value: string; label: string }>;
    roleOptions: ReadonlyArray<{ value: string; label: string }>;
    roleDisabled: boolean;
    roleReason: string;
}>();

const emit = defineEmits<{
    "update:search": [value: string];
    "update:kind": [value: MemberKindFilter];
    "update:unit": [value: string];
    "update:ownership": [value: MemberOwnershipFilter];
    "update:role": [value: string];
    clear: [];
}>();

const { t } = useI18n();

const active = computed(
    () =>
        props.search.trim() !== "" ||
        props.kind !== "all" ||
        props.unit !== "all" ||
        props.ownership !== "all" ||
        props.role !== "all",
);
</script>

<template>
    <div class="flex flex-wrap items-end gap-2 border-b px-4 py-3" data-testid="org-member-filters">
        <label
            class="flex min-w-48 flex-1 flex-col gap-1 text-xs text-muted-foreground"
            for="org-member-filter-search"
        >
            {{ t("orgMembers.filterSearch") }}
            <input
                id="org-member-filter-search"
                :value="search"
                type="search"
                class="w-full rounded-md border bg-background px-2 py-1.5 text-sm text-foreground outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                :placeholder="t('orgMembers.filterSearchPlaceholder')"
                data-testid="org-member-filter-search"
                @input="emit('update:search', ($event.target as HTMLInputElement).value)"
            />
        </label>
        <label class="flex flex-col gap-1 text-xs text-muted-foreground">
            {{ t("orgMembers.colKind") }}
            <Select
                :model-value="kind"
                @update:model-value="emit('update:kind', $event as MemberKindFilter)"
            >
                <SelectTrigger class="w-32" data-testid="org-member-filter-kind">
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in kindOptions"
                        :key="option.value"
                        :value="option.value"
                    >
                        {{ option.label }}
                    </SelectItem>
                </SelectContent>
            </Select>
        </label>
        <label class="flex flex-col gap-1 text-xs text-muted-foreground">
            {{ t("orgMembers.colUnit") }}
            <Select :model-value="unit" @update:model-value="emit('update:unit', String($event))">
                <SelectTrigger class="w-40" data-testid="org-member-filter-unit">
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in unitOptions"
                        :key="option.value"
                        :value="option.value"
                    >
                        {{ option.label }}
                    </SelectItem>
                </SelectContent>
            </Select>
        </label>
        <label class="flex flex-col gap-1 text-xs text-muted-foreground">
            {{ t("orgMembers.colOwnership") }}
            <Select
                :model-value="ownership"
                @update:model-value="emit('update:ownership', $event as MemberOwnershipFilter)"
            >
                <SelectTrigger class="w-36" data-testid="org-member-filter-ownership">
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in ownershipOptions"
                        :key="option.value"
                        :value="option.value"
                    >
                        {{ option.label }}
                    </SelectItem>
                </SelectContent>
            </Select>
        </label>
        <label class="flex flex-col gap-1 text-xs text-muted-foreground">
            {{ t("orgMembers.colRole") }}
            <Select
                :model-value="role"
                :disabled="roleDisabled"
                @update:model-value="emit('update:role', String($event))"
            >
                <SelectTrigger
                    class="w-40"
                    :title="roleDisabled ? roleReason : undefined"
                    data-testid="org-member-filter-role"
                >
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in roleOptions"
                        :key="option.value"
                        :value="option.value"
                    >
                        {{ option.label }}
                    </SelectItem>
                </SelectContent>
            </Select>
        </label>
        <Button
            v-if="active"
            type="button"
            variant="ghost"
            size="sm"
            data-testid="org-member-filter-clear"
            @click="emit('clear')"
        >
            {{ t("orgMembers.filterClear") }}
        </Button>
        <p v-if="roleDisabled && roleReason" class="w-full text-xs text-muted-foreground">
            {{ roleReason }}
        </p>
    </div>
</template>
