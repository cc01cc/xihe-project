import { config, mount, flushPromises } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import RegisterView from "../RegisterView.vue";
import { i18n } from "../../../i18n";

const { authMock, pushMock, currentWorkspaceMock } = vi.hoisted(() => ({
    authMock: {
        register:
            vi.fn<
                (input: {
                    email: string;
                    password: string;
                    name: string;
                    username?: string;
                }) => Promise<boolean>
            >(),
        error: null as string | null,
        lastError: null as { code: string; retryAfterSeconds?: number } | null,
        workspace: null as { id: string } | null,
    },
    pushMock: vi.fn<(location: unknown) => Promise<unknown>>(),
    currentWorkspaceMock: vi.fn<() => Promise<{ id: string; name: string }>>(),
}));

vi.mock("../../../stores/auth", () => ({ useAuthStore: () => authMock }));
vi.mock("../../../composables/api", () => ({
    api: { getCurrentWorkspace: currentWorkspaceMock },
}));
vi.mock("vue-router", () => ({
    useRouter: () => ({ push: pushMock }),
}));
// 夹具用**真实 locale**（注入 `../../../i18n` 的 i18n 实例）：旧写法把 `t` 替成
// 「原样回显键名」，渲染结果里出现裸键，断言又拿键名当文案比对。
(config.global.plugins ??= []).push(i18n);

function mountView() {
    return mount(RegisterView, {
        global: {
            stubs: {
                RouterLink: { template: "<a><slot /></a>" },
                Sun: true,
            },
        },
    });
}

async function fillAndSubmit(wrapper: ReturnType<typeof mountView>) {
    await wrapper.find("#email").setValue("a@test.com");
    await wrapper.find("#password").setValue("pw-12345678");
    await wrapper.find("#confirmPassword").setValue("pw-12345678");
    await wrapper.find("form").trigger("submit");
}

beforeEach(() => {
    authMock.register.mockReset();
    authMock.error = null;
    authMock.lastError = null;
    authMock.workspace = null;
    pushMock.mockReset();
    pushMock.mockResolvedValue(undefined);
    currentWorkspaceMock.mockReset();
    currentWorkspaceMock.mockResolvedValue({ id: "ws-default", name: "Default Workspace" });
});

describe("RegisterView submission lock", () => {
    it("ignores a second submit while navigation is pending", async () => {
        authMock.register.mockResolvedValue(true);
        let resolvePush: (value: unknown) => void = () => {};
        pushMock.mockReturnValue(
            new Promise((resolve) => {
                resolvePush = resolve;
            }),
        );
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await wrapper.find("form").trigger("submit");

        expect(authMock.register).toHaveBeenCalledTimes(1);
        expect(wrapper.find("form").attributes("aria-busy")).toBe("true");
        expect(wrapper.find("#email").attributes("disabled")).toBeDefined();
        expect(wrapper.find('button[type="submit"]').text()).toBe("正在进入工作区…");
        resolvePush(undefined);
        await flushPromises();
    });

    it("restores the form when navigation fails", async () => {
        authMock.register.mockResolvedValue(true);
        pushMock.mockRejectedValue(new Error("navigation rejected"));
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(wrapper.text()).toContain("无法进入工作区，请重试");
        expect(wrapper.find('button[type="submit"]').attributes("disabled")).toBeUndefined();
    });

    it("shows the localized retry copy for a 429", async () => {
        authMock.register.mockResolvedValue(false);
        authMock.error = "Too many login attempts; retry later";
        authMock.lastError = { code: "AUTH_RATE_LIMITED", retryAfterSeconds: 9 };
        const wrapper = mountView();

        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(wrapper.text()).toContain("9 秒后再试");
        expect(wrapper.text()).toContain("9");
    });

    it("lands in the default workspace instead of the empty picker", async () => {
        authMock.register.mockResolvedValue(true);
        const wrapper = mountView();
        await fillAndSubmit(wrapper);
        await flushPromises();

        expect(currentWorkspaceMock).toHaveBeenCalledTimes(1);
        expect(pushMock).toHaveBeenCalledWith("/workbench/ws-default");
    });
});

// 2026-11-04 用户裁定：用户名规则（字母/中文汉字/数字、不得数字开头、不含空格、≤32 位）必须在**前端**拦住，
// 否则用户填完提交才被 CP 以 400 USERNAME_INVALID 打回（且 detail 是英文）。
describe("RegisterView username validation", () => {
    async function fillWithUsername(wrapper: ReturnType<typeof mountView>, username: string) {
        await wrapper.find("#email").setValue("a@test.com");
        await wrapper.find("#username").setValue(username);
        await wrapper.find("#password").setValue("pw-12345678");
        await wrapper.find("#confirmPassword").setValue("pw-12345678");
        await wrapper.find("form").trigger("submit");
        await flushPromises();
    }

    it.each([
        "Headed Second",
        "1abc",
        "ab-c",
        "abc-def",
        " abc ",
        "abc ",
        "a".repeat(33),
        "ab_c",
        "1王小明",
    ])("blocks %s before any request and shows the rule hint", async (username) => {
        authMock.register.mockResolvedValue(true);
        const wrapper = mountView();
        await fillWithUsername(wrapper, username);

        expect(authMock.register, "invalid username must not reach the CP").not.toHaveBeenCalled();
        expect(wrapper.text()).toContain("用户名只能使用英文字母、中文汉字或数字");
    });

    it.each(["王小明", "HeadedSecond", "abc123"])(
        "accepts %s under the 2026-11-04 naming rule",
        async (username) => {
            authMock.register.mockResolvedValue(true);
            pushMock.mockResolvedValue(undefined);
            const wrapper = mountView();
            await fillWithUsername(wrapper, username);

            expect(authMock.register).toHaveBeenCalledWith({
                email: "a@test.com",
                password: "pw-12345678",
                name: "a",
                username,
            });
        },
    );

    it("submits a valid username unchanged", async () => {
        authMock.register.mockResolvedValue(true);
        pushMock.mockResolvedValue(undefined);
        const wrapper = mountView();
        await fillWithUsername(wrapper, "headed_second");

        // 下划线也不合法（规则只允许小写字母/数字）—— 这条断言同时固定了"合法集"的边界。
        expect(authMock.register).not.toHaveBeenCalled();

        await wrapper.find("#username").setValue("headedsecond");
        await wrapper.find("form").trigger("submit");
        await flushPromises();
        expect(authMock.register).toHaveBeenCalledTimes(1);
        expect(authMock.register.mock.calls[0]?.[0]?.username).toBe("headedsecond");
    });
});
