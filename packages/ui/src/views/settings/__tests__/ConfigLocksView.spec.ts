import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { i18n } from "../../../i18n";
import ConfigLocksView from "../ConfigLocksView.vue";

// jsdom 没有布局引擎：reka 的 listbox 在开层/高亮时会对选项调 scrollIntoView。
// 只在本文件替换，结束后还原（同 src/components/__tests__/Select.spec.ts 的做法）。
const originalScrollIntoView = Element.prototype.scrollIntoView;

beforeAll(() => {
    Element.prototype.scrollIntoView = vi.fn<(argCount?: number) => void>();
});

afterAll(() => {
    Element.prototype.scrollIntoView = originalScrollIntoView;
});

const request = vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>();
const admin = { value: true };

vi.mock("../../../composables/api", () => ({
    request: (path: string, options?: RequestInit) => request(path, options),
    ApiError: class ApiError extends Error {
        problem: { code: string; detail?: string };
        constructor(problem: { code: string; detail?: string }) {
            super(problem.detail ?? problem.code);
            this.name = "ApiError";
            this.problem = problem;
        }
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({ isAdmin: admin.value }),
}));

const catalog = {
    domain: "rag",
    revision: 111,
    keys: [
        {
            key: "chunkSize",
            lockable: true,
            notLockableReason: null,
            locked: true,
            reason: "统一分块",
            mode: "enforce_value",
            updatedBy: "admin",
            updatedAt: "2026-10-27T00:00:00Z",
            revision: 111,
            valuePresent: true,
        },
        {
            key: "topK",
            lockable: true,
            notLockableReason: null,
            locked: false,
            reason: null,
            mode: null,
            updatedBy: null,
            updatedAt: null,
            revision: 0,
            valuePresent: false,
        },
        {
            key: "minScore",
            lockable: false,
            notLockableReason: "ENV_LOCKED",
            locked: false,
            reason: null,
            mode: null,
            updatedBy: null,
            updatedAt: null,
            revision: 0,
            valuePresent: false,
        },
        {
            key: "pinnedKey",
            lockable: false,
            notLockableReason: "INSTANCE_ONLY",
            locked: false,
            reason: null,
            mode: null,
            updatedBy: null,
            updatedAt: null,
            revision: 0,
            valuePresent: false,
        },
    ],
};

function stubApi() {
    request.mockImplementation((path: string) => {
        if (path.startsWith("/config-locks")) return Promise.resolve(catalog);
        if (path.startsWith("/config/")) return Promise.resolve({ chunkSize: "4096" });
        return Promise.resolve({});
    });
}

async function mountView() {
    const wrapper = mount(ConfigLocksView, { global: { plugins: [i18n] } });
    await flushPromises();
    return wrapper;
}

describe("ConfigLocksView", () => {
    beforeEach(() => {
        admin.value = true;
        request.mockReset();
        stubApi();
    });

    it("renders the catalog with lock state and reasons", async () => {
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="config-lock-table"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="config-lock-domain"]').text()).toContain("RAG 设置");
        expect(wrapper.get('[data-testid="config-lock-key-label-chunkSize"]').text()).toBe(
            "分段长度",
        );
        expect(wrapper.get('[data-testid="config-lock-row-chunkSize"]').text()).not.toContain(
            "chunkSize",
        );
        expect(wrapper.find('[data-testid="config-lock-row-chunkSize"]').text()).toContain(
            "统一分块",
        );
        expect(wrapper.find('[data-testid="config-lock-badge-chunkSize"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="config-lock-row-topK"]').text()).toContain("未锁定");
        expect(wrapper.find('[data-testid="config-lock-not-lockable-minScore"]').text()).toContain(
            "环境变量覆盖",
        );
        expect(request).toHaveBeenCalledWith(
            expect.stringContaining("/config-locks?domain=rag"),
            undefined,
        );
    });

    it("404 走统一错误面的后端缺口态，不直渲 code/detail (F-18)", async () => {
        const { ApiError } = await import("../../../composables/api");
        request.mockImplementation((path: string) => {
            if (path.startsWith("/config-locks")) {
                return Promise.reject(
                    new ApiError({ status: 404, code: "MOCK_ENDPOINT_MISSING", requestId: "t" }),
                );
            }
            return Promise.resolve({});
        });
        const wrapper = await mountView();

        const gap = wrapper.get('[data-testid="settings-error-gap"]');
        expect(gap.text()).toContain(i18n.global.t("settings.ia.backendGapBadgeGeneric"));
        expect(wrapper.text()).not.toContain("MOCK_ENDPOINT_MISSING");
        expect(wrapper.text()).not.toContain("API error");
        expect(wrapper.find('[data-testid="config-lock-error"]').exists()).toBe(false);
        // task-22 / P2-5：gap 态不得渲染空表与「已锁定 N 个键」——「取不到」不是「没有」。
        expect(wrapper.find('[data-testid="config-lock-table"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("已锁定");
    });

    it("renders 403 for non-admin without loading the catalog", async () => {
        admin.value = false;
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="config-locks-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="config-lock-table"]').exists()).toBe(false);
        expect(request).not.toHaveBeenCalled();
    });

    it("submits the lock with the current revision and reason", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="config-lock-select-topK"]').trigger("click");
        await wrapper.find('[data-testid="config-lock-value-input"]').setValue("7");
        await wrapper.find('[data-testid="config-lock-reason-input"]').setValue("固定召回");
        await wrapper.find('[data-testid="config-lock-save"]').trigger("click");
        await flushPromises();

        expect(request).toHaveBeenCalledWith(
            "/config-locks/rag/topK",
            expect.objectContaining({ method: "PUT" }),
        );
        const init = request.mock.calls.find(([path]) => path === "/config-locks/rag/topK")?.[1];
        expect(JSON.parse(String(init?.body))).toMatchObject({
            mode: "enforce_value",
            reason: "固定召回",
            value: "7",
            revision: 0,
        });
    });

    it("层名与状态词全中文：不出现 instance / code default 裸词 (F-07/R1)", async () => {
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="config-lock-not-lockable-pinnedKey"]').text()).toContain(
            "仅实例层",
        );
        expect(wrapper.text()).not.toMatch(/\binstance\b/);
        expect(wrapper.text()).not.toContain("code default");

        await wrapper.find('[data-testid="config-lock-select-chunkSize"]').trigger("click");
        const form = wrapper.get('[data-testid="config-lock-form"]');
        expect(form.text()).toContain("分段长度");
        expect(form.text()).toContain("值写入实例层");
        expect(form.text()).toContain("恢复为继承代码默认值");
        expect(form.text()).not.toMatch(/\binstance\b/);
        expect(form.text()).not.toContain("code default");
    });

    it("unlocks with clearValue and the row revision", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="config-lock-select-chunkSize"]').trigger("click");
        await wrapper.find('[data-testid="config-lock-clear-value"]').setValue(true);
        await wrapper.find('[data-testid="config-lock-unlock"]').trigger("click");
        await flushPromises();

        expect(request).toHaveBeenCalledWith(
            "/config-locks/rag/chunkSize?revision=111&clearValue=true",
            expect.objectContaining({ method: "DELETE" }),
        );
    });
});
/**
 * task-152 / task-198：域选择器由 shadcn `Select` 换成可搜索的 `SearchableCombobox`
 * （12 个域超过「> 8 项就别用 Select」阈值）。这一节只钉**迁移带来的新行为**：
 * 旧 Select 没有任何搜索框，所以「展开后输入即可收敛」这条在迁移前必然红
 * （负向自证读数见 evidence/2026-11-21-select-contract/README.md §10）。
 */
describe("ConfigLocksView · task-152 域选择器迁移", () => {
    beforeEach(() => {
        admin.value = true;
        request.mockReset();
        stubApi();
    });

    /** combobox 展开/选中都走 pointer 事件，脱离 body 挂载时 reka 不会开层。 */
    async function mountAttached() {
        const wrapper = mount(ConfigLocksView, {
            global: { plugins: [i18n] },
            attachTo: document.body,
        });
        await flushPromises();
        return wrapper;
    }

    async function openDomainPicker(wrapper: Awaited<ReturnType<typeof mountAttached>>) {
        await wrapper.get('[data-testid="config-lock-domain"]').trigger("click");
        await flushPromises();
        await nextTick();
    }

    function searchBox(wrapper: Awaited<ReturnType<typeof mountAttached>>) {
        return wrapper.find('[data-testid="searchable-combobox-input"]');
    }

    it("展开后才有搜索框，输入即收敛到唯一域", async () => {
        const wrapper = await mountAttached();
        // 收起态不挂搜索框（新载体不常驻，旧 Select 更是从来没有）
        expect(searchBox(wrapper).exists()).toBe(false);

        await openDomainPicker(wrapper);
        const input = searchBox(wrapper);
        expect(input.exists()).toBe(true);
        // Current instance domain universe, including provider-egress.
        expect(wrapper.findAll('[role="option"]')).toHaveLength(10);
        expect(wrapper.findAll('[role="option"]')[0]!.text()).toContain("模型配置");

        await input.setValue("任务");
        await flushPromises();
        await nextTick();
        expect(input.element.value).toBe("任务");

        const options = wrapper.findAll('[role="option"]');
        expect(options).toHaveLength(1);
        expect(options[0]!.text()).toContain("任务执行时限");
        wrapper.unmount();
    });

    it("选中后按新域重取目录（update:model-value → watch(domain) → load）", async () => {
        const wrapper = await mountAttached();
        expect(request).toHaveBeenCalledWith(
            expect.stringContaining("/config-locks?domain=rag"),
            undefined,
        );

        await openDomainPicker(wrapper);
        await searchBox(wrapper).setValue("任务");
        await flushPromises();
        await nextTick();

        const target = wrapper
            .findAll('[role="option"]')
            .find((option) => option.text().includes("任务执行时限"));
        expect(target).toBeTruthy();
        await target!.trigger("click");
        await flushPromises();

        expect(request).toHaveBeenCalledWith(
            expect.stringContaining("/config-locks?domain=job-policy"),
            undefined,
        );
        // 选中后面板收起：搜索框不再存在
        expect(searchBox(wrapper).exists()).toBe(false);
        wrapper.unmount();
    });
});
