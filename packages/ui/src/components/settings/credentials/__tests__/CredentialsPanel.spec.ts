import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { setActivePinia, createPinia } from "pinia";
import CredentialsPanel from "../CredentialsPanel.vue";
import { api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import type { CredentialSummary } from "../../../../types";

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listCredentials: vi.fn<typeof apiModule.api.listCredentials>(),
            createCredential: vi.fn<typeof apiModule.api.createCredential>(),
            replaceCredential: vi.fn<typeof apiModule.api.replaceCredential>(),
            deleteCredential: vi.fn<typeof apiModule.api.deleteCredential>(),
            getCredentialReferences: vi.fn<typeof apiModule.api.getCredentialReferences>(),
            listWorkspaces: vi.fn<typeof apiModule.api.listWorkspaces>(),
            getSelfPermissions: vi.fn<typeof apiModule.api.getSelfPermissions>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);

/** PLAN-0752 T4.4：写操作按 atom 门控；默认给「已授予」，各用例按需收回。 */
function selfPermissions(atoms: string[]) {
    return {
        userId: "user-1",
        instanceCapabilities: [] as string[],
        instancePermissions: atoms.map((actionClass) => ({ actionClass, resource: "*" })),
        workspaces: [],
    };
}

function credential(overrides: Partial<CredentialSummary> = {}): CredentialSummary {
    return {
        id: "11111111-2222-3333-4444-555555555555",
        label: "OpenAI key",
        kind: "token",
        deliveryTier: "lease",
        ownerType: "USER",
        ownerId: "user-1",
        status: "active",
        fingerprint: "abcdef0123456789abcdef0123456789",
        revision: 2,
        createdAt: "2026-10-13T00:00:00Z",
        replacedAt: null,
        referenceCount: 1,
        ...overrides,
    };
}

let wrappers: VueWrapper[] = [];

async function mountPanel(props: Record<string, unknown> = {}): Promise<VueWrapper> {
    const wrapper = mount(CredentialsPanel, {
        attachTo: document.body,
        props,
        global: { plugins: [i18n] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

function bodyEl<T extends Element>(selector: string): T | null {
    return document.body.querySelector(selector) as T | null;
}

/** task-239：工作区层上下文来自 `lib/workspaceContext.ts` 的 sessionStorage 键（唯一 SSOT）。 */
const WORKSPACE_ID = "ws-1";

function seedWorkspaceContext(id: string = WORKSPACE_ID) {
    sessionStorage.setItem("xihe-workspace", JSON.stringify({ id }));
}

async function clickBody(selector: string) {
    const el = bodyEl<HTMLElement>(selector);
    expect(el).toBeTruthy();
    el!.click();
    await nextTick();
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    // task-239：层上下文逐 tab 存在 sessionStorage —— 每个用例都从「没有上下文」起步，
    // 需要工作区的用例显式 seed。
    sessionStorage.removeItem("xihe-workspace");
    // auth store 的 token 取自 localStorage；没有 token 时 ensureSelfPermissions() 直接 fail-closed。
    localStorage.setItem("xihe-token", "test-token");
    setActivePinia(createPinia());
    // 默认：这台开发机的账号被授予凭据管理（V87:145 给默认角色的 credential_manage@credential:*）。
    mockedApi.getSelfPermissions.mockResolvedValue(
        selfPermissions(["credential_manage", "credential_reveal"]) as never,
    );
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
});

describe("CredentialsPanel (PLAN-0498 T1.1/T1.3)", () => {
    it("renders sanitized list metadata without any plaintext", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential()],
            count: 1,
        });

        const wrapper = await mountPanel();
        const html = wrapper.html();
        expect(wrapper.text()).toContain("OpenAI key");
        expect(wrapper.text()).toContain("abcdef01234");
        expect(wrapper.text()).not.toContain("abcdef0123456789abcdef0123456789");
        expect(html).not.toContain("sk-test-value");
        expect(bodyEl('[data-testid="credentials-empty"]')).toBeNull();
    });

    it("shows the empty state when the owner has no credentials", async () => {
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });

        const wrapper = await mountPanel();
        expect(bodyEl('[data-testid="credentials-empty"]')?.textContent).toContain("暂无凭据");
        expect(bodyEl('[data-testid="credentials-empty-next-step"]')?.textContent).toContain(
            i18n.global.t("credentials.createDesc"),
        );
        expect(wrapper.find('[data-testid="credentials-create-button"]').exists()).toBe(true);
    });

    it("localizes a failed load and reissues the request from the error surface (task-189)", async () => {
        mockedApi.listCredentials.mockRejectedValue(new Error("API error 404"));

        const wrapper = await mountPanel();
        const errorBox = wrapper.get('[data-testid="credentials-error"]');
        // 原始 message 不得直渲；统一错误面给本地化文案 + 重试出口。
        expect(errorBox.text()).toContain(i18n.global.t("credentials.loadFailed"));
        expect(errorBox.text()).not.toContain("API error 404");
        expect(wrapper.find('[data-testid="settings-error-panel"]').exists()).toBe(true);

        const before = mockedApi.listCredentials.mock.calls.length;
        await wrapper.get('[data-testid="settings-error-retry"]').trigger("click");
        await flushPromises();
        // 重试必须真的重发（不是只换文案）。
        expect(mockedApi.listCredentials.mock.calls.length).toBeGreaterThan(before);
        const { toast } = await import("vue-sonner");
        expect(toast.error).toHaveBeenCalledWith(i18n.global.t("credentials.refreshFailed"));
    });

    it("opens the detail dialog from a row and shows the delete reference report", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential()],
            count: 1,
        });
        mockedApi.getCredentialReferences.mockResolvedValue({
            references: [
                {
                    source: "grant",
                    subjectType: "agent_principal",
                    subjectId: "principal-1",
                    actionClass: "credential_use",
                    resource: "credential:11111111-2222-3333-4444-555555555555",
                },
            ],
        });

        await mountPanel();
        await clickBody('[data-testid="credentials-row-11111111-2222-3333-4444-555555555555"]');
        await flushPromises();
        expect(bodyEl('[data-testid="credentials-detail-dialog"]')).toBeTruthy();

        await clickBody('[data-testid="credentials-detail-delete"]');
        await flushPromises();
        const refs = bodyEl('[data-testid="credentials-delete-references"]');
        expect(refs?.textContent).toContain("principal-1");
    });

    it("deletes after confirmation and refreshes the list", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential()],
            count: 1,
        });
        mockedApi.getCredentialReferences.mockResolvedValue({ references: [] });
        mockedApi.deleteCredential.mockResolvedValue({
            id: "11111111-2222-3333-4444-555555555555",
            deleted: true,
            references: [],
        });

        await mountPanel();
        await clickBody('[data-testid="credentials-row-11111111-2222-3333-4444-555555555555"]');
        await flushPromises();
        await clickBody('[data-testid="credentials-detail-delete"]');
        await flushPromises();
        expect(bodyEl('[data-testid="credentials-delete-no-refs"]')).toBeTruthy();

        await clickBody('[data-testid="credentials-delete-submit"]');
        await flushPromises();

        expect(mockedApi.deleteCredential).toHaveBeenCalledWith(
            "11111111-2222-3333-4444-555555555555",
        );
        expect(mockedApi.listCredentials.mock.calls.length).toBeGreaterThanOrEqual(2);
    });

    it("shows the reveal entry only for reveal-tier credentials", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential({ deliveryTier: "reveal" })],
            count: 1,
        });

        await mountPanel();
        await clickBody('[data-testid="credentials-row-11111111-2222-3333-4444-555555555555"]');
        await flushPromises();
        expect(bodyEl('[data-testid="credentials-detail-reveal"]')).toBeTruthy();

        await clickBody('[data-testid="credentials-detail-reveal"]');
        await flushPromises();
        expect(bodyEl('[data-testid="credentials-reveal-dialog"]')).toBeTruthy();
        expect(bodyEl('[data-testid="credentials-reveal-password"]')).toBeTruthy();
    });

    // PLAN-0752 T4.4：有 atom ⇒ 出「新建」按钮（正常路径）；没 atom ⇒ 403 说明 + **无按钮**，
    // 但列表照旧加载（列表在 CP 侧没有 atom，整页 403 会骗人）。
    it("shows the create entry when credential_manage is granted", async () => {
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });

        await mountPanel();
        await flushPromises();

        expect(bodyEl('[data-testid="credentials-create-button"]')).toBeTruthy();
        expect(bodyEl('[data-testid="settings-atom-denied"]')).toBeNull();
    });

    it("replaces the create entry with a 403 explanation when credential_manage is missing", async () => {
        mockedApi.getSelfPermissions.mockResolvedValue(selfPermissions([]) as never);
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });

        await mountPanel();
        await flushPromises();

        expect(bodyEl('[data-testid="credentials-create-button"]')).toBeNull();
        const denied = bodyEl<HTMLElement>('[data-testid="settings-atom-denied"]');
        expect(denied?.textContent).toContain("credential_manage");
        // PLAN-0772 M2 / Lead 裁定 a：**先判权限再判错误** —— 没有 atom 时连列表请求都不发，
        // 页面上也就不会同时出现「权限不足」卡片与「无法加载凭据列表」错误条（一件事说两遍）。
        expect(mockedApi.listCredentials).not.toHaveBeenCalled();
        expect(bodyEl('[data-testid="credentials-error"]')).toBeNull();
        expect(mockedApi.createCredential).not.toHaveBeenCalled();
    });

    // PLAN-0752 T4.2：工作区层把同一份面板限定到 owner_type=WORKSPACE（凭据只有 USER/WORKSPACE
    // 两档，实例层没有承载 ⇒ 外层左栏走缺口说明，不进这个面板）。
    //
    // task-239（治本 task-237 真栈证实的 P1）：WORKSPACE 层**必须同时带**
    // `ownerType=WORKSPACE` 与 `ownerId=<workspaceId>`。**这条断言此前写的是
    // `{ ownerType: "WORKSPACE" }`（只传 ownerType）——那正是真栈返回 403 的那次请求**
    // （D-1034：绿在错误期望上 = 把 bug 固化），所以必须把期望改对，而不是"改代码迁就测试"。
    it("scopes the list and the create flow to WORKSPACE when mounted for the workspace layer", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential({ ownerType: "WORKSPACE", ownerId: "ws-1", label: "ws key" })],
            count: 1,
        });
        seedWorkspaceContext();

        const wrapper = await mountPanel({ ownerType: "WORKSPACE" });

        expect(mockedApi.listCredentials).toHaveBeenCalledWith({
            ownerType: "WORKSPACE",
            ownerId: WORKSPACE_ID,
        });
        // task-509（Lead 2026-11-14 裁 ①）：这一句在凭据页**用户可见**，不能把库里的归属列名
        // （owner_type）印上去。判据反向钉：说清"当前工作区"，且**明写不许出现列名** ——
        // 「必须出现 Y」抓不到「两个都出现」的半修状态。
        const scopeNote = bodyEl('[data-testid="credentials-scope-note"]')?.textContent ?? "";
        expect(scopeNote).toContain("当前工作区");
        expect(scopeNote).not.toContain("owner_type");
        expect(wrapper.text()).toContain("ws key");
        expect(bodyEl('[data-testid="credentials-workspace-missing"]')).toBeNull();
    });

    // task-239：没有工作区上下文时**不发请求**（缺 ownerId 的 WORKSPACE 请求在 CP 侧恒 403），
    // 但**屏幕上必须解释**「为什么没有列表」——静默只对 toast 成立，对屏幕不成立；
    // 文案复用资源壳的同一组键 `resources.workspaceMissing.*`（不新增 i18n）。
    it("explains the missing workspace context instead of calling the API", async () => {
        await mountPanel({ ownerType: "WORKSPACE" });

        expect(mockedApi.listCredentials).not.toHaveBeenCalled();
        const hint = bodyEl<HTMLElement>('[data-testid="credentials-workspace-missing"]');
        expect(hint?.textContent).toContain(i18n.global.t("resources.workspaceMissing.title"));
        expect(hint?.textContent).toContain(i18n.global.t("resources.workspaceMissing.body"));
        // 无上下文 ≠ 0 条：不得渲染「暂无凭据」空态或列表。
        expect(bodyEl('[data-testid="credentials-empty"]')).toBeNull();
        expect(bodyEl('[data-testid="credentials-list"]')).toBeNull();
        expect(
            bodyEl<HTMLElement>('[data-testid="credentials-refresh"]')?.hasAttribute("disabled"),
        ).toBe(true);
    });

    it("keeps the unscoped view (both owner types) when no layer is pinned", async () => {
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });

        await mountPanel();

        expect(mockedApi.listCredentials).toHaveBeenCalledWith({});
        expect(bodyEl('[data-testid="credentials-scope-note"]')).toBeNull();
    });

    it("hides the reveal entry for lease-tier credentials", async () => {
        mockedApi.listCredentials.mockResolvedValue({
            credentials: [credential()],
            count: 1,
        });

        await mountPanel();
        await clickBody('[data-testid="credentials-row-11111111-2222-3333-4444-555555555555"]');
        await flushPromises();
        expect(bodyEl('[data-testid="credentials-detail-reveal"]')).toBeNull();
    });
});

/**
 * task-53 item 4/5（批次02 P2）—— 这两条都是"同屏重复/中英混排"这类**读起来才看得出**的问题，
 * 单测原本一条都没钉（变异腿实测 gate-blind：把两处改回去，12 条用例全绿）。
 * 因此补两条判据，让"改回去"必然变红。
 */
describe("CredentialsPanel 设置页文案细节（task-53 item 4/5）", () => {
    it("item4: 页面标题与卡片标题不得复用同一个键（否则同屏出现两次「凭据管理」）", async () => {
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });
        const wrapper = await mountPanel();

        const pageTitle = wrapper.get('[data-testid="settings-page-title"]').text().trim();
        const listHeading = wrapper.get('[data-testid="credentials-list-heading"]').text().trim();

        // 两条判据：① 两个标题必须互不相同（同键复用正是原缺陷）；② 卡片标题必须是本地化后的人话，
        // 不是裸键（裸键说明用了不存在的键）。
        expect(listHeading, "卡片标题与页面标题重名 = 同屏两个「凭据管理」").not.toBe(pageTitle);
        expect(listHeading).not.toBe("credentials.listHeading");
        expect(listHeading.length).toBeGreaterThan(0);
    });

    it("item5: 说明文案的实体主名词按 D-1664 用「Provider」，不得回退成「提供商」", async () => {
        mockedApi.listCredentials.mockResolvedValue({ credentials: [], count: 0 });
        await mountPanel();

        const desc = i18n.global.t("credentials.desc") as string;
        /**
         * task-101：本条原先断言「desc 不得含 Provider、必须含『提供商』」（task-53 的本地化取向，
         * 引入于 4f74b1db8）。D-1664（task-18，2026-11-16 02:58，早 13 小时）已把实体主名词
         * 标准化为 Provider（技术专名未译，如 API/MCP），并让 terminology.spec 立了
         * 「zh 树任何角落不许『提供商』」的禁词扫描 —— 两条判据在同一串上互斥，authority = D-1664
         * （全树判据 + zh 树既有「Provider 连接 / 删除 Provider 连接」用法）。task-53 改写方向后
         * 没跑 terminology.spec，于是留下一条方向相反的陈旧判据（task-101）。
         *
         * **覆盖不删**：仍钉这一串，只把方向改回现行口径；语义面（独立凭据 + 不回显）另外钉住，
         * 防止有人为了过词把整句删成空话。
         */
        expect(desc).toContain("Provider");
        expect(desc).not.toContain("提供商");
        expect(desc).toContain("独立凭据");
        expect(desc).toContain("不回显");
    });
});
