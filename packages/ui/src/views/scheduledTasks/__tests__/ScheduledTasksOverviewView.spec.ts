import { describe, it, expect } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter, type Router } from "vue-router";
import ScheduledTasksOverviewView from "../ScheduledTasksOverviewView.vue";
import { i18n } from "../../../i18n";

/**
 * task-1090（940-F7 收口）：自动化任务总览页是「数据面未接入」的诚实态，
 * 判据分三层，且**第二层是本卡的主要价值**：
 *
 * <ol>
 *   <li>缺口在场的 testid 真的渲染出来了（`scheduled-tasks-not-wired`）——没有它，
 *       页面就是一张空白列表，读者会以为「任务本来就是 0 条」。</li>
 *   <li><b>不泄露内部标识</b>：整页渲染文本不得出现接口路径（`/api/v1`）与来源卡号
 *       （`task-\d+`）。旧口径把这两串当「下游找实现的线索」写进用户文案，这是错的：
 *       需要线索的是开发者，用户看到的是噪音。实现线索留在代码注释与卡台账里即可。</li>
 *   <li><b>空态必须可执行</b>：只给一段说明文字等于把用户停在死路上。页面必须给出
 *       一个真实可点的下一步，且这里断言它的导航目标（不是「有个 <a>」就算过）。</li>
 * </ol>
 *
 * <p>反证口径：把断言 2/3 跑在改前的组件上必须失败（`red-before.txt`），改后通过
 * （`green-after.txt`）。只验证「渲染不报错」的测试对这三条判据零覆盖。</p>
 */

const WORKBENCH_PATH = "/workbench";

function makeRouter(): Router {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            { path: "/", component: { template: "<div />" } },
            { path: "/scheduled-tasks", component: { template: "<div />" } },
            { path: WORKBENCH_PATH, component: { template: "<div />" } },
        ],
    });
}

async function mountPage() {
    const router = makeRouter();
    await router.push("/scheduled-tasks");
    await router.isReady();
    const wrapper = mount(ScheduledTasksOverviewView, {
        attachTo: document.body,
        global: { plugins: [i18n, router] },
    });
    return { wrapper, router };
}

/**
 * 用例分组说明（task-11 建立，task-1090 改写了第 2 条判据）：
 *
 * <ol>
 *   <li><b>缺口在场的 testid 真的渲染出来了</b>（`scheduled-tasks-not-wired`）——没有它，
 *       页面就是一张空白列表，读者会以为「任务本来就是 0 条」。</li>
 *   <li><b>用户文案里没有内部标识</b>（task-1090 推翻旧口径）：旧版要求文案点名
 *       `GET /api/v1/scheduled-tasks` 与 `task-10`，理由是「下游顺着卡号找实现」。那是
 *       开发者需求；对用户是噪音，且与 `check-copy-leak.mjs` 的「`/api/v1/` 不得出现在
 *       面向用户的文案里」相冲突。该门无实例时 SKIP 的盲区，由下面基于整页文本的断言
 *       补上（不需要栈）。实现线索留在代码注释与卡台账里。</li>
 *   <li><b>不许出现伪装成品的措辞</b>：`加载中` / `暂无数据` 一律禁 —— 缺口要显式呈现，
 *       不用加载态或空态冒充「已经查过，结果是空的」。</li>
 *   <li><b>空态可执行</b>：必须有一个真实可点的下一步，断言的是导航目标而不是「有个链接」。</li>
 * </ol>
 */
describe("ScheduledTasksOverviewView（task-11：数据面缺口的显式呈现）", () => {
    it("缺口条真的渲染出来了，不是空白页", async () => {
        const { wrapper } = await mountPage();
        const notice = wrapper.find('[data-testid="scheduled-tasks-not-wired"]');
        expect(notice.exists()).toBe(true);
        // 页根也在：顶层路由页必须有 main landmark 与自持滚动容器。
        expect(wrapper.find('[data-testid="scheduled-tasks-page"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("整页渲染文本不泄露内部标识（接口路径 / 来源卡号）", async () => {
        const { wrapper } = await mountPage();
        const pageText = wrapper.text();
        // 反证锚点：这两个断言在改前必须红（见 red-before.txt）。
        expect(pageText).not.toMatch(/\/api\/v1/);
        expect(pageText).not.toMatch(/task-\d+/);
        // 次级：内部术语也不该出现在用户文案里。
        expect(pageText).not.toMatch(/\bendpoint\b/i);
        expect(pageText).not.toMatch(/\bnot-wired\b/i);
        wrapper.unmount();
    });

    it("空态给出真实可点的下一步，且导航到工作台选工作区", async () => {
        const { wrapper, router } = await mountPage();
        const notice = wrapper.get('[data-testid="scheduled-tasks-not-wired"]');
        const action = notice.find("[data-testid='scheduled-tasks-not-wired-action']");
        expect(action.exists(), "空态必须给出可点击的下一步").toBe(true);
        // 断言的是导航目标，不是「存在一个链接」。
        expect(action.attributes("href")).toBe(WORKBENCH_PATH);
        await action.trigger("click");
        await flushPromises();
        expect(router.currentRoute.value.path).toBe(WORKBENCH_PATH);
        wrapper.unmount();
    });

    it("不许用「加载中」「暂无数据」冒充成品", async () => {
        const { wrapper } = await mountPage();
        const rootText = wrapper.text();
        expect(rootText).not.toContain("加载中");
        expect(rootText).not.toContain("暂无数据");
        wrapper.unmount();
    });

    /**
     * 两侧 locale 是分别渲染的：只断言 zh 等于放过 en。这里把 locale 临时切到 en-US，
     * 用同一组判据再跑一遍；`finally` 恢复，避免污染同一 i18n 单例上的其它 spec。
     */
    it("英文 locale 同样零内部标识且保留可执行下一步", async () => {
        const { wrapper, router } = await mountPage();
        const globalLocale = i18n.global.locale as unknown as { value: string };
        const original = globalLocale.value;
        try {
            globalLocale.value = "en-US";
            await flushPromises();
            const pageText = wrapper.text();
            expect(pageText).not.toMatch(/\/api\/v1/);
            expect(pageText).not.toMatch(/task-\d+/);
            expect(pageText).not.toMatch(/\bendpoint\b/i);
            expect(wrapper.find("[data-testid='scheduled-tasks-not-wired-action']").exists()).toBe(
                true,
            );
            // 断言真的切到了英文，否则本用例可能因 fallback 静默地又测了一遍中文。
            expect(pageText).toMatch(/Automations overview/);
            await flushPromises();
            expect(router.currentRoute.value.path).toBe("/scheduled-tasks");
        } finally {
            globalLocale.value = original;
            wrapper.unmount();
        }
    });
});
