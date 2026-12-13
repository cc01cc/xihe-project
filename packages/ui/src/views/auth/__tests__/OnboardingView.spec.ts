import { mount, flushPromises } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { request } from "../../../composables/api";
import OnboardingView from "../OnboardingView.vue";
import type * as apiModule from "../../../composables/api";
import type * as vueI18nModule from "vue-i18n";
import { nextTick } from "vue";

const { authMock, pushMock, replaceMock, routeMock, setupProviderMock, currentWorkspaceMock } =
    vi.hoisted(() => ({
        authMock: {
            register: vi.fn<(email: string, password: string, name: string) => Promise<boolean>>(),
            retryFirstRunWorkspace: vi.fn<() => Promise<boolean>>(),
            adoptGuardSession: vi.fn<(...args: unknown[]) => void>(),
            isAdmin: true,
            isAuthenticated: false,
            workspace: null as { id: string } | null,
            workspaceSeedError: null as string | null,
            error: null as string | null,
            errorDetail: null as string | null,
            lastError: null as { code: string; retryAfterSeconds?: number } | null,
        },
        pushMock: vi.fn<(location: unknown) => Promise<unknown>>(),
        replaceMock: vi.fn<(location: unknown) => Promise<unknown>>(),
        routeMock: { query: {} as Record<string, string> },
        setupProviderMock: vi.fn<(input: unknown) => Promise<unknown>>(),
        currentWorkspaceMock: vi.fn<() => Promise<{ id: string; name: string }>>(),
    }));

vi.mock("../../../stores/auth", () => ({ useAuthStore: () => authMock }));
vi.mock("../../../stores/config", () => ({
    useConfigStore: () => ({}),
}));
vi.mock("vue-router", () => ({
    useRouter: () => ({ push: pushMock, replace: replaceMock }),
    useRoute: () => routeMock,
}));
vi.mock("../../../components/settings/provider-hub/useProviderConnections", () => ({
    completeFirstRunProviderSetup: setupProviderMock,
}));
vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));
vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: { ...actual.api, getCurrentWorkspace: currentWorkspaceMock },
        request: vi.fn<typeof actual.request>(),
    };
});
vi.mock("vue-i18n", async (importOriginal) => ({
    ...(await importOriginal<typeof vueI18nModule>()),
    useI18n: () => ({
        t: (key: string) =>
            key === "onboarding.firstRunTitle"
                ? "首启管理员账号"
                : key === "authErrors.technicalDetails"
                  ? "技术详情"
                  : key,
    }),
}));

const mockedRequest = vi.mocked(request);

const notInstalledRuntime = {
    kind: "node",
    version: "24.22.3",
    platform: "win-x64",
    state: "not_installed",
    installDir: "C:\\Users\\test\\AppData\\Local\\Xihe\\runtimes\\node\\24.22.3",
    executablePath: null,
    sourceKind: "official",
    source: "official",
    downloadBytes: 37_762_649,
    downloadedBytes: 0,
    installedBytes: 0,
    probedVersion: null,
    pathIsolated: true,
    errorCode: "NODE_RUNTIME_MISSING",
    errorDetail: "Node is not installed",
    checkedAt: "2026-12-01T00:00:00Z",
};

const installedRuntime = {
    ...notInstalledRuntime,
    state: "installed",
    executablePath: "C:\\Users\\test\\AppData\\Local\\Xihe\\runtimes\\node\\24.22.3\\node.exe",
    installedBytes: 107_375_634,
    probedVersion: "v24.22.3",
    errorCode: null,
    errorDetail: null,
};

const runtimeEntry = {
    id: "playwright",
    name: "Playwright",
    category: "Browser",
    description: "Browser automation",
    transport: "stdio",
    url: null,
    command: "npx",
    args: ["@playwright/mcp@0.0.86"],
    runtime: { kind: "node", minVersion: "20" },
    browser: { kind: "system", channel: "chrome", download: false },
    installSizeBytes: 19_190_362,
    credential: { required: false, kind: "none", fields: [] },
    risk: "medium",
    sideEffect: "browser",
    defaultEnabled: true,
    toolAllowlist: ["browser_navigate"],
    homepage: null,
    license: "Apache-2.0",
    versionLabel: "0.0.86",
    availability: "runtime_required",
    notes: null,
};

const remoteEntry = {
    ...runtimeEntry,
    id: "context7",
    name: "Context7",
    category: "Docs",
    description: "Versioned documentation lookup",
    transport: "http",
    url: "https://mcp.context7.com/mcp",
    command: null,
    args: null,
    runtime: null,
    browser: null,
    installSizeBytes: null,
    toolAllowlist: ["resolve-library-id"],
    versionLabel: "remote",
    availability: "ready",
};

const catalog = {
    version: 1,
    updatedAt: "2026-12-01",
    entries: [runtimeEntry, remoteEntry],
    count: 2,
};

function mountView() {
    return mount(OnboardingView, {
        global: {
            stubs: {
                Sun: true,
                FirstRunAccount: { template: "<div data-testid='first-run' />" },
            },
        },
    });
}

async function settle() {
    await flushPromises();
    await flushPromises();
}

beforeEach(() => {
    authMock.register.mockReset();
    authMock.register.mockResolvedValue(true);
    authMock.retryFirstRunWorkspace.mockReset();
    authMock.retryFirstRunWorkspace.mockResolvedValue(true);
    authMock.adoptGuardSession.mockReset();
    authMock.error = null;
    authMock.errorDetail = null;
    authMock.lastError = null;
    authMock.isAdmin = true;
    authMock.isAuthenticated = false;
    authMock.workspace = null;
    authMock.workspaceSeedError = null;
    pushMock.mockReset();
    replaceMock.mockReset();
    pushMock.mockResolvedValue(undefined);
    replaceMock.mockResolvedValue(undefined);
    routeMock.query = {};
    setupProviderMock.mockReset();
    setupProviderMock.mockResolvedValue({ model: "deepseek-flash" });
    currentWorkspaceMock.mockReset();
    currentWorkspaceMock.mockResolvedValue({ id: "ws-default", name: "Default Workspace" });
    mockedRequest.mockReset();
    mockedRequest.mockImplementation(async (path: string, options?: unknown) => {
        if (path === "/instance/mcp/runtimes/node") return notInstalledRuntime as never;
        if (path === "/instance/mcp/runtimes/node/install") return installedRuntime as never;
        if (path === "/instance/mcp/catalog") return catalog as never;
        if (path.endsWith("/add")) {
            const body = JSON.parse(
                String((options as { body?: string } | undefined)?.body ?? "{}"),
            ) as { enabled?: boolean };
            return {
                server: { enabled: body.enabled === true },
                credentialRequired: false,
            } as never;
        }
        throw new Error(`unexpected request: ${path}`);
    });
});

async function openRecommendations() {
    routeMock.query = { providerSetup: "1" };
    const wrapper = mountView();
    await settle();
    await wrapper.find("#first-run-provider-key").setValue("sk-test");
    await wrapper.find("form").trigger("submit");
    await settle();
    await wrapper.find('[data-testid="onboarding-guide-open"]').trigger("click");
    await settle();
    await wrapper.find('[data-testid="onboarding-mcp-recommendations-toggle"]').trigger("click");
    await settle();
    return wrapper;
}

async function reachProviderSuccess() {
    routeMock.query = { providerSetup: "1" };
    const wrapper = mountView();
    await settle();
    await wrapper.find("#first-run-provider-key").setValue("sk-test");
    await wrapper.find("form").trigger("submit");
    await settle();
    return wrapper;
}

function requestsFor(path: string): number {
    return mockedRequest.mock.calls.filter(([candidate]) => candidate === path).length;
}

describe("OnboardingView validation", () => {
    it("布局标志只在 providerSetup 完成态出现，不改变首登表单语义", () => {
        const wrapper = mountView();
        expect(wrapper.get('[data-testid="onboarding-shell"]').classes()).toContain("max-w-md");
        expect(wrapper.find('[data-testid="onboarding-provider-body"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="onboarding-mcp-recommendations"]').exists()).toBe(false);
    });

    it("uses the existing onboarding shell for the first-run entry", () => {
        routeMock.query = { firstRun: "1" };
        const wrapper = mountView();
        expect(wrapper.find('[data-testid="first-run"]').exists()).toBe(true);
        expect(wrapper.find("#email").exists()).toBe(false);
    });
    it("uses a native email input", async () => {
        const wrapper = mountView();
        await settle();
        expect(wrapper.find("#email").attributes("type")).toBe("email");
        expect(wrapper.find("#email").attributes("inputmode")).toBe("email");
    });

    it("blocks an invalid email before any request and shows an inline alert", async () => {
        const wrapper = mountView();
        await settle();
        await wrapper.find("#email").setValue("not-an-email");
        await wrapper.find("form").trigger("submit");
        await settle();

        expect(authMock.register).not.toHaveBeenCalled();
        const alert = wrapper.find('[data-testid="onboarding-email-error"]');
        expect(alert.exists()).toBe(true);
        expect(alert.attributes("role")).toBe("alert");
        expect(alert.text()).toBe("onboarding.emailInvalid");
    });

    it("shows the required hint on an empty submit (button is clickable)", async () => {
        const wrapper = mountView();
        await settle();
        await wrapper.find("form").trigger("submit");
        await settle();

        expect(authMock.register).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="onboarding-email-error"]').text()).toBe(
            "onboarding.emailRequired",
        );
    });

    it("clears the email hint once valid and blocks submit until a password is present", async () => {
        const wrapper = mountView();
        await settle();
        await wrapper.find("#email").setValue("bad");
        await wrapper.find("form").trigger("submit");
        await settle();
        expect(wrapper.find('[data-testid="onboarding-email-error"]').exists()).toBe(true);

        await wrapper.find("#email").setValue("  a@test.com  ");
        await wrapper.find("#email").trigger("blur");
        await settle();
        expect(wrapper.find('[data-testid="onboarding-email-error"]').exists()).toBe(false);

        // The password is required (no local-mode exemption), so the
        // first submit surfaces the inline password error and registers nothing.
        await wrapper.find("form").trigger("submit");
        await settle();
        expect(authMock.register).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="onboarding-password-error"]').exists()).toBe(true);

        await wrapper.find("#password").setValue("s3cret-pass");
        await wrapper.find("form").trigger("submit");
        await settle();
        expect(authMock.register).toHaveBeenCalledWith({
            email: "a@test.com",
            password: "s3cret-pass",
            name: "",
        });
        expect(pushMock).toHaveBeenCalled();
    });

    it("lands a non-first-run registration in the default workspace", async () => {
        const wrapper = mountView();
        await settle();
        await wrapper.find("#email").setValue("new@test.com");
        await wrapper.find("#password").setValue("s3cret-pass");
        await wrapper.find("form").trigger("submit");
        await settle();

        expect(authMock.register).toHaveBeenCalled();
        expect(currentWorkspaceMock).toHaveBeenCalledTimes(1);
        expect(pushMock).toHaveBeenCalledWith("/workbench/ws-default");
    });

    it("localizes register failure + code, keeping the raw detail in the disclosure", async () => {
        authMock.register.mockResolvedValue(false);
        authMock.error = "该邮箱已注册，请直接登录或使用其他邮箱";
        authMock.lastError = { code: "EMAIL_TAKEN" };
        authMock.errorDetail = "Email already registered";
        const wrapper = mountView();
        await settle();

        await wrapper.find("#email").setValue("taken@test.com");
        await wrapper.find("#password").setValue("s3cret-pass");
        await wrapper.find("form").trigger("submit");
        await settle();

        const alert = wrapper.get('[data-testid="auth-error"]');
        expect(alert.get("p").text()).toContain("该邮箱已注册");
        expect(alert.get('[data-testid="auth-error-code"]').text()).toContain("EMAIL_TAKEN");
        expect(alert.get("p").text()).not.toContain("Email already registered");
        expect(alert.get('[data-testid="auth-error-detail"] pre').text()).toBe(
            "Email already registered",
        );
        expect(alert.text()).not.toMatch(/\b(workspace|auth|settings|chat)\./);
    });
});

describe("OnboardingView managed MCP runtime", () => {
    it("READY 后自动进入默认工作区的欢迎会话，不要求再点完成", async () => {
        const wrapper = await reachProviderSuccess();
        const main = wrapper.get("main");
        const shell = wrapper.get('[data-testid="onboarding-shell"]');
        const providerBody = wrapper.get('[data-testid="onboarding-provider-body"]');
        expect(pushMock).toHaveBeenCalledWith({
            path: "/workbench/ws-default",
            query: { newChat: "1" },
        });
        expect(wrapper.find('[data-testid="onboarding-provider-finish"]').exists()).toBe(false);
        expect(main.classes()).toContain("h-dvh");
        expect(main.classes()).toContain("overflow-hidden");
        expect(shell.classes()).toContain("h-full");
        expect(shell.classes()).toContain("max-w-6xl");
        expect(providerBody.classes()).toContain("grid-rows-[auto_minmax(0,1fr)]");
        expect(providerBody.classes()).toContain("lg:grid-cols-[minmax(0,1fr)_minmax(0,1.15fr)]");
        wrapper.unmount();
    });

    it("资源、推荐 MCP 与运行时只在按需引导抽屉里", async () => {
        const wrapper = await reachProviderSuccess();
        expect(wrapper.find('[data-testid="resource-readiness"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="onboarding-mcp-recommendations"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-confirm"]').exists()).toBe(false);

        await wrapper.find('[data-testid="onboarding-guide-open"]').trigger("click");
        await settle();
        expect(wrapper.find('[data-testid="onboarding-guide-drawer"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="resource-readiness"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="onboarding-mcp-recommendations"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("进入欢迎会话失败时给出可执行的重试，而不是静默停在 READY", async () => {
        currentWorkspaceMock.mockRejectedValue(new Error("WORKSPACE_NOT_FOUND"));
        const wrapper = await reachProviderSuccess();
        expect(wrapper.get('[data-testid="onboarding-provider-welcome-error"]').text()).toBe(
            "onboarding.providerWizardWorkspaceMissing",
        );
        expect(wrapper.find('[data-testid="onboarding-provider-finish"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="onboarding-provider-finish"]').text()).toBe(
            "onboarding.providerWizardRetryEnter",
        );
        wrapper.unmount();
    });

    it("凭据表单阶段保持紧凑单列，避免未完成时铺开成工作台", async () => {
        routeMock.query = { providerSetup: "1" };
        const wrapper = mountView();
        await settle();

        expect(wrapper.get('[data-testid="onboarding-shell"]').classes()).toContain("max-w-lg");
        expect(wrapper.get('[data-testid="onboarding-provider-body"]').classes()).toContain(
            "space-y-4",
        );
        wrapper.unmount();
    });
    it.each([
        ["1440", "lg:grid-cols-[minmax(0,1fr)_minmax(0,1.15fr)]"],
        ["1024", "lg:grid-cols-[minmax(0,1fr)_minmax(0,1.15fr)]"],
        ["390", "grid-rows-[auto_minmax(0,1fr)]"],
    ])("%s 布局类保留桌面双列与窄屏单列结构", async (_width, expectedClass) => {
        const wrapper = await reachProviderSuccess();
        expect(wrapper.get("main").classes()).toContain("px-4");
        expect(wrapper.get('[data-testid="onboarding-shell"]').classes()).toContain("w-full");
        expect(wrapper.get('[data-testid="onboarding-shell"]').classes()).toContain("max-w-6xl");
        expect(wrapper.get('[data-testid="onboarding-provider-body"]').classes()).toContain(
            expectedClass,
        );
        wrapper.unmount();
    });

    it("surfaces an Agent-binding failure as its own 智能体配置存在问题 copy", async () => {
        routeMock.query = { providerSetup: "1" };
        setupProviderMock.mockResolvedValue({
            connection: { providerId: "deepseek" },
            model: "deepseek-flash",
            models: ["deepseek-flash"],
            errorCode: "FIRST_RUN_AGENT_BINDING_FAILED",
        });
        const wrapper = mountView();
        await settle();
        await wrapper.find("#first-run-provider-key").setValue("sk-test");
        await wrapper.find("form").trigger("submit");
        await settle();

        expect(wrapper.text()).toContain("onboarding.providerWizardAgentBindingFailed");
        expect(wrapper.find("#first-run-provider-key").exists()).toBe(true);
        wrapper.unmount();
    });

    it("hides the Provider error code outside the collapsed administrator details", async () => {
        routeMock.query = { providerSetup: "1" };
        setupProviderMock.mockResolvedValue({ errorCode: "PROVIDER_KEY_REJECTED" });
        const wrapper = mountView();
        await settle();
        await wrapper.find("#first-run-provider-key").setValue("sk-test");
        await wrapper.find("form").trigger("submit");
        await settle();

        const alert = wrapper.get('[data-testid="onboarding-provider-error"]');
        expect(alert.text()).toBe("onboarding.providerWizardFailed");
        expect(alert.text()).not.toContain("PROVIDER_KEY_REJECTED");
        const diagnostic = wrapper.get('[data-testid="onboarding-provider-diagnostic"]');
        expect(diagnostic.attributes("open")).toBeUndefined();
        expect(diagnostic.text()).toContain("PROVIDER_KEY_REJECTED");
        wrapper.unmount();
    });

    it("does not render administrator diagnostics for a non-admin first-run user", async () => {
        authMock.isAdmin = false;
        routeMock.query = { providerSetup: "1" };
        setupProviderMock.mockResolvedValue({ errorCode: "PROVIDER_KEY_REJECTED" });
        const wrapper = mountView();
        await settle();
        await wrapper.find("#first-run-provider-key").setValue("sk-test");
        await wrapper.find("form").trigger("submit");
        await settle();

        expect(wrapper.find('[data-testid="onboarding-provider-diagnostic"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="onboarding-provider-error"]').text()).not.toContain(
            "PROVIDER_KEY_REJECTED",
        );
        wrapper.unmount();
    });

    it("安装期间显示服务端下载进度，并在完成后停止轮询", async () => {
        let finishInstall: (value: typeof installedRuntime) => void = () => {};
        const installResult = new Promise<typeof installedRuntime>((resolve) => {
            finishInstall = resolve;
        });
        const wrapper = await openRecommendations();
        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();
        mockedRequest.mockImplementation(async (path: string) => {
            if (path === "/instance/mcp/runtimes/node/install") return installResult as never;
            if (path === "/instance/mcp/runtimes/node") {
                return {
                    ...notInstalledRuntime,
                    state: "downloading",
                    downloadedBytes: 1024,
                } as never;
            }
            if (path.endsWith("/add")) return { server: {} } as never;
            throw new Error(`unexpected request: ${path}`);
        });
        vi.useFakeTimers();
        try {
            await wrapper
                .find('[data-testid="onboarding-mcp-runtime-confirm-install"]')
                .trigger("click");
            await vi.advanceTimersByTimeAsync(1000);
            await nextTick();
            const progress = wrapper.get(
                '[data-testid="onboarding-mcp-runtime-progress"] progress',
            );
            expect(progress.attributes("value")).toBe("1024");
            finishInstall(installedRuntime);
            await vi.advanceTimersByTimeAsync(0);
            const countAfterInstall = requestsFor("/instance/mcp/runtimes/node");
            await vi.advanceTimersByTimeAsync(3000);
            expect(requestsFor("/instance/mcp/runtimes/node")).toBe(countAfterInstall);
        } finally {
            wrapper.unmount();
            vi.useRealTimers();
        }
    });

    it("缺 Node 时先打开确认，不提前发起安装请求", async () => {
        const wrapper = await openRecommendations();

        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();

        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-confirm"]').exists()).toBe(true);
        expect(
            wrapper
                .get('[data-testid="onboarding-mcp-runtime-confirm"]')
                .attributes("data-dialog-width"),
        ).toBe("config");
        expect(wrapper.get('[data-testid="onboarding-mcp-runtime-body"]').classes()).toContain(
            "overflow-y-auto",
        );
        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-summary"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-consent"]').exists()).toBe(true);
        expect(wrapper.text()).not.toContain("installDir");
        expect(wrapper.text()).not.toContain(String.raw`C:\Users`);
        expect(wrapper.text()).not.toContain("NODE_RUNTIME_MISSING");
        expect(requestsFor("/instance/mcp/runtimes/node/install")).toBe(0);
        expect(wrapper.find('[data-testid="onboarding-mcp-manage-link"]').attributes("href")).toBe(
            "/resources/mcp",
        );
        wrapper.unmount();
    });

    it("取消运行时确认保持零下载、零添加", async () => {
        const wrapper = await openRecommendations();

        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();
        await wrapper.find('[data-testid="onboarding-mcp-runtime-cancel"]').trigger("click");
        await settle();

        expect(requestsFor("/instance/mcp/runtimes/node/install")).toBe(0);
        expect(
            mockedRequest.mock.calls.filter(([path]) => String(path).endsWith("/add")),
        ).toHaveLength(0);
        wrapper.unmount();
    });

    it("确认后安装 Node，并在原地添加所点 Playwright", async () => {
        const wrapper = await openRecommendations();

        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();
        await wrapper
            .find('[data-testid="onboarding-mcp-runtime-confirm-install"]')
            .trigger("click");
        await settle();
        await settle();

        expect(requestsFor("/instance/mcp/runtimes/node/install")).toBe(1);
        expect(requestsFor("/instance/mcp/catalog/playwright/add")).toBe(1);
        const addCall = mockedRequest.mock.calls.find(
            ([path]) => path === "/instance/mcp/catalog/playwright/add",
        );
        expect(JSON.parse(String(addCall?.[1]?.body))).toEqual({ enabled: true });
        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-success"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="instance-mcp-catalog-startup-summary"]').exists()).toBe(
            true,
        );
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-startup-summary"]').text(),
        ).toContain("startupVerified");
        expect(
            wrapper.find('[data-testid="instance-mcp-catalog-startup-summary"]').text(),
        ).toContain("startupEnabled");
        wrapper.unmount();
    });

    it("已装 Node 时直接添加 Playwright，不重复安装运行时", async () => {
        mockedRequest.mockImplementation(async (path: string) => {
            if (path === "/instance/mcp/runtimes/node") return installedRuntime as never;
            if (path === "/instance/mcp/catalog") return catalog as never;
            if (path === "/instance/mcp/catalog/playwright/add") {
                return { server: { enabled: true } } as never;
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = await openRecommendations();

        expect(
            wrapper
                .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
                .exists(),
        ).toBe(false);
        await wrapper.find('[data-testid="instance-mcp-catalog-add-playwright"]').trigger("click");
        await settle();
        await wrapper.find('[data-testid="instance-mcp-catalog-confirm-add"]').trigger("click");
        await settle();

        expect(requestsFor("/instance/mcp/runtimes/node/install")).toBe(0);
        expect(requestsFor("/instance/mcp/catalog/playwright/add")).toBe(1);
        wrapper.unmount();
    });

    it("确认安装时可以选择添加后保持停用", async () => {
        const wrapper = await openRecommendations();

        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();
        await wrapper.find('[data-testid="onboarding-mcp-runtime-enable"]').trigger("click");
        await settle();
        await wrapper
            .find('[data-testid="onboarding-mcp-runtime-confirm-install"]')
            .trigger("click");
        await settle();
        await settle();

        const addCall = mockedRequest.mock.calls.find(
            ([path]) => path === "/instance/mcp/catalog/playwright/add",
        );
        expect(JSON.parse(String(addCall?.[1]?.body))).toEqual({ enabled: false });
        wrapper.unmount();
    });

    it("远程 MCP 不等待 Node，确认后照常添加", async () => {
        const wrapper = await openRecommendations();

        await wrapper.find('[data-testid="instance-mcp-catalog-add-context7"]').trigger("click");
        await settle();
        await wrapper.find('[data-testid="instance-mcp-catalog-confirm-add"]').trigger("click");
        await settle();

        expect(requestsFor("/instance/mcp/catalog/context7/add")).toBe(1);
        expect(requestsFor("/instance/mcp/runtimes/node/install")).toBe(0);
        wrapper.unmount();
    });

    it("安装失败保留确认框并显示重试动作", async () => {
        mockedRequest.mockImplementation(async (path: string) => {
            if (path === "/instance/mcp/runtimes/node") return notInstalledRuntime as never;
            if (path === "/instance/mcp/catalog") return catalog as never;
            if (path === "/instance/mcp/runtimes/node/install") {
                throw new Error("network down");
            }
            throw new Error(`unexpected request: ${path}`);
        });
        const wrapper = await openRecommendations();

        await wrapper
            .find('[data-testid="instance-mcp-catalog-install-runtime-playwright"]')
            .trigger("click");
        await settle();
        await wrapper
            .find('[data-testid="onboarding-mcp-runtime-confirm-install"]')
            .trigger("click");
        await settle();

        expect(wrapper.find('[data-testid="onboarding-mcp-runtime-install-error"]').exists()).toBe(
            true,
        );
        const error = wrapper.get('[data-testid="onboarding-mcp-runtime-install-error"]');
        expect(error.get("p").text()).toBe("onboarding.providerWizardMcpRuntimeInstallFailed");
        expect(error.get("p").text()).not.toContain("network down");
        const diagnostic = error.get('[data-testid="onboarding-mcp-runtime-install-diagnostic"]');
        expect(diagnostic.attributes("open")).toBeUndefined();
        expect(diagnostic.text()).toContain("onboarding.diagnosticFallback");
        expect(diagnostic.text()).not.toContain("network down");
        const retry = wrapper.find('[data-testid="onboarding-mcp-runtime-confirm-install"]');
        expect(retry.text()).toContain("onboarding.providerWizardMcpRuntimeRetry");
        expect(retry.attributes("disabled")).toBeUndefined();
        wrapper.unmount();
    });
});
