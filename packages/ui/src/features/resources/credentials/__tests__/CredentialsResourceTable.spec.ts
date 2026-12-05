import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import CredentialsResourceTable from "../CredentialsResourceTable.vue";
import { i18n } from "../../../../i18n";

const apiMock = vi.hoisted(() => ({
    listCredentials: vi.fn<() => Promise<unknown>>(),
    getCredentialEvents: vi.fn<() => Promise<unknown>>(),
    getSelfPermissions: vi.fn<() => Promise<unknown>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = (await importOriginal()) as Record<string, unknown>;
    return { ...actual, api: apiMock };
});

vi.mock("../../../../services/instanceResources", () => ({
    listInstanceCredentials: vi.fn<() => Promise<unknown>>().mockResolvedValue({
        credentials: [],
        count: 0,
    }),
}));

vi.mock("../../../../services/providerConnectionService", () => ({
    listProviderConnections: vi.fn<() => Promise<unknown>>().mockResolvedValue({
        connections: [],
    }),
}));

function selfPermissions(atoms: string[]) {
    return {
        userId: "user-1",
        instanceCapabilities: [],
        instancePermissions: atoms.map((actionClass) => ({ actionClass, resource: "*" })),
        workspaces: [],
    };
}

let wrappers: ReturnType<typeof mount>[] = [];

async function mountTable(workspaceId?: string) {
    const wrapper = mount(CredentialsResourceTable, {
        props: workspaceId ? { workspaceId } : {},
        global: { plugins: [i18n] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.setItem("xihe-token", "test-token");
    sessionStorage.clear();
    vi.clearAllMocks();
    apiMock.listCredentials.mockResolvedValue({ credentials: [], count: 0 });
    apiMock.getCredentialEvents.mockResolvedValue({ events: [] });
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
});

describe("CredentialsResourceTable 空态（task-1953）", () => {
    it("有管理权限时显示唯一新建入口与下一步说明", async () => {
        const { api } = await import("../../../../composables/api");
        vi.mocked(api.getSelfPermissions).mockResolvedValue(
            selfPermissions(["credential_manage"]) as never,
        );
        const wrapper = await mountTable("ws-1");
        const empty = wrapper.get('[data-testid="credentials-empty"]');
        expect(empty.text()).toContain(i18n.global.t("credentials.empty"));
        expect(empty.get('[data-testid="credentials-empty-next-step"]').text()).toContain(
            i18n.global.t("credentials.createDesc"),
        );
        expect(wrapper.findAll('[data-testid="credentials-create-button"]')).toHaveLength(1);
    });

    it("无管理权限时只说明权限原因，不伪造新建入口", async () => {
        const { api } = await import("../../../../composables/api");
        vi.mocked(api.getSelfPermissions).mockResolvedValue(selfPermissions([]) as never);
        const wrapper = await mountTable("ws-1");
        expect(wrapper.find('[data-testid="credentials-manage-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="credentials-create-button"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="credentials-empty-next-step"]').exists()).toBe(false);
    });
});
