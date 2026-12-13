<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { ref, computed } from "vue";
import { useRouter } from "vue-router";
import { useAuthStore } from "../../stores/auth";
import { Sun } from "@lucide/vue";
import { usernameError } from "../../lib/principalName";
import { defaultWorkspacePath } from "./workspaceLanding";

const { t } = useI18n(),
    router = useRouter(),
    auth = useAuthStore();

const email = ref(""),
    username = ref(""),
    password = ref(""),
    confirmPassword = ref(""),
    localError = ref<string | null>(null),
    phase = ref<"idle" | "submitting" | "entering">("idle"),
    busy = computed(() => phase.value !== "idle");

const passwordMismatch = computed(() => {
    return !!(confirmPassword.value && password.value !== confirmPassword.value);
});

/**
 * 2026-11-04 用户裁定（v23 + v29）：username 与 agent 主体名/昵称共用一条字符规范 ——
 * 字母（含大写）/ 中文汉字 / 数字，不得数字开头、不得含空格与符号，≤32（CP 列宽 VARCHAR(32)）。
 * 规则**单一来源** `lib/principalName.ts#usernameError`（不要在组件里再写正则或长度判断）；
 * 对**原始输入**判定（不 trim，与 CP 一致——静默 trim 会让 `" abc "` 在前端放行、到 CP 才 400）。
 * 留空合法 —— 由 CP 从邮箱派生。前端**前置拦截**，错误文案走 i18n。
 */
const usernameInvalid = computed(
    () => username.value !== "" && usernameError(username.value) !== null,
);

function rateLimitMessage(): string | null {
    if (auth.lastError?.code !== "AUTH_RATE_LIMITED") return null;
    const seconds = auth.lastError.retryAfterSeconds;
    return seconds ? t("register.rateLimitedSeconds", { seconds }) : t("register.rateLimited");
}

async function handleSubmit() {
    // Email is optional — only the password is required to submit.
    if (phase.value !== "idle" || !password.value) return;
    if (usernameInvalid.value) {
        // 不发请求：规则在客户端就能判定，没必要让用户等一次 400。
        localError.value = t("register.usernameInvalid");
        return;
    }
    if (password.value !== confirmPassword.value) {
        localError.value = t("common.passwordMismatch");
        return;
    }
    phase.value = "submitting";
    localError.value = null;
    const name = email.value.includes("@") ? email.value.split("@")[0] : email.value,
        ok = await auth.register({
            email: email.value,
            password: password.value,
            name,
            username: username.value || undefined,
        });
    if (!ok) {
        localError.value = rateLimitMessage() ?? auth.error;
        phase.value = "idle";
        return;
    }
    phase.value = "entering";
    try {
        // A new account on an initialized instance lands in its default workspace,
        // not on the empty picker. Same resolver as login/onboarding.
        const failure = await router.push(await defaultWorkspacePath(auth.workspace?.id ?? null));
        if (failure) {
            phase.value = "idle";
            localError.value = t("register.navigationFailed");
        }
    } catch {
        phase.value = "idle";
        localError.value = t("register.navigationFailed");
    }
}
</script>

<template>
    <!-- 页面根即主内容区 ⇒ 用 HTML main 元素给出顶层 landmark
         （W3C ARIA APG · Main Landmark：每页一个、应为顶层地标、用 main 元素定义）。
         auth 面无侧栏，故不套 SidebarInset（它带 sidebar 布局语义，产品代码里也零引用）。 -->
    <main class="flex items-center justify-center min-h-screen bg-muted/30">
        <div class="w-full max-w-md p-8 bg-background rounded-xl shadow-sm border">
            <div class="text-center mb-6">
                <div class="mb-2 text-3xl"><Sun class="mx-auto size-8" aria-hidden="true" /></div>
                <h1 class="text-2xl font-bold">{{ t("register.title") }}</h1>
            </div>
            <p class="text-sm text-muted-foreground mb-6">{{ t("login.hint") }}</p>

            <form class="space-y-4" :aria-busy="busy" @submit.prevent="handleSubmit">
                <div>
                    <label class="block text-sm font-medium mb-1" for="email">{{
                        t("register.email")
                    }}</label>
                    <input
                        id="email"
                        v-model="email"
                        type="text"
                        name="email"
                        autocomplete="email"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    />
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="username">{{
                        t("register.username")
                    }}</label>
                    <input
                        id="username"
                        v-model="username"
                        type="text"
                        name="username"
                        autocomplete="username"
                        :disabled="busy"
                        :placeholder="t('register.usernameHint')"
                        :aria-invalid="usernameInvalid"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    />
                    <p
                        v-if="usernameInvalid"
                        data-testid="register-username-invalid"
                        class="mt-1 text-xs text-destructive"
                    >
                        {{ t("register.usernameInvalid") }}
                    </p>
                    <p v-else class="mt-1 text-xs text-muted-foreground">
                        {{ t("register.usernameRule") }}
                    </p>
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="password">{{
                        t("register.password")
                    }}</label>
                    <input
                        id="password"
                        v-model="password"
                        type="password"
                        name="password"
                        autocomplete="new-password"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    />
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="confirmPassword">{{
                        t("register.confirmPassword")
                    }}</label>
                    <input
                        id="confirmPassword"
                        v-model="confirmPassword"
                        type="password"
                        name="confirmPassword"
                        autocomplete="new-password"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                        :class="passwordMismatch ? 'ring-1 ring-destructive' : ''"
                    />
                    <p v-if="passwordMismatch" class="text-xs text-destructive mt-1">
                        {{ t("common.passwordMismatch") }}
                    </p>
                </div>

                <p v-if="localError" class="text-sm text-destructive">{{ localError }}</p>

                <button
                    type="submit"
                    :disabled="busy || !password || passwordMismatch"
                    class="w-full px-4 py-2 rounded-lg bg-primary text-primary-foreground text-sm font-medium hover:opacity-90 disabled:opacity-50 transition-opacity"
                >
                    {{
                        phase === "submitting"
                            ? t("register.submitting")
                            : phase === "entering"
                              ? t("register.entering")
                              : t("register.submit")
                    }}
                </button>

                <p class="text-sm text-center text-muted-foreground">
                    {{ t("login.hasAccount") }}
                    <router-link to="/login" class="text-primary hover:underline">{{
                        t("login.login")
                    }}</router-link>
                </p>
            </form>
        </div>
    </main>
</template>
