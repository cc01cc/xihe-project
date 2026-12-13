import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import { nextTick } from "vue";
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

function job(overrides: Record<string, unknown>) {
    return {
        runtimeJobId: null,
        workspaceId: "workspace-1",
        sessionId: null,
        runId: null,
        source: "ui",
        scope: "session",
        status: "running",
        jobId: "job-1",
        startedAt: "2026-09-21T00:00:00Z",
        endedAt: null,
        exitCode: null,
        timeoutSecs: 60,
        cancelReason: null,
        backendKind: "docker",
        executionMode: "docker",
        actorType: "user",
        createdAt: "2026-09-21T00:00:00Z",
        cleanupStatus: "running",
        errorCode: null,
        ...overrides,
    };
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
const BARE_SNAKE_ENUM = /(?<![A-Za-z0-9_])[a-z]+_[a-z_]+(?![A-Za-z0-9_])/g;
function bareSnakeTokens(text: string): string[] {
    return [...text.matchAll(BARE_SNAKE_ENUM)].map((match) => match[0]);
}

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

describe("WorkspaceEnvironmentView 其余枚举字段人话化", () => {
    beforeEach(() => {
        applyLocale("zh-CN");
    });

    it("状态徽标：已知值给人话，原值只留在 title / data-value 属性", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            status: "materializing",
        } as never);

        const wrapper = await mountView();
        const badge = wrapper.get('[data-testid="workspace-environment-status"]');

        expect(badge.text()).toBe("物化中");
        // 排障信息不丢：原值在属性上，不在可见文本里。
        expect(badge.attributes("title")).toBe("materializing");
        expect(badge.attributes("data-value")).toBe("materializing");
    });

    it("状态徽标：未知值 → 「未知状态」，且不透传原值到可见文本", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            status: "hibernating",
        } as never);

        const wrapper = await mountView();
        const badge = wrapper.get('[data-testid="workspace-environment-status"]');

        expect(badge.text()).toBe("未知状态");
        expect(badge.attributes("data-value")).toBe("hibernating");
        expect(wrapper.text()).not.toContain("hibernating");
    });

    it("runtime.status 与 executionSpec.status 同一套标签 + 未知兜底", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            status: "ready",
            runtime: { ...environment("windows-host").runtime, status: "degraded" },
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-runtime-status"]').text()).toBe("降级");
        // executionSpec 缺省时走同一兜底，不再输出硬编码英文 "unknown"
        expect(wrapper.text()).not.toContain("unknown");
    });

    it("执行模式给人话（docker / windows-mxc / windows-host 三个原值都不出现）", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageMode: "managed_import",
            storageBackend: "host_directory",
        } as never);

        const wrapper = await mountView();
        const fixed = wrapper.get('[data-testid="workspace-execution-mode-fixed"]');

        expect(fixed.text()).toContain("Docker 容器");
        expect(fixed.attributes("data-value")).toBe("docker");
        // 白名单式负例：这三个值是连字符/单词形态，蛇形正则抓不到。
        for (const raw of ["docker", "windows-mxc", "windows-host"]) {
            expect(wrapper.text(), raw).not.toMatch(
                new RegExp(String.raw`\b` + raw + String.raw`\b`),
            );
        }
    });

    it("capability.maturity 给人话，原值不进可见文本", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            capability: {
                contractVersion: "v1",
                backendKind: "windows-mxc",
                backendRevision: "rev-1",
                maturity: "stable",
                executionMode: "windows-mxc",
                available: true,
            },
        } as never);

        const wrapper = await mountView();

        expect(wrapper.text()).toContain("稳定");
        expect(wrapper.text()).not.toMatch(/\bstable\b/);
        expect(wrapper.text()).not.toMatch(/\bexperimental\b/);
    });

    it("job.source / job.scope 给人话；未知值走兜底且原值只在属性上", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
            storageBackend: "host_directory",
        } as never);
        mockedApi.getWorkspaceJobs.mockResolvedValue([
            job({ source: "scheduled", scope: "workspace" }),
            job({ jobId: "job-2", source: "legacy_import", scope: "everything" }),
        ] as never);

        const wrapper = await mountView();
        const text = wrapper.text();

        expect(text).toContain("自动化任务");
        expect(text).toContain("工作区");
        expect(text).toContain("未知发起方");
        expect(text).toContain("未知作用域");
        expect(text).not.toContain("legacy_import");
        expect(text).not.toContain("everything");
        // 已映射的 source 原值同样不得出现在可见文本里
        expect(text).not.toMatch(/\bscheduled\b/);
    });

    it("机器判据：整页正文既无蛇形裸标识符，也无这些原值字面量", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            status: "ready",
            storageBackend: "host_directory",
            storageMode: "managed_import",
            capability: {
                contractVersion: "v1",
                backendKind: "docker",
                backendRevision: "rev-1",
                maturity: "experimental",
                executionMode: "docker",
                available: true,
            },
        } as never);
        mockedApi.getWorkspaceJobs.mockResolvedValue([
            job({ source: "agent", scope: "session" }),
        ] as never);

        const wrapper = await mountView();
        const text = wrapper.text();

        expect(bareSnakeTokens(text)).toEqual([]);
        // 白名单式负例（第 2 层判据）：这些原值不是蛇形，只有逐值断言才抓得住。
        for (const raw of [
            "docker",
            "windows-mxc",
            "windows-host",
            "managed_import",
            "direct_attach",
            "host_directory",
            "experimental",
            "agent",
            "session",
        ]) {
            expect(text, raw).not.toMatch(new RegExp(String.raw`\b` + raw + String.raw`\b`));
        }
    });
});

describe("WorkspaceEnvironmentView 执行配置细节", () => {
    function envWithSpec(overrides: Record<string, unknown> = {}) {
        return {
            ...environment("windows-host"),
            executionSpec: {
                status: "assigned",
                generation: 1,
                sandboxSpecHash: "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            },
            ...overrides,
        };
    }

    it("item2: executionSpec.status=assigned 必须显示人话，不能落到「未知状态」", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(envWithSpec() as never);
        const wrapper = await mountView();

        // 执行配置卡片里的状态值（不是左侧 environment.status 那一处）。
        const execCard = wrapper
            .findAll("article")
            .find((a) => a.text().includes(i18n.global.t("workspace.environmentExecutionTitle")));
        expect(execCard, "执行配置卡片必须存在").toBeTruthy();
        expect(execCard!.text()).not.toContain(i18n.global.t("workspace.environmentStatusUnknown"));
        expect(execCard!.text()).toContain(i18n.global.t("workspace.environmentStatus.assigned"));
    });

    it("item2: unassigned 同样走人话（不是未知）", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(
            envWithSpec({
                executionSpec: { status: "unassigned", generation: 0, sandboxSpecHash: "" },
            }) as never,
        );
        const wrapper = await mountView();
        const execCard = wrapper
            .findAll("article")
            .find((a) => a.text().includes(i18n.global.t("workspace.environmentExecutionTitle")));
        expect(execCard!.text()).toContain(i18n.global.t("workspace.environmentStatus.unassigned"));
        expect(execCard!.text()).not.toContain(i18n.global.t("workspace.environmentStatusUnknown"));
    });

    it("item1: 默认只给人话摘要，完整指纹收进折叠区，复制入口常驻", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(envWithSpec() as never);
        const wrapper = await mountView();

        const hash = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        // 首屏不得出现 64 位 hex：技术值收进折叠区，不再直接上屏。
        expect(wrapper.text()).not.toContain(hash);
        expect(wrapper.text()).toContain(i18n.global.t("workspace.environmentSpecDigestSummary"));
        expect(wrapper.find('[data-testid="workspace-spec-digest-copy"]').exists()).toBe(true);

        await wrapper.get('[data-testid="workspace-spec-digest-toggle"]').trigger("click");
        await nextTick();
        const digest = wrapper.get('[data-testid="workspace-spec-digest"]');
        // 展开后完整值必须可读、可复制 —— 「折叠」不等于「丢失信息」。
        expect(digest.text()).toBe(hash);
        expect(digest.attributes("title")).toBe(hash);
    });

    it("item3: 释放运行资源是中性按钮，不是 destructive 描红", async () => {
        const wrapper = await mountView();
        const release = wrapper.get('[data-testid="workspace-runtime-release"]');
        // destructive 的视觉语言（text-destructive / border-destructive）不得出现在这里：
        // 该动作可逆（不删文件，下次自动重建），红色应留给真正不可逆的动作。
        expect(release.classes().join(" ")).not.toMatch(/destructive/);
    });
});

describe("WorkspaceEnvironmentView 不把 i18n key 当文字渲染", () => {
    /** 形如 workspace.xxx 的裸键（窄判据：仅本页命名空间）。 */
    const BARE_WORKSPACE_KEY = /\bworkspace\.[a-zA-Z][a-zA-Z0-9]*/;

    function bareKeys(wrapper: VueWrapper): string[] {
        return wrapper.text().match(BARE_WORKSPACE_KEY) ?? [];
    }

    it("未探测态（executionSpec / assignment 都缺）不渲染裸键，且说清「是什么 + 能做什么」", async () => {
        applyLocale("zh-CN");
        // environment() 夹具本身不带 executionSpec / assignment ⇒ 正是「未探测」这一支。
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(environment("windows-host") as never);

        const wrapper = await mountView();

        // 判据④：整页不得出现任何 workspace.xxx 裸键。
        expect(bareKeys(wrapper), "未探测态渲染出了裸 i18n key").toEqual([]);

        const cell = wrapper.get('[data-testid="workspace-execution-spec-status"]');
        expect(cell.text()).toContain(messageIn("zh-CN", "workspace.environmentStatusUnprobed"));

        // 判据②：不是「未探测」三个字了事 —— 提示句必须在场（说清状态与可做的动作）。
        const hint = wrapper.get('[data-testid="workspace-execution-spec-unprobed-hint"]');
        expect(hint.text()).toBe(messageIn("zh-CN", "workspace.environmentStatusUnprobedHint"));
        expect(hint.text().length).toBeGreaterThan(10);

        // 正例锚：两个键真的两侧都有词条（删掉任一 ⇒ 上面的 toBe/toContain 立刻红）。
        expect(messageIn("zh-CN", "workspace.environmentStatusUnprobed")).not.toBe("");
        expect(messageIn("zh-CN", "workspace.environmentStatusUnprobedHint")).not.toBe("");
    });

    it("en-US 未探测态同样不渲染裸键（两侧都缺才叫键漏）", async () => {
        applyLocale("en-US");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(environment("windows-host") as never);

        const wrapper = await mountView();

        expect(bareKeys(wrapper), "en-US 未探测态渲染出了裸 i18n key").toEqual([]);
        const hint = wrapper.get('[data-testid="workspace-execution-spec-unprobed-hint"]');
        expect(hint.text()).toBe(messageIn("en-US", "workspace.environmentStatusUnprobedHint"));
        // 两侧必须真的不同（同一串复制两份不算翻译）。
        expect(messageIn("en-US", "workspace.environmentStatusUnprobedHint")).not.toBe(
            messageIn("zh-CN", "workspace.environmentStatusUnprobedHint"),
        );
        // 复原全局 locale，避免影响后续用例（applyLocale 是全局态）。
        applyLocale("zh-CN");
    });

    it("已探测态不出现「未探测」提示（提示只属于缺快照那一支）", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "a".repeat(41) },
        } as never);

        const wrapper = await mountView();

        expect(bareKeys(wrapper)).toEqual([]);
        expect(
            wrapper.find('[data-testid="workspace-execution-spec-unprobed-hint"]').exists(),
        ).toBe(false);
        const cell = wrapper.get('[data-testid="workspace-execution-spec-status"]');
        expect(cell.text()).toBe(messageIn("zh-CN", "workspace.environmentStatus.assigned"));
    });
});
