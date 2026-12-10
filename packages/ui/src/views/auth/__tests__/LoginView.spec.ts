import { mount, flushPromises } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as VueI18nModule from "vue-i18n";
import LoginView from "../LoginView.vue";
import { i18n } from "../../../i18n";

const { authMock, pushMock, configMock, routeMock, currentWorkspaceMock } = vi.hoisted(() => ({
    authMock: {
        login: vi.fn<(email: string, password: string) => Promise<boolean>>(),
        error: null as string | null,
        errorDetail: null as string | null,
        lastError: null as { code: string; retryAfterSeconds?: number } | null,
        isAdmin: false,
        workspace: null as { id: string } | null,
    },
    pushMock: vi.fn<(location: unknown) => Promise<unknown>>(),
    configMock: { loadAllDomains: vi.fn<() => Promise<void>>(() => Promise.resolve()) },
    routeMock: { query: {} as Record<string, unknown> },
    currentWorkspaceMock: vi.fn<() => Promise<{ id: string; name: string }>>(),
}));

vi.mock("../../../stores/auth", () => ({ useAuthStore: () => authMock }));
vi.mock("../../../stores/config", () => ({ useConfigStore: () => configMock }));
vi.mock("../../../composables/api", () => ({
    api: { getCurrentWorkspace: currentWorkspaceMock },
}));
vi.mock("vue-router", () => ({
    useRouter: () => ({ push: pushMock }),
    useRoute: () => routeMock,
}));
vi.mock("vue-i18n", async (importOriginal) => {
    const actual = await importOriginal<typeof VueI18nModule>();
    return {
        ...actual,
        useI18n: () => ({
            t: (key: string, params?: Record<string, unknown>) =>
                key === "authErrors.technicalDetails"
                    ? "技术详情"
                    : params
                      ? `${key} ${JSON.stringify(params)}`
                      : key,
        }),
    };
});

function mountView() {
    return mount(LoginView, {
        global: {
            stubs: {
                RouterLink: { template: "<a><slot /></a>" },
                Sun: true,
            },
        },
    });
}

async function fillAndSubmit(wrapper: ReturnType<typeof mountView>) {
    // PLAN-0565 ruling #7: the login field is the dual identifier (email or username).
    await wrapper.find("#identifier").setValue("a@test.com");
    await wrapper.find("#password").setValue("pw-12345678");
    await wrapper.find("form").trigger("submit");
}

beforeEach(() => {
    authMock.login.mockReset();
    authMock.error = null;
    authMock.errorDetail = null;
    authMock.lastError = null;
    authMock.isAdmin = false;
    authMock.workspace = null;
    pushMock.mockReset();
    configMock.loadAllDomains.mockClear();
    routeMock.query = {};
    currentWorkspaceMock.mockReset();
    currentWorkspaceMock.mockResolvedValue({ id: "ws-default", name: "Default Workspace" });
});

describe("LoginView submission lock", () => {
    it("ignores a second submit while the first navigation is pending", async () => {
        authMock.login.mockResolvedValue(true);
        let resolvePush: (value: unknown) => void = () => {};
        pushMock.mockReturnValue(
            new Promise((resolve) => {
                resolvePush = resolve;
            }),
        );
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await wrapper.find("form").trigger("submit");

        expect(authMock.login).toHaveBeenCalledTimes(1);
        expect(wrapper.find("form").attributes("aria-busy")).toBe("true");
        expect(wrapper.find("#identifier").attributes("disabled")).toBeDefined();
        expect(wrapper.find('button[type="submit"]').text()).toBe("login.entering");
        resolvePush(undefined);
        await flushPromises();
    });

    it("restores an editable form when navigation fails", async () => {
        authMock.login.mockResolvedValue(true);
        pushMock.mockRejectedValue(new Error("navigation rejected"));
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(wrapper.text()).toContain("login.navigationFailed");
        expect(wrapper.find('button[type="submit"]').attributes("disabled")).toBeUndefined();
    });

    it("uses the sanitized redirect target after a successful login (task-224)", async () => {
        authMock.login.mockResolvedValue(true);
        pushMock.mockResolvedValue(undefined);
        // 正常站内路径原样消费
        routeMock.query = { redirect: "/workspace/ws-1/sessions?s=abc" };
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(pushMock).toHaveBeenCalledWith("/workspace/ws-1/sessions?s=abc");
    });

    it("falls back to the default workspace for a nested or entry redirect (task-224/2282)", async () => {
        authMock.login.mockResolvedValue(true);
        pushMock.mockResolvedValue(undefined);
        routeMock.query = { redirect: "/login?redirect=/workspace" };
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        // 嵌套/自引用串一律不认：登录成功后不该再被送回登录页
        expect(pushMock).toHaveBeenCalledWith("/workbench/ws-default");
    });

    it("opens the default workspace instead of the empty picker (task-2282)", async () => {
        authMock.login.mockResolvedValue(true);
        pushMock.mockResolvedValue(undefined);
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(currentWorkspaceMock).toHaveBeenCalledTimes(1);
        expect(pushMock).toHaveBeenCalledWith("/workbench/ws-default");
    });

    it("shows the localized retry copy for a 429", async () => {
        authMock.login.mockResolvedValue(false);
        authMock.error = "Too many login attempts; retry later";
        authMock.lastError = { code: "AUTH_RATE_LIMITED", retryAfterSeconds: 12 };
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(wrapper.text()).toContain("login.rateLimitedSeconds");
        expect(wrapper.text()).toContain("12");
    });

    it("shows localized auth copy + code, and keeps the raw detail in the disclosure", async () => {
        authMock.login.mockResolvedValue(false);
        authMock.error = "邮箱/用户名或密码不正确";
        authMock.lastError = { code: "INVALID_CREDENTIALS" };
        authMock.errorDetail = "Invalid credentials";
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        const alert = wrapper.get('[data-testid="auth-error"]');
        expect(alert.get("p").text()).toContain("邮箱/用户名或密码不正确");
        expect(alert.get('[data-testid="auth-error-code"]').text()).toContain(
            "INVALID_CREDENTIALS",
        );
        // 英文原文不得出现在主文案，只能在技术详情里。
        expect(alert.get("p").text()).not.toContain("Invalid credentials");
        expect(alert.get('[data-testid="auth-error-detail"] pre').text()).toBe(
            "Invalid credentials",
        );
        expect(alert.text()).not.toMatch(/\b(workspace|auth|settings|chat)\./);
    });

    it("passes a username identifier through unchanged (task-1013)", async () => {
        // CP AuthService 对不含 @ 的 identifier 走 findByUsername；UI 不得改写它。
        authMock.login.mockResolvedValue(false);
        const wrapper = mountView();
        await wrapper.find("#identifier").setValue("admin");
        await wrapper.find("#password").setValue("pw-12345678");
        await wrapper.find("form").trigger("submit");

        expect(authMock.login).toHaveBeenCalledWith("admin", "pw-12345678");
    });

    it("passes an email identifier through unchanged (task-1013)", async () => {
        authMock.login.mockResolvedValue(false);
        const wrapper = mountView();
        await wrapper.find("#identifier").setValue("admin@xihe.local");
        await wrapper.find("#password").setValue("pw-12345678");
        await wrapper.find("form").trigger("submit");

        expect(authMock.login).toHaveBeenCalledWith("admin@xihe.local", "pw-12345678");
    });

    it("names email and username as the two sign-in identifiers (task-1013)", () => {
        // 与 CP 契约（LoginRequest.identifier = email 含 @ 或 username）及 AuthService 分支一致。
        const label = i18n.global.t("login.username");
        const hint = i18n.global.t("login.identifierHint");
        expect(label).toContain("邮箱");
        expect(label).toContain("用户名");
        expect(hint).toContain("邮箱");
        expect(hint).toContain("用户名");
    });
});
