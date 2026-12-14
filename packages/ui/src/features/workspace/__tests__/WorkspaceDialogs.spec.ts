import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { mount, type VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import type { toast } from "vue-sonner";
import { api, ApiError, type MxcInstallSnapshot } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import { expectModalDialog } from "../../../test-utils/modalDialog";
import type { WorkspaceDirectAttachExecutionMode } from "../../../types";
import WorkspaceCreateDialog from "../components/WorkspaceCreateDialog.vue";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            createWorkspace: vi.fn<typeof actual.api.createWorkspace>(),
            updateWorkspace: vi.fn<typeof actual.api.updateWorkspace>(),
            deleteWorkspace: vi.fn<typeof actual.api.deleteWorkspace>(),
            listImportSources: vi.fn<typeof actual.api.listImportSources>(),
            listImportSourceRoots: vi.fn<typeof actual.api.listImportSourceRoots>(),
            createImportSourceDirectory: vi.fn<typeof actual.api.createImportSourceDirectory>(),
            preflightDirectAttach: vi.fn<typeof actual.api.preflightDirectAttach>(),
            getMxcInstallSnapshot: vi.fn<typeof actual.api.getMxcInstallSnapshot>(),
            installManagedMxc: vi.fn<typeof actual.api.installManagedMxc>(),
        },
    };
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<typeof toast.success>(),
        error: vi.fn<typeof toast.error>(),
    },
}));

const { workspaceMock } = vi.hoisted(() => ({
    workspaceMock: { value: null as null | { id: string; name: string } },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        get workspace() {
            return workspaceMock.value;
        },
        set workspace(value: null | { id: string; name: string }) {
            workspaceMock.value = value;
        },
        currentWorkspaceId: workspaceMock.value?.id ?? null,
        canWriteWorkspace: true,
    }),
}));

const mockedApi = vi.mocked(api, true);
let wrappers: VueWrapper[] = [];

const MXC_INSTALL: MxcInstallSnapshot = {
    state: "system",
    source: "test",
    installDir: "",
    pinnedVersion: "1.0.0",
    downloadSizeBytes: 0,
    sha256: "",
    archiveName: "",
    sourceUrl: "",
    sourceConfigured: false,
    installSupported: false,
    checksumState: "not-applicable",
    managedVersion: null,
    overridePresent: false,
    overrideExecutable: null,
    availableVersions: [],
};

function problemError(status: number, code: string): ApiError {
    return new ApiError({ status, code, detail: code, requestId: "test" });
}

function preflightResult(
    executionMode: WorkspaceDirectAttachExecutionMode,
    available: boolean,
    reason?: string,
) {
    return {
        contractVersion: "v1",
        backendKind: executionMode,
        backendRevision: "builtin",
        maturity: executionMode === "windows-mxc" ? "experimental" : "stable",
        executionMode,
        available,
        reason: reason ?? null,
        checkedAt: "2026-09-21T00:00:00Z",
    } as const;
}

async function bodyEl<T extends Element>(selector: string): Promise<T> {
    await vi.waitFor(() => {
        expect(document.body.querySelector(selector)).toBeTruthy();
    });
    return document.body.querySelector(selector) as T;
}

async function clickBody(selector: string) {
    const element = await bodyEl<HTMLElement>(selector);
    element.click();
    await nextTick();
}

async function setBodyValue(selector: string, value: string) {
    const input = await bodyEl<HTMLInputElement>(selector);
    input.value = value;
    input.dispatchEvent(new Event("input", { bubbles: true }));
    await nextTick();
}

function submitDisabled(): boolean {
    const button = document.body.querySelector(
        '[data-testid="workspace-create-submit"]',
    ) as HTMLButtonElement | null;
    return !button || button.disabled;
}

async function mountCreateDialog() {
    const wrapper = mount(WorkspaceCreateDialog, {
        props: { open: true },
        attachTo: document.body,
        global: { plugins: [i18n] },
    });
    wrappers.push(wrapper);
    await bodyEl('[data-testid="workspace-create-dialog"]');
    return wrapper;
}

async function chooseDirectory(path: string) {
    await clickBody('[data-testid="workspace-root-add"]');
    await bodyEl('[data-testid="directory-picker-dialog"]');
    await bodyEl('[data-testid="directory-picker-use"]');

    const current = (): string =>
        document.querySelector('[data-testid="directory-picker-current"]')?.textContent?.trim() ??
        "";
    if (current() !== path) {
        await setBodyValue('[data-testid="directory-picker-path"]', path);
        await clickBody('[data-testid="directory-picker-read"]');
        await vi.waitFor(() => expect(current()).toBe(path));
    }

    await clickBody('[data-testid="directory-picker-use"]');
    await vi.waitFor(() => {
        expect(document.querySelector('[data-testid="directory-picker-dialog"]')).toBeNull();
    });
}

beforeEach(() => {
    vi.resetAllMocks();
    mockedApi.createWorkspace.mockResolvedValue({ id: "ws-default", name: "Default" });
    mockedApi.preflightDirectAttach.mockImplementation(({ executionMode }) =>
        Promise.resolve(preflightResult(executionMode, true)),
    );
    mockedApi.getMxcInstallSnapshot.mockResolvedValue(MXC_INSTALL);
    mockedApi.installManagedMxc.mockResolvedValue(MXC_INSTALL);
    mockedApi.listImportSourceRoots.mockResolvedValue([
        { path: "/work", label: "work", kind: "root" },
    ]);
    mockedApi.listImportSources.mockImplementation((path: string) =>
        Promise.resolve({ path, entries: [] }),
    );
    mockedApi.createImportSourceDirectory.mockImplementation((parentPath: string, name: string) =>
        Promise.resolve({ path: `${parentPath}/${name}` }),
    );
});

afterEach(() => {
    wrappers.forEach((wrapper) => wrapper.unmount());
    wrappers = [];
    workspaceMock.value = null;
    localStorage.clear();
    document.body.innerHTML = "";
});

describe("WorkspaceCreateDialog current single-page flow", () => {
    it("keeps one configuration page with identity, execution and roots; retired storage and inline browser surfaces stay absent", async () => {
        await mountCreateDialog();

        const stepPages = document.body.querySelectorAll('[data-testid^="workspace-step-"]');
        expect(stepPages).toHaveLength(1);
        expect(stepPages[0]?.getAttribute("data-testid")).toBe("workspace-step-config");
        expect(
            document.body.querySelector('[data-testid="workspace-config-identity"]'),
        ).toBeTruthy();
        expect(
            document.body.querySelector('[data-testid="workspace-execution-section"]'),
        ).toBeTruthy();
        expect(document.body.querySelector('[data-testid="workspace-roots"]')).toBeTruthy();
        expect(
            document.body.querySelector('[data-testid="workspace-create-summary"]'),
        ).toBeTruthy();
        expect(document.body.querySelector('[data-testid="workspace-root-add"]')).toBeTruthy();
        expect(submitDisabled()).toBe(true);

        expect(document.body.querySelector('[data-testid="workspace-config-storage"]')).toBeNull();
        expect(document.body.querySelector('[data-testid="workspace-storage-managed"]')).toBeNull();
        expect(document.body.querySelector('[data-testid="workspace-system-root"]')).toBeNull();
        expect(document.body.querySelector('[data-testid="workspace-source-read"]')).toBeNull();
        expect(document.body.querySelector('[data-testid="workspace-root-path"]')).toBeNull();
    });

    it("asks for the directory workspace before the execution backend", async () => {
        await mountCreateDialog();

        const roots = document.body.querySelector('[data-testid="workspace-roots"]');
        const backend = document.body.querySelector('[data-testid="workspace-execution-section"]');
        expect(roots).toBeTruthy();
        expect(backend).toBeTruthy();
        expect(
            roots!.compareDocumentPosition(backend!) & Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBeTruthy();
    });

    it("keeps a directory-free backend selectable before a directory is chosen and still blocks submit", async () => {
        await mountCreateDialog();
        await setBodyValue('[data-testid="workspace-create-name"]', "No directory yet");

        const mxc = document.body.querySelector(
            '[data-testid="workspace-execution-mode-mxc"]',
        ) as HTMLButtonElement;
        const host = document.body.querySelector(
            '[data-testid="workspace-execution-mode-host"]',
        ) as HTMLButtonElement;
        expect(mxc.disabled).toBe(false);
        expect(host.disabled).toBe(false);
        await clickBody('[data-testid="workspace-execution-mode-host"]');
        // 互斥后端卡用 radiogroup/radio 表达（select-hygiene SH5），选中态读 aria-checked。
        expect(host.getAttribute("role")).toBe("radio");
        expect(host.getAttribute("aria-checked")).toBe("true");
        expect(submitDisabled()).toBe(true);
        expect(
            document.body.querySelector('[data-testid="workspace-submit-blocked"]')?.textContent,
        ).toContain(i18n.global.t("workspace.submitBlockedNoRoot"));
    });

    it("sends one rapid directory read and disables navigation while it is pending", async () => {
        let resolveRead: ((value: { path: string; entries: [] }) => void) | undefined;
        mockedApi.listImportSources.mockImplementationOnce(
            () =>
                new Promise((resolve) => {
                    resolveRead = resolve as (value: { path: string; entries: [] }) => void;
                }),
        );
        await mountCreateDialog();
        await clickBody('[data-testid="workspace-root-add"]');
        await bodyEl('[data-testid="directory-picker-dialog"]');
        await vi.waitFor(() => expect(mockedApi.listImportSources).toHaveBeenCalledWith("/work"));
        const pathInput = await bodyEl<HTMLInputElement>('[data-testid="directory-picker-path"]');
        expect(pathInput.disabled).toBe(true);
        expect(
            (await bodyEl<HTMLButtonElement>('[data-testid="directory-picker-read"]')).disabled,
        ).toBe(true);
        expect(
            (await bodyEl<HTMLElement>('[data-testid="directory-picker-tree"]')).getAttribute(
                "aria-busy",
            ),
        ).toBe("true");
        resolveRead?.({ path: "/work", entries: [] });
        await vi.waitFor(() => expect(pathInput.disabled).toBe(false));

        mockedApi.listImportSources.mockClear();
        let resolveRapidRead: ((value: { path: string; entries: [] }) => void) | undefined;
        mockedApi.listImportSources.mockImplementationOnce(
            () =>
                new Promise((resolve) => {
                    resolveRapidRead = resolve as (value: { path: string; entries: [] }) => void;
                }),
        );
        await setBodyValue('[data-testid="directory-picker-path"]', "/rapid");
        await clickBody('[data-testid="directory-picker-read"]');
        await clickBody('[data-testid="directory-picker-read"]');
        expect(mockedApi.listImportSources).toHaveBeenCalledTimes(1);
        expect(mockedApi.listImportSources).toHaveBeenCalledWith("/rapid");
        expect(
            (await bodyEl<HTMLButtonElement>('[data-testid="directory-picker-read"]')).disabled,
        ).toBe(true);
        resolveRapidRead?.({ path: "/rapid", entries: [] });
    });

    it("validates a full path locally and never asks CP to read a nested-drive path", async () => {
        await mountCreateDialog();
        await clickBody('[data-testid="workspace-root-add"]');
        await bodyEl('[data-testid="directory-picker-dialog"]');
        await bodyEl('[data-testid="directory-picker-read"]');
        const callsBefore = mockedApi.listImportSources.mock.calls.length;

        await setBodyValue('[data-testid="directory-picker-path"]', String.raw`C:\G:\work`);
        await clickBody('[data-testid="directory-picker-read"]');

        expect(
            document.body.querySelector('[data-testid="directory-picker-path-error"]')?.textContent,
        ).toContain(i18n.global.t("workspace.sourcePathNestedDrive"));
        expect(mockedApi.listImportSources.mock.calls.length).toBe(callsBefore);
    });

    it("creates one directory through CP, refreshes the picker and selects it", async () => {
        await mountCreateDialog();
        await clickBody('[data-testid="workspace-root-add"]');
        await bodyEl('[data-testid="directory-picker-dialog"]');
        await bodyEl('[data-testid="directory-picker-new"]');

        await clickBody('[data-testid="directory-picker-new"]');
        await setBodyValue('[data-testid="directory-picker-new-name"]', "audit-case");
        await clickBody('[data-testid="directory-picker-new-confirm"]');

        await vi.waitFor(() =>
            expect(mockedApi.createImportSourceDirectory).toHaveBeenCalledWith(
                "/work",
                "audit-case",
            ),
        );
        await vi.waitFor(() =>
            expect(document.querySelector('[data-testid="directory-picker-dialog"]')).toBeNull(),
        );
        expect(
            document.body.querySelector('[data-testid="workspace-root-path"]')?.textContent?.trim(),
        ).toBe("/work/audit-case");
    });

    it("registers a directory only after the separate picker returns it, then preflights both execution modes", async () => {
        await mountCreateDialog();
        await chooseDirectory("/work");

        expect(mockedApi.listImportSourceRoots).toHaveBeenCalledTimes(1);
        expect(mockedApi.listImportSources).toHaveBeenCalledWith("/work");
        const rootPath = await bodyEl<HTMLElement>('[data-testid="workspace-root-path"]');
        expect(rootPath.tagName).toBe("SPAN");
        expect(rootPath.textContent?.trim()).toBe("/work");
        expect(document.body.querySelector('[data-testid="directory-picker-dialog"]')).toBeNull();

        await vi.waitFor(() => {
            expect(mockedApi.preflightDirectAttach).toHaveBeenCalledWith({
                hostPath: "/work",
                executionMode: "windows-mxc",
            });
            expect(mockedApi.preflightDirectAttach).toHaveBeenCalledWith({
                hostPath: "/work",
                executionMode: "windows-host",
            });
        });
    });

    it("submits every selected root as a plain path list and never adds primary/secondary root fields", async () => {
        await mountCreateDialog();
        await chooseDirectory("/work");
        await chooseDirectory("/repo");
        await setBodyValue('[data-testid="workspace-create-name"]', "Two roots");

        expect(document.querySelectorAll('[data-testid="workspace-root-row"]')).toHaveLength(2);
        await vi.waitFor(() => expect(submitDisabled()).toBe(false));
        await clickBody('[data-testid="workspace-create-submit"]');
        await vi.waitFor(() => expect(mockedApi.createWorkspace).toHaveBeenCalledTimes(1));

        const payload = mockedApi.createWorkspace.mock.calls[0]![0];
        expect(payload).toEqual(
            expect.objectContaining({
                name: "Two roots",
                storageMode: "direct_attach",
                executionMode: "windows-mxc",
                roots: [{ path: "/work" }, { path: "/repo" }],
                idempotencyKey: expect.any(String),
            }),
        );
        expect(Object.keys(payload)).not.toContain("primaryRoot");
        expect(Object.keys(payload)).not.toContain("secondaryRoots");
    });

    it("validates the name inline and keeps the disabled reason in the footer with aria-describedby", async () => {
        await mountCreateDialog();

        expect(document.body.querySelector('[data-testid="workspace-submit-blocked"]')).toBeNull();
        await setBodyValue('[data-testid="workspace-create-name"]', "   ");
        expect(
            document.body.querySelector('[data-testid="workspace-name-error"]')?.textContent,
        ).toContain(i18n.global.t("validation.principalNameRequired"));
        expect(submitDisabled()).toBe(true);
        const reason = document.body.querySelector('[data-testid="workspace-submit-blocked"]');
        expect(reason?.textContent).toContain(i18n.global.t("workspace.submitBlockedNoRoot"));
        expect(reason?.closest('[data-slot="dialog-footer"]')).toBeTruthy();

        const button = document.body.querySelector(
            '[data-testid="workspace-create-submit"]',
        ) as HTMLButtonElement;
        expect(button.getAttribute("aria-describedby")).toBe("workspace-create-submit-blocked");

        await setBodyValue('[data-testid="workspace-create-name"]', "Demo");
        expect(document.body.querySelector('[data-testid="workspace-name-error"]')).toBeNull();
    });

    it("does not auto-fallback when MXC is unavailable; host execution needs an explicit selection and risk acknowledgement", async () => {
        mockedApi.preflightDirectAttach.mockImplementation(({ executionMode }) =>
            Promise.resolve(
                executionMode === "windows-mxc"
                    ? preflightResult("windows-mxc", false, "MXC_EXECUTABLE_MISSING")
                    : preflightResult("windows-host", true),
            ),
        );
        await mountCreateDialog();
        await chooseDirectory("/work");
        await setBodyValue('[data-testid="workspace-create-name"]', "Host workspace");

        await bodyEl('[data-testid="workspace-mxc-guidance"]');
        const mxc = document.body.querySelector(
            '[data-testid="workspace-execution-mode-mxc"]',
        ) as HTMLButtonElement;
        expect(mxc.disabled).toBe(true);
        expect(submitDisabled()).toBe(true);
        expect(
            document.body.querySelector('[data-testid="workspace-submit-blocked"]')?.textContent,
        ).toContain(i18n.global.t("workspace.executionModeMxc"));

        await clickBody('[data-testid="workspace-switch-to-host"]');
        await bodyEl('[data-testid="workspace-host-risk-ack"]');
        expect(submitDisabled()).toBe(true);
        await clickBody('[data-testid="workspace-host-risk-ack"]');
        await vi.waitFor(() => expect(submitDisabled()).toBe(false));

        await clickBody('[data-testid="workspace-create-submit"]');
        await vi.waitFor(() => expect(mockedApi.createWorkspace).toHaveBeenCalledTimes(1));
        expect(mockedApi.createWorkspace.mock.calls[0]![0]).toEqual(
            expect.objectContaining({
                executionMode: "windows-host",
                acknowledgeNoIsolation: true,
                roots: [{ path: "/work" }],
            }),
        );
    });

    it("attributes a preflight failure to its directory row and blocks creation with a readable reason", async () => {
        mockedApi.preflightDirectAttach.mockRejectedValue(problemError(502, "RUNTIME_UNAVAILABLE"));
        await mountCreateDialog();
        await chooseDirectory("/work");

        const rowError = await bodyEl<HTMLElement>(
            '[data-testid="workspace-root-preflight-error"]',
        );
        expect(rowError.textContent).toContain(i18n.global.t("workspace.runtimeUnavailable"));
        const reason = await bodyEl<HTMLElement>('[data-testid="workspace-submit-blocked"]');
        expect(reason.textContent).toContain(
            i18n.global.t("workspace.submitBlockedInvalidRoot", {
                index: 1,
                reason: i18n.global.t("workspace.runtimeUnavailable"),
            }),
        );
        await setBodyValue('[data-testid="workspace-create-name"]', "Blocked");
        expect(submitDisabled()).toBe(true);
    });

    it("keeps the create error on screen and reuses the same idempotency key on retry", async () => {
        mockedApi.createWorkspace.mockRejectedValue(problemError(502, "RUNTIME_UNAVAILABLE"));
        await mountCreateDialog();
        await chooseDirectory("/work");
        await setBodyValue('[data-testid="workspace-create-name"]', "Retry workspace");
        await vi.waitFor(() => expect(submitDisabled()).toBe(false));

        await clickBody('[data-testid="workspace-create-submit"]');
        await vi.waitFor(() => expect(mockedApi.createWorkspace).toHaveBeenCalledTimes(1));
        await bodyEl('[data-testid="workspace-create-error"]');
        expect(
            document.body.querySelector('[data-testid="workspace-create-error"]')?.textContent,
        ).toContain(i18n.global.t("workspace.runtimeUnavailable"));

        await clickBody('[data-testid="workspace-create-submit"]');
        await vi.waitFor(() => expect(mockedApi.createWorkspace).toHaveBeenCalledTimes(2));
        const first = mockedApi.createWorkspace.mock.calls[0]?.[0];
        const second = mockedApi.createWorkspace.mock.calls[1]?.[0];
        expect(first?.idempotencyKey).toBe(second?.idempotencyKey);
    });

    it("is a modal dialog with an accessible name from its title", async () => {
        await mountCreateDialog();
        expectModalDialog(
            "workspace-create-dialog",
            "dialog",
            i18n.global.t("workspace.addWorkspaceTitle"),
        );
    });

    it("guards the roots and availability summary rows without constraining the fixed enum rows", async () => {
        await mountCreateDialog();
        await chooseDirectory("/work");
        await vi.waitFor(() => {
            expect(
                document.querySelector('[data-testid="workspace-summary-availability"]'),
            ).toBeTruthy();
        });

        const summary = await bodyEl<HTMLElement>('[data-testid="workspace-create-summary"]');
        const rows = Array.from(summary.querySelectorAll(":scope > div")) as HTMLElement[];
        expect(rows).toHaveLength(5);
        const byLabel = (label: string) =>
            rows.find((row) => (row.querySelector("dt")?.textContent ?? "").trim() === label);

        for (const label of [
            i18n.global.t("workspace.summaryDirectory"),
            i18n.global.t("workspace.summaryAvailability"),
        ]) {
            const row = byLabel(label);
            expect(row).toBeTruthy();
            expect(row!.className).toContain("items-start");
            expect(row!.querySelector("dt")!.className).toContain("shrink-0");
        }

        for (const label of [
            i18n.global.t("workspace.summaryStorageMode"),
            i18n.global.t("workspace.summaryExecutionMode"),
            i18n.global.t("workspace.summaryMaturity"),
        ]) {
            const row = byLabel(label);
            expect(row).toBeTruthy();
            expect(row!.className).not.toContain("items-start");
            expect(row!.querySelector("dt")!.className ?? "").not.toContain("shrink-0");
        }
    });
});
