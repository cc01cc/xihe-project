import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import WorkspaceEnvironmentView from "../pages/WorkspaceEnvironmentView.vue";
import { api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { applyLocale } from "../../../i18n/locale";
import type {
    WorkspaceJobCancelReason,
    WorkspaceJobCleanupStatus,
    WorkspaceJobStatus,
} from "../../../types";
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
const JOB_STATUS_VALUES: WorkspaceJobStatus[] = [
    "pending",
    "running",
    "succeeded",
    "cancelled",
    "timeout",
    "orphaned",
    "interrupted",
];
const CANCEL_REASON_VALUES: WorkspaceJobCancelReason[] = [
    "user_cancel",
    "scope_run_end",
    "scope_session_stop",
    "workspace_destroy",
    "runtime_restart",
    "destroy_orphan",
    "job_missing",
];
const CLEANUP_STATUS_VALUES: WorkspaceJobCleanupStatus[] = [
    "not_started",
    "running",
    "completed",
    "failed",
];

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
function camel(value: string): string {
    return value.replace(/_([a-z])/g, (_, char: string) => char.toUpperCase());
}

/** CJK 判据：en-US 下这三个字段出现任何一条即"没译文"。 */
const CJK = /[\u3400-\u9fff\uf900-\ufaff]/;

/** 覆盖三套枚举值的 job 列表（每个值至少一条）。 */
function jobsCoveringEnums() {
    const terminal = new Set(["succeeded", "cancelled", "timeout", "orphaned", "interrupted"]),
        startedCleanup = CLEANUP_STATUS_VALUES.filter((value) => value !== "not_started"),
        rows = JOB_STATUS_VALUES.map((status, index) =>
            job({
                jobId: `job-status-${status}`,
                status,
                cancelReason: terminal.has(status)
                    ? CANCEL_REASON_VALUES[index % CANCEL_REASON_VALUES.length]
                    : null,
                cleanupStatus: terminal.has(status)
                    ? null
                    : startedCleanup[index % startedCleanup.length],
            }),
        );
    rows.push(
        ...CANCEL_REASON_VALUES.map((reason) =>
            job({
                jobId: `job-reason-${reason}`,
                status: "cancelled",
                cancelReason: reason,
                cleanupStatus: null,
            }),
        ),
    );
    rows.push(
        ...startedCleanup.map((cleanupStatus) =>
            job({
                jobId: `job-cleanup-${cleanupStatus}`,
                status: "running",
                cancelReason: null,
                cleanupStatus,
            }),
        ),
    );
    return rows;
}

// ---------------------------------------------------------------------------
// 整页 i18n（骨架 / 状态 / 原因 / 提示四块）：页面骨架（eyebrow、副标题、加载态、
// 三张卡的标题与字段名）、recovery 文案、Job 启动原因都必须走词条。
// 判据：①en 整页渲染文本不得含 CJK；②四块逐块与 `getLocaleMessage("en")` 现算值相等；
// ③zh 与 en 每一条词条都不同（证明真的翻译过，而不是两侧复制同一串）。
// ---------------------------------------------------------------------------
/** 本页新增/复用的全部 environment 词条键（不含三张枚举表）。 */
const ENVIRONMENT_MESSAGE_KEYS = [
    "environmentEyebrow",
    "environmentSubtitle",
    "environmentLoading",
    "environmentWorkspaceId",
    "environmentUnmaterializedTitle",
    "environmentUnmaterializedHint",
    "environmentPrepare",
    "environmentPreparePreparing",
    "environmentStorageTitle",
    "environmentExecutionTitle",
    "environmentRuntimeTitle",
    "environmentJobsTitle",
    "environmentFieldBackend",
    "environmentFieldStorageMode",
    "environmentFieldStorageRef",
    "environmentFieldHostPath",
    "environmentFieldStatus",
    "environmentFieldExecutionMode",
    "environmentFieldCapability",
    "environmentFieldGeneration",
    "environmentFieldSpecHash",
    "environmentFieldDevice",
    "environmentFieldLastHeartbeat",
    "environmentFieldReleaseStatus",
    "environmentValueUnknown",
    "environmentValueNone",
    "environmentValueNotObserved",
    // executionSpec/assignment 整个缺失时的「未探测」态文案（含提示句）。
    // 两侧都必须有这两个键 ⇒ 否则该状态把裸 key 当文字渲染出去。
    "environmentStatusUnprobed",
    "environmentStatusUnprobedHint",
    "environmentCapabilityAvailable",
    "environmentCapabilityUnavailable",
    "environmentCapabilityReasonUnknown",
    "environmentBackendUnknown",
    // storageMode 未知值兜底词条（两侧都要有，否则未知模式会露出原值或空白）。
    "environmentStorageModeUnknown",
    "environmentJobCapabilityUnknown",
    "environmentJobCapabilityUnavailable",
    "environmentJobCapabilityReasonMissing",
    "environmentJobCapabilitySandboxed",
    "environmentJobCapabilityUnrestricted",
    "environmentJobCapabilityUnknownIsolation",
    "environmentJobCount",
    "environmentJobsEmpty",
    "environmentRecovery.ready",
    "environmentRecovery.materializing",
    "environmentRecovery.paused",
    "environmentRecovery.stopped",
    "environmentRecovery.destroying",
    "environmentRecovery.degraded",
    "environmentRecovery.blocked",
    "environmentRecovery.stale",
    "environmentRecovery.unbound",
    "environmentRecovery.pending",
    "environmentRecovery.unknown",
] as const;

/** 极简插值：把 `{name}` 换成入参（只用于断言期望值，不参与产品渲染）。 */
function interpolate(template: string, params: Record<string, string | number>): string {
    return template.replace(/\{(\w+)\}/g, (_, name: string) => String(params[name] ?? `{${name}}`));
}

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

describe("WorkspaceEnvironmentView job enum i18n", () => {
    it("en-US 界面：三个枚举字段都不得出现 CJK", async () => {
        applyLocale("en-US");
        mockedApi.getWorkspaceJobs.mockResolvedValue(jobsCoveringEnums() as never);

        const wrapper = await mountView(),
            statuses = wrapper.findAll('[data-testid="workspace-job-status"]').map((n) => n.text()),
            secondary = wrapper
                .findAll('[data-testid="workspace-job-secondary"]')
                .map((n) => n.text());

        // 每行 job 都有状态位（17 行：7 状态 + 7 取消原因 + 3 清理状态）
        expect(statuses).toHaveLength(jobsCoveringEnums().length);
        for (const text of statuses) expect(text).not.toMatch(CJK);
        for (const text of secondary) expect(text).not.toMatch(CJK);

        // 期望集合由 i18n 键现算（不写死文案）
        const expected = new Set(
            JOB_STATUS_VALUES.map((value) =>
                messageIn("en-US", `workspace.environmentJobStatus.${camel(value)}`),
            ),
        );
        expect(expected.size).toBe(JOB_STATUS_VALUES.length);
        for (const text of statuses) expect(expected.has(text)).toBe(true);
        expect(new Set(statuses).size).toBe(expected.size);
        for (const value of CANCEL_REASON_VALUES) {
            expect(
                messageIn("en-US", `workspace.environmentJobCancelReason.${camel(value)}`),
            ).toBeTruthy();
        }
        for (const value of CLEANUP_STATUS_VALUES) {
            expect(
                messageIn("en-US", `workspace.environmentJobCleanupStatus.${camel(value)}`),
            ).toBeTruthy();
        }
    });

    it("zh-CN 界面：同一批 job 用中文文案，且与英文文案不同（证明真的翻译过）", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceJobs.mockResolvedValue(jobsCoveringEnums() as never);

        const wrapper = await mountView(),
            statuses = wrapper.findAll('[data-testid="workspace-job-status"]').map((n) => n.text());

        const zhExpected = JOB_STATUS_VALUES.map((value) =>
            messageIn("zh-CN", `workspace.environmentJobStatus.${camel(value)}`),
        );
        expect([...new Set(statuses)].sort()).toEqual([...new Set(zhExpected)].sort());

        for (const value of JOB_STATUS_VALUES) {
            const key = `workspace.environmentJobStatus.${camel(value)}`;
            expect(messageIn("zh-CN", key)).not.toBe(messageIn("en-US", key));
        }
    });
});

describe("WorkspaceEnvironmentView full-page i18n", () => {
    it("en-US 界面：整页不得出现 CJK，且四块区域分别取 en-US 词条", async () => {
        applyLocale("en-US");
        // 带 jobCapability 的宿主后端工作区：让「原因」块落到可插值的那条文案上。
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            jobCapability: {
                available: true,
                canStart: true,
                canIsolateFilesystem: true,
                backendKind: "windows-mxc",
                unavailableReason: null,
            },
        } as never);
        mockedApi.getWorkspaceJobs.mockResolvedValue([] as never);

        const wrapper = await mountView();

        // ① 整页无 CJK —— 这是本卡的反向断言：漏一个键就会有一行中文漏出来。
        expect(wrapper.text()).not.toMatch(CJK);

        // ② 四块区域逐块与现算期望值对齐（不写死英文文案）。
        const heading = wrapper.get('[data-testid="workspace-environment-heading"]').text();
        expect(heading).toBe(messageIn("en-US", "workspace.environmentState"));

        // The summary is ready: there is no recovery hint to show. The status
        // label is the user-visible assertion here; a recovery element would
        // mean the page is telling the user to repair a healthy workspace.
        expect(wrapper.find('[data-testid="workspace-environment-recovery"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-environment-status"]').text()).toBe(
            messageIn("en-US", "workspace.environmentStatus.ready"),
        );

        const startHint = wrapper.get('[data-testid="workspace-job-start-hint"]').text();
        expect(startHint).toBe(
            interpolate(messageIn("en-US", "workspace.environmentJobCapabilitySandboxed"), {
                backend: messageIn("en-US", "workspace.environmentExecutionMode.windowsMxc"),
            }),
        );

        // 提示块：无 durable Job 时的空态文案
        expect(wrapper.get('[data-testid="workspace-jobs-panel"]').text()).toContain(
            messageIn("en-US", "workspace.environmentJobsEmpty"),
        );

        // 骨架标题逐个在场（证明模板真的走了 t()，而不是恰好没有中文）
        for (const key of [
            "environmentEyebrow",
            "environmentStorageTitle",
            "environmentExecutionTitle",
            "environmentRuntimeTitle",
        ]) {
            expect(wrapper.text()).toContain(messageIn("en-US", `workspace.${key}`));
        }
    });

    it("zh-CN 界面：每条 environment 词条都有中文译文，且与 en-US 不同", () => {
        for (const suffix of ENVIRONMENT_MESSAGE_KEYS) {
            const key = `workspace.${suffix}`,
                zh = messageIn("zh-CN", key),
                en = messageIn("en-US", key);

            expect(zh, key).not.toBe("");
            expect(en, key).not.toBe("");
            expect(zh, key).toMatch(CJK);
            expect(zh, key).not.toBe(en);
        }
    });
});

describe("WorkspaceEnvironmentView 存储字段人话化", () => {
    // 同文件前面的 i18n 用例会切到 en-US（applyLocale 是全局态），这里必须自钉 zh-CN，
    // 否则本组断言会跟着前一条用例的执行顺序漂（shuffle 下必红）。
    beforeEach(() => {
        applyLocale("zh-CN");
    });

    it("host_directory + direct_attach ⇒ 「宿主机目录」/「直接挂载」，且不出现冻结提示", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageBackend: "host_directory",
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-environment-storage-backend"]').text()).toBe(
            "宿主机目录",
        );
        expect(wrapper.get('[data-testid="workspace-environment-storage-mode"]').text()).toBe(
            "直接挂载",
        );
        expect(
            wrapper.find('[data-testid="workspace-environment-storage-mode-frozen"]').exists(),
        ).toBe(false);
    });

    it("managed_import ⇒ 「托管副本」+ 冻结提示（事实：Docker 后端已冻结，不是「尚未接通」）", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageBackend: "host_directory",
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-environment-storage-mode"]').text()).toContain(
            "托管副本",
        );
        expect(
            wrapper.get('[data-testid="workspace-environment-storage-mode-frozen"]').text(),
        ).toBe("执行后端已冻结，暂不可用");
    });

    it("未知 storageBackend / storageMode ⇒ 「未知后端」/「未知存储方式」，不透传原值", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageBackend: "network_share",
            storageMode: "gluster_fuse",
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-environment-storage-backend"]').text()).toBe(
            "未知后端",
        );
        expect(wrapper.get('[data-testid="workspace-environment-storage-mode"]').text()).toBe(
            "未知存储方式",
        );
        // 原值一个字都不能出现在页面上（这就是「数据字段直显」的缺陷本体）。
        expect(wrapper.text()).not.toContain("network_share");
        expect(wrapper.text()).not.toContain("gluster_fuse");
    });

    it("机器判据：整页正文没有 snake_case 裸标识符，且三个已知枚举值都不出现", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageBackend: "host_directory",
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView();
        const text = wrapper.text();

        expect(bareSnakeTokens(text)).toEqual([]);
        for (const raw of ["host_directory", "direct_attach", "managed_import"]) {
            expect(text, raw).not.toContain(raw);
        }
    });
});
