<script setup lang="ts">
import { useT } from "@/i18n/useT";
import { computed, ref } from "vue";
import { useRouter, useRoute } from "vue-router";
import { useAuthStore } from "../../stores/auth";
import { useConfigStore } from "../../stores/config";
import { validateField } from "../../lib/formValidation";
import { safeRedirect } from "../../router/safeRedirect";
import { defaultWorkspacePath } from "./workspaceLanding";
import { Sun } from "@lucide/vue";

const t = useT(),
    router = useRouter(),
    route = useRoute(),
    auth = useAuthStore(),
    config = useConfigStore();

// The identifier field accepts either email or username.
const identifier = ref(""),
    password = ref(""),
    errorMsg = ref<string | null>(null),
    phase = ref<"idle" | "submitting" | "entering">("idle"),
    busy = computed(() => phase.value !== "idle");

/** 错误码与原始 detail 分开渲染；detail 只进可展开区。 */
const authErrorCode = computed(() => (errorMsg.value ? (auth.lastError?.code ?? null) : null));
const authErrorDetail = computed(() => (errorMsg.value ? (auth.errorDetail ?? null) : null));

/**
 * 登录标识符 = 邮箱**或**用户名（CP 对含 `@` 的走邮箱、否则走用户名），两条具名规则都不适用：
 * `username` 会把合法邮箱判错，`email.required` 会把合法用户名判错。故用通用长档，只判
 * 「必填 + 无控制字符 + 长度上限」，不发明格式判据；口令不做判定（共享规则表无口令策略）。
 */
const tried = ref(false);
const identifierValidation = computed(() =>
    validateField("text.required.long", identifier.value, { touched: tried.value }),
);
/** 口令只判「非空 + 无不可见控制字符」，不做长度/复杂度判定（`password.required` 不 trim，
 *  提交值仍是原始口令）。 */
const passwordValidation = computed(() =>
    validateField("password.required", password.value, { touched: tried.value }),
);

function rateLimitMessage(): string | null {
    if (auth.lastError?.code !== "AUTH_RATE_LIMITED") return null;
    const seconds = auth.lastError.retryAfterSeconds;
    return seconds ? t("login.rateLimitedSeconds", { seconds }) : t("login.rateLimited");
}

/** Shared post-authentication transition so both entries behave identically. */
async function enterWorkspace() {
    phase.value = "entering";
    // 与 `App.vue` 同一契约，判据同 CP 的 `READ_INSTANCE_CONTENT` 原子
    // （`ConfigController.java:89-90`），不查能力位。
    config.loadAllDomains({ canReadInstanceContent: auth.canReadInstanceContent }).catch(() => {
        // 后端不可用时使用本地持久化配置；错误已在 store 中记录
    });
    // `?redirect=` 是外来输入（可能被手工改、也可能是登出链里的嵌套串），
    // 一律过 `safeRedirect`：入口页/已嵌套/站外/超长都回落到 `/workbench`（模块入口；
    // fallback 在 `router/safeRedirect.ts`）。
    const redirect = safeRedirect(route.query.redirect);
    // `/workbench` is the picker. An account that authenticated without an explicit
    // workspace belongs in its default workspace, resolved by the same `/workspaces/current`
    // path login itself uses. A deeper redirect is an explicit destination and stays untouched.
    const target =
        redirect === "/workbench"
            ? await defaultWorkspacePath(auth.workspace?.id ?? null)
            : redirect;
    try {
        const failure = await router.push(target);
        if (failure) {
            phase.value = "idle";
            errorMsg.value = t("login.navigationFailed");
        }
    } catch {
        phase.value = "idle";
        errorMsg.value = t("login.navigationFailed");
    }
}

async function handleSubmit() {
    tried.value = true;
    if (
        phase.value !== "idle" ||
        !identifier.value ||
        !password.value ||
        identifierValidation.value.submitDisabled ||
        passwordValidation.value.submitDisabled
    )
        return;
    phase.value = "submitting";
    errorMsg.value = null;
    const ok = await auth.login(identifier.value, password.value);
    if (!ok) {
        errorMsg.value = rateLimitMessage() ?? auth.error;
        phase.value = "idle";
        return;
    }
    // Keep the form locked through the route transition: the old code cleared
    // `loading` before the un-awaited push, which reopened the submit window.
    await enterWorkspace();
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
                <h1 class="text-2xl font-bold">{{ t("login.title") }}</h1>
                <p class="text-sm text-muted-foreground mt-1">{{ t("login.hint") }}</p>
            </div>

            <form class="space-y-4" :aria-busy="busy" @submit.prevent="handleSubmit">
                <div>
                    <label class="block text-sm font-medium mb-1" for="identifier">{{
                        t("login.username")
                    }}</label>
                    <input
                        id="identifier"
                        v-model="identifier"
                        type="text"
                        name="identifier"
                        autocomplete="username"
                        data-form-field="text.required.long"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary disabled:opacity-60"
                    />
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("login.identifierHint") }}
                    </p>
                    <p
                        v-if="identifierValidation.showError"
                        class="mt-1 text-xs text-destructive"
                        data-testid="login-identifier-error"
                    >
                        {{ t(identifierValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="password">{{
                        t("login.password")
                    }}</label>
                    <input
                        id="password"
                        v-model="password"
                        type="password"
                        name="password"
                        autocomplete="current-password"
                        data-form-field="password.required"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary disabled:opacity-60"
                    />
                    <p
                        v-if="passwordValidation.showError"
                        class="mt-1 text-xs text-destructive"
                        data-testid="login-password-error"
                    >
                        {{ t(passwordValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <!--
                    禁用观感不靠整行 opacity，且文字色**按分支给全**。
                    ① 原静态 text-primary-foreground 与禁用分支的 text-muted-foreground 同特异性
                    （0,1,0），源码序前者恒胜 ⇒ 分支文字色一直是死类，禁用键实际=白字 on washed 灰底
                    （light 实测 1.539 / dark 1.529）。② 原 disabled:opacity-40 再把整体压到
                    1.194 / 1.208（<3:1 禁用判据）。修法：静态只留布局/光标，两个分支各带完整
                    底色+字色（启用 = bg-primary + text-primary-foreground；未就绪/提交中 =
                    bg-muted-foreground/30 + text-muted-foreground，washed 灰底表达"不可点"），
                    实测 light ≈3.3 / dark ≈4.6，达标且观感不变。disabled:cursor-not-allowed 保留
                    （pointer-events 未关，光标真实生效）。
                -->
                <button
                    type="submit"
                    class="w-full py-2 px-4 rounded-md font-medium transition-colors disabled:cursor-not-allowed"
                    :class="
                        identifier && password && !busy
                            ? 'bg-primary hover:bg-primary/90 text-primary-foreground'
                            : 'bg-muted-foreground/30 text-muted-foreground'
                    "
                    :disabled="
                        !identifier ||
                        !password ||
                        busy ||
                        identifierValidation.submitDisabled ||
                        passwordValidation.submitDisabled
                    "
                >
                    {{
                        phase === "submitting"
                            ? t("login.loggingIn")
                            : phase === "entering"
                              ? t("login.entering")
                              : t("login.login")
                    }}
                </button>

                <div
                    v-if="errorMsg"
                    data-testid="auth-error"
                    class="text-sm text-destructive text-center"
                >
                    <p>
                        {{ errorMsg
                        }}<span
                            v-if="authErrorCode"
                            data-testid="auth-error-code"
                            class="ml-1 text-xs opacity-80"
                            >（{{ authErrorCode }}）</span
                        >
                    </p>
                    <details
                        v-if="authErrorDetail"
                        data-testid="auth-error-detail"
                        class="mt-1 text-left text-xs text-muted-foreground"
                    >
                        <summary class="cursor-pointer">
                            {{ t("authErrors.technicalDetails") }}
                        </summary>
                        <pre class="mt-1 whitespace-pre-wrap break-all">{{ authErrorDetail }}</pre>
                    </details>
                </div>

                <p class="text-sm text-center text-muted-foreground">
                    {{ t("login.noAccount") }}
                    <router-link to="/register" class="text-primary hover:underline font-medium">{{
                        t("login.register")
                    }}</router-link>
                </p>
            </form>
        </div>
    </main>
</template>
