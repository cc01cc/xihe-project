<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { computed, ref } from "vue";
import { useRouter, useRoute } from "vue-router";
import { useAuthStore } from "../../stores/auth";
import { completeFirstRunProviderSetup } from "../../components/settings/provider-hub/useProviderConnections";
import { ApiError } from "../../composables/api";
import { Sun } from "@lucide/vue";
import FirstRunAccount from "./FirstRunAccount.vue";
import InstanceMcpCatalogSection from "../../components/settings/InstanceMcpCatalogSection.vue";

const { t } = useI18n(),
    router = useRouter(),
    route = useRoute(),
    auth = useAuthStore();

const email = ref(""),
    name = ref(""),
    password = ref(""),
    errorMsg = ref<string | null>(null),
    loading = ref(false),
    emailTouched = ref(false),
    passwordTouched = ref(false),
    firstRunMode = ref(route.query.firstRun === "1"),
    registered = ref(false),
    providerSetupMode = ref(route.query.providerSetup === "1"),
    providerKey = ref(""),
    providerBusy = ref(false),
    providerError = ref(""),
    providerModel = ref(""),
    showMcpRecommendations = ref(false);

/** task-758：错误码与原始 detail 分开渲染；detail 只进可展开区。 */
const authErrorCode = computed(() => (errorMsg.value ? (auth.lastError?.code ?? null) : null));
const authErrorDetail = computed(() => (errorMsg.value ? (auth.errorDetail ?? null) : null));

/** Client-side mirror of the CP's email shape; the server stays the authority (400). */
const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

const emailError = computed(() => {
    if (!emailTouched.value) return null;
    const value = email.value.trim();
    if (!value) return t("onboarding.emailRequired");
    return EMAIL_PATTERN.test(value) ? null : t("onboarding.emailInvalid");
});

const passwordError = computed(() => {
    if (!passwordTouched.value || password.value) return null;
    return t("onboarding.passwordRequired");
});

const canSubmit = () =>
    Boolean(email.value.trim()) &&
    EMAIL_PATTERN.test(email.value.trim()) &&
    Boolean(password.value) &&
    !loading.value;

async function handleSubmit() {
    // The submit button stays clickable when the form is incomplete so the inline errors can
    // explain what is missing (BL-151: a disabled button plus zero feedback was the bug).
    emailTouched.value = true;
    passwordTouched.value = true;
    if (!canSubmit()) return;
    loading.value = true;
    errorMsg.value = null;
    const ok = await auth.register(email.value.trim(), password.value, name.value);
    loading.value = false;
    if (ok) {
        registered.value = true;
        if (auth.workspaceSeedError) {
            errorMsg.value = auth.workspaceSeedError;
            return;
        }
        sessionStorage.setItem("xihe:first-run-provider-setup", "1");
        router.push((route.query.redirect as string) || "/workbench");
    } else {
        errorMsg.value = auth.error ?? t("authErrors.registerFailed");
    }
}

async function retryFirstWorkspace() {
    if (loading.value) return;
    loading.value = true;
    errorMsg.value = null;
    const ready = await auth.retryFirstRunWorkspace();
    loading.value = false;
    if (ready) {
        sessionStorage.setItem("xihe:first-run-provider-setup", "1");
        router.push((route.query.redirect as string) || "/workbench");
    } else {
        errorMsg.value = auth.workspaceSeedError ?? t("onboarding.failed");
    }
}

async function saveProviderKey() {
    if (providerBusy.value || !providerKey.value.trim()) return;
    providerBusy.value = true;
    providerError.value = "";
    try {
        const { useConfigStore } = await import("../../stores/config");
        const result = await completeFirstRunProviderSetup({
            apiKey: providerKey.value,
            instanceAdmin: auth.isAdmin,
            configStore: useConfigStore(),
        });
        if (result.errorCode) {
            providerError.value = `${t("onboarding.providerWizardFailed")} (${result.errorCode})`;
            return;
        }
        providerKey.value = "";
        providerModel.value = result.model ?? "";
        sessionStorage.removeItem("xihe:first-run-provider-setup");
    } catch (cause) {
        const code =
            cause instanceof ApiError
                ? cause.problem.code
                : cause instanceof Error && cause.message
                  ? cause.message
                  : "PROVIDER_SETUP_FAILED";
        providerError.value = `${t("onboarding.providerWizardFailed")} (${code})`;
    } finally {
        providerBusy.value = false;
    }
}

async function openProviderSettings() {
    sessionStorage.removeItem("xihe:first-run-provider-setup");
    const { settingsDomainPath } = await import("../../lib/settingsIa");
    void router.push(settingsDomainPath(auth.isAdmin ? "instance" : "user", "model-config"));
}

function finishProviderSetup() {
    sessionStorage.removeItem("xihe:first-run-provider-setup");
    void router.push((route.query.redirect as string) || "/workbench");
}
</script>

<template>
    <!-- task-81：页面根即主内容区 ⇒ 用 HTML main 元素给出顶层 landmark
         （W3C ARIA APG · Main Landmark：每页一个、应为顶层地标、用 main 元素定义）。
         auth 面无侧栏，故不套 SidebarInset（它带 sidebar 布局语义，产品代码里也零引用）。 -->
    <main class="flex items-center justify-center min-h-screen bg-muted/30">
        <div
            class="w-full p-8 bg-background rounded-xl shadow-sm border"
            :class="providerSetupMode ? 'max-w-lg' : 'max-w-md'"
        >
            <div class="text-center mb-6">
                <div class="mb-2 text-3xl"><Sun class="mx-auto size-8" aria-hidden="true" /></div>
                <h1 class="text-2xl font-bold">
                    {{
                        t(
                            providerSetupMode
                                ? "onboarding.providerWizardTitle"
                                : firstRunMode
                                  ? "onboarding.firstRunTitle"
                                  : "onboarding.title",
                        )
                    }}
                </h1>
                <p v-if="providerSetupMode" class="text-sm text-muted-foreground mt-1">
                    {{ t("onboarding.providerWizardIntro") }}
                </p>
                <p v-else-if="!firstRunMode" class="text-sm text-muted-foreground mt-1">
                    {{ t("onboarding.hint") }}
                </p>
            </div>

            <div v-if="providerSetupMode" class="space-y-4">
                <template v-if="providerModel">
                    <p role="status" class="rounded-md border p-3 text-sm">
                        {{ t("onboarding.providerWizardReady", { model: providerModel }) }}
                    </p>
                    <div class="space-y-2 rounded-md border p-3">
                        <button
                            type="button"
                            class="w-full text-left text-sm font-medium"
                            data-testid="onboarding-mcp-recommendations-toggle"
                            :aria-expanded="showMcpRecommendations"
                            @click="showMcpRecommendations = !showMcpRecommendations"
                        >
                            {{ t("onboarding.providerWizardMcpTitle") }}
                        </button>
                        <p class="text-xs text-muted-foreground">
                            {{ t("onboarding.providerWizardMcpHint") }}
                        </p>
                        <InstanceMcpCatalogSection v-if="showMcpRecommendations" :servers="[]" />
                    </div>
                    <button
                        type="button"
                        class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground"
                        @click="finishProviderSetup"
                    >
                        {{ t("onboarding.providerWizardFinish") }}
                    </button>
                </template>
                <form v-else class="space-y-4" @submit.prevent="saveProviderKey">
                    <label class="block text-sm font-medium" for="first-run-provider-key">
                        {{ t("onboarding.providerWizardKey") }}
                    </label>
                    <input
                        id="first-run-provider-key"
                        v-model="providerKey"
                        type="password"
                        autocomplete="off"
                        spellcheck="false"
                        class="w-full rounded-md border bg-background px-3 py-2"
                    />
                    <p class="text-xs text-muted-foreground">
                        {{ t("onboarding.providerWizardKeyHint") }}
                    </p>
                    <button
                        type="submit"
                        class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground disabled:opacity-60"
                        :disabled="providerBusy || !providerKey.trim()"
                    >
                        {{
                            providerBusy
                                ? t("onboarding.providerWizardBusy")
                                : t("onboarding.providerWizardSubmit")
                        }}
                    </button>
                </form>
                <p v-if="providerError" role="alert" class="text-sm text-destructive">
                    {{ providerError }}
                </p>
                <button
                    type="button"
                    class="w-full text-center text-sm text-primary hover:underline"
                    :disabled="providerBusy"
                    @click="openProviderSettings"
                >
                    {{ t("onboarding.providerWizardGoSettings") }}
                </button>
            </div>

            <FirstRunAccount
                v-else-if="firstRunMode"
                auto-reveal
                @unavailable="firstRunMode = false"
            />
            <form v-else class="space-y-4" @submit.prevent="handleSubmit">
                <div>
                    <label class="block text-sm font-medium mb-1" for="email">{{
                        t("onboarding.email")
                    }}</label>
                    <input
                        id="email"
                        v-model="email"
                        type="email"
                        inputmode="email"
                        name="email"
                        autocomplete="email"
                        @blur="emailTouched = true"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary"
                    />
                    <p
                        v-if="emailError"
                        role="alert"
                        data-testid="onboarding-email-error"
                        class="mt-1 text-sm text-destructive"
                    >
                        {{ emailError }}
                    </p>
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="name">{{
                        t("onboarding.name")
                    }}</label>
                    <input
                        id="name"
                        v-model="name"
                        type="text"
                        name="name"
                        autocomplete="name"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary"
                    />
                </div>
                <div>
                    <label class="block text-sm font-medium mb-1" for="password">{{
                        t("onboarding.password")
                    }}</label>
                    <input
                        id="password"
                        v-model="password"
                        type="password"
                        name="password"
                        autocomplete="new-password"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary"
                        @blur="passwordTouched = true"
                    />
                    <p
                        v-if="passwordError"
                        role="alert"
                        data-testid="onboarding-password-error"
                        class="mt-1 text-sm text-destructive"
                    >
                        {{ passwordError }}
                    </p>
                </div>

                <!-- task-125：同 LoginView——字色按分支给全（原 text-primary-foreground 压死分支的
                    text-muted-foreground），撤 disabled:opacity-40（详见 LoginView 同款注释）。 -->
                <button
                    type="submit"
                    class="w-full py-2 px-4 rounded-md font-medium transition-colors disabled:cursor-not-allowed"
                    :class="
                        canSubmit()
                            ? 'bg-primary hover:bg-primary/90 text-primary-foreground'
                            : 'bg-muted-foreground/30 text-muted-foreground'
                    "
                    :disabled="loading"
                >
                    {{ loading ? t("onboarding.creating") : t("onboarding.submit") }}
                </button>
                <button
                    v-if="registered && auth.workspaceSeedError"
                    type="button"
                    class="w-full rounded-md border px-4 py-2 font-medium"
                    :disabled="loading"
                    @click="retryFirstWorkspace"
                >
                    {{ t("common.retry") }}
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
            </form>
        </div>
    </main>
</template>
