<script setup lang="ts">
import { ref } from "vue";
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

const text = ref("示例文本");
const multiline = ref("多行示例文本");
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
                <Button size="sm">保存</Button>
                <Button size="sm" variant="outline">取消</Button>
                <Button size="sm" variant="ghost">更多</Button>
            </div>
        </template>
        <template v-else-if="props.name === 'Badge'">
            <div class="flex flex-wrap gap-2">
                <Badge>默认</Badge>
                <Badge variant="secondary">中性</Badge>
                <Badge variant="outline">轮廓</Badge>
            </div>
        </template>
        <template v-else-if="props.name === 'Input'">
            <Input v-model="text" class="max-w-56" aria-label="组件目录输入示例" />
        </template>
        <template v-else-if="props.name === 'Textarea'">
            <Textarea
                v-model="multiline"
                class="max-w-72"
                rows="2"
                aria-label="组件目录多行输入示例"
            />
        </template>
        <template v-else-if="props.name === 'Checkbox'">
            <label class="flex items-center gap-2 text-sm">
                <Checkbox v-model="checked" />
                已启用
            </label>
        </template>
        <template v-else-if="props.name === 'Switch'">
            <label class="flex items-center gap-2 text-sm">
                <Switch v-model="switched" />
                实时更新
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
                <AlertTitle>目录示例</AlertTitle>
                <AlertDescription>真实原语的最小上下文。</AlertDescription>
            </Alert>
        </template>
        <template v-else-if="props.name === 'AlertTitle'">
            <Alert class="w-full">
                <AlertTitle>目录示例</AlertTitle>
            </Alert>
        </template>
        <template v-else-if="props.name === 'AlertDescription'">
            <Alert class="w-full">
                <AlertDescription>最小上下文中的说明文字。</AlertDescription>
            </Alert>
        </template>
        <template v-else-if="props.name === 'Card'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>目录示例</CardTitle>
                    <CardDescription>真实卡片与真实 token。</CardDescription>
                </CardHeader>
                <CardContent class="text-sm">内容区。</CardContent>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardHeader'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>目录示例</CardTitle>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardTitle'">
            <Card class="w-full">
                <CardHeader>
                    <CardTitle>目录示例</CardTitle>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardDescription'">
            <Card class="w-full">
                <CardHeader>
                    <CardDescription>最小上下文中的卡片说明。</CardDescription>
                </CardHeader>
            </Card>
        </template>
        <template v-else-if="props.name === 'CardContent'">
            <Card class="w-full">
                <CardContent class="text-sm">最小内容区。</CardContent>
            </Card>
        </template>
        <template v-else-if="props.name === 'Empty'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>目录示例</EmptyTitle>
                    <EmptyDescription>无结果时的真实空态。</EmptyDescription>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyHeader'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>目录示例</EmptyTitle>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyTitle'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyTitle>目录示例</EmptyTitle>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else-if="props.name === 'EmptyDescription'">
            <Empty class="border">
                <EmptyHeader>
                    <EmptyDescription>最小上下文中的空态说明。</EmptyDescription>
                </EmptyHeader>
            </Empty>
        </template>
        <template v-else>
            <p class="text-xs text-muted-foreground">
                该组件需要业务上下文，目录页只记录路径与状态，不伪造内联实样。
            </p>
        </template>
    </div>
</template>
