import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
const USER_ID = "11111111-1111-4111-8111-111111111111";

const READ = { actionClass: "action:read", resource: "*" };
const WRITE = { actionClass: "action:write", resource: "*" };

const apiMock = vi.hoisted(() => ({
    getWorkspaceMemberPermissionDefault: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    updateWorkspaceMemberPermissionDefault: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    clearWorkspaceMemberPermissionDefault: vi.fn<(...args: unknown[]) => Promise<void>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = (await importOriginal()) as Record<string, unknown>;
    return {
        ...actual,
        api: {
            ...(actual.api as Record<string, unknown>),
            ...apiMock,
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

async function mountDialog() {
    const { default: MemberPermissionDefaultsDialog } =
        await import("../MemberPermissionDefaultsDialog.vue");
    const wrapper = mount(MemberPermissionDefaultsDialog, {
        attachTo: document.body,
        props: {
            open: true,
            workspaceId: WORKSPACE_ID,
            principalKind: "HUMAN" as const,
            principalId: USER_ID,
            memberName: "owner",
            canManage: true,
        },
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    apiMock.getWorkspaceMemberPermissionDefault.mockResolvedValue({
        workspaceId: WORKSPACE_ID,
        principalKind: "HUMAN",
        principalId: USER_ID,
        basePermission: [READ, WRITE],
        workspaceDefault: [READ],
        sessionPermission: [READ],
        defaultConfigured: true,
    });
    apiMock.updateWorkspaceMemberPermissionDefault.mockResolvedValue({
        workspaceId: WORKSPACE_ID,
        principalKind: "HUMAN",
        principalId: USER_ID,
        basePermission: [READ, WRITE],
        workspaceDefault: [READ],
        sessionPermission: [READ],
        defaultConfigured: true,
    });
    apiMock.clearWorkspaceMemberPermissionDefault.mockResolvedValue(undefined);
});

afterEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
});

describe("MemberPermissionDefaultsDialog", () => {
    it("shows base, workspaceDefault and the resulting session permission together", async () => {
        const wrapper = await mountDialog();
        const dialog = document.body.querySelector(
            '[data-testid="member-permission-defaults-dialog"]',
        );
        expect(dialog).not.toBeNull();
        expect(dialog?.textContent).toContain("成员自身权限（base）");
        expect(dialog?.textContent).toContain("工作区默认值");
        expect(dialog?.textContent).toContain("新会话初始权限");
        expect(dialog?.textContent).toContain("不是运行时上限");
        expect(
            (
                wrapper.find('[data-testid="member-permission-default-enabled"]')
                    .element as HTMLInputElement
            ).checked,
        ).toBe(true);
        wrapper.unmount();
    });

    it("saves the selected subset and clears it when the default switch is off", async () => {
        const wrapper = await mountDialog();

        await wrapper.get('[data-testid="member-permission-defaults-save"]').trigger("click");
        await flushPromises();
        expect(apiMock.updateWorkspaceMemberPermissionDefault).toHaveBeenCalledWith(WORKSPACE_ID, {
            principalKind: "HUMAN",
            principalId: USER_ID,
            atoms: [READ],
        });

        vi.clearAllMocks();
        const second = await mountDialog();
        await second.get('[data-testid="member-permission-default-enabled"]').setValue(false);
        await second.get('[data-testid="member-permission-defaults-save"]').trigger("click");
        await flushPromises();
        expect(apiMock.clearWorkspaceMemberPermissionDefault).toHaveBeenCalledWith(
            WORKSPACE_ID,
            "HUMAN",
            USER_ID,
        );
        wrapper.unmount();
        second.unmount();
    });
});
