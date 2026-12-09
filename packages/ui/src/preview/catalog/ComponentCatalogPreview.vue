<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { Checkbox } from "@/components/ui/checkbox";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { Input } from "@/components/ui/input";
import { Progress } from "@/components/ui/progress";
import { Separator } from "@/components/ui/separator";
import { Skeleton } from "@/components/ui/skeleton";
import { Switch } from "@/components/ui/switch";
import { Textarea } from "@/components/ui/textarea";

const props = defineProps<{ name: string }>();

const { t } = useI18n();
const text = ref(t("catalog.preview.sampleText"));
const multiline = ref(t("catalog.preview.sampleMultiline"));
const checked = ref(true);
const switched = ref(true);
</script>

<template>
    <div
        class="flex min-h-16 items-center rounded-md border border-border bg-muted/30 px-3 py-2"
        :data-testid="`catalog-preview-${props.name}`"
    >
        <template v-if="props.name === 'Button'">
            <div class="flex flex-wrap gap-2">
                <Button size="sm">{{ t("common.save") }}</Button>
                <Button size="sm" variant="outline">{{ t("common.cancel") }}</Button>
                <Button size="sm" variant="ghost">{{ t("catalog.preview.more") }}</Button>
            </div>
        </template>
        <template v-else-if="props.name === 'Badge'">
            <div class="flex flex-wrap gap-2">
                <Badge>{{ t("catalog.preview.badgeDefault") }}</Badge>
                <Badge variant="secondary">{{ t("catalog.preview.badgeNeutral") }}</Badge>
                <Badge variant="outline">{{ t("catalog.preview.badgeOutline") }}</Badge>
            </div>
        </template>
        <template v-else-if="props.name === 'Input'">
            <Input v-model="text" class="max-w-56" :aria-label="t('catalog.preview.inputAria')" />
        </template>
        <template v-else-if="props.name === 'Textarea'">
            <Textarea
                v-model="multiline"
                class="max-w-72"
                rows="2"
                :aria-label="t('catalog.preview.textareaAria')"
            />
        </template>
        <template v-else-if="props.name === 'Checkbox'">
            <label class="flex items-center gap-2 text-sm">
                <Checkbox v-model="checked" />
                {{ t("catalog.preview.enabled") }}
            </label>
        </template>
        <template v-else-if="props.name === 'Switch'">
            <label class="flex items-center gap-2 text-sm">
                <Switch v-model="switched" />
                {{ t("catalog.preview.liveUpdate") }}
            </label>
        </template>
        <template v-else-if="props.name === 'Progress'">
            <div class="w-full max-w-64 space-y-1">
                <Progress :model-value="42" />
                <p class="text-xs text-muted-foreground">42%</p>
            </div>
        </template>
        <template v-else-if="props.name === 'Separator'">
            <Separator class="w-full" />
        </template>
        <template v-else-if="props.name === 'Skeleton'">
            <div class="w-full max-w-64 space-y-2">
                <Skeleton class="h-4 w-2/3" />
                <Skeleton class="h-4 w-full" />
            </div>
        </template>
        <template v-else-if="props.name === 'Alert'">
            <Alert class="w-full">
                <AlertTitle>{{ t("catalog.preview.exampleTitle") }}</AlertTitle>
                <AlertDescription>{{ t("catalog.preview.alertDescription") }}</AlertDescription>
            </Alert>
        </template>
        <template v-else-if="props.name === 'AlertTitle'">
            <Alert class="w-full">
                <AlertTitle>{{ t("catalog.preview.exampleTitle") }}</AlertTitle>
            </Alert>
        </template>
        <template v-else-if="props.name === 'AlertDescription'">
            <Alert class="w-full">
                <AlertDescription>{{ t("catalog.preview.descriptionText") }}</AlertDescription>
            </Alert>
        </template>
        <template v-else-if="props.name === 'Card'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>{{ t("catalog.preview.exampleTitle") }}</CardTitle>
                    <CardDescription>{{ t("catalog.preview.cardDescription") }}</CardDescription>
                </CardHeader>
                <CardContent class="text-sm">{{ t("catalog.preview.content") }}</CardContent>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardHeader'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>{{ t("catalog.preview.exampleTitle") }}</CardTitle>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardTitle'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>{{ t("catalog.preview.exampleTitle") }}</CardTitle>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardDescription'">
            <Card class="w-full">
                <CardHeader>
                    <CardDescription>{{
                        t("catalog.preview.cardDescriptionMinimal")
                    }}</CardDescription>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardContent'">
            <Card class="w-full">
                <CardContent class="text-sm">{{ t("catalog.preview.contentMinimal") }}</CardContent>
            </Card>
        </template>
        <template v-else-if="props.name === 'Empty'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>{{ t("catalog.preview.exampleTitle") }}</EmptyTitle>
                    <EmptyDescription>{{ t("catalog.preview.emptyDescription") }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyHeader'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>{{ t("catalog.preview.exampleTitle") }}</EmptyTitle>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyTitle'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>{{ t("catalog.preview.exampleTitle") }}</EmptyTitle>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyDescription'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyDescription>{{
                        t("catalog.preview.emptyDescriptionMinimal")
                    }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else>
            <p class="text-xs text-muted-foreground">
                {{ t("catalog.inventory.noPreview") }}
            </p>
        </template>
    </div>
</template>
