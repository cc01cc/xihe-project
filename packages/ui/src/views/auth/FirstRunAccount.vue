<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { useRouter } from "vue-router";
import { Check, Copy } from "@lucide/vue";
import { api, ApiError, request, type FirstRunAccountDisclosure } from "../../composables/api";
import { markFirstRunAccountConfirmed } from "../../lib/authEntry";
import { useAuthStore } from "../../stores/auth";
import { FIRST_RUN_PROVIDER_SETUP_MARKER } from "../../router/entryGuard";
import type { components } from "../../types/generated/openapi";
import type { User } from "../../types";
import { welcomeSessionTarget } from "./workspaceLanding";

const props = defineProps<{ autoReveal?: boolean }>();
const emit = defineEmits<{ unavailable: []; signedIn: [] }>();
const t = useT();
const runtimeT = useRuntimeT();
const router = useRouter();
const auth = useAuthStore();
const disclosure = ref<FirstRunAccountDisclosure | null>(null);
const username = ref("");
const password = ref("");
const busy = ref(false);
const attempted = ref(false);
const consumed = ref(false);
const rewritten = ref(false);
const signedIn = ref(false);
const copied = ref(false);
const unavailable = ref(false);
const error = ref("");
let active = true;
let copiedTimer: ReturnType<typeof setTimeout> | null = null;

/**
 * The rewrite face answers with the same sign-in payload as `/auth/login`. The
 * generated contract is the type source; the handwritten api wrapper intentionally stays narrower
 * (it predates this field set), so the view reads the signed-in shape here.
 */
type RewriteResponse = Omit<components["schemas"]["FirstRunAccountRewriteResponse"], "user"> & {
    user?: User & { workspaceId?: string | null };
};

/**
 * 410 有两个来源：本 boot 已经披露过，或账号已经改写。
 * 前者 `rewrite()` 仍然可用（后端只在 `REWRITTEN` 才 409），所以表单必须照常渲染；
 * 后者在提交时返回 409，转成「已保存」出口。两种情况都不再是零入口的死页。
 */
const canRewrite = computed(() => disclosure.value !== null || consumed.value);

/**
 * 用户名输入框在披露后被预填（首启种子账号是 `admin`），
 * 直接键入会变成 `adminadmin`。获得焦点时全选即可让键入替换原值；
 * 鼠标点击还要吞掉紧随其后的 mouseup，否则浏览器会把光标落到点击位置、
 * 覆盖掉 select() 的结果。只在「这次按下会带来焦点」时介入，避免影响
 * 已聚焦后的正常光标定位。
 */
let focusFromMouseDown = false;

function onUsernameMouseDown(event: MouseEvent) {
    focusFromMouseDown = document.activeElement !== event.target;
}

function onUsernameFocus(event: FocusEvent) {
    (event.target as HTMLInputElement | null)?.select();
}

function onUsernameMouseUp(event: MouseEvent) {
    if (!focusFromMouseDown) return;
    focusFromMouseDown = false;
    event.preventDefault();
}

onUnmounted(() => {
    active = false;
    disclosure.value = null;
    consumed.value = false;
    password.value = "";
    if (copiedTimer) clearTimeout(copiedTimer);
});

onMounted(() => {
    if (props.autoReveal) void reveal();
});

async function reveal() {
    if (busy.value || attempted.value) return;
    disclosure.value = null;
    consumed.value = false;
    password.value = "";
    attempted.value = true;
    busy.value = true;
    error.value = "";
    try {
        const result = await api.discloseFirstRunAccount();
        if (!active) return;
        disclosure.value = result;
        username.value = result.account.username;
    } catch (cause) {
        if (!active) return;
        const status = cause instanceof ApiError ? cause.problem.status : null;
        if (status === 410) {
            consumed.value = true;
        } else if (status === 403) {
            unavailable.value = true;
            error.value = "onboarding.firstRunUnavailable";
            emit("unavailable");
        } else {
            attempted.value = false;
            error.value = "onboarding.firstRunRevealFailed";
        }
    } finally {
        if (active) busy.value = false;
    }
}

async function rewrite() {
    if (busy.value || password.value.length < 8 || password.value.length > 128) return;
    busy.value = true;
    error.value = "";
    try {
        const resolvedUsername = username.value.trim() || undefined;
        const result = (await request("/bootstrap/first-run-account/rewrite", {
            method: "POST",
            cache: "no-store",
            body: JSON.stringify({
                password: password.value,
                ...(resolvedUsername ? { username: resolvedUsername } : {}),
            }),
        })) as RewriteResponse;
        if (!active) return;
        disclosure.value = null;
        consumed.value = false;
        password.value = "";
        rewritten.value = true;
        markFirstRunAccountConfirmed();
        if (result.accessToken && result.refreshToken && result.user) {
            signedIn.value = true;
            auth.adoptGuardSession({
                accessToken: result.accessToken,
                user: result.user,
                workspace: null,
                refreshToken: result.refreshToken,
            });
            localStorage.setItem(FIRST_RUN_PROVIDER_SETUP_MARKER, "1");
            // Best effort: Step 2 can still resolve the default workspace later. A seed hiccup must
            // not turn a successful sign-in into a failed rewrite, and it must not delay the step
            // transition (the welcome landing reuses `/workspaces/current` in any case).
            void auth.retryFirstRunWorkspace();
            emit("signedIn");
        } else {
            // Degraded assembly (old CP without the sign-in payload): keep the rewrite result
            // visible and offer an explicit sign-in path; never bounce silently to /login.
            error.value = "onboarding.firstRunSignInFailed";
        }
    } catch (cause) {
        if (!active) return;
        if (cause instanceof ApiError && cause.problem.status === 409) {
            // 410 的另一个来源：本次 boot 已经改写完成。这不是失败，给「已保存」出口。
            consumed.value = false;
            rewritten.value = true;
            markFirstRunAccountConfirmed();
        } else {
            error.value = "onboarding.firstRunFailed";
        }
    } finally {
        if (active) busy.value = false;
    }
}

async function copySecret() {
    const value = disclosure.value?.secret?.value;
    if (!value) return;
    error.value = "";
    try {
        await navigator.clipboard.writeText(value);
        copied.value = true;
        if (copiedTimer) clearTimeout(copiedTimer);
        copiedTimer = setTimeout(() => {
            copied.value = false;
        }, 2000);
    } catch {
        error.value = "credentials.revealCopyFailed";
    }
}

async function acknowledgeLater() {
    if (busy.value) return;
    if (unavailable.value) {
        await router.push({ name: "login" });
        return;
    }
    busy.value = true;
    error.value = "";
    try {
        await request("/bootstrap/first-run-account/acknowledge", {
            method: "POST",
            cache: "no-store",
        });
        markFirstRunAccountConfirmed();
        if (auth.isAuthenticated) {
            // Signed in already: "later" means skip the optional provider step and start in the
            // default workspace's welcome session. Force-onboarding would trap the user here.
            localStorage.removeItem(FIRST_RUN_PROVIDER_SETUP_MARKER);
            const target = await welcomeSessionTarget(auth.workspace?.id ?? null);
            if (!target) {
                error.value = "onboarding.providerWizardWorkspaceMissing";
                return;
            }
            await router.push(target);
            return;
        }
        localStorage.setItem(FIRST_RUN_PROVIDER_SETUP_MARKER, "1");
        await router.push({ name: "login" });
    } catch {
        error.value = "onboarding.firstRunFailed";
    } finally {
        if (active) busy.value = false;
    }
}

const laterLabel = computed(() =>
    auth.isAuthenticated ? t("onboarding.firstRunEnterWorkspace") : t("onboarding.firstRunLogin"),
);
</script>

<template>
    <div class="space-y-4">
        <p class="text-sm text-muted-foreground">{{ t("onboarding.firstRunIntro") }}</p>
        <button
            v-if="!attempted"
            type="button"
            class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground"
            :disabled="busy"
            @click="reveal"
        >
            {{ t("onboarding.firstRunReveal") }}
        </button>
        <template v-if="disclosure">
            <p v-if="disclosure.state === 'generated-secret'" class="text-sm">
                {{ t("onboarding.firstRunOnce") }}
            </p>
            <p v-else class="text-sm">{{ t("onboarding.firstRunOperator") }}</p>
            <p class="text-sm">
                {{ t("onboarding.firstRunEmail") }}: {{ disclosure.account.email }}
            </p>
            <p class="text-xs text-muted-foreground">
                {{ t("onboarding.firstRunLoginHint") }}
            </p>
            <div
                v-if="disclosure.state === 'generated-secret' && disclosure.secret?.value"
                class="flex items-start gap-2 text-sm"
            >
                <p class="min-w-0 break-all">
                    {{ t("onboarding.firstRunSecret") }}:
                    <code>{{ disclosure.secret.value }}</code>
                </p>
                <button
                    type="button"
                    class="shrink-0 rounded-md border p-1.5 hover:bg-muted"
                    :aria-label="t('chat.copy')"
                    :title="t('chat.copy')"
                    data-testid="first-run-copy-secret"
                    @click="copySecret"
                >
                    <Check v-if="copied" class="size-4" aria-hidden="true" />
                    <Copy v-else class="size-4" aria-hidden="true" />
                </button>
            </div>
            <p v-if="copied" role="status" class="text-xs text-muted-foreground">
                {{ t("chat.copied") }}
            </p>
        </template>
        <template v-else-if="consumed">
            <p class="text-sm">{{ t("onboarding.firstRunConsumed") }}</p>
        </template>
        <form v-if="canRewrite" class="space-y-4" @submit.prevent="rewrite">
            <div class="space-y-1">
                <label class="block text-sm" for="first-run-username">
                    {{ t("onboarding.firstRunUsername") }}
                </label>
                <input
                    id="first-run-username"
                    v-model="username"
                    autocomplete="username"
                    maxlength="32"
                    aria-describedby="first-run-username-hint"
                    @mousedown="onUsernameMouseDown"
                    @focus="onUsernameFocus"
                    @mouseup="onUsernameMouseUp"
                    class="w-full rounded-md border bg-background px-3 py-2"
                />
                <p id="first-run-username-hint" class="text-xs text-muted-foreground">
                    {{ t("onboarding.firstRunUsernameHint") }}
                </p>
            </div>
            <label class="block text-sm" for="first-run-password">
                {{ t("onboarding.firstRunNewPassword") }}
            </label>
            <input
                id="first-run-password"
                v-model="password"
                type="password"
                autocomplete="new-password"
                minlength="8"
                maxlength="128"
                required
                class="w-full rounded-md border bg-background px-3 py-2"
            />
            <button
                type="submit"
                :disabled="busy"
                class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground disabled:opacity-60"
            >
                {{ t("onboarding.firstRunRewrite") }}
            </button>
        </form>
        <p v-if="rewritten" role="status" class="text-sm">
            {{
                t(signedIn ? "onboarding.firstRunRewritten" : "onboarding.firstRunAlreadyRewritten")
            }}
        </p>
        <p v-if="error" role="alert" class="text-sm text-destructive">{{ runtimeT(error) }}</p>
        <button
            v-if="disclosure || consumed || rewritten || unavailable"
            type="button"
            class="block w-full text-center text-sm text-primary hover:underline disabled:opacity-60"
            :disabled="busy"
            @click="acknowledgeLater"
        >
            {{ laterLabel }}
        </button>
    </div>
</template>
