import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";

import { i18n } from "../../../i18n";
import FileStorageRootsPanel from "../FileStorageRootsPanel.vue";
import type { ManifestStorageRoot } from "../../../services/instanceManifest";

const ROOTS: ManifestStorageRoot[] = [
    {
        rootId: "default",
        kind: "local",
        path: "G:/xihe/blobs",
        quotaBytes: 50 * 1024 * 1024 * 1024,
        priority: 0,
        enabled: true,
    },
    {
        rootId: "extra",
        kind: "local",
        path: "G:/xihe/extra",
        quotaBytes: 1024,
        priority: 0,
        enabled: true,
    },
];

describe("FileStorageRootsPanel", () => {
    it("shows every manifest field read-only for an operator without the write atom", () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: true },
            global: { plugins: [i18n] },
        });
        const row = wrapper.get('[data-testid="file-storage-root-0"]');
        expect(row.text()).toContain("default");
        expect(row.text()).toContain("G:/xihe/blobs");
        expect(row.text()).toContain("51200.0 MB");
        expect(row.text()).toContain("优先级 0");
        expect(wrapper.find('[data-testid="file-storage-add"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-remove-0"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-remove-1"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("file-storage.add");
    });

    it("adds a root after local shape and overlap checks pass", async () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: false },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="file-storage-new-root-id"]').setValue("archive");
        await wrapper
            .get('[data-testid="file-storage-new-path"]')
            .setValue(String.raw`G:\xihe\archive\blobs`);
        await wrapper.get('[data-testid="file-storage-add"]').trigger("submit");
        expect(wrapper.emitted("add")?.[0]?.[0]).toEqual({
            rootId: "archive",
            kind: "local",
            path: "G:/xihe/archive/blobs",
            quotaBytes: 50 * 1024 * 1024 * 1024,
            priority: 0,
            enabled: true,
        });
        expect(wrapper.find('[data-testid="file-storage-add-error"]').exists()).toBe(false);
    });

    it("rejects a path that overlaps an existing root", async () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: false },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="file-storage-new-root-id"]').setValue("nested");
        await wrapper
            .get('[data-testid="file-storage-new-path"]')
            .setValue(String.raw`g:\XIHE\extra\child`);
        await wrapper.get('[data-testid="file-storage-add"]').trigger("submit");
        expect(wrapper.find('[data-testid="file-storage-add-error"]').text()).toContain("重叠");
        expect(wrapper.emitted("add")).toBeUndefined();
    });

    it("rejects traversal and duplicate root ids before emitting", async () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: false },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="file-storage-new-root-id"]').setValue("default");
        await wrapper.get('[data-testid="file-storage-new-path"]').setValue("G:/extra");
        await wrapper.get('[data-testid="file-storage-add"]').trigger("submit");
        expect(wrapper.find('[data-testid="file-storage-add-error"]').text()).toContain("重复");
        expect(wrapper.emitted("add")).toBeUndefined();

        await wrapper.get('[data-testid="file-storage-new-root-id"]').setValue("outside");
        await wrapper.get('[data-testid="file-storage-new-path"]').setValue("G:/../escape");
        await wrapper.get('[data-testid="file-storage-add"]').trigger("submit");
        expect(wrapper.find('[data-testid="file-storage-add-error"]').text()).toContain(
            "不能包含 ..",
        );
        expect(wrapper.emitted("add")).toBeUndefined();
    });

    it("emits removal for a non-default root but not for default", async () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: false },
            global: { plugins: [i18n] },
        });
        expect(wrapper.find('[data-testid="file-storage-remove-0"]').exists()).toBe(false);
        await wrapper.get('[data-testid="file-storage-remove-1"]').trigger("click");
        expect(wrapper.emitted("remove")).toEqual([["extra"]]);
    });

    it("does not add while the page is readonly", async () => {
        const wrapper = mount(FileStorageRootsPanel, {
            props: { roots: ROOTS, readonly: true },
            global: { plugins: [i18n] },
        });
        expect(wrapper.find('[data-testid="file-storage-new-path"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-storage-remove-1"]').exists()).toBe(false);
    });
});
