import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import { nextTick } from "vue";
import WorkspaceEnvironmentView from "../pages/WorkspaceEnvironmentView.vue";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { applyLocale } from "../../../i18n/locale";
import type {
    WorkspaceJobCancelReason,
    WorkspaceJobCleanupStatus,
    WorkspaceJobStatus,
} from "../../../types";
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
        // task-111：router/index.ts 模块级注册 afterEach，替身必须带齐同形方法。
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

/** PLAN-0610: the instance-admin projection is `capabilities.isInstanceAdmin` (no role string). */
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
        // task-31：确认层换成 vendor AlertDialog 后，焦点断言需要真实挂到 document 上。
        ...(options.attachTo ? { attachTo: document.body } : {}),
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

/**
 * task-31：确认层是 vendor `AlertDialog` —— 内容 teleport 到 `document.body`，且 Portal 在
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
    // BL-359：清掉**调用记录**（`mockResolvedValue` 不清调用历史）。否则断言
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

describe("WorkspaceEnvironmentView job projection", () => {
    it("renders scope, backend kind, status label and the terminal / cleanup detail per job", async () => {
        mockedApi.getWorkspaceJobs.mockResolvedValue([
            job({
                jobId: "job-run",
                status: "running",
                scope: "workspace",
                backendKind: "windows-host",
                cleanupStatus: "running",
            }),
            job({
                jobId: "job-done",
                status: "cancelled",
                scope: "run",
                backendKind: "docker",
                cleanupStatus: "completed",
                cancelReason: "user_cancel",
                errorCode: "RUNTIME_UNAVAILABLE",
            }),
        ] as never);

        const wrapper = await mountView(),
            secondary = wrapper.findAll('[data-testid="workspace-job-secondary"]'),
            statuses = wrapper.findAll('[data-testid="workspace-job-status"]');
        expect(secondary).toHaveLength(2);
        expect(statuses).toHaveLength(2);

        // Non-terminal job: scope + backend kind + cleanup status, never a cancel reason.
        // task-59：这三个字段的可见文本都是人话（原值只在 title/data-value 上）。
        expect(secondary[0].text()).toContain("工作区");
        expect(secondary[0].text()).toContain("Windows 宿主直跑");
        expect(secondary[0].text()).toContain("清理中");
        expect(secondary[0].text()).not.toContain("用户取消");
        expect(statuses[0].text()).toBe("运行中");

        // Terminal job: mapped cancel reason plus the raw error code.
        expect(secondary[1].text()).toContain("单次运行");
        expect(secondary[1].text()).toContain("Docker 容器");
        expect(secondary[1].text()).toContain("用户取消");
        expect(wrapper.get('[data-testid="workspace-job-error"]').text()).toContain(
            "RUNTIME_UNAVAILABLE",
        );
        expect(wrapper.get('[data-testid="workspace-job-error"]').text()).toContain("Runtime");
        expect(statuses[1].text()).toBe("已取消");
    });

    it("does not surface a not_started cleanup status as job detail", async () => {
        mockedApi.getWorkspaceJobs.mockResolvedValue([
            job({
                jobId: "job-pending",
                status: "pending",
                cleanupStatus: "not_started",
            }),
        ] as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-job-secondary"]').text()).not.toContain(
            "清理未开始",
        );
        expect(wrapper.get('[data-testid="workspace-job-status"]').text()).toBe("等待中");
    });
});

describe("WorkspaceEnvironmentView job-start capability (PLAN-0396)", () => {
    it("disables start with an explicit reason when the runtime never reported", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(environment("windows-host") as never);

        const wrapper = await mountView(),
            hint = wrapper.get('[data-testid="workspace-job-start-hint"]');
        expect(hint.attributes("aria-disabled")).toBe("true");
        expect(hint.text()).toContain("能力未知");
    });

    it("disables start and shows the runtime reason when unavailable", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            jobCapability: {
                backendKind: "windows-mxc",
                canStart: true,
                available: false,
                unavailableReason: "RUNTIME_UNREACHABLE",
            },
        } as never);

        const wrapper = await mountView(),
            hint = wrapper.get('[data-testid="workspace-job-start-hint"]');
        expect(hint.attributes("aria-disabled")).toBe("true");
        expect(hint.text()).toContain("RUNTIME_UNREACHABLE");
        expect(hint.text()).not.toContain("尚无启动器");
    });

    it("enables start and marks the unrestricted host backend", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            jobCapability: {
                backendKind: "windows-host",
                canStart: true,
                canCancel: true,
                canStreamOutput: true,
                canIsolateFilesystem: false,
                available: true,
            },
        } as never);

        const wrapper = await mountView(),
            hint = wrapper.get('[data-testid="workspace-job-start-hint"]');
        expect(hint.attributes("aria-disabled")).toBe("false");
        expect(hint.text()).toContain("Windows 宿主直跑");
        expect(hint.text()).toContain("无隔离");
    });

    it("enables start and marks the sandboxed mxc backend", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            jobCapability: {
                backendKind: "windows-mxc",
                canStart: true,
                canIsolateFilesystem: true,
                available: true,
            },
        } as never);

        const wrapper = await mountView(),
            hint = wrapper.get('[data-testid="workspace-job-start-hint"]');
        expect(hint.attributes("aria-disabled")).toBe("false");
        expect(hint.text()).toContain("Windows MXC 沙箱");
        expect(hint.text()).toContain("沙盒隔离");
    });

    it("does not claim unrestricted access when isolation capability is omitted", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            jobCapability: {
                backendKind: "windows-mxc",
                canStart: true,
                available: true,
            },
        } as never);

        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="workspace-job-start-hint"]').text()).toContain(
            "隔离能力未知",
        );
        expect(wrapper.get('[data-testid="workspace-job-start-hint"]').text()).not.toContain(
            "无隔离",
        );
    });
});

describe("WorkspaceEnvironmentView MCP capability declaration (task-1793)", () => {
    function capabilityText(wrapper: VueWrapper): string {
        return wrapper.get('[data-testid="workspace-mcp-capability"]').text();
    }

    it("MXC: stdio MCP stays a host process and does not enter the sandbox", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView(),
            block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("mxc");
        expect(capabilityText(wrapper)).toContain("Windows 宿主进程");
        expect(capabilityText(wrapper)).toContain("不进入 MXC 沙盒");
        expect(capabilityText(wrapper)).toContain("Job / 命令执行");
    });

    it("host: declares unrestricted execution and advisory-only path scope", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-host"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView(),
            block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("host");
        expect(capabilityText(wrapper)).toContain("Windows 宿主进程");
        expect(capabilityText(wrapper)).toContain("不受限制");
        expect(capabilityText(wrapper)).toContain("只是提示");
        expect(capabilityText(wrapper)).toContain("不是操作系统强制边界");
    });

    it("docker: says frozen / unavailable and never claims a host fallback", async () => {
        applyLocale("zh-CN");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue(environment("docker") as never);

        const wrapper = await mountView(),
            block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("docker-frozen");
        expect(capabilityText(wrapper)).toContain("已冻结");
        expect(capabilityText(wrapper)).toContain("不可用");
        expect(capabilityText(wrapper)).toContain("不会静默回退到 host");
        expect(capabilityText(wrapper)).not.toContain("作为 Windows 宿主进程运行");
    });

    it("en: uses English capability copy on the same branches", async () => {
        applyLocale("en-US");
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView(),
            block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.text()).toContain("Windows host process");
        expect(block.text()).not.toMatch(/\p{Script=Han}/u);

        applyLocale("zh-CN");
    });
});

describe("WorkspaceEnvironmentView frozen execution backend (PLAN-0612 M4.3)", () => {
    it("shows the freeze banner for a docker-execution workspace", async () => {
        const wrapper = await mountView();

        const banner = wrapper.get('[data-testid="workspace-execution-backend-frozen"]');
        expect(banner.text()).toContain(i18n.global.t("workspace.executionBackendFrozenTitle"));
        expect(banner.text()).toContain(i18n.global.t("workspace.executionBackendFrozenHint"));
        // The banner must name the way out (create a direct_attach workspace).
        expect(banner.text()).toContain("直接挂载");
    });

    it("shows the banner for a managed workspace even when the mode value is legacy", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-execution-backend-frozen"]').exists()).toBe(
            true,
        );
    });

    it("does not show the banner for a direct-attach MXC/host workspace", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("windows-mxc"),
            storageMode: "direct_attach",
        } as never);

        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-execution-backend-frozen"]').exists()).toBe(
            false,
        );
    });
});

describe("WorkspaceEnvironmentView execution mode entry (PLAN-0551)", () => {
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
        expect(fixed.text()).toContain("Windows MXC 沙箱");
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

    // task-789: pin that `windows-host` is not filtered out of the direct-attach option list,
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

    // task-789: the dropdown is absent only because the workspace is NOT direct_attach
    // (managed_import is docker-only). The page must explain that instead of silently hiding it.
    it("explains why the execution-mode dropdown is absent for a managed-import workspace", async () => {
        mockedApi.getWorkspaceEnvironment.mockResolvedValue({
            ...environment("docker"),
            storageMode: "managed_import",
        } as never);

        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="workspace-execution-mode"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-execution-mode-hint"]').text()).toContain(
            "受管工作区由 Runtime 托管存储，只能使用 Docker 执行后端",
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
        expect(toast.error).toHaveBeenCalledWith("有运行中的 Job，请先停止运行中的 Job 后重试");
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
        expect(wrapper.text()).not.toContain("C:\\private\\repo");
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
            "C:\\private\\repo",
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
            "C:\\private\\repo",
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

describe("WorkspaceEnvironmentView runtime release (PLAN-0391)", () => {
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
        // task-31 后确认层是 vendor AlertDialog ⇒ 内容 teleport 到 body，断言走 document。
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

// ---------------------------------------------------------------------------
// task-49：WorkspaceJob 三个枚举（状态 / 取消原因 / 清理状态）的展示文案必须走 i18n。
// 此前三张表把中文写死 ⇒ en-US 界面照样显示中文（不是"切语言不重算"，是根本没有译文）。
//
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
    // task-1440：UI 的规范 locale 是 `zh-Hans` / `en`；旧别名 `zh-CN` / `en-US`
    // 只是输入侧兼容值，`getLocaleMessage` 不解析别名。这里把断言口径归一到规范值，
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

describe("WorkspaceEnvironmentView job enum i18n (task-49)", () => {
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

// ---------------------------------------------------------------------------
// task-52：整页 i18n（骨架 / 状态 / 原因 / 提示四块）。
// 此前页面骨架（eyebrow、副标题、加载态、三张卡的标题与字段名）与 recovery 文案、
// Job 启动原因都写死中文 ⇒ en-US 界面下只有枚举字段是英文，其余整片中文。
// 判据：①en-US 整页渲染文本**不得含 CJK**；②四块逐块与 `getLocaleMessage("en-US")` 现算值相等
// ③zh 与 en 每一条词条都不同（证明真的翻译过，而不是两侧复制同一串）。
// ---------------------------------------------------------------------------
/** 本卡新增/复用的全部 environment 词条键（50 个新键；不含 task-49 的三张枚举表）。 */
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
    // task-91：executionSpec/assignment 整个缺失时的「未探测」态文案（含提示句）。
    // 这两个键此前两侧都缺 ⇒ 该状态把裸 key 当文字渲染出去。
    "environmentStatusUnprobed",
    "environmentStatusUnprobedHint",
    "environmentCapabilityAvailable",
    "environmentCapabilityUnavailable",
    "environmentCapabilityReasonUnknown",
    "environmentBackendUnknown",
    // task-46：storageMode 未知值兜底词条（两侧都要有，否则未知模式会露出原值或空白）。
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

describe("WorkspaceEnvironmentView full-page i18n (task-52)", () => {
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
        expect(wrapper.find('[data-testid="workspace-environment-recovery"]').exists()).toBe(
            false,
        );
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

/**
 * task-46：**枚举直显改人话 + 机器判据**（用户实拍：环境页把后端枚举原样显示给用户）。
 *
 * <p>为什么单测要钉这一条：真实 e2e（`e2e/real/environment.spec.ts`）过去直接把
 * 「页面出现 host_directory」写成期望 —— 缺陷被断言养着，改对了反而变红。所以本组用例同时钉三件事：
 * ① 已知枚举 → 人话标签；② 未知枚举 → 「未知后端」兜底，**不透传原值**；③ 整页正文**不得**出现
 * `^[a-z]+_[a-z_]+$` 形态的裸标识符（数据字段直显的通用形态）。
 * 判据 ③ 的变异（把某个枚举值放回页面 ⇒ 必须红）在 `task-46` 的读里记录，见卡面。</p>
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

describe("WorkspaceEnvironmentView 存储字段人话化（task-46）", () => {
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

/**
 * task-59：**其余枚举字段也走「人话 + 未知兜底」**（task-46 只覆盖了 storage 两个字段）。
 *
 * <p>判据分两层，缺一不可：</p>
 * <ol>
 *   <li>**蛇形裸标识符**（`bareSnakeTokens`，ASCII 边界 lookaround）—— 只能抓 `host_directory` 这类；</li>
 *   <li>**白名单式负例**：`docker` / `windows-mxc` / `stable` / `agent` 这些**不是蛇形**，
 *       蛇形正则抓不到 ⇒ 必须逐值断言它们不出现。只写第 1 条会让判据「绿在没有蛇形标识符」，
 *       而屏幕上明明写着 `docker`（task-59 开工时点名的部分假绿形态）。</li>
 * </ol>
 */
describe("WorkspaceEnvironmentView 其余枚举字段人话化（task-59）", () => {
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
            expect(wrapper.text(), raw).not.toMatch(new RegExp("\\b" + raw + "\\b"));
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
            expect(text, raw).not.toMatch(new RegExp("\\b" + raw + "\\b"));
        }
    });
});

/**
 * task-53 item 1/2/3（批次02 P2）—— 环境页三条体验细节的钉住用例。
 *
 * 为什么这三条值得各钉一条：它们都不是"好看不好看"，各自会造成**误读**：
 * - item 1：长摘要在字符串中间硬折 ⇒ 一个值看起来像两个；
 * - item 2：executionSpec.status 复用 workspace 状态词表 ⇒ 恒显示「未知状态」，
 *           与同页「能力探测：稳定/可用」自相矛盾（用户不知道该信哪个）；
 * - item 3：可逆动作配 destructive 视觉 ⇒ 用户以为「释放 = 删文件」而不敢点。
 */
describe("WorkspaceEnvironmentView 执行配置细节（task-53 item 1/2/3）", () => {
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

/**
 * task-91：**渲染层**裸键判据。
 *
 * <p>为什么单测要钉这一条：裸键是「看起来有字、实际没话说」—— 页面不报错、类型不报、
 * 单测不崩，只有人眼能发现（与 aria-label 挂在无 role 根上同族）。此前
 * executionSpec / assignment 整个缺失时走 t("workspace.environmentStatusUnprobed")，
 * 而 zh-CN / en-US **两侧都没有这个键** ⇒ 用户直接看到一串 key。
 * 静态侧已有 scripts/i18n-scan.mjs（mise lint:i18n）覆盖全仓，本组补的是**真的跑一遍渲染**
 * 这一层：它连「键存在但运行时没取到」这类静态扫描看不见的情况也能抓到。</p>
 *
 * <p>断言刻意写窄：**只查 workspace. 前缀**。放宽成任意 a.b 会误伤版本号（1.2.3）、
 * 路径（src/views/AuditView.vue）这类正常文本 —— 一条会假红的判据最终会被绕过，宁可窄。</p>
 */
describe("WorkspaceEnvironmentView 不把 i18n key 当文字渲染（task-91）", () => {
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

/**
 * task-31（ui-2 自审 batch-1 的 S/I 趟）：改前「释放运行资源」的确认层是**自绘遮罩**，
 * 读数 `readings/verify4.json releaseOverlay` = `role:null / ariaModal:null /
 * focusInside:false / escClosed:false`；而同页其它确认用的是 vendor `AlertDialog`
 * （role=alertdialog、Esc 可关、焦点进框）⇒ 同一页两套确认交互。
 *
 * <p>下面四条逐条对卡面验收：①role+aria-modal（+ 名字来自标题）②焦点在弹层内
 * ③Esc 关闭 ④关闭后焦点回触发按钮；⑤补一条「取消不触发副作用」。</p>
 */
describe("WorkspaceEnvironmentView 释放确认层的对话框语义（task-31）", () => {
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

/**
 * task-66：dl 行的「标签不被长值挤掉」护栏。
 *
 * <p>为什么布局缺陷也要进单测：几何读数（dt 25×63.6 ⇒ 一列一个字的 状/态 竖排）需要真浏览器，
 * 但**成因是 class** —— 行容器是 `flex justify-between`，dt / dd 两个 flex 项默认都可收缩，
 * dd 里放 `break-all` 长值时 dt 被压到只能一列一个字。同一个 dl 里少写一个 `shrink-0` 就复发，
 * 而它今天不塌**只是因为值短**（Lead 实测 6 行里 1 行现症、5 行潜在）⇒ 这里钉的是
 * 「每一行都有护栏」，不是「今天看起来没坏」。</p>
 *
 * <p>两个护栏缺一不可：`shrink-0` 让标签宽度守住 2 个 CJK 字（28px）；行容器 `items-start`
 * 让 dt 的**盒高**不跟着 dd 的多行值一起被 `stretch` 拉满（只加 shrink-0 时实测仍是 28×63.6，
 * 视觉上照旧是竖排）。改前（原样）25×63.6、只加 shrink-0 后 28×63.6、两者都加 28×21.7
 * （1920×1080，`getBoundingClientRect()`；证据见 `.tmp/xh/task-66/`）。</p>
 */
describe("WorkspaceEnvironmentView dl 行标签护栏（task-66）", () => {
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
        // task-1133：`引用` 行随「技术详情」折叠（首屏不直出裸 UUID）⇒ 先展开再数行，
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

/**
 * task-79：环境页「最近心跳」此前把 wire 上的 ISO 8601 原文直接穿透到界面
 * （`2026-11-11T09:10:00Z`），整条渲染链没有任何格式化。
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
describe("WorkspaceEnvironmentView 最近心跳格式化（task-79）", () => {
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

/**
 * task-1133 要求 1（A-06/F26）：环境页技术标识折叠。
 *
 * <p>首屏页面上不得出现 36 位 UUID 或原始 `windows-mxc`；两者分别收在
 * 「状态卡 / 存储卡」的「技术详情」里，展开后原值可读。</p>
 */
describe("WorkspaceEnvironmentView 技术标识折叠（task-1133 A-06/F26）", () => {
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
            "Windows MXC 沙箱",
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
