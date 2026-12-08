<script setup lang="ts">
import { computed, ref } from "vue";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { Input } from "@/components/ui/input";
import { Skeleton } from "@/components/ui/skeleton";
import { COMPONENT_CATALOG } from "./component-catalog.generated";

const query = ref("");
const category = ref("all");

const rows = computed(() =>
    COMPONENT_CATALOG.categories.flatMap((group) =>
        group.components.map((component) => ({
            ...component,
            category: group.id,
            categoryDescription: group.description,
        })),
    ),
);

const filtered = computed(() => {
    const needle = query.value.trim().toLocaleLowerCase();
    return rows.value.filter((component) => {
        if (category.value !== "all" && component.category !== category.value) return false;
        if (!needle) return true;
        return [
            component.name,
            component.category,
            component.path,
            component.categoryDescription,
        ].some((value) => value.toLocaleLowerCase().includes(needle));
    });
});

const usedCount = computed(() => rows.value.filter((component) => component.usageCount > 0).length);
const previewCount = computed(
    () => rows.value.filter((component) => component.hasLivePreview).length,
);

function clearFilters() {
    query.value = "";
    category.value = "all";
}
</script>

<template>
    <div class="min-h-screen bg-background text-foreground">
        <header class="sticky top-0 z-20 border-b border-border bg-background/95 backdrop-blur">
            <div class="mx-auto flex max-w-[1840px] flex-wrap items-center gap-3 px-8 py-3">
                <div class="min-w-0">
                    <p class="text-sm font-semibold tracking-tight">XH UI 组件目录</p>
                    <p class="text-xs text-muted-foreground">
                        dev-only · 结构投影 · 真组件预览 · 不进入产品路由
                    </p>
                </div>
                <div class="ml-auto flex flex-wrap items-center gap-2">
                    <Badge variant="outline">{{ COMPONENT_CATALOG.summary.categories }} 类</Badge>
                    <Badge variant="outline">{{ COMPONENT_CATALOG.summary.components }} 个</Badge>
                    <Badge variant="secondary">{{ usedCount }} 个已引用</Badge>
                </div>
            </div>
        </header>

        <main class="mx-auto max-w-[1840px] space-y-8 px-8 py-8">
            <section class="grid gap-3 md:grid-cols-3">
                <Card>
                    <CardHeader>
                        <CardDescription>原语目录</CardDescription>
                        <CardTitle class="text-2xl">
                            {{ COMPONENT_CATALOG.summary.components }}
                        </CardTitle>
                    </CardHeader>
                    <CardContent class="text-xs text-muted-foreground">
                        从 <code class="font-mono">components/ui</code> 的 index 导出与文件树生成。
                    </CardContent>
                </Card>
                <Card>
                    <CardHeader>
                        <CardDescription>有真实引用</CardDescription>
                        <CardTitle class="text-2xl">{{ usedCount }}</CardTitle>
                    </CardHeader>
                    <CardContent class="text-xs text-muted-foreground">
                        使用次数是静态 token 投影，不代替运行时覆盖率。
                    </CardContent>
                </Card>
                <Card>
                    <CardHeader>
                        <CardDescription>目录内实样</CardDescription>
                        <CardTitle class="text-2xl">{{ previewCount }}</CardTitle>
                    </CardHeader>
                    <CardContent class="text-xs text-muted-foreground">
                        少量高频原语直接在下方用真组件渲染；其余先列结构。
                    </CardContent>
                </Card>
            </section>

            <section class="space-y-4" aria-labelledby="catalog-live-preview">
                <div>
                    <h2 id="catalog-live-preview" class="text-lg font-semibold">实样预览</h2>
                    <p class="text-sm text-muted-foreground">
                        全部来自产品原语与现有 token，不引入第二套设计语言。
                    </p>
                </div>
                <div class="grid gap-4 lg:grid-cols-2">
                    <Card>
                        <CardHeader>
                            <CardTitle>Button / Badge</CardTitle>
                            <CardDescription>主次动作与紧凑状态。</CardDescription>
                        </CardHeader>
                        <CardContent class="flex flex-wrap items-center gap-2">
                            <Button>保存</Button>
                            <Button variant="secondary">次要</Button>
                            <Button variant="outline">边框</Button>
                            <Button variant="ghost">幽灵</Button>
                            <Button variant="destructive">危险</Button>
                            <Badge>默认</Badge>
                            <Badge variant="secondary">中性</Badge>
                            <Badge variant="outline">轮廓</Badge>
                            <Badge variant="destructive">危险</Badge>
                        </CardContent>
                    </Card>
                    <Card>
                        <CardHeader>
                            <CardTitle>Input / Skeleton</CardTitle>
                            <CardDescription>输入与加载占位。</CardDescription>
                        </CardHeader>
                        <CardContent class="space-y-3">
                            <Input placeholder="过滤组件…" aria-label="过滤组件示例" />
                            <div class="space-y-2">
                                <Skeleton class="h-4 w-2/3" />
                                <Skeleton class="h-4 w-full" />
                                <Skeleton class="h-4 w-4/5" />
                            </div>
                        </CardContent>
                    </Card>
                    <Card>
                        <CardHeader>
                            <CardTitle>Alert</CardTitle>
                            <CardDescription>页面内说明与告警。</CardDescription>
                        </CardHeader>
                        <CardContent class="space-y-2">
                            <Alert>
                                <AlertTitle>结构已接入</AlertTitle>
                                <AlertDescription>目录只做发现，不替代产品页面。</AlertDescription>
                            </Alert>
                            <Alert variant="destructive">
                                <AlertTitle>破坏性动作</AlertTitle>
                                <AlertDescription>危险语义只在需要确认时出现。</AlertDescription>
                            </Alert>
                        </CardContent>
                    </Card>
                    <Card>
                        <CardHeader>
                            <CardTitle>Empty</CardTitle>
                            <CardDescription>无结果与首装空态。</CardDescription>
                        </CardHeader>
                        <CardContent>
                            <Empty>
                                <EmptyHeader>
                                    <EmptyTitle>没有匹配组件</EmptyTitle>
                                    <EmptyDescription
                                        >清除筛选后重新查看完整目录。</EmptyDescription
                                    >
                                </EmptyHeader>
                            </Empty>
                        </CardContent>
                    </Card>
                </div>
            </section>

            <section class="space-y-3" aria-labelledby="catalog-inventory">
                <div class="flex flex-wrap items-end gap-3">
                    <div class="min-w-64 flex-1">
                        <h2 id="catalog-inventory" class="text-lg font-semibold">结构清单</h2>
                        <p class="text-sm text-muted-foreground">
                            名称来自 index 导出；路径来自文件树；引用数是当前源码 token 投影。
                        </p>
                    </div>
                    <div class="flex items-center gap-2">
                        <Input
                            v-model="query"
                            data-testid="catalog-search"
                            class="w-72"
                            placeholder="搜索名称、分类或路径…"
                            aria-label="搜索组件"
                        />
                        <Button variant="outline" data-testid="catalog-clear" @click="clearFilters">
                            清除
                        </Button>
                    </div>
                </div>

                <div class="flex flex-wrap gap-1">
                    <Button
                        size="sm"
                        :variant="category === 'all' ? 'secondary' : 'ghost'"
                        data-testid="catalog-category-all"
                        @click="category = 'all'"
                    >
                        全部
                    </Button>
                    <Button
                        v-for="group in COMPONENT_CATALOG.categories"
                        :key="group.id"
                        size="sm"
                        :variant="category === group.id ? 'secondary' : 'ghost'"
                        :data-testid="`catalog-category-${group.id}`"
                        @click="category = group.id"
                    >
                        {{ group.id }}
                    </Button>
                </div>

                <div class="overflow-hidden rounded-lg border border-border">
                    <table class="w-full border-collapse text-sm">
                        <thead class="bg-muted/60 text-left">
                            <tr>
                                <th class="px-3 py-2 font-medium">组件</th>
                                <th class="px-3 py-2 font-medium">分类</th>
                                <th class="px-3 py-2 font-medium">引用</th>
                                <th class="px-3 py-2 font-medium">路径</th>
                                <th class="px-3 py-2 font-medium">实样</th>
                            </tr>
                        </thead>
                        <tbody>
                            <tr
                                v-for="component in filtered"
                                :key="`${component.category}/${component.name}`"
                                :data-testid="`catalog-row-${component.name}`"
                                class="border-t border-border align-top"
                            >
                                <td class="px-3 py-2 font-medium">{{ component.name }}</td>
                                <td class="px-3 py-2">
                                    <Badge variant="outline">{{ component.category }}</Badge>
                                    <p class="mt-1 text-xs text-muted-foreground">
                                        {{ component.categoryDescription }}
                                    </p>
                                </td>
                                <td class="px-3 py-2">
                                    <span class="font-mono">{{ component.usageCount }}</span>
                                    <p
                                        v-if="component.usedBy.length"
                                        class="mt-1 max-w-72 truncate text-xs text-muted-foreground"
                                        :title="component.usedBy.join('\n')"
                                    >
                                        {{ component.usedBy.slice(0, 3).join(" · ") }}
                                    </p>
                                </td>
                                <td class="px-3 py-2">
                                    <code class="break-all font-mono text-xs">{{
                                        component.path
                                    }}</code>
                                </td>
                                <td class="px-3 py-2">
                                    <Badge
                                        :variant="
                                            component.hasLivePreview ? 'secondary' : 'outline'
                                        "
                                    >
                                        {{ component.hasLivePreview ? "有" : "—" }}
                                    </Badge>
                                </td>
                            </tr>
                        </tbody>
                    </table>
                    <Empty v-if="filtered.length === 0">
                        <EmptyHeader>
                            <EmptyTitle>没有匹配组件</EmptyTitle>
                            <EmptyDescription>调整搜索词或清除分类筛选。</EmptyDescription>
                        </EmptyHeader>
                    </Empty>
                </div>
            </section>
        </main>
    </div>
</template>
