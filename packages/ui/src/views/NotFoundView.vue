<script setup lang="ts">
/**
 * D-02：通用 404。挂在顶层 catch-all 路由上，不归设置域/资源域专用。
 *
 * 路由本身带 requiresAuth：未登录访问未知地址时先由守卫送去登录页，
 * 因此本页不会在未认证状态下暴露任何内部导航或页面结构。
 */
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { Button } from "../components/ui/button";

const { t } = useI18n();
const router = useRouter();

/** 直接输入地址（无历史）时不能把用户留在原地：回退失败就回工作台。 */
function goBack(): void {
    if (window.history.length > 1) {
        router.back();
        return;
    }
    void router.push("/workbench");
}
</script>

<template>
    <main class="flex min-h-dvh items-center justify-center bg-background px-6 py-12">
        <section
            data-testid="not-found"
            class="w-full max-w-xl rounded-lg border bg-card p-8 text-card-foreground"
            aria-labelledby="not-found-title"
        >
            <p class="text-sm font-medium text-muted-foreground">404</p>
            <h1 id="not-found-title" class="mt-2 text-2xl font-semibold">
                {{ t("common.notFound.title") }}
            </h1>
            <p id="not-found-body" class="mt-3 text-sm text-muted-foreground">
                {{ t("common.notFound.body") }}
            </p>
            <div class="mt-6 flex flex-wrap gap-3">
                <Button as-child>
                    <router-link to="/workbench">{{
                        t("common.notFound.backToWorkbench")
                    }}</router-link>
                </Button>
                <Button variant="outline" type="button" @click="goBack">
                    {{ t("common.notFound.backToPrevious") }}
                </Button>
            </div>
        </section>
    </main>
</template>
