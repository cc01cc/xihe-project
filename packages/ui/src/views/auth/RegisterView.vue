<script setup lang="ts">
import { useT } from "@/i18n/useT";
import { ref, computed } from "vue";
import { useRouter } from "vue-router";
import { useAuthStore } from "../../stores/auth";
import { Sun } from "@lucide/vue";
import { validateField } from "../../lib/formValidation";
import { defaultWorkspacePath } from "./workspaceLanding";

const t = useT(),
    router = useRouter(),
    auth = useAuthStore();

const email = ref(""),
    username = ref(""),
    password = ref(""),
    confirmPassword = ref(""),
    localError = ref<string | null>(null),
    phase = ref<"idle" | "submitting" | "entering">("idle"),
    busy = computed(() => phase.value !== "idle");

/** 模板里的「不一致」态从 `confirmValidation` 取：判据只有规则表那一份。 */
const passwordMismatch = computed(() => confirmValidation.value.primaryIssue?.code === "mismatch");

/**
 * 共享校验器接入：邮箱走通用族 `email.optional`（留空合法，有值才判格式）；用户名走具名
 * `username`（与 `usernameError` 同一规则源）。口令走 `password.required`（不 trim、不判策略，
 * 与 CP 只判非空一致）；确认口令走 `password.confirmMatch`（引擎跨字段比对）。
 */
const tried = ref(false);
const emailValidation = computed(() =>
    validateField("email.optional", email.value, { touched: tried.value }),
);
const usernameValidation = computed(() =>
    validateField("username", username.value, { touched: tried.value }),
);
/**
 * 口令只判「非空 + 无不可见控制字符」（`password.required`，不 trim/不做长度档）；
 * 提交值仍是原始口令，不 trim 后再发。
 */
const passwordValidation = computed(() =>
    validateField("password.required", password.value, { touched: tried.value }),
);
/** 确认口令：判据同 `password.required`，另加「与口令一致」的跨字段比对。 */
const confirmValidation = computed(() =>
    validateField("password.confirmMatch", confirmPassword.value, {
        touched: tried.value,
        compareValue: password.value,
    }),
);

/**
 * 2026-11-04 用户裁定（v23 + v29）：username 与 agent 主体名/昵称共用一条字符规范 ——
 * 字母（含大写）/ 中文汉字 / 数字，不得数字开头、不得含空格与符号，≤32（CP 列宽 VARCHAR(32)）。
 * 规则**单一来源** `lib/principalName.ts#usernameError`（不要在组件里再写正则或长度判断）；
 * 对**原始输入**判定（不 trim，与 CP 一致——静默 trim 会让 `" abc "` 在前端放行、到 CP 才 400）。
 * 留空合法 —— 由 CP 从邮箱派生。前端**前置拦截**，错误文案走 i18n。
 */
/** 留空合法（CP 从邮箱派生）：`username` 规则的 required 只对非空值生效，别把空值判成必填。 */
const usernameInvalid = computed(
    () => username.value !== "" && usernameValidation.value.primaryIssue !== null,
);

function rateLimitMessage(): string | null {
    if (auth.lastError?.code !== "AUTH_RATE_LIMITED") return null;
    const seconds = auth.lastError.retryAfterSeconds;
    return seconds ? t("register.rateLimitedSeconds", { seconds }) : t("register.rateLimited");
}

async function handleSubmit() {
    // Email is optional — only the password is required to submit.
    tried.value = true;
    if (phase.value !== "idle" || passwordValidation.value.submitDisabled) return;
    if (emailValidation.value.submitDisabled) {
        // 有值但格式非法：本地拦住，别把明显错的邮箱发给 CP。
        localError.value = t(emailValidation.value.primaryIssue!.messageKey);
        return;
    }
    if (usernameInvalid.value) {
        // 不发请求：规则在客户端就能判定，没必要让用户等一次 400。
        localError.value = t("register.usernameInvalid");
        return;
    }
    if (confirmValidation.value.submitDisabled) {
        localError.value = t(confirmValidation.value.primaryIssue!.messageKey);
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
                        data-form-field="email.optional"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    />
                    <p
                        v-if="emailValidation.showError"
                        data-testid="register-email-invalid"
                        class="mt-1 text-xs text-destructive"
                    >
                        {{ t(emailValidation.primaryIssue!.messageKey) }}
                    </p>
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
                        data-form-field="username"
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
                        data-form-field="password.required"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    />
                    <p
                        v-if="passwordValidation.showError"
                        data-testid="register-password-invalid"
                        class="mt-1 text-xs text-destructive"
                    >
                        {{ t(passwordValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="confirmPassword">{{
                        t("register.confirmPassword")
                    }}</label>
                    <input
                        id="confirmPassword"
                        v-model="confirmPassword"
                        data-form-field="password.confirmMatch"
                        type="password"
                        name="confirmPassword"
                        autocomplete="new-password"
                        :disabled="busy"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                        :class="passwordMismatch ? 'ring-1 ring-destructive' : ''"
                    />
                    <p v-if="confirmValidation.showError" class="text-xs text-destructive mt-1">
                        {{ t(confirmValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>

                <p v-if="localError" class="text-sm text-destructive">{{ localError }}</p>

                <button
                    type="submit"
                    :disabled="
                        busy ||
                        !password ||
                        passwordMismatch ||
                        passwordValidation.submitDisabled ||
                        emailValidation.submitDisabled ||
                        usernameInvalid
                    "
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
