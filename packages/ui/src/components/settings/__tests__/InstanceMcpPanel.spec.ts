import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent } from "vue";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
    listInstanceCredentials,
    listInstanceMcpServers,
    type InstanceMcpServer,
} from "../../../services/instanceResources";
import { i18n } from "../../../i18n";
import SettingsLayerHeader from "../SettingsLayerHeader.vue";
import InstanceMcpPanel from "../InstanceMcpPanel.vue";
import type * as instanceResourcesModule from "../../../services/instanceResources";

const RouterLinkStub = defineComponent({
    props: ["to"],
    template: '<a :href="to" v-bind="$attrs"><slot /></a>',
});

/**
 * task-165：实例层「MCP 注册表」面板。判据同凭据面板 —— 真列表 / 403 卡片 / 空态出口。
 *
 * <p>多锁一条：凭据下拉**只列实例凭据**（D-1006 B5「只可引用实例凭据」）——
 * 它取的是 `listInstanceCredentials()`，不是个人凭据端点。</p>
 */
/**
 * task-1494：实例 MCP 注册表五个端点（含读面）统一要求 `cap:instance:admin`。
 * 替身故意保留可分离的 `isAdmin`，用来钉「面板读的是能力位访问器，不是 isAdmin 字面量」。
 */
const authState = vi.hoisted(() => ({
    isAdmin: true,
    hasInstanceAdminCapability: true,
    isAuthenticated: true,
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => authState,
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

vi.mock("../../../services/instanceResources", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceResourcesModule>();
    return {
        ...actual,
        listInstanceMcpServers: vi.fn<typeof actual.listInstanceMcpServers>(),
        createInstanceMcpServer: vi.fn<typeof actual.createInstanceMcpServer>(),
        deleteInstanceMcpServer: vi.fn<typeof actual.deleteInstanceMcpServer>(),
        listInstanceCredentials: vi.fn<typeof actual.listInstanceCredentials>(),
    };
});

const mockedList = vi.mocked(listInstanceMcpServers);
const mockedCredentials = vi.mocked(listInstanceCredentials);

function server(id: string, name: string): InstanceMcpServer {
    return {
        id,
        name,
        transport: "http",
        url: "https://mcp.internal.example.com/docs",
        command: null,
        args: null,
        cwd: null,
        enabled: true,
        toolAllowlist: null,
        credentialId: null,
        credentialScope: "instance",
        packageId: null,
        packageVersion: null,
        catalogId: null,
        createdAt: "2026-10-30T01:10:00Z",
        updatedAt: "2026-10-30T01:10:00Z",
        states: {
            name: "value",
            transport: "value",
            url: "value",
            command: "absent",
            args: "absent",
            enabled: "value",
            toolAllowlist: "absent",
            credentialId: "empty",
            credentialScope: "value",
            packageId: "absent",
            catalogId: "absent",
            createdAt: "value",
        },
    };
}

function mountPanel() {
    return mount(InstanceMcpPanel, {
        global: { plugins: [i18n], stubs: { "router-link": RouterLinkStub } },
        attachTo: document.body,
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    authState.isAdmin = true;
    authState.hasInstanceAdminCapability = true;
    authState.isAuthenticated = true;
    mockedList.mockResolvedValue({ servers: [], count: 0 });
    mockedCredentials.mockResolvedValue({ credentials: [], count: 0 });
});

describe("InstanceMcpPanel", () => {
    it("管理员：列出实例级 MCP 服务（名称/传输/地址）", async () => {
        mockedList.mockResolvedValue({ servers: [server("mcp-1", "internal-docs")], count: 1 });
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-table"]').exists()).toBe(true);
        const row = wrapper.find('[data-testid="instance-mcp-row-mcp-1"]');
        expect(row.exists()).toBe(true);
        expect(row.text()).toContain("internal-docs");
        const detail = row.get('[data-testid="instance-mcp-detail-mcp-1"]');
        expect(detail.attributes("href")).toBe("/resources/mcp/mcp-1?layer=INSTANCE");
        expect(detail.attributes("title")).toContain("internal-docs");
        // task-165 五维自审 P2：传输方式按语义显示（wire 的 "http" → 展示 "HTTP"），不再直出小写字面量。
        expect(row.text()).toContain("HTTP");
        expect(wrapper.text()).toContain("1 个服务");
        // 表单的凭据候选来自**实例**凭据端点。
        expect(mockedCredentials).toHaveBeenCalledTimes(1);

        wrapper.unmount();
    });

    it("bound credentials expose the existing credential detail route", async () => {
        const bound = { ...server("mcp-1", "internal-docs"), credentialId: "cred-1" };
        mockedList.mockResolvedValue({ servers: [bound], count: 1 });
        mockedCredentials.mockResolvedValue({
            credentials: [
                {
                    id: "cred-1",
                    label: "Deploy token",
                    kind: "token",
                    deliveryTier: "lease",
                    status: "active",
                    fingerprint: "fp",
                    revision: 1,
                    referenceCount: 0,
                    createdAt: "2026-10-30T01:10:00Z",
                    replacedAt: null,
                    states: {
                        label: "value",
                        kind: "value",
                        deliveryTier: "value",
                        status: "value",
                        fingerprint: "value",
                        revision: "value",
                        references: "value",
                        createdAt: "value",
                        replacedAt: "value",
                    },
                },
            ],
            count: 1,
        });
        const wrapper = mountPanel();
        await flushPromises();

        const detail = wrapper.get('[data-testid="instance-mcp-credential-detail-mcp-1"]');
        expect(detail.attributes("href")).toBe("/resources/credentials/cred-1?layer=INSTANCE");
        expect(detail.attributes("title")).toContain("Deploy token");

        wrapper.unmount();
    });

    it("空列表：空态有出口（可点注册）", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-empty"]').exists()).toBe(true);
        await wrapper.find('[data-testid="instance-mcp-empty-create"]').trigger("click");
        expect(wrapper.find('[data-testid="instance-mcp-form-dialog"]').exists()).toBe(true);

        wrapper.unmount();
    });

    it("非实例管理员：不取数、不渲染管理面，只显示能力位提示", async () => {
        authState.hasInstanceAdminCapability = false;
        mockedList.mockResolvedValue({ servers: [server("mcp-1", "internal-docs")], count: 1 });
        const wrapper = mountPanel();
        await flushPromises();

        // 读面同受 cap:instance:admin 保护 ⇒ 非管理员不请求、不渲染注册表。
        expect(mockedList).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="instance-mcp-row-mcp-1"]').exists()).toBe(false);
        // 写入口全部消失（新建 / 行内删除）。
        expect(wrapper.find('[data-testid="instance-mcp-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="instance-mcp-delete-mcp-1"]').exists()).toBe(false);
        const notice = wrapper.find('[data-testid="instance-mcp-admin-only"]');
        expect(notice.exists()).toBe(true);
        // task-26（P1 修复）：原断言是 toContain("instance:admin") —— 它把**wire 标识**当成了
        // 判据，于是 task-18/22 把文案改成用户语言后它红了。判据要的是「点名了哪个能力」，
        // 不是「印出了内部标识」⇒ 改成用户语言正断言 + 两条负断言（旧断言位不删，改成反例）。
        expect(notice.text()).toContain("实例管理员");
        expect(notice.text()).not.toContain("cap:");
        expect(notice.text()).not.toContain("instance:admin");
        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(false);
        // 凭据候选只服务写面 ⇒ 非管理员不取（否则只会拿到 403，是无谓请求）。
        expect(mockedCredentials).not.toHaveBeenCalled();

        wrapper.unmount();
    });

    it("非实例管理员 + 空注册表：只给能力位提示，不摆空态出口", async () => {
        authState.hasInstanceAdminCapability = false;
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-admin-only"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="instance-mcp-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="instance-mcp-empty-create"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("写面判据读能力位访问器，不读 isAdmin 字面量（两者同源但纪律不同）", async () => {
        // 故意让两个信号不一致：若面板仍读 isAdmin，本条必红。
        authState.isAdmin = true;
        authState.hasInstanceAdminCapability = false;
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="instance-mcp-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="instance-mcp-admin-only"]').exists()).toBe(true);
        expect(mockedList).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("未认证：不取数、不渲染主体（fail-closed，不静默空列表）", async () => {
        authState.isAuthenticated = false;
        const wrapper = mountPanel();
        await flushPromises();

        expect(mockedList).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="instance-mcp-table"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="instance-mcp-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });
    it("标题层级不跳级：页面标题序列是 h1 → h2 → h3", async () => {
        const Host = defineComponent({
            components: { SettingsLayerHeader, InstanceMcpPanel },
            template: `<div>
                <SettingsLayerHeader layer="instance" domain="MCP 服务器" />
                <InstanceMcpPanel />
            </div>`,
        });
        const wrapper = mount(Host, {
            global: { plugins: [i18n], stubs: { RouterLink: true } },
            attachTo: document.body,
        });
        await flushPromises();
        const tags = Array.from(wrapper.element.querySelectorAll("h1,h2,h3,h4")).map(
            (node) => node.tagName,
        );
        expect(tags).toEqual(["H1", "H2", "H3"]);
        wrapper.unmount();
    });
});
