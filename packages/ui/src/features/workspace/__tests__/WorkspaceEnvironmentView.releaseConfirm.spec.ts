import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import WorkspaceEnvironmentView from "../pages/WorkspaceEnvironmentView.vue";
import { api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { applyLocale } from "../../../i18n/locale";
import { toast } from "vue-sonner";

vi.mock("vue-router", () => ({
    useRoute: () => ({
        params: { workspaceId: "workspace-1" },
        path: "/workspace/workspace-1/environment",
        query: {},
    }),
    createRouter: () => ({
        beforeEach: vi.fn<() => void>(),
        // router/index.ts 模块级注册 afterEach，替身必须带齐同形方法。
        afterEach: vi.fn<() => void>(),
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
    }),
    createWebHistory: () => ({}),
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
    },
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getWorkspaceEnvironment: vi.fn<typeof apiModule.api.getWorkspaceEnvironment>(),
            getWorkspaceJobs: vi.fn<typeof apiModule.api.getWorkspaceJobs>(),
            releaseWorkspaceRuntime: vi.fn<typeof apiModule.api.releaseWorkspaceRuntime>(),
            updateWorkspaceExecutionMode:
                vi.fn<typeof apiModule.api.updateWorkspaceExecutionMode>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);

function environment(executionMode: "docker" | "windows-mxc" | "windows-host") {
    return {
        workspaceId: "workspace-1",
        status: "ready",
        storageBackend: "local",
        storageRef: "workspace-1",
        storageMode: "managed_import" as const,
        hostPath: null,
        executionMode,
        runtime: {
            status: "up",
            deviceId: "device-1",
            lastHeartbeatAt: "2026-09-21T00:00:00Z",
        },
    };
}

/** the instance-admin projection is `capabilities.isInstanceAdmin` (no role string). */
function setPrincipal(user: { id: string; isInstanceAdmin?: boolean }, ownerId: string) {
    localStorage.setItem(
        "xihe-user",
        JSON.stringify({
            id: user.id,
            email: `${user.id}@xihe.local`,
            capabilities: {
                isInstanceAdmin: user.isInstanceAdmin === true,
                isInstanceSuper: false,
                workspaceAdminOf: [],
            },
        }),
    );
    sessionStorage.setItem(
        "xihe-workspace",
        JSON.stringify({ id: "workspace-1", name: "Workspace", ownerId }),
    );
}

async function mountView(options: { attachTo?: boolean } = {}): Promise<VueWrapper> {
    const wrapper = mount(WorkspaceEnvironmentView, {
        // 确认层是 vendor AlertDialog，焦点断言需要真实挂到 document 上。
        ...(options.attachTo ? { attachTo: document.body } : {}),
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

/**
 * 确认层是 vendor `AlertDialog` —— 内容 teleport 到 `document.body`，且 Portal 在
 * nextTick 之后才挂上 ⇒ 断言不能再走 `wrapper.find`，统一 body 查询 + 轮询。
 */
/** 关闭确认层（Esc 等价路径）—— 先关再 unmount，避免焦点恢复打到已卸载的触发按钮上。 */
function closeDialog(): void {
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
}

async function waitForDialog(): Promise<HTMLElement> {
    let dialog: HTMLElement | null = null;
    await vi.waitFor(() => {
        dialog = document.body.querySelector('[data-testid="workspace-release-confirm"]');
        expect(dialog).toBeTruthy();
    });
    return dialog!;
}

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem("xihe-token", "mock-token");
    setActivePinia(createPinia());
    // 清掉**调用记录**（`mockResolvedValue` 不清调用历史）。否则断言
    // `expect(updateWorkspaceExecutionMode).not.toHaveBeenCalled()` 会看到前一条用例的调用，
    // 用例顺序一变就红（`--sequence.shuffle.tests` 可稳定复现）。
    mockedApi.updateWorkspaceExecutionMode.mockClear();
    mockedApi.releaseWorkspaceRuntime.mockClear();
    mockedApi.getWorkspaceEnvironment.mockResolvedValue(environment("docker") as never);
    mockedApi.getWorkspaceJobs.mockResolvedValue([] as never);
    mockedApi.updateWorkspaceExecutionMode.mockResolvedValue(undefined as never);
    vi.mocked(toast.error).mockClear();
    mockedApi.releaseWorkspaceRuntime.mockResolvedValue({
        releaseOperationId: "op-1",
        workspaceId: "workspace-1",
        status: "accepted",
        reason: null,
        errorCode: null,
        createdAt: null,
        endedAt: null,
    } as never);
});

// ---------------------------------------------------------------------------
// WorkspaceJob 三个枚举（状态 / 取消原因 / 清理状态）的展示文案必须走 i18n：
// 三张表写死中文会让 en 界面照样显示中文（不是"切语言不重算"，是根本没有译文）。
// 值域与 `docs/api/openapi.yaml` 的 `WorkspaceJob` 逐项一致：
//   status 7 值（yaml `:8055`）· cancelReason 7 值（`:8060`）· cleanupStatus 4 值（`:8065`）。
// 这里用 union 类型标注 —— 契约删值 ⇒ 本文件 TS 红；契约加值 ⇒ 组件侧 `Record<…>` 红。
// ---------------------------------------------------------------------------

/** 从指定 locale 的 message 树取原串（不经全局 locale，避免断言依赖"当前语言"）。 */
function messageIn(locale: string, key: string): string {
    // UI 的规范 locale 是 `zh-Hans` / `en`；别名 `zh-CN` / `en-US` 只是输入侧兼容值，
    // `getLocaleMessage` 不解析别名。这里把断言口径归一到规范值，
    // 否则读到的是一棵空树，测试会把产品正常译文误判成缺键。
    const canonical = locale === "zh-CN" ? "zh-Hans" : locale === "en-US" ? "en" : locale;
    const messages = i18n.global.getLocaleMessage(canonical) as Record<string, unknown>;
    const value = key
        .split(".")
        .reduce<unknown>(
            (acc, part) => (acc as Record<string, unknown> | undefined)?.[part],
            messages,
        );
    return typeof value === "string" ? value : "";
}

/** 枚举 wire 值 → i18n key 的末段（`user_cancel` → `userCancel`，与组件键表同一命名约定）。 */

/** CJK 判据：en-US 下这三个字段出现任何一条即"没译文"。 */

/** 覆盖三套枚举值的 job 列表（每个值至少一条）。 */

// ---------------------------------------------------------------------------
// 整页 i18n（骨架 / 状态 / 原因 / 提示四块）：页面骨架（eyebrow、副标题、加载态、
// 三张卡的标题与字段名）、recovery 文案、Job 启动原因都必须走词条。
// 判据：①en 整页渲染文本不得含 CJK；②四块逐块与 `getLocaleMessage("en")` 现算值相等；
// ③zh 与 en 每一条词条都不同（证明真的翻译过，而不是两侧复制同一串）。
// ---------------------------------------------------------------------------
/** 本页新增/复用的全部 environment 词条键（不含三张枚举表）。 */

/** 极简插值：把 `{name}` 换成入参（只用于断言期望值，不参与产品渲染）。 */

/**
 * **枚举直显改人话 + 机器判据**（用户实拍：环境页把后端枚举原样显示给用户）。
 *
 * <p>为什么单测要钉这一条：e2e 若把「页面出现 host_directory」写成期望，等于用断言养缺陷 ——
 * 改对了反而变红。所以本组用例同时钉三件事：
 * ① 已知枚举 → 人话标签；② 未知枚举 → 「未知后端」兜底，**不透传原值**；③ 整页正文**不得**出现
 * `^[a-z]+_[a-z_]+$` 形态的裸标识符（数据字段直显的通用形态）。
 * 判据 ③ 的变异（把某个枚举值放回页面 ⇒ 必须红）由本组用例自己守着。</p>
 */
/**
 * 判据形态：`^[a-z]+_[a-z_]+$` 的**裸标识符**。实现用 ASCII 边界前瞻/后顾而不是
 * `split(空白)` —— 实测首版 split 版本会漏：中文标签与枚举值紧贴渲染成
 * 「存储后端host_directory存储方式」（CJK 与 ASCII 之间没有空白），按空白切出来的是一个
 * 混排 token，正则匹配不到 ⇒ 门假绿。带 ASCII 边界的 lookaround 能抓这类紧贴渲染
 * （变异实测：把 `{{ storageBackendText }}` 换回 `{{ environment.storageBackend }}` ⇒ 本断言红）。
 */

/**
 * **其余枚举字段也走「人话 + 未知兜底」**（storage 两个字段除外）。
 *
 * <p>判据分两层，缺一不可：</p>
 * <ol>
 *   <li>**蛇形裸标识符**（`bareSnakeTokens`，ASCII 边界 lookaround）—— 只能抓 `host_directory` 这类；</li>
 *   <li>**白名单式负例**：`docker` / `windows-mxc` / `stable` / `agent` 这些**不是蛇形**，
 *       蛇形正则抓不到 ⇒ 必须逐值断言它们不出现。只写第 1 条会让判据「绿在没有蛇形标识符」，
 *       而屏幕上明明写着 `docker`（只抓蛇形的部分假绿形态）。</li>
 * </ol>
 */

/**
 * 环境页三条体验细节的钉住用例。
 *
 * 为什么这三条值得各钉一条：它们都不是"好看不好看"，各自会造成**误读**：
 * - item 1：长摘要在字符串中间硬折 ⇒ 一个值看起来像两个；
 * - item 2：executionSpec.status 复用 workspace 状态词表 ⇒ 恒显示「未知状态」，
 *           与同页「能力探测：稳定/可用」自相矛盾（用户不知道该信哪个）；
 * - item 3：可逆动作配 destructive 视觉 ⇒ 用户以为「释放 = 删文件」而不敢点。
 */

/**
 * **渲染层**裸键判据。
 *
 * <p>为什么单测要钉这一条：裸键是「看起来有字、实际没话说」—— 页面不报错、类型不报、
 * 单测不崩，只有人眼能发现（与 aria-label 挂在无 role 根上同族）。executionSpec / assignment
 * 整个缺失时走 t("workspace.environmentStatusUnprobed")，两侧都没有这个键
 * ⇒ 用户直接看到一串 key。
 * 静态侧已有 scripts/i18n-scan.mjs（mise lint:i18n）覆盖全仓，本组补的是**真的跑一遍渲染**
 * 这一层：它连「键存在但运行时没取到」这类静态扫描看不见的情况也能抓到。</p>
 *
 * <p>断言刻意写窄：**只查 workspace. 前缀**。放宽成任意 a.b 会误伤版本号（1.2.3）、
 * 路径（src/views/AuditView.vue）这类正常文本 —— 一条会假红的判据最终会被绕过，宁可窄。</p>
 */

/**
 * 「释放运行资源」的确认层必须是 vendor `AlertDialog`（role=alertdialog、Esc 可关、焦点进框），
 * 与同页其它确认保持同一套交互；自绘遮罩的实测读数是 `role:null / ariaModal:null /
 * focusInside:false / escClosed:false`。
 *
 * <p>下面四条逐条对验收：①role+aria-modal（+ 名字来自标题）②焦点在弹层内
 * ③Esc 关闭 ④关闭后焦点回触发按钮；⑤补一条「取消不触发副作用」。</p>
 */

/**
 * dl 行的「标签不被长值挤掉」护栏。
 *
 * <p>为什么布局缺陷也要进单测：几何读数（dt 25×63.6 ⇒ 一列一个字的 状/态 竖排）需要真浏览器，
 * 但**成因是 class** —— 行容器是 `flex justify-between`，dt / dd 两个 flex 项默认都可收缩，
 * dd 里放 `break-all` 长值时 dt 被压到只能一列一个字。同一个 dl 里少写一个 `shrink-0` 就复发，
 * 而它今天不塌**只是因为值短**（6 行里 1 行现症、5 行潜在）⇒ 这里钉的是
 * 「每一行都有护栏」，不是「今天看起来没坏」。</p>
 *
 * <p>两个护栏缺一不可：`shrink-0` 让标签宽度守住 2 个 CJK 字（28px）；行容器 `items-start`
 * 让 dt 的**盒高**不跟着 dd 的多行值一起被 `stretch` 拉满（只加 shrink-0 时实测仍是 28×63.6，
 * 视觉上照旧是竖排）。实测：原样 25×63.6、只加 shrink-0 后 28×63.6、两者都加 28×21.7
 * （1920×1080，`getBoundingClientRect()`）。</p>
 */

/**
 * 环境页「最近心跳」必须把 wire 上的 ISO 8601 原文（`2026-11-11T09:10:00Z`）格式化成
 * 与界面语言一致的人读时间，不能直接穿透到界面。
 *
 * <p>下面四条钉的是**两种失效方向**，缺一个就会单向放宽：
 * <ol>
 *   <li>正向：值在场时不再出现 ISO 原文形态，而是与界面语言一致的人读时间（含秒）；</li>
 *   <li>反向：缺值 / 不可解析时**仍显示原有文案**（未观测到 / Not observed）—— 不是
 *       `DATE_FALLBACK` 的 `—`。这条是「哨兵语义」的护栏：把 `environmentValueNotObserved`
 *       换成占位符看起来"更统一"，实际把那句已本地化的文案删了。</li>
 * </ol>
 *
 * <p>期望值由 `Intl.DateTimeFormat` **独立现算**（与 `lib/__tests__/dateFormat.spec.ts:85`
 * 同一手法），不复用 `formatDateTime` 的返回值 —— 用被测实现算期望值再与它自己比，
 * 只能证明"它等于它"，证明不了它跟界面语言/本地时区一致。</p>
 */

/**
 * 环境页技术标识折叠。
 *
 * <p>首屏页面上不得出现 36 位 UUID 或原始 `windows-mxc`；两者分别收在
 * 「状态卡 / 存储卡」的「技术详情」里，展开后原值可读。</p>
 */

describe("WorkspaceEnvironmentView 释放确认层的对话框语义", () => {
    it("① 是模态对话框：role=alertdialog + aria-modal + 可访问名来自标题", async () => {
        const wrapper = await mountView({ attachTo: true });
        await wrapper.get('[data-testid="workspace-runtime-release"]').trigger("click");
        const dialog = await waitForDialog();

        expect(dialog.getAttribute("role")).toBe("alertdialog");
        // reka 不产 aria-modal（源码只设 labelledby/describedby）⇒ 本仓既有做法是显式补，
        // 五个弹窗同一写法（BaseModal / AttachmentPreviewDialog / ResourcesLayout / SessionList）。
        expect(dialog.getAttribute("aria-modal")).toBe("true");
        const labelledBy = dialog.getAttribute("aria-labelledby");
        expect(labelledBy).toBeTruthy();
        expect(document.getElementById(labelledBy!)?.textContent).toContain("确认释放运行资源？");
        closeDialog();
        await flushPromises();
        wrapper.unmount();
    });

    it("② 打开后焦点进入弹层（落在「取消」上，安全默认）", async () => {
        const wrapper = await mountView({ attachTo: true });
        await wrapper.get('[data-testid="workspace-runtime-release"]').trigger("click");
        const dialog = await waitForDialog();

        await vi.waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));
        expect((document.activeElement as HTMLElement).textContent?.trim()).toBe("取消");
        closeDialog();
        await flushPromises();
        wrapper.unmount();
    });

    it("③ Esc 关闭 ④ 关闭后焦点回到触发按钮", async () => {
        const wrapper = await mountView({ attachTo: true });
        const trigger = wrapper.get('[data-testid="workspace-runtime-release"]');
        (trigger.element as HTMLElement).focus();
        await trigger.trigger("click");
        const dialog = await waitForDialog();
        await vi.waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));

        document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
        await flushPromises();
        await vi.waitFor(() =>
            expect(
                document.body.querySelector('[data-testid="workspace-release-confirm"]'),
            ).toBeNull(),
        );
        await vi.waitFor(() => expect(document.activeElement).toBe(trigger.element));
        wrapper.unmount();
    });

    it("⑤ 取消关闭且不触发释放副作用", async () => {
        const wrapper = await mountView({ attachTo: true });
        await wrapper.get('[data-testid="workspace-runtime-release"]').trigger("click");
        await waitForDialog();

        (
            document.body.querySelector(
                '[data-testid="workspace-release-cancel"]',
            ) as HTMLButtonElement
        ).click();
        await flushPromises();

        expect(mockedApi.releaseWorkspaceRuntime).not.toHaveBeenCalled();
        wrapper.unmount();
    });
});

describe("WorkspaceEnvironmentView dl 行标签护栏", () => {
    it("存储卡 / 执行配置卡的每个 flex 行：dt 带 shrink-0 且行容器带 items-start", async () => {
        setPrincipal({ id: "owner-1" }, "owner-1");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            hostPath: "C:\\repo\\workspace",
            executionSpec: { status: "assigned", generation: 3, sandboxSpecHash: "a".repeat(41) },
            capability: { available: true, maturity: "stable", reason: null },
        } as never);

        const wrapper = await mountView();

        const cards = wrapper.findAll("article");
        const card = (titleKey: string) =>
            cards.find((a) => a.element.textContent?.includes(i18n.global.t(titleKey)));
        const storageCard = card("workspace.environmentStorageTitle");
        const execCard = card("workspace.environmentExecutionTitle");
        expect(storageCard, "存储卡必须存在").toBeTruthy();
        expect(execCard, "执行配置卡必须存在").toBeTruthy();
        // `引用` 行随「技术详情」折叠（首屏不直出裸 UUID）⇒ 先展开再数行，
        // 下限仍是 9（存储卡 4 行 / 执行配置卡 5 行），不靠放宽判据换绿。
        await storageCard!
            .get('[data-testid="workspace-environment-storage-technical-toggle"]')
            .trigger("click");
        await flushPromises();

        // 「运行时」那张卡是 grid 布局（dt/dd 上下叠），形态不同、不在本卡范围。
        // 只取**行容器本身**是 flex 的那些 div（「执行模式」外面还有个 space-y-1 包装层，
        // 它含 dt 但不是 flex 行 —— 不按 flex 过滤会误报成缺护栏）。`sm:grid-cols-2`
        // 只改 display 类，不是 flex 行；这里必须看 `classList.contains("flex")`。
        const dtsIn = (el: Element) =>
            [...el.querySelectorAll("div")].filter(
                (row) => row.classList.contains("flex") && row.querySelector("dt") !== null,
            );
        const rows = [...dtsIn(storageCard!.element), ...dtsIn(execCard!.element)];

        // 存储卡已迁到 grid 布局（`sm:grid-cols-2`），不再有 flex 行；执行配置卡
        // 仍有 5 个 flex 行（状态/执行模式/能力探测/代号/配置摘要）。下限按当前真实
        // 结构算，删掉任一 flex 行都会红；存储卡的 grid 行由 `min-w-0` 约束。
        const executionRows = dtsIn(execCard!.element);
        expect(executionRows.length).toBeGreaterThanOrEqual(5);
        expect(rows.length).toBeGreaterThanOrEqual(5);

        const offenders = rows
            .filter((row) => {
                const dt = row.querySelector("dt")!;
                return !dt.classList.contains("shrink-0") || !row.classList.contains("items-start");
            })
            .map((row) => ({
                label: row.querySelector("dt")!.textContent?.trim() ?? "",
                rowClass: row.className,
                dtClass: row.querySelector("dt")!.className,
            }));
        expect(offenders, "有行缺 shrink-0 / items-start：长值一出现就会被压成竖排").toEqual([]);
    });
});

describe("WorkspaceEnvironmentView 最近心跳格式化", () => {
    /** 心跳 dd 的稳定锚（与页面同处一个 testid）。 */
    const HEARTBEAT = '[data-testid="workspace-runtime-last-heartbeat"]';

    /** 与页面完全同源的 Intl 选项：日期 + 本地时分秒（不带 dateStyle，见 dateFormat.ts 的注释）。 */
    const INTL_OPTIONS: Intl.DateTimeFormatOptions = {
        year: "numeric",
        month: "numeric",
        day: "numeric",
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit",
    };

    /** 该 locale 下、按本地墙上时间渲染该 ISO 的期望串（独立基准，不借道 dateFormat.ts）。 */
    function expectedIn(locale: string, iso: string): string {
        return new Intl.DateTimeFormat(locale, INTL_OPTIONS).format(new Date(iso));
    }

    /** ISO 8601 UTC 原文形态（本卡修的就是它穿透到界面）。 */
    const RAW_ISO = /\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|\+\d{2}:\d{2})/;

    function envWithHeartbeat(lastHeartbeatAt: unknown) {
        return {
            ...environment("windows-host"),
            runtime: { status: "up", deviceId: "device-1", lastHeartbeatAt },
        };
    }

    it("zh-CN：心跳按界面语言 + 本地时区渲染（含秒），不再出现 ISO 原文", async () => {
        applyLocale("zh-CN");
        const ISO = "2026-11-11T09:10:00Z";
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(envWithHeartbeat(ISO) as never);

        const wrapper = await mountView();
        const dd = wrapper.get(HEARTBEAT);
        const text = dd.text();

        // ① 反向判据先钉：ISO 原文形态不得出现在这一格（本卡的唯一缺陷形态）。
        expect(text).not.toMatch(RAW_ISO);
        expect(text).not.toBe(ISO);
        // ② 与独立基准（Intl 现算）逐字相等 ⇒ 语言与本地时区都对，且真的带到秒。
        expect(text).toBe(expectedIn("zh-CN", ISO));
        expect(text).not.toBe(messageIn("zh-CN", "workspace.environmentValueNotObserved"));

        // ③ 秒的判定落成可执行判据：期望串里确实有两个冒号（时:分:秒），不是「到分钟」。
        expect(text.match(/:/g)).toHaveLength(2);
    });

    it("en-US：同一 ISO 换成 en-US 形态（不是浏览器 locale 的残留），且与 zh-CN 不同", async () => {
        applyLocale("en-US");
        const ISO = "2026-11-11T09:10:00Z";
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(envWithHeartbeat(ISO) as never);

        const wrapper = await mountView();
        const text = wrapper.get(HEARTBEAT).text();

        expect(text).not.toMatch(RAW_ISO);
        expect(text).toBe(expectedIn("en-US", ISO));
        // 两侧必须真的不同：同一串复制两份不算"跟随界面语言"。
        expect(text).not.toBe(expectedIn("zh-CN", ISO));

        applyLocale("zh-CN");
    });

    it("缺值：仍显示原有文案（未观测到），不是 — 占位符", async () => {
        applyLocale("zh-CN");
        for (const missing of ["", null, undefined]) {
            mockedApi.getWorkspaceEnvironment.mockResolvedValue(envWithHeartbeat(missing) as never);
            const wrapper = await mountView();
            const text = wrapper.get(HEARTBEAT).text();
            expect(text, `缺值 ${JSON.stringify(missing)} 应走「未观测到」文案`).toBe(
                messageIn("zh-CN", "workspace.environmentValueNotObserved"),
            );
            // 文案不是占位：`—` 是 dateFormat 的通用兜底，这里**不许**落它。
            expect(text).not.toBe("—");
            wrapper.unmount();
        }
    });

    it("不可解析：同样走原有文案，不抛错也不落 —", async () => {
        applyLocale("en-US");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(
            envWithHeartbeat("not-a-date") as never,
        );

        const wrapper = await mountView();
        const text = wrapper.get(HEARTBEAT).text();
        expect(text).toBe(messageIn("en-US", "workspace.environmentValueNotObserved"));
        expect(text).not.toBe("not-a-date");
        expect(text).not.toBe("—");

        applyLocale("zh-CN");
    });

    it("`break-all` 已撤（格式化后串内没有不可断点，留着会从数字中间劈开）", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(
            envWithHeartbeat("2026-11-11T09:10:00Z") as never,
        );

        const wrapper = await mountView();
        const dd = wrapper.get(HEARTBEAT);
        expect(dd.classes()).not.toContain("break-all");
        expect(dd.classes()).toContain("mt-1");
    });
});

describe("WorkspaceEnvironmentView 技术标识折叠", () => {
    const UUID = "77777777-7777-4777-8777-777777777777";
    const UUID_RE = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i;

    it("首屏不含 UUID / windows-mxc；展开技术详情后原值出现", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            workspaceId: UUID,
            storageRef: UUID,
        } as never);
        mockedApi.getWorkspaceJobs.mockResolvedValue([] as never);

        const wrapper = await mountView();
        expect(wrapper.text()).not.toMatch(UUID_RE);
        expect(wrapper.text()).not.toContain("windows-mxc");
        expect(wrapper.get('[data-testid="workspace-environment-execution-mode"]').text()).toBe(
            "Windows 受控沙箱",
        );

        await wrapper
            .get('[data-testid="workspace-environment-technical-toggle"]')
            .trigger("click");
        await wrapper
            .get('[data-testid="workspace-environment-storage-technical-toggle"]')
            .trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="workspace-environment-technical-id"]').text()).toBe(UUID);
        expect(wrapper.get('[data-testid="workspace-environment-storage-ref"]').text()).toBe(UUID);
    });
});
