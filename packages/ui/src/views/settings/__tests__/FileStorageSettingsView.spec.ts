import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { i18n } from "../../../i18n";
import FileStorageRootsPanel from "../../../components/settings/FileStorageRootsPanel.vue";
import FileStorageSettingsView from "../FileStorageSettingsView.vue";
import type * as instanceManifestModule from "../../../services/instanceManifest";
import type { InstanceManifestView, ManifestStorageRoot } from "../../../services/instanceManifest";

const authState = vi.hoisted(() => ({
    canRead: true,
    writable: true,
    status: "ready" as "idle" | "loading" | "ready" | "error",
    ensureSelfPermissions: vi.fn<() => Promise<boolean>>(),
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        canReadInstanceContent: authState.canRead,
        hasInstanceAtom: (atom: string) => atom === "WRITE_INSTANCE_CONTENT" && authState.writable,
        selfPermissionsStatus: authState.status,
        ensureSelfPermissions: authState.ensureSelfPermissions,
    }),
}));

const manifestApi = vi.hoisted(() => ({
    getInstanceManifest: vi.fn<() => Promise<unknown>>(),
    patchInstanceManifest: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
}));

vi.mock("../../../services/instanceManifest", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceManifestModule>();
    return {
        ...actual,
        getInstanceManifest: () => manifestApi.getInstanceManifest(),
        patchInstanceManifest: (...args: unknown[]) => manifestApi.patchInstanceManifest(...args),
    };
});

const SHA = "a".repeat(64);
const ROOT: ManifestStorageRoot = {
    rootId: "default",
    kind: "local",
    path: "G:/xihe/blobs",
    quotaBytes: 1024,
    priority: 0,
    enabled: true,
};
const EXTRA: ManifestStorageRoot = {
    rootId: "extra",
    kind: "local",
    path: "G:/xihe/extra",
    quotaBytes: 2048,
    priority: 1,
    enabled: true,
};

function manifest(overrides: Partial<InstanceManifestView> = {}): InstanceManifestView {
    return {
        schemaVersion: 1,
        instanceId: "11111111-1111-4111-8111-111111111111",
        purpose: "ops",
        description: "main",
        versions: { app: "1.0.0", pg: "17", node: "24", mxc: "1.0" },
        ports: { ui: 1, cp: 2, agent: 3, runtime: 4, pg: 5 },
        storageRoots: [ROOT],
        revision: 4,
        sha256: SHA,
        createdAt: "2026-12-06T00:00:00Z",
        updatedAt: "2026-12-07T00:00:00Z",
        ...overrides,
    };
}

async function mountView() {
    const wrapper = mount(FileStorageSettingsView, { global: { plugins: [i18n] } });
    await flushPromises();
    return wrapper;
}

function addRoot(wrapper: ReturnType<typeof mount>, root: ManifestStorageRoot) {
    wrapper.findComponent(FileStorageRootsPanel).vm.$emit("add", root);
}

describe("FileStorageSettingsView", () => {
    beforeEach(() => {
        authState.canRead = true;
        authState.writable = true;
        authState.status = "ready";
        manifestApi.getInstanceManifest.mockReset();
        manifestApi.patchInstanceManifest.mockReset();
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest(),
            etag: `"${SHA}"`,
        });
    });

    it("loads the typed view and renders revision/roots without dataRoot", async () => {
        const wrapper = await mountView();
        expect(manifestApi.getInstanceManifest).toHaveBeenCalledTimes(1);
        expect(wrapper.get('[data-testid="file-storage-revision"]').text()).toContain("revision 4");
        expect(wrapper.get('[data-testid="file-storage-root-0"]').text()).toContain(
            "G:/xihe/blobs",
        );
        expect(wrapper.text()).not.toContain("secret");
        expect(
            wrapper.get('[data-testid="file-storage-save"]').attributes("disabled"),
        ).toBeDefined();
    });

    it("sends a new root with the observed revision and ETag, then adopts the new revision", async () => {
        manifestApi.patchInstanceManifest.mockResolvedValue({
            view: manifest({
                revision: 5,
                sha256: "b".repeat(64),
                storageRoots: [ROOT, EXTRA],
            }),
            etag: `"${"b".repeat(64)}"`,
        });
        const wrapper = await mountView();
        addRoot(wrapper, EXTRA);
        await flushPromises();
        expect(wrapper.find('[data-testid="file-storage-root-1"]').exists()).toBe(true);
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).toHaveBeenCalledWith(
            {
                expectedRevision: 4,
                expectedSha256: SHA,
                storageRoots: [{ rootId: "extra", path: "G:/xihe/extra" }],
            },
            `"${SHA}"`,
        );
        expect(wrapper.get('[data-testid="file-storage-revision"]').text()).toContain("revision 5");
        expect(wrapper.get('[data-testid="file-storage-result"]').text()).toContain("已保存");
    });

    it("removes a non-default root with the observed revision and ETag", async () => {
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest({ storageRoots: [ROOT, EXTRA] }),
            etag: `"${SHA}"`,
        });
        manifestApi.patchInstanceManifest.mockResolvedValue({
            view: manifest({ revision: 5, sha256: "b".repeat(64), storageRoots: [ROOT] }),
            etag: `"${"b".repeat(64)}"`,
        });
        const wrapper = await mountView();
        await wrapper.get('[data-testid="file-storage-remove-1"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="file-storage-root-1"]').exists()).toBe(false);
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).toHaveBeenCalledWith(
            {
                expectedRevision: 4,
                expectedSha256: SHA,
                removeStorageRootIds: ["extra"],
            },
            `"${SHA}"`,
        );
        expect(wrapper.get('[data-testid="file-storage-revision"]').text()).toContain("revision 5");
    });

    it("rejects a missing default root before sending a write", async () => {
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest({ storageRoots: [EXTRA] }),
            etag: `"${SHA}"`,
        });
        const wrapper = await mountView();
        addRoot(wrapper, { ...EXTRA, rootId: "archive", path: "G:/xihe/archive" });
        await flushPromises();
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).not.toHaveBeenCalled();
        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("files.storage.issueDefaultMissing"),
        );
    });

    it("rejects a disabled default root before sending a write", async () => {
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest({ storageRoots: [{ ...ROOT, enabled: false }] }),
            etag: `"${SHA}"`,
        });
        const wrapper = await mountView();
        addRoot(wrapper, EXTRA);
        await flushPromises();
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).not.toHaveBeenCalled();
        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("files.storage.issueDefaultDisabled"),
        );
    });

    it("rejects a non-positive quota before sending a write", async () => {
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest({ storageRoots: [{ ...ROOT, quotaBytes: 0 }] }),
            etag: `"${SHA}"`,
        });
        const wrapper = await mountView();
        addRoot(wrapper, EXTRA);
        await flushPromises();
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).not.toHaveBeenCalled();
        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("files.storage.issueQuota", { index: 1 }),
        );
    });

    it("keeps the add form reachable when the manifest has no roots", async () => {
        manifestApi.getInstanceManifest.mockResolvedValue({
            view: manifest({ storageRoots: [] }),
            etag: `"${SHA}"`,
        });
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="file-storage-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-storage-add"]').exists()).toBe(true);
        expect(
            (wrapper.get('[data-testid="file-storage-new-root-id"]').element as HTMLInputElement)
                .value,
        ).toBe("default");
    });

    it("does not turn INSTANCE_MANIFEST_UNAVAILABLE into an empty storage-root form", async () => {
        manifestApi.getInstanceManifest.mockRejectedValue({
            problem: {
                status: 503,
                code: "INSTANCE_MANIFEST_UNAVAILABLE",
                detail: "XIHE_LAUNCHER_JAR and XIHE_INSTALL_DIR are not injected",
                requestId: "req-unavailable",
            },
        });
        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("settings.ia.fileStorageUnavailable"),
        );
        expect(wrapper.find('[data-testid="file-storage-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-add"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-save"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-refresh"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("XIHE_LAUNCHER_JAR");

        await wrapper.get('[data-testid="file-storage-refresh"]').trigger("click");
        await flushPromises();
        expect(manifestApi.getInstanceManifest).toHaveBeenCalledTimes(2);
    });

    it("renders a stable conflict message and reloads after a 409", async () => {
        manifestApi.patchInstanceManifest.mockRejectedValue({
            problem: {
                status: 409,
                code: "INSTANCE_MANIFEST_CONFLICT",
                detail: "The instance manifest changed",
                requestId: "req-1",
            },
        });
        const wrapper = await mountView();
        addRoot(wrapper, EXTRA);
        await flushPromises();
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(manifestApi.patchInstanceManifest).toHaveBeenCalledTimes(1);
        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("files.storage.conflict"),
        );
        expect(manifestApi.getInstanceManifest).toHaveBeenCalledTimes(2);
    });

    it("surfaces a server-side path rejection without claiming it is saved", async () => {
        manifestApi.patchInstanceManifest.mockRejectedValue({
            problem: {
                status: 400,
                code: "INVALID_REQUEST",
                detail: "storageRoot 路径重叠或 junction 逃逸",
                requestId: "req-2",
            },
        });
        const wrapper = await mountView();
        addRoot(wrapper, EXTRA);
        await flushPromises();
        await wrapper.get('[data-testid="file-storage-save"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="file-storage-error"]').text()).toContain(
            i18n.global.t("errors.unknownCode"),
        );
        expect(wrapper.text()).toContain("INVALID_REQUEST");
        expect(wrapper.text()).toContain("junction 逃逸");
        expect(wrapper.find('[data-testid="file-storage-result"]').exists()).toBe(false);
    });

    it("renders forbidden without loading when READ_INSTANCE_CONTENT is absent", async () => {
        authState.canRead = false;
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(true);
        expect(manifestApi.getInstanceManifest).not.toHaveBeenCalled();
    });

    it("shows a readonly notice but still loads for a reader without the write atom", async () => {
        authState.writable = false;
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="settings-instance-readonly-notice"]').exists()).toBe(
            true,
        );
        expect(manifestApi.getInstanceManifest).toHaveBeenCalledTimes(1);
        expect(wrapper.find('[data-testid="file-storage-add"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-save"]').exists()).toBe(false);
    });
});
