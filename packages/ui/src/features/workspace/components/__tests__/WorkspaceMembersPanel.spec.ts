import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { setSelectValue } from "../../../../test-utils/select";
import { i18n } from "../../../../i18n";

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";

const apiMock = vi.hoisted(() => ({
    addWorkspaceMember: vi.fn<(input: { username: string; role: string }) => Promise<unknown>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = (await importOriginal()) as Record<string, unknown>;
    return {
        ...actual,
        api: apiMock,
        // PLAN-0565: minimal ApiError stand-in carrying problem.code for mapping.
        ApiError: class MockApiError extends Error {
            problem: { code: string };
            constructor(code: string, message = code) {
                super(message);
                this.name = "MockApiError";
                this.problem = { code };
            }
        },
    };
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
        warning: vi.fn<(message?: unknown) => string | number>(),
        info: vi.fn<(message?: unknown) => string | number>(),
    },
}));

async function mountPanel(readonly = false) {
    const { default: WorkspaceMembersPanel } = await import("../WorkspaceMembersPanel.vue");
    const wrapper = mount(WorkspaceMembersPanel, {
        attachTo: document.body,
        props: { workspaceId: WORKSPACE_ID, readonly },
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    apiMock.addWorkspaceMember.mockResolvedValue({});
});

afterEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
});

describe("WorkspaceMembersPanel", () => {
    it("adds a member by username with the selected role and emits added", async () => {
        const wrapper = await mountPanel();
        await wrapper.find('[data-testid="ws-members-add-input"]').setValue("newmember");
        await setSelectValue(wrapper, '[data-testid="ws-members-add-role"]', "VIEWER");
        await wrapper.find('[data-testid="ws-members-add-btn"]').trigger("click");
        await flushPromises();

        expect(apiMock.addWorkspaceMember).toHaveBeenCalledWith(WORKSPACE_ID, {
            username: "newmember",
            role: "VIEWER",
        });
        expect(wrapper.emitted("added")).toHaveLength(1);
        expect(
            (wrapper.get('[data-testid="ws-members-add-input"]').element as HTMLInputElement).value,
        ).toBe("");
    });

    it("add-role combobox 有稳定可访问名称，且不随选中值漂移", async () => {
        // task-793：AX 首行曾为 `- combobox: 可编辑`（值当名字）；名字必须来自可见标题。
        // jsdom 没有 testing-library，这里按 aria-labelledby 解析出等价的可访问名称。
        const wrapper = await mountPanel();
        const trigger = wrapper.get('[data-testid="ws-members-add-role"]');
        expect(trigger.attributes("role")).toBe("combobox");

        const labelId = trigger.attributes("aria-labelledby");
        expect(labelId, "combobox 必须有 aria-labelledby").toBeTruthy();
        const label = wrapper.get(`#${labelId}`);
        expect(label.text()).toBe(i18n.global.t("workspace.membersAddTitle"));
        expect(label.text()).not.toBe("可编辑");
        expect(label.text()).not.toBe("只读");

        const before = label.text();
        await setSelectValue(wrapper, '[data-testid="ws-members-add-role"]', "VIEWER");
        expect(wrapper.get(`#${labelId}`).text()).toBe(before);
    });

    it("blocks a username outside the shared name rule before any request (v29)", async () => {
        // v23/v29：username 与主体名同规则。含前后空格不静默 trim，符号/数字开头同样拦在前端。
        const wrapper = await mountPanel();
        const input = wrapper.find('[data-testid="ws-members-add-input"]');
        const button = wrapper.find('[data-testid="ws-members-add-btn"]');
        const hint = () => wrapper.find('[data-testid="ws-members-add-username-error"]');

        await input.setValue(" bad name ");
        await flushPromises();
        expect(button.attributes("disabled")).toBeDefined();
        expect(hint().text()).toContain("名称前后不能有空格");

        await input.setValue("abc-def");
        await flushPromises();
        expect(button.attributes("disabled")).toBeDefined();
        expect(hint().text()).toContain("只能使用英文字母、中文汉字或数字");

        await input.setValue("a".repeat(33));
        await flushPromises();
        expect(button.attributes("disabled")).toBeDefined();
        expect(hint().text()).toContain("用户名最长 32 个字符");

        await input.setValue("王小明");
        await flushPromises();
        expect(hint().exists()).toBe(false);
        expect(button.attributes("disabled")).toBeUndefined();

        expect(apiMock.addWorkspaceMember).not.toHaveBeenCalled();
    });

    it("surfaces the ruling-6 copy for unknown usernames", async () => {
        const { ApiError } = await import("../../../../composables/api");
        apiMock.addWorkspaceMember.mockRejectedValue(new ApiError("USER_NOT_FOUND"));
        const wrapper = await mountPanel();
        await wrapper.find('[data-testid="ws-members-add-input"]').setValue("ghost");
        await wrapper.find('[data-testid="ws-members-add-btn"]').trigger("click");
        await flushPromises();

        expect(wrapper.text()).toContain("该用户不存在，请对方先注册");
        expect(wrapper.emitted("added")).toBeUndefined();
    });

    it("maps already-exists to localized copy", async () => {
        const { ApiError } = await import("../../../../composables/api");
        const wrapper = await mountPanel();

        apiMock.addWorkspaceMember.mockRejectedValue(new ApiError("MEMBER_ALREADY_EXISTS"));
        await wrapper.find('[data-testid="ws-members-add-input"]').setValue("owner");
        await wrapper.find('[data-testid="ws-members-add-btn"]').trigger("click");
        await flushPromises();
        expect(wrapper.text()).toContain("该用户已是工作区成员");
    });

    /**
     * BL-344 残留（首帧竞态）：`readonly` 三态。修前 `readonly` 是 boolean，首帧
     * `workspaceRole === undefined ⇒ canManageWorkspace=false ⇒ readonly=true` ⇒ 加人表单
     * **不渲染**，role 解析后才挂载 ⇒ host E2E 的 `fill()` 落在随后被替换的节点上（detached）。
     */
    it("三态：readonly 未解析（undefined）时加人表单可见但控件禁用", async () => {
        const wrapper = await mountPanel();
        await wrapper.setProps({ readonly: undefined });

        const form = wrapper.get('[data-testid="ws-members-add"]');
        expect(form.exists(), "readonly 未知时表单必须已挂载（修前首帧不渲染）").toBe(true);
        expect(form.classes(), "未知 ≠ 只读：容器可见").not.toContain("hidden");
        const input = wrapper.get('[data-testid="ws-members-add-input"]');
        expect((input.element as HTMLInputElement).disabled, "未知态按不可用渲染").toBe(true);
        expect(
            (wrapper.get('[data-testid="ws-members-add-btn"]').element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
        wrapper.unmount();
    });

    it("三态：确定只读时表单仍挂载但视觉隐藏（hidden 类，不卸载）", async () => {
        const wrapper = await mountPanel(true);

        const form = wrapper.get('[data-testid="ws-members-add"]');
        expect(form.exists(), "确定只读时也不卸载，避免节点被替换").toBe(true);
        expect(form.classes(), "只读 ⇒ 视觉隐藏（hidden 类），不是 v-if").toContain("hidden");
        expect(
            (wrapper.get('[data-testid="ws-members-add-input"]').element as HTMLInputElement)
                .disabled,
        ).toBe(true);
        wrapper.unmount();
    });

    it("切换工作区后加人表单节点 identity 与已填草稿都保持不变", async () => {
        const wrapper = await mountPanel();
        const inputBefore = wrapper.get('[data-testid="ws-members-add-input"]')
            .element as HTMLInputElement;
        await wrapper.get('[data-testid="ws-members-add-input"]').setValue("membereditor");
        expect(inputBefore.value).toBe("membereditor");

        await wrapper.setProps({ workspaceId: "77777777-7777-4777-8777-777777777777" });
        await flushPromises();

        const inputAfter = wrapper.get('[data-testid="ws-members-add-input"]')
            .element as HTMLInputElement;
        expect(inputAfter, "刷新后 input 必须是同一个 DOM 节点（不被销毁重建）").toBe(inputBefore);
        expect(inputAfter.value, "刷新后草稿不能被清空").toBe("membereditor");
        wrapper.unmount();
    });
});

// task-1026 F25：用户名输入此前只有 placeholder ⇒ AX 树里是「无名输入框」。
describe("WorkspaceMembersPanel add-member accessible name (task-1026 F25)", () => {
    it("用户名输入有独立可访问名称，且不与角色下拉共用 label", async () => {
        const wrapper = await mountPanel();
        const input = wrapper.get('[data-testid="ws-members-add-input"]');
        const role = wrapper.get('[data-testid="ws-members-add-role"]');

        const inputLabelId = input.attributes("aria-labelledby");
        expect(inputLabelId, "用户名输入必须有 aria-labelledby").toBeTruthy();
        expect(inputLabelId).not.toBe(role.attributes("aria-labelledby"));

        const label = wrapper.get(`#${inputLabelId}`);
        expect(label.text().trim().length).toBeGreaterThan(0);
        expect(label.text()).toBe(i18n.global.t("workspace.membersAddUsernameLabel"));
        wrapper.unmount();
    });

    it("空输入时提交禁用，并给出可见原因（不是只有 disabled 态）", async () => {
        const wrapper = await mountPanel();
        const input = wrapper.get('[data-testid="ws-members-add-input"]');
        const button = wrapper.get('[data-testid="ws-members-add-btn"]');

        expect(button.attributes("disabled")).toBeDefined();
        const hint = wrapper.get('[data-testid="ws-members-add-empty-hint"]');
        expect(hint.text()).toBe(i18n.global.t("workspace.membersAddEmptyHint"));

        await input.setValue("newmember");
        await flushPromises();
        expect(
            wrapper.find('[data-testid="ws-members-add-empty-hint"]').exists(),
            "填入用户名后空输入原因应消失",
        ).toBe(false);
        wrapper.unmount();
    });

    it("390px 加人表单两行排布，桌面端恢复三段横排", async () => {
        const wrapper = await mountPanel();
        const form = wrapper.get('[data-testid="ws-members-add"]');
        const grid = form.find(String.raw`div.grid`);

        expect(grid.classes()).toContain("min-w-0");
        expect(grid.classes()).toContain("grid-cols-[minmax(0,1fr)_auto]");
        expect(grid.classes()).toContain("sm:grid-cols-[minmax(0,1fr)_auto_auto]");
        expect(wrapper.get('[data-testid="ws-members-add-btn"]').classes()).toContain(
            "col-start-2",
        );
        // 列/行定位必须落在 grid 的直接子项上；trigger 在它里面、不是 grid item。
        expect(wrapper.get('[data-testid="ws-members-add-role-slot"]').classes()).toContain(
            "row-start-2",
        );
        expect(wrapper.get('[data-testid="ws-members-add-role"]').classes()).toContain("w-full");
        expect(wrapper.get('[data-testid="ws-members-add-role"]').classes()).toContain("sm:w-auto");
        expect(wrapper.get('[data-testid="ws-members-add-btn"]').classes()).toContain("w-full");
        expect(wrapper.get('[data-testid="ws-members-add-btn"]').classes()).toContain("sm:w-auto");
        wrapper.unmount();
    });
});
