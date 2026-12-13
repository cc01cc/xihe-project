import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import WorkspaceEnvironmentView from "../pages/WorkspaceEnvironmentView.vue";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { toast } from "vue-sonner";
import {
    openSelectAt,
    selectItemComponents,
    selectItemValues,
    selectModelValue,
    setSelectValue,
} from "../../../test-utils/select";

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

describe("WorkspaceEnvironmentView execution mode entry", () => {
    it("shows a managed workspace as read-only docker with a reason", async () => {
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="workspace-execution-mode"]').exists()).toBe(false);
        const fixed = wrapper.get('[data-testid="workspace-execution-mode-fixed"]');
        expect(fixed.text()).toContain("Docker 容器");
        expect(fixed.text()).toContain("固定");
        expect(wrapper.get('[data-testid="workspace-execution-mode-hint"]').text()).toContain(
            "只能使用 Docker",
        );
        expect(mockedApi.updateWorkspaceExecutionMode).not.toHaveBeenCalled();
    });

    it("does not disguise a managed legacy non-docker value as docker", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView(),
            fixed = wrapper.get('[data-testid="workspace-execution-mode-fixed"]');
        expect(fixed.text()).toContain("Windows 受控沙箱");
        expect(fixed.text()).toContain("历史配置");
        expect(fixed.text()).not.toContain("固定");
    });

    it("treats a missing storageMode as managed", async () => {
        const missing = { ...environment("docker") } as Record<string, unknown>;
        delete missing.storageMode;
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(missing as never);

        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-execution-mode"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-execution-mode-fixed"]').text()).toContain(
            "Docker 容器",
        );
        expect(mockedApi.updateWorkspaceExecutionMode).not.toHaveBeenCalled();
    });

    it("offers only MXC and host for a direct-attach workspace", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();
        await openSelectAt(wrapper, 0);
        expect(selectItemValues(wrapper)).toEqual(["windows-mxc", "windows-host"]);
        expect(wrapper.find('[data-testid="workspace-execution-mode-fixed"]').exists()).toBe(false);
    });

    // pin that `windows-host` is not filtered out of the direct-attach option list,
    // and that it is rendered with the localized label (never the raw wire value).
    it("renders windows-host with its localized label for a direct-attach workspace", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();
        await openSelectAt(wrapper, 0);
        const host = selectItemComponents(wrapper).find(
            (item) => item.attributes("data-value") === "windows-host",
        );
        expect(host, "windows-host option must exist for direct_attach").toBeTruthy();
        expect(host?.text()).toContain("Windows 宿主直跑");
    });

    // the dropdown is absent only because the workspace is NOT direct_attach
    // (managed_import is docker-only). The page must explain that instead of silently hiding it.
    it("explains why the execution-mode dropdown is absent for a managed-import workspace", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-execution-mode"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-execution-mode-hint"]').text()).toContain(
            "受管工作区由执行服务托管存储，只能使用 Docker 执行后端",
        );
    });

    it("switches a direct-attach workspace between MXC and host", async () => {
        mockedApi.getWorkspaceEnvironment
            .mockResolvedValueOnce({
                ...environment("windows-mxc"),
                storageMode: "direct_attach",
            } as never)
            .mockResolvedValueOnce({
                ...environment("windows-host"),
                storageMode: "direct_attach",
            } as never);

        const wrapper = await mountView();
        await setSelectValue(wrapper, '[data-testid="workspace-execution-mode"]', "windows-host");
        await flushPromises();

        expect(mockedApi.updateWorkspaceExecutionMode).toHaveBeenCalledWith(
            "workspace-1",
            "windows-host",
        );
        expect(selectModelValue(wrapper, '[data-testid="workspace-execution-mode"]')).toBe(
            "windows-host",
        );
    });

    it("shows a legacy direct-attach docker value as a disabled option", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();
        await openSelectAt(wrapper, 0);
        expect(selectItemValues(wrapper)).toEqual(["docker", "windows-mxc", "windows-host"]);
        const legacy = selectItemComponents(wrapper).find(
            (item) => item.attributes("data-testid") === "workspace-execution-mode-legacy",
        );
        expect(legacy?.props("disabled")).toBe(true);
        expect(legacy?.text()).toContain("历史配置");
    });

    it("labels an empty direct-attach execution mode as unknown", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            executionMode: "",
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();
        await openSelectAt(wrapper, 0);
        const legacy = selectItemComponents(wrapper).find(
            (item) => item.attributes("data-testid") === "workspace-execution-mode-legacy",
        );
        expect(legacy?.text()).toContain("未知");
    });

    it("rolls back and explains when an active job blocks the switch", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);
        mockedApi.updateWorkspaceExecutionMode.mockRejectedValue(
            new ApiError({
                status: 409,
                code: "WORKSPACE_BUSY",
                detail: "workspace has running jobs",
            } as never),
        );

        const wrapper = await mountView();
        await setSelectValue(wrapper, '[data-testid="workspace-execution-mode"]', "windows-host");
        await flushPromises();

        expect(selectModelValue(wrapper, '[data-testid="workspace-execution-mode"]')).toBe(
            "windows-mxc",
        );
        expect(toast.error).toHaveBeenCalledWith("有运行中的任务，请先停止运行中的任务后重试");
    });
});

describe("WorkspaceEnvironmentView hostPath disclosure", () => {
    it("hides a raw host path from a regular member", async () => {
        setPrincipal({ id: "member-1" }, "owner-1");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            hostPath: "C:\\private\\repo",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="workspace-host-path"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain(String.raw`C:\private\repo`);
    });

    it("shows a raw host path to the workspace owner", async () => {
        setPrincipal({ id: "owner-1" }, "owner-1");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            hostPath: "C:\\private\\repo",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-host-path"]').text()).toContain(
            String.raw`C:\private\repo`,
        );
    });

    it("shows a raw host path to an instance admin", async () => {
        setPrincipal({ id: "admin-1", isInstanceAdmin: true }, "owner-1");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            hostPath: "C:\\private\\repo",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-host-path"]').text()).toContain(
            String.raw`C:\private\repo`,
        );
    });

    it("does not invent a host path when the server sends a safe null projection", async () => {
        setPrincipal({ id: "owner-1" }, "owner-1");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            hostPath: null,
        } as never);

        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="workspace-host-path"]').exists()).toBe(false);
    });
});

describe("WorkspaceEnvironmentView runtime release", () => {
    it("offers the release entry while the runtime holds resources", async () => {
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-runtime-release"]').exists()).toBe(true);
    });

    it("hides the release entry when the workspace is unbound", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            status: "unbound",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="workspace-runtime-release"]').exists()).toBe(false);
    });

    it("confirms then calls the release API with a non-empty idempotency key", async () => {
        const wrapper = await mountView({ attachTo: true });
        await wrapper.get('[data-testid="workspace-runtime-release"]').trigger("click");
        // 确认层是 vendor AlertDialog ⇒ 内容 teleport 到 body，断言走 document。
        const dialog = await waitForDialog();
        expect(dialog).toBeTruthy();
        (
            document.body.querySelector(
                '[data-testid="workspace-release-confirm-button"]',
            ) as HTMLButtonElement
        ).click();
        await flushPromises();

        expect(mockedApi.releaseWorkspaceRuntime).toHaveBeenCalledTimes(1);
        const [wsId, key] = mockedApi.releaseWorkspaceRuntime.mock.calls[0];
        expect(wsId).toBe("workspace-1");
        expect(typeof key).toBe("string");
        expect((key as string).length).toBeGreaterThan(0);
    });

    it("disables release and explains why while an active Job blocks it", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            runtime: {
                status: "up",
                deviceId: "device-1",
                lastHeartbeatAt: "2026-09-21T00:00:00Z",
                activeJobCount: 2,
            },
        } as never);

        const wrapper = await mountView(),
            button = wrapper.get('[data-testid="workspace-runtime-release"]');
        expect(button.attributes("disabled")).toBeDefined();
        expect(wrapper.get('[data-testid="workspace-runtime-release-status"]').text()).toContain(
            "2",
        );
    });

    it("surfaces the release origin reason from the environment projection", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            runtime: {
                status: "unbound",
                deviceId: "device-1",
                lastHeartbeatAt: "2026-09-21T00:00:00Z",
                reason: "USER_RELEASED",
            },
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-runtime-reason"]').text()).toContain(
            "已手动释放",
        );
    });
});
