import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import FirstRunAccount from "../FirstRunAccount.vue";
import { i18n } from "../../../i18n";
import { ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY } from "../../../lib/authEntry";
import { messages as onboardingMessages } from "../../../i18n/messages/onboarding";

const mocks = vi.hoisted(() => ({
    disclose: vi.fn<typeof apiModule.api.discloseFirstRunAccount>(),
    request: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
    push: vi.fn<(location: { name: string }) => Promise<void>>(),
    auth: {
        adoptGuardSession: vi.fn<(...args: unknown[]) => void>(),
        retryFirstRunWorkspace: vi.fn<() => Promise<boolean>>(),
        isAuthenticated: false,
        workspace: null as { id: string } | null,
    },
}));

vi.mock("../../../composables/api", () => ({
    api: {
        discloseFirstRunAccount: mocks.disclose,
        getCurrentWorkspace: vi.fn<() => Promise<never>>(() =>
            Promise.reject(new Error("no default workspace")),
        ),
    },
    request: mocks.request,
    ApiError: class MockApiError extends Error {
        readonly problem: { status: number };

        constructor(problem: { status: number }) {
            super("ApiError: HTTP " + problem.status);
            this.name = "MockApiError";
            this.problem = problem;
        }
    },
}));
vi.mock("../../../stores/auth", () => ({ useAuthStore: () => mocks.auth }));
vi.mock("vue-router", () => ({ useRouter: () => ({ push: mocks.push }) }));
function mountView() {
    return mount(FirstRunAccount, { global: { plugins: [i18n], stubs: { RouterLink: true } } });
}

beforeEach(() => {
    mocks.disclose.mockReset();
    mocks.request.mockReset();
    mocks.push.mockReset();
    mocks.push.mockResolvedValue(undefined);
    mocks.auth.adoptGuardSession.mockReset();
    mocks.auth.retryFirstRunWorkspace.mockReset();
    mocks.auth.retryFirstRunWorkspace.mockResolvedValue(true);
    mocks.auth.isAuthenticated = false;
    mocks.auth.workspace = null;
    localStorage.clear();
    sessionStorage.clear();
});

describe("first-run account", () => {
    it("discloses only on explicit action, holds it in memory, and clears it on rewrite", async () => {
        const sample = "example-generated-value";
        mocks.disclose.mockResolvedValue({
            state: "generated-secret",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: { value: sample },
        });
        mocks.request.mockImplementation(async (path) => {
            if (path !== "/bootstrap/first-run-account/rewrite") {
                throw new Error(`unexpected request: ${path}`);
            }
            return {
                account: { email: "admin@example.invalid", username: "admin" },
                secretRevoked: true,
                accessToken: "access-token-value",
                refreshToken: "refresh-token-value",
                expiresIn: 900,
                tokenType: "Bearer",
                user: {
                    id: "user-1",
                    email: "admin@example.invalid",
                    username: "admin",
                    name: "Admin",
                },
                workspaceId: "workspace-1",
            };
        });
        const wrapper = mountView();
        expect(mocks.disclose).not.toHaveBeenCalled();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(wrapper.text()).toContain(sample);
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunOnce"));
        expect(JSON.stringify(localStorage)).not.toContain(sample);
        expect(JSON.stringify(sessionStorage)).not.toContain(sample);
        await wrapper.get("#first-run-password").setValue("example-new-value");
        await wrapper.get("form").trigger("submit");
        await flushPromises();
        expect(mocks.request).toHaveBeenCalledWith(
            "/bootstrap/first-run-account/rewrite",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ password: "example-new-value", username: "admin" }),
            }),
        );
        expect(mocks.auth.adoptGuardSession).toHaveBeenCalledWith({
            accessToken: "access-token-value",
            user: expect.objectContaining({ id: "user-1" }),
            workspace: null,
            refreshToken: "refresh-token-value",
        });
        expect(wrapper.emitted("signedIn")).toHaveLength(1);
        // The service account marker is action state; the tokens must not be copied anywhere else.
        expect(JSON.stringify(localStorage)).not.toContain("access-token-value");
        expect(wrapper.text()).not.toContain(sample);
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunRewritten"));
        expect(localStorage.getItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY)).toBe("1");
        expect(localStorage.getItem("xihe:first-run-provider-setup")).toBe("1");
        wrapper.unmount();
        expect(mountView().text()).not.toContain(sample);
    });

    it("acknowledges only after the user chooses to continue, then records deployment completion", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        mocks.request.mockResolvedValue({ acknowledged: true });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(mocks.request).not.toHaveBeenCalled();

        const returnToLogin = wrapper
            .findAll("button")
            .find((button) => button.text() === i18n.global.t("onboarding.firstRunLogin"));
        expect(returnToLogin).toBeDefined();
        await returnToLogin!.trigger("click");
        await flushPromises();

        expect(mocks.request).toHaveBeenCalledWith("/bootstrap/first-run-account/acknowledge", {
            method: "POST",
            cache: "no-store",
        });
        expect(localStorage.getItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY)).toBe("1");
        expect(mocks.push).toHaveBeenCalledWith({ name: "login" });
    });

    it("lands a signed-in first-run user in the default workspace instead of /login", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        mocks.request.mockResolvedValue({ acknowledged: true });
        mocks.auth.isAuthenticated = true;
        mocks.auth.workspace = { id: "workspace-1" };
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();

        const continueInWorkspace = wrapper
            .findAll("button")
            .find((button) => button.text() === i18n.global.t("onboarding.firstRunEnterWorkspace"));
        expect(continueInWorkspace).toBeDefined();
        await continueInWorkspace!.trigger("click");
        await flushPromises();

        expect(mocks.push).toHaveBeenCalledWith({
            path: "/workbench/workspace-1",
            query: { newChat: "1" },
        });
        expect(mocks.push).not.toHaveBeenCalledWith({ name: "login" });
    });

    it("does not bounce to /login when the rewrite response carries no sign-in", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        mocks.request.mockResolvedValue({
            account: { email: "admin@example.invalid", username: "admin" },
            secretRevoked: true,
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        await wrapper.get("#first-run-password").setValue("example-new-value");
        await wrapper.get("form").trigger("submit");
        await flushPromises();

        expect(wrapper.get('[role="alert"]').text()).toBe(
            i18n.global.t("onboarding.firstRunSignInFailed"),
        );
        expect(mocks.push).not.toHaveBeenCalled();
        expect(mocks.auth.adoptGuardSession).not.toHaveBeenCalled();
    });

    it("does not show an operator-provided password", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunOperator"));
        expect(wrapper.text()).not.toContain(i18n.global.t("onboarding.firstRunSecret"));
    });

    it("distinguishes a clipboard denial from an uncertain disclosure", async () => {
        mocks.disclose.mockResolvedValue({
            state: "generated-secret",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: { value: "example-generated-value" },
        });
        const writeText = vi
            .fn<(text: string) => Promise<void>>()
            .mockRejectedValue(new DOMException("denied", "NotAllowedError"));
        Object.defineProperty(navigator, "clipboard", {
            configurable: true,
            value: { writeText },
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();

        await wrapper.get('[data-testid="first-run-copy-secret"]').trigger("click");
        await flushPromises();

        expect(writeText).toHaveBeenCalledWith("example-generated-value");
        expect(wrapper.get('[role="alert"]').text()).toBe(
            i18n.global.t("credentials.revealCopyFailed"),
        );
        expect(wrapper.get('[role="alert"]').text()).not.toBe(
            i18n.global.t("onboarding.firstRunRevealFailed"),
        );
    });

    it("selects the prefilled username on focus so typing replaces it", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();

        const input = wrapper.get("#first-run-username");
        const element = input.element as HTMLInputElement;
        expect(element.value).toBe("admin");

        // 鼠标点击带来的焦点：mousedown 后的 mouseup 不得把光标落回点击位置。
        await input.trigger("mousedown");
        await input.trigger("focus");
        await input.trigger("mouseup");

        expect(element.selectionStart).toBe(0);
        expect(element.selectionEnd).toBe("admin".length);
        // 模拟「直接键入」：选中区间被替换，而不是追加成 adminadmin。
        element.setRangeText("root", element.selectionStart ?? 0, element.selectionEnd ?? 0, "end");
        expect(element.value).toBe("root");
    });

    it("explains that both the email and the username can sign in", async () => {
        mocks.disclose.mockResolvedValue({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();

        const usernameHint = i18n.global.t("onboarding.firstRunUsernameHint");
        const loginHint = i18n.global.t("onboarding.firstRunLoginHint");
        expect(i18n.global.t("onboarding.firstRunUsername")).toContain("用户名");
        expect(usernameHint).toContain("邮箱");
        expect(loginHint).toContain("邮箱");
        expect(loginHint).toContain("用户名");
        expect(wrapper.text()).toContain(usernameHint);
        expect(wrapper.text()).toContain(loginHint);
        expect(wrapper.get("#first-run-username").attributes("aria-describedby")).toBe(
            "first-run-username-hint",
        );
    });

    it.each([
        ["server error", new ApiError({ status: 500, code: "ERROR", requestId: "test" })],
        ["network error", new Error("network")],
    ])("allows retry after a %s", async (_label, failure) => {
        mocks.disclose.mockRejectedValue(failure);
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(wrapper.find("button").exists()).toBe(true);
        expect(wrapper.get('[role="alert"]').text()).toBe(
            i18n.global.t("onboarding.firstRunRevealFailed"),
        );
        expect(mocks.disclose).toHaveBeenCalledTimes(1);
    });

    it("does not retry an unavailable disclosure", async () => {
        mocks.disclose.mockRejectedValue(
            new ApiError({ status: 403, code: "FIRST_RUN_ACCOUNT_UNAVAILABLE", requestId: "test" }),
        );
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(wrapper.findAll("button")).toHaveLength(1);
        expect(wrapper.get("button").text()).toBe(i18n.global.t("onboarding.firstRunLogin"));
        expect(wrapper.get('[role="alert"]').text()).toBe(
            i18n.global.t("onboarding.firstRunUnavailable"),
        );
        expect(wrapper.text()).not.toMatch(/mise run|reset-admin|seeding off/i);
        expect(wrapper.text()).not.toMatch(/Settings\s*>\s*Members|设置\s*>\s*成员/i);
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunLogin"));
    });

    it("keeps the rewrite form usable after a consumed disclosure", async () => {
        mocks.disclose.mockRejectedValue(
            new ApiError({
                status: 410,
                code: "FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED",
                requestId: "test",
            }),
        );
        mocks.request.mockResolvedValue({
            account: { email: "admin@example.invalid", username: "admin" },
            secretRevoked: true,
            accessToken: "access-token-value",
            refreshToken: "refresh-token-value",
            user: { id: "user-1", email: "admin@example.invalid", username: "admin" },
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();

        // 口令取不回来，但改写入口必须在：410 之后页面不得只剩错误与链接。
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunConsumed"));
        expect(wrapper.text()).not.toMatch(/mise run|reset-admin|seeding off/i);
        expect(wrapper.find("form").exists()).toBe(true);
        expect(wrapper.find('[role="alert"]').exists()).toBe(false);

        await wrapper.get("#first-run-password").setValue("example-new-value");
        await wrapper.get("form").trigger("submit");
        await flushPromises();
        expect(mocks.request).toHaveBeenCalledWith(
            "/bootstrap/first-run-account/rewrite",
            expect.objectContaining({
                body: JSON.stringify({ password: "example-new-value" }),
            }),
        );
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunRewritten"));
    });

    it("treats a 409 on rewrite as already rewritten, not as a failure", async () => {
        mocks.disclose.mockRejectedValue(
            new ApiError({
                status: 410,
                code: "FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED",
                requestId: "test",
            }),
        );
        mocks.request.mockRejectedValue(
            new ApiError({
                status: 409,
                code: "FIRST_RUN_ACCOUNT_ALREADY_REWRITTEN",
                requestId: "test",
            }),
        );
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        await wrapper.get("#first-run-password").setValue("example-new-value");
        await wrapper.get("form").trigger("submit");
        await flushPromises();
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunAlreadyRewritten"));
        expect(wrapper.find("form").exists()).toBe(false);
        expect(wrapper.find('[role="alert"]').exists()).toBe(false);
    });

    it("shows the disclosure after a successful retry", async () => {
        mocks.disclose.mockRejectedValueOnce(new Error("network")).mockResolvedValueOnce({
            state: "operator-provided",
            account: { email: "admin@example.invalid", username: "admin" },
            secret: null,
            source: "env",
        });
        const wrapper = mountView();
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(wrapper.get('[role="alert"]').text()).toBe(
            i18n.global.t("onboarding.firstRunRevealFailed"),
        );
        await wrapper.get("button").trigger("click");
        await flushPromises();
        expect(mocks.disclose).toHaveBeenCalledTimes(2);
        expect(wrapper.find('[role="alert"]').exists()).toBe(false);
        expect(wrapper.text()).toContain(i18n.global.t("onboarding.firstRunOperator"));
        expect(wrapper.find("form").exists()).toBe(true);
    });
});

describe("onboarding recovery copy", () => {
    const keys = [
        "firstRunUnavailable",
        "firstRunConsumed",
        "firstRunRevealFailed",
        "providerWizardFailed",
        "providerWizardMcpRuntimeLoadFailed",
        "providerWizardMcpRuntimeInstallFailed",
    ] as const;

    it.each(["zh-Hans", "en"] as const)(
        "keeps %s recovery errors free of developer commands, internal paths and raw codes",
        (locale) => {
            const copy = onboardingMessages[locale].onboarding;
            for (const key of keys) {
                expect(copy[key]).not.toMatch(
                    /mise run|reset-admin|seeding off|installDir|[A-Za-z]:\\/i,
                );
                expect(copy[key]).not.toMatch(/Settings\s*>\s*Members|设置\s*>\s*成员/i);
                expect(copy[key]).not.toMatch(/\b[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\b/);
            }
        },
    );
});
