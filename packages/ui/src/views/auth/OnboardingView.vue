<script setup lang="ts">
import { useT } from "@/i18n/useT";
import { computed, nextTick, onUnmounted, ref } from "vue";
import { useRouter, useRoute } from "vue-router";
import { useAuthStore } from "../../stores/auth";
import { completeFirstRunProviderSetup } from "../../components/settings/provider-hub/useProviderConnections";
import { ApiError, request } from "../../composables/api";
import { formatFileSize } from "../../lib/fileSize";
import { validateField } from "../../lib/formValidation";
import { logger } from "../../lib/logger";
import { Download, Sun } from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";
import FirstRunAccount from "./FirstRunAccount.vue";
import OnboardingProviderSummary from "./OnboardingProviderSummary.vue";
import InstanceMcpCatalogSection from "../../components/settings/InstanceMcpCatalogSection.vue";
import ResourceReadinessPanel from "../../components/resources/ResourceReadinessPanel.vue";
import { Button } from "../../components/ui/button";
import { Switch } from "../../components/ui/switch";
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetHeader,
    SheetTitle,
} from "../../components/ui/sheet";
import { FIRST_RUN_PROVIDER_SETUP_MARKER } from "../../router/entryGuard";
import { defaultWorkspacePath, welcomeSessionTarget } from "./workspaceLanding";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../../components/ui/alert-dialog";

const NODE_RUNTIME_PATH = "/instance/mcp/runtimes/node";

interface ManagedNodeRuntimeStatus {
    version: string;
    state: string;
    downloadBytes: number;
    downloadedBytes: number;
    installedBytes: number;
    probedVersion: string | null;
}

interface McpCatalogHandle {
    addAfterRuntime: (entryId: string, enabled?: boolean) => Promise<boolean>;
}

const t = useT(),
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
    providerDiagnostic = ref(""),
    providerModel = ref(""),
    welcomeLandingBusy = ref(false),
    welcomeLandingError = ref(""),
    showGuideDrawer = ref(false),
    showMcpRecommendations = ref(false),
    mcpCatalog = ref<McpCatalogHandle | null>(null),
    mcpRuntime = ref<ManagedNodeRuntimeStatus | null>(null),
    mcpRuntimeLoading = ref(false),
    mcpRuntimeInstalling = ref(false),
    mcpRuntimeLoaded = ref(false),
    mcpRuntimeLoadError = ref(""),
    mcpRuntimeLoadDiagnostic = ref(""),
    mcpRuntimeInstallError = ref(""),
    mcpRuntimeInstallDiagnostic = ref(""),
    mcpRuntimeActionError = ref(""),
    mcpRuntimeSuccess = ref(""),
    mcpRuntimeConfirmOpen = ref(false),
    mcpPendingEntryId = ref<string | null>(null),
    mcpPendingEntryEnabled = ref(false);

const mcpRuntimeState = computed(() => mcpRuntime.value?.state ?? "not_installed");
const mcpRuntimeInstalled = computed(() => mcpRuntimeState.value === "installed");
const mcpRuntimeVersion = computed(
    () => mcpRuntime.value?.probedVersion ?? mcpRuntime.value?.version ?? null,
);
const mcpRuntimeBusy = computed(
    () =>
        mcpRuntimeInstalling.value ||
        ["downloading", "verifying", "installing"].includes(mcpRuntimeState.value),
);
let runtimeProgressTimer: ReturnType<typeof setInterval> | undefined;
let runtimeProgressRequest = false;

function stopRuntimeProgress(): void {
    if (runtimeProgressTimer !== undefined) clearInterval(runtimeProgressTimer);
    runtimeProgressTimer = undefined;
}

onUnmounted(stopRuntimeProgress);

async function refreshRuntimeProgress(): Promise<void> {
    if (runtimeProgressRequest) return;
    runtimeProgressRequest = true;
    try {
        const status = await request<ManagedNodeRuntimeStatus>(NODE_RUNTIME_PATH);
        if (mcpRuntimeInstalling.value) mcpRuntime.value = status;
    } catch (cause) {
        logger.warn("Failed to refresh the managed Node runtime progress", cause);
    } finally {
        runtimeProgressRequest = false;
    }
}

/** 错误码与原始 detail 分开渲染；detail 只进可展开区。 */
const authErrorCode = computed(() => (errorMsg.value ? (auth.lastError?.code ?? null) : null));
const authErrorDetail = computed(() => (errorMsg.value ? (auth.errorDetail ?? null) : null));

/**
 * 共享校验器接入：邮箱走 `email.required`（本地镜像 CP 的邮箱形状，服务端仍是权威）；
 * 姓名走通用可选档（自由文本、留空合法）；首启 Provider API Key 走通用长档（凭证类无具名规则,
 * 只判必填 + 无控制字符）。口令不接校验：规则表没有口令策略，硬套长度档会误判合法口令。
 */
const tried = ref(false);
const emailValidation = computed(() =>
    validateField("email.required", email.value, { touched: tried.value || emailTouched.value }),
);
const nameValidation = computed(() =>
    validateField("text.optional.medium", name.value, { touched: tried.value }),
);
const providerKeyValidation = computed(() =>
    validateField("text.required.long", providerKey.value, { touched: tried.value }),
);
/** 口令只判「非空 + 无不可见控制字符」（`password.required`，不 trim），提交值保持原样。 */
const passwordValidation = computed(() =>
    validateField("password.required", password.value, {
        touched: tried.value || passwordTouched.value,
    }),
);

const emailError = computed(() => {
    if (!emailTouched.value || emailValidation.value.valid) return null;
    return t(email.value.trim() ? "onboarding.emailInvalid" : "onboarding.emailRequired");
});

const passwordError = computed(() => {
    if (!passwordTouched.value || passwordValidation.value.valid) return null;
    return t("onboarding.passwordRequired");
});

const canSubmit = () =>
    !emailValidation.value.submitDisabled &&
    !nameValidation.value.submitDisabled &&
    !passwordValidation.value.submitDisabled &&
    !loading.value;

async function handleSubmit() {
    // The submit button stays clickable when the form is incomplete so the inline errors can
    // explain what is missing.
    tried.value = true;
    emailTouched.value = true;
    passwordTouched.value = true;
    if (!canSubmit()) return;
    loading.value = true;
    errorMsg.value = null;
    localStorage.setItem(FIRST_RUN_PROVIDER_SETUP_MARKER, "1");
    const ok = await auth.register({
        email: email.value.trim(),
        password: password.value,
        name: name.value,
    });
    loading.value = false;
    if (ok) {
        registered.value = true;
        if (auth.workspaceSeedError) {
            errorMsg.value = auth.workspaceSeedError;
            return;
        }
        router.push(
            (route.query.redirect as string) ||
                (await defaultWorkspacePath(auth.workspace?.id ?? null)),
        );
    } else {
        localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
        errorMsg.value = auth.error ?? t("authErrors.registerFailed");
    }
}

async function retryFirstWorkspace() {
    if (loading.value) return;
    loading.value = true;
    errorMsg.value = null;
    localStorage.setItem(FIRST_RUN_PROVIDER_SETUP_MARKER, "1");
    const ready = await auth.retryFirstRunWorkspace();
    loading.value = false;
    if (ready) {
        router.push(
            (route.query.redirect as string) ||
                (await defaultWorkspacePath(auth.workspace?.id ?? null)),
        );
    } else {
        localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
        errorMsg.value = auth.workspaceSeedError ?? t("onboarding.failed");
    }
}

async function saveProviderKey() {
    if (providerBusy.value) return;
    tried.value = true;
    if (providerKeyValidation.value.submitDisabled) return;
    providerBusy.value = true;
    providerError.value = "";
    providerDiagnostic.value = "";
    try {
        const { useConfigStore } = await import("../../stores/config");
        const result = await completeFirstRunProviderSetup({
            apiKey: providerKey.value,
            instanceAdmin: auth.isAdmin,
            configStore: useConfigStore(),
        });
        if (result.errorCode === "FIRST_RUN_AGENT_BINDING_FAILED") {
            providerError.value = t("onboarding.providerWizardAgentBindingFailed");
            providerDiagnostic.value = result.errorCode;
            return;
        }
        if (result.errorCode) {
            providerError.value = t("onboarding.providerWizardFailed");
            providerDiagnostic.value = result.errorCode;
            return;
        }
        providerKey.value = "";
        providerModel.value = result.model ?? "";
        localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
        await enterWelcomeSession();
    } catch (cause) {
        providerError.value = t("onboarding.providerWizardFailed");
        providerDiagnostic.value = diagnosticText(cause);
        logger.warn("Provider setup failed during onboarding", cause);
    } finally {
        providerBusy.value = false;
    }
}

async function openProviderSettings() {
    localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
    const { settingsDomainPath } = await import("../../lib/settingsIa");
    void router.push(settingsDomainPath(auth.isAdmin ? "instance" : "user", "model-config"));
}

function finishProviderSetup() {
    void enterWelcomeSession();
}

/**
 * READY lands in the default workspace's fresh-session surface instead of asking for a
 * second click. The workspace id comes from the shared default resolver (`/workspaces/current`),
 * which is also what login/register use; `?newChat=1` is the existing welcome-session entry.
 */
async function enterWelcomeSession(): Promise<void> {
    if (welcomeLandingBusy.value) return;
    welcomeLandingBusy.value = true;
    welcomeLandingError.value = "";
    try {
        const target = await welcomeSessionTarget(auth.workspace?.id ?? null);
        if (!target) {
            welcomeLandingError.value = t("onboarding.providerWizardWorkspaceMissing");
            return;
        }
        localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
        const failure = await router.push(target);
        if (failure) {
            welcomeLandingError.value = t("onboarding.providerWizardWelcomeFailed");
        }
    } catch (cause) {
        welcomeLandingError.value = t("onboarding.providerWizardWelcomeFailed");
        logger.warn("Failed to enter the first-run welcome session", cause);
    } finally {
        welcomeLandingBusy.value = false;
    }
}

function handleFirstRunSignedIn(): void {
    firstRunMode.value = false;
    providerSetupMode.value = true;
    void router.replace({ name: "onboarding", query: { providerSetup: "1" } });
}

function diagnosticText(cause: unknown): string {
    if (cause instanceof ApiError) {
        const detail = cause.problem.detail?.trim();
        return detail ? `${cause.problem.code}: ${detail}` : cause.problem.code;
    }
    return t("onboarding.diagnosticFallback");
}

async function loadMcpRuntime(): Promise<void> {
    if (mcpRuntimeLoading.value || mcpRuntimeInstalling.value) return;
    mcpRuntimeLoading.value = true;
    mcpRuntimeLoadError.value = "";
    mcpRuntimeLoadDiagnostic.value = "";
    try {
        mcpRuntime.value = await request<ManagedNodeRuntimeStatus>(NODE_RUNTIME_PATH);
        mcpRuntimeLoaded.value = true;
    } catch (cause) {
        mcpRuntimeLoadError.value = t("onboarding.providerWizardMcpRuntimeLoadFailed");
        mcpRuntimeLoadDiagnostic.value = diagnosticText(cause);
        logger.warn("Failed to load the managed Node runtime during onboarding", cause);
    } finally {
        mcpRuntimeLoading.value = false;
    }
}

function toggleMcpRecommendations(): void {
    showMcpRecommendations.value = !showMcpRecommendations.value;
    if (showMcpRecommendations.value && !mcpRuntimeLoaded.value) void loadMcpRuntime();
}

function openMcpRuntimeConfirm(entryId: string, defaultEnabled?: boolean): void {
    mcpPendingEntryId.value = entryId;
    mcpPendingEntryEnabled.value = defaultEnabled ?? false;
    mcpRuntimeInstallError.value = "";
    mcpRuntimeInstallDiagnostic.value = "";
    mcpRuntimeActionError.value = "";
    mcpRuntimeSuccess.value = "";
    mcpRuntimeConfirmOpen.value = true;
}

function closeMcpRuntimeConfirm(open: boolean): void {
    if (!open && !mcpRuntimeInstalling.value) {
        mcpRuntimeConfirmOpen.value = false;
        mcpPendingEntryId.value = null;
        mcpPendingEntryEnabled.value = false;
        mcpRuntimeInstallError.value = "";
        mcpRuntimeInstallDiagnostic.value = "";
    }
}

async function installMcpRuntime(): Promise<void> {
    if (mcpRuntimeInstalling.value) return;
    const entryId = mcpPendingEntryId.value;
    const entryEnabled = mcpPendingEntryEnabled.value;
    mcpRuntimeInstalling.value = true;
    runtimeProgressTimer = setInterval(() => void refreshRuntimeProgress(), 1000);
    mcpRuntimeInstallError.value = "";
    mcpRuntimeInstallDiagnostic.value = "";
    mcpRuntimeActionError.value = "";
    mcpRuntimeSuccess.value = "";
    try {
        const runtime = await request<ManagedNodeRuntimeStatus>(`${NODE_RUNTIME_PATH}/install`, {
            method: "POST",
            body: JSON.stringify({ confirm: true }),
        });
        mcpRuntime.value = runtime;
        mcpRuntimeLoaded.value = true;
        if (runtime.state !== "installed") {
            mcpRuntimeInstallError.value = t("onboarding.providerWizardMcpRuntimeInstallNotReady");
            return;
        }

        mcpRuntimeConfirmOpen.value = false;
        mcpPendingEntryId.value = null;
        const version = runtime.probedVersion ?? runtime.version;
        mcpRuntimeSuccess.value = t("onboarding.providerWizardMcpRuntimeInstalled", {
            version,
        });
        if (!entryId) return;

        await nextTick();
        const added = await mcpCatalog.value?.addAfterRuntime(entryId, entryEnabled);
        if (added) {
            mcpRuntimeSuccess.value = t("onboarding.providerWizardMcpRuntimeInstalledAndAdded", {
                version,
            });
        } else {
            mcpRuntimeActionError.value = t("onboarding.providerWizardMcpRuntimeAddFailed");
        }
    } catch (cause) {
        mcpRuntimeInstallError.value = t("onboarding.providerWizardMcpRuntimeInstallFailed");
        mcpRuntimeInstallDiagnostic.value = diagnosticText(cause);
        logger.warn("Failed to install the managed Node runtime during onboarding", cause);
    } finally {
        mcpRuntimeInstalling.value = false;
        stopRuntimeProgress();
    }
}
</script>

<template>
    <!-- 页面根即主内容区 ⇒ 用 HTML main 元素给出顶层 landmark
         （W3C ARIA APG · Main Landmark：每页一个、应为顶层地标、用 main 元素定义）。
         auth 面无侧栏，故不套 SidebarInset（它带 sidebar 布局语义，产品代码里也零引用）。 -->
    <main
        class="flex justify-center bg-muted/30 px-4"
        :class="
            providerModel
                ? 'h-dvh min-h-0 items-stretch overflow-hidden py-4'
                : 'min-h-screen items-center py-8'
        "
    >
        <div
            data-testid="onboarding-shell"
            class="w-full rounded-xl border bg-background shadow-sm"
            :class="
                providerModel
                    ? 'flex h-full min-h-0 max-w-6xl flex-col overflow-hidden p-4 sm:p-6'
                    : providerSetupMode
                      ? 'max-w-lg p-8'
                      : 'max-w-md p-8'
            "
        >
            <div class="mb-4 shrink-0 text-center sm:mb-6">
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

            <div
                v-if="providerSetupMode"
                data-testid="onboarding-provider-body"
                :class="
                    providerModel
                        ? 'grid min-h-0 flex-1 grid-rows-[auto_minmax(0,1fr)] gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1.15fr)] lg:grid-rows-1 lg:gap-6'
                        : 'space-y-4'
                "
            >
                <div
                    class="min-h-0 space-y-4 overflow-y-auto pr-1"
                    :class="providerModel ? 'max-h-[45dvh] lg:max-h-none' : ''"
                >
                    <OnboardingProviderSummary
                        v-if="providerModel"
                        :provider-model="providerModel"
                        :welcome-landing-busy="welcomeLandingBusy"
                        :welcome-landing-error="welcomeLandingError"
                        @finish="finishProviderSetup"
                    />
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
                            data-form-field="text.required.long"
                            class="w-full rounded-md border bg-background px-3 py-2"
                        />
                        <p v-if="providerKeyValidation.showError" class="text-xs text-destructive">
                            {{ t(providerKeyValidation.primaryIssue!.messageKey) }}
                        </p>
                        <p class="text-xs text-muted-foreground">
                            {{ t("onboarding.providerWizardKeyHint") }}
                        </p>
                        <button
                            type="submit"
                            class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground disabled:opacity-60"
                            :disabled="providerBusy || providerKeyValidation.submitDisabled"
                        >
                            {{
                                providerBusy
                                    ? t("onboarding.providerWizardBusy")
                                    : t("onboarding.providerWizardSubmit")
                            }}
                        </button>
                    </form>
                    <p
                        v-if="providerError"
                        role="alert"
                        data-testid="onboarding-provider-error"
                        class="text-sm text-destructive"
                    >
                        {{ providerError }}
                    </p>
                    <details
                        v-if="auth.isAdmin && providerDiagnostic"
                        data-testid="onboarding-provider-diagnostic"
                        class="text-xs text-muted-foreground"
                    >
                        <summary class="cursor-pointer">
                            {{ t("authErrors.technicalDetails") }}
                        </summary>
                        <pre class="mt-1 whitespace-pre-wrap break-all">{{
                            providerDiagnostic
                        }}</pre>
                    </details>
                    <button
                        type="button"
                        data-testid="onboarding-guide-open"
                        class="w-full rounded-md border px-4 py-2 text-sm font-medium hover:bg-muted"
                        @click="showGuideDrawer = true"
                    >
                        {{ t("onboarding.providerWizardGuideOpen") }}
                    </button>
                    <button
                        type="button"
                        class="w-full text-center text-sm text-primary hover:underline"
                        :disabled="providerBusy"
                        @click="openProviderSettings"
                    >
                        {{ t("onboarding.providerWizardGoSettings") }}
                    </button>
                </div>
            </div>

            <FirstRunAccount
                v-else-if="firstRunMode"
                auto-reveal
                @unavailable="firstRunMode = false"
                @signed-in="handleFirstRunSignedIn"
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
                        data-form-field="email.required"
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
                        data-form-field="text.optional.medium"
                        class="w-full px-3 py-2 rounded-md border bg-background focus:outline-none focus:ring-2 focus:ring-primary"
                    />
                    <p v-if="nameValidation.showError" class="mt-1 text-sm text-destructive">
                        {{ t(nameValidation.primaryIssue!.messageKey) }}
                    </p>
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
                        data-form-field="password.required"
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

                <!-- 同 LoginView——字色按分支给全（原 text-primary-foreground 压死分支的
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
        <!--
            Resources, recommended MCP and the managed Node runtime are on-demand
            guidance, not a first-screen step. They stay reachable here without blocking the
            first sentence in the welcome session.
        -->
        <Sheet v-model:open="showGuideDrawer">
            <SheetContent side="right" width="config" data-testid="onboarding-guide-drawer">
                <SheetHeader class="border-b pr-12">
                    <SheetTitle>{{ t("onboarding.providerWizardGuideTitle") }}</SheetTitle>
                    <SheetDescription>
                        {{ t("onboarding.providerWizardGuideIntro") }}
                    </SheetDescription>
                </SheetHeader>
                <div class="flex min-h-0 flex-1 flex-col gap-4 overflow-y-auto px-4 pb-4">
                    <ResourceReadinessPanel compact />
                    <div
                        data-testid="onboarding-mcp-recommendations"
                        class="flex min-h-0 flex-col gap-2 rounded-md border p-3"
                    >
                        <button
                            type="button"
                            class="w-full text-left text-sm font-medium"
                            data-testid="onboarding-mcp-recommendations-toggle"
                            :aria-expanded="showMcpRecommendations"
                            @click="toggleMcpRecommendations"
                        >
                            {{ t("onboarding.providerWizardMcpTitle") }}
                        </button>
                        <p class="text-xs text-muted-foreground">
                            {{ t("onboarding.providerWizardMcpHint") }}
                        </p>
                        <template v-if="showMcpRecommendations">
                            <p
                                v-if="mcpRuntimeLoading"
                                role="status"
                                data-testid="onboarding-mcp-runtime-loading"
                                class="flex items-center gap-2 text-xs text-muted-foreground"
                            >
                                <Loader2 class="size-3.5" aria-hidden="true" />
                                {{ t("onboarding.providerWizardMcpRuntimeChecking") }}
                            </p>
                            <p
                                v-if="mcpRuntimeInstalling"
                                role="status"
                                data-testid="onboarding-mcp-runtime-installing"
                                class="flex items-center gap-2 text-xs text-muted-foreground"
                            >
                                <Loader2 class="size-3.5" aria-hidden="true" />
                                {{ t("onboarding.providerWizardMcpRuntimeInstalling") }}
                            </p>
                            <div
                                v-if="mcpRuntimeLoadError"
                                role="alert"
                                data-testid="onboarding-mcp-runtime-load-error"
                                class="flex items-center justify-between gap-2 rounded-md border border-destructive/30 px-3 py-2 text-xs text-destructive"
                            >
                                <div class="min-w-0">
                                    <p>{{ mcpRuntimeLoadError }}</p>
                                    <details
                                        v-if="auth.isAdmin && mcpRuntimeLoadDiagnostic"
                                        data-testid="onboarding-mcp-runtime-load-diagnostic"
                                        class="mt-1 text-left text-muted-foreground"
                                    >
                                        <summary class="cursor-pointer">
                                            {{ t("authErrors.technicalDetails") }}
                                        </summary>
                                        <pre class="mt-1 whitespace-pre-wrap break-all">{{
                                            mcpRuntimeLoadDiagnostic
                                        }}</pre>
                                    </details>
                                </div>
                                <Button
                                    variant="ghost"
                                    size="sm"
                                    data-testid="onboarding-mcp-runtime-retry"
                                    @click="loadMcpRuntime"
                                >
                                    {{ t("common.retry") }}
                                </Button>
                            </div>
                            <p
                                v-if="mcpRuntimeSuccess"
                                role="status"
                                data-testid="onboarding-mcp-runtime-success"
                                class="rounded-md border border-emerald-600/30 px-3 py-2 text-xs text-emerald-700 dark:text-emerald-400"
                            >
                                {{ mcpRuntimeSuccess }}
                            </p>
                            <p
                                v-else-if="mcpRuntimeInstalled"
                                role="status"
                                data-testid="onboarding-mcp-runtime-ready"
                                class="rounded-md border px-3 py-2 text-xs text-muted-foreground"
                            >
                                {{
                                    t("onboarding.providerWizardMcpRuntimeReady", {
                                        version: mcpRuntimeVersion ?? "—",
                                    })
                                }}
                            </p>
                            <p
                                v-if="mcpRuntimeActionError"
                                role="alert"
                                data-testid="onboarding-mcp-runtime-action-error"
                                class="rounded-md border border-destructive/30 px-3 py-2 text-xs text-destructive"
                            >
                                {{ mcpRuntimeActionError }}
                            </p>
                            <InstanceMcpCatalogSection
                                ref="mcpCatalog"
                                class="min-h-0 flex-1"
                                compact
                                :servers="[]"
                                :runtime-installed="mcpRuntimeInstalled"
                                :runtime-version="mcpRuntimeVersion"
                                :runtime-installed-bytes="mcpRuntime?.installedBytes ?? 0"
                                :runtime-busy="mcpRuntimeBusy"
                                :runtime-install-action="mcpRuntimeLoaded"
                                @install-runtime="openMcpRuntimeConfirm"
                            />
                            <a
                                href="/resources/mcp"
                                data-testid="onboarding-mcp-manage-link"
                                class="inline-flex shrink-0 text-xs font-medium text-primary underline-offset-4 hover:underline"
                            >
                                {{ t("onboarding.providerWizardMcpManage") }}
                            </a>
                        </template>
                    </div>
                </div>
            </SheetContent>
        </Sheet>
        <AlertDialog :open="mcpRuntimeConfirmOpen" @update:open="closeMcpRuntimeConfirm">
            <AlertDialogContent
                width="config"
                data-testid="onboarding-mcp-runtime-confirm"
                class="max-h-[min(90vh,44rem)] grid-rows-[auto_minmax(0,1fr)_auto]"
            >
                <AlertDialogHeader>
                    <AlertDialogTitle>
                        {{ t("onboarding.providerWizardMcpRuntimeInstallTitle") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("onboarding.providerWizardMcpRuntimeInstallBody") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <div
                    data-testid="onboarding-mcp-runtime-body"
                    class="min-h-0 space-y-4 overflow-y-auto pr-1"
                >
                    <section
                        data-testid="onboarding-mcp-runtime-summary"
                        class="space-y-2 rounded-md border bg-muted/20 p-3"
                    >
                        <dl class="grid grid-cols-[7rem_1fr] gap-x-3 gap-y-1 text-xs">
                            <dt class="text-muted-foreground">
                                {{ t("onboarding.providerWizardMcpRuntimeVersion") }}
                            </dt>
                            <dd class="font-mono">{{ mcpRuntime?.version ?? "—" }}</dd>
                            <dt class="text-muted-foreground">
                                {{ t("onboarding.providerWizardMcpRuntimeSize") }}
                            </dt>
                            <dd>{{ formatFileSize(mcpRuntime?.downloadBytes ?? 0) }}</dd>
                        </dl>
                        <div
                            v-if="mcpRuntimeInstalling && mcpRuntime?.state === 'downloading'"
                            class="space-y-1 text-xs text-muted-foreground"
                            role="status"
                            data-testid="onboarding-mcp-runtime-progress"
                        >
                            <p>
                                {{ formatFileSize(mcpRuntime.downloadedBytes) }} /
                                {{ formatFileSize(mcpRuntime.downloadBytes) }}
                            </p>
                            <progress
                                class="w-full"
                                :value="mcpRuntime.downloadedBytes"
                                :max="mcpRuntime.downloadBytes || undefined"
                                :aria-label="t('onboarding.providerWizardMcpRuntimeInstalling')"
                            />
                        </div>
                    </section>
                    <section
                        data-testid="onboarding-mcp-runtime-consent"
                        class="space-y-2 rounded-md border p-3"
                    >
                        <div class="flex items-center gap-2">
                            <Switch
                                id="onboarding-mcp-runtime-enable"
                                v-model="mcpPendingEntryEnabled"
                                data-testid="onboarding-mcp-runtime-enable"
                            />
                            <label for="onboarding-mcp-runtime-enable" class="text-xs">
                                {{ t("settings.mcpCatalog.enableOnAdd") }}
                            </label>
                        </div>
                        <p class="text-xs text-muted-foreground">
                            {{ t("settings.mcpCatalog.enableHint") }}
                        </p>
                    </section>
                    <div
                        v-if="mcpRuntimeInstallError"
                        role="alert"
                        data-testid="onboarding-mcp-runtime-install-error"
                        class="rounded-md border border-destructive/30 px-3 py-2 text-xs text-destructive"
                    >
                        <p>{{ mcpRuntimeInstallError }}</p>
                        <details
                            v-if="auth.isAdmin && mcpRuntimeInstallDiagnostic"
                            data-testid="onboarding-mcp-runtime-install-diagnostic"
                            class="mt-1 text-left text-muted-foreground"
                        >
                            <summary class="cursor-pointer">
                                {{ t("authErrors.technicalDetails") }}
                            </summary>
                            <pre class="mt-1 whitespace-pre-wrap break-all">{{
                                mcpRuntimeInstallDiagnostic
                            }}</pre>
                        </details>
                    </div>
                </div>
                <AlertDialogFooter class="border-t pt-3">
                    <AlertDialogCancel
                        data-testid="onboarding-mcp-runtime-cancel"
                        :disabled="mcpRuntimeInstalling"
                    >
                        {{ t("onboarding.providerWizardMcpRuntimeCancel") }}
                    </AlertDialogCancel>
                    <Button
                        data-testid="onboarding-mcp-runtime-confirm-install"
                        :disabled="mcpRuntimeInstalling"
                        @click="installMcpRuntime"
                    >
                        <Loader2 v-if="mcpRuntimeInstalling" class="size-3.5" aria-hidden="true" />
                        <Download v-else class="size-3.5" aria-hidden="true" />
                        {{
                            mcpRuntimeInstalling
                                ? t("onboarding.providerWizardMcpRuntimeInstalling")
                                : mcpRuntimeInstallError
                                  ? t("onboarding.providerWizardMcpRuntimeRetry")
                                  : t("onboarding.providerWizardMcpRuntimeConfirm")
                        }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </main>
</template>
