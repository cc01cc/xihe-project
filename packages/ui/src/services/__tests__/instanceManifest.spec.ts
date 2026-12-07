import { beforeEach, describe, expect, it, vi } from "vitest";

import {
    getInstanceManifest,
    normalizeManifestPath,
    patchInstanceManifest,
    validateStorageRoots,
} from "../instanceManifest";

const request = vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>();

vi.mock("../../composables/api", () => ({
    request: (path: string, options?: RequestInit) => request(path, options),
}));

const SHA = "c".repeat(64);

const view = {
    schemaVersion: 1,
    instanceId: "11111111-1111-4111-8111-111111111111",
    purpose: "ops",
    description: "main",
    dataRoot: "G:/secret/host-root",
    versions: { app: "1.0.0", pg: "17", node: "24", mxc: "1.0" },
    ports: { ui: 1, cp: 2, agent: 3, runtime: 4, pg: 5 },
    storageRoots: [
        {
            rootId: "default",
            kind: "local",
            path: "G:/xihe/blobs",
            quotaBytes: 1024,
            priority: 0,
            enabled: true,
        },
    ],
    labels: {},
    notes: [],
    revision: 9,
    sha256: SHA,
    createdAt: "2026-12-06T00:00:00Z",
    updatedAt: "2026-12-07T00:00:00Z",
};

describe("instance manifest typed client", () => {
    beforeEach(() => request.mockReset());

    it("keeps the host dataRoot out of the UI-facing read shape", async () => {
        request.mockResolvedValue(view);
        const read = await getInstanceManifest();
        expect(read.etag).toBe(`"${SHA}"`);
        expect(read.view.revision).toBe(9);
        expect("dataRoot" in read.view).toBe(false);
        expect(read.view.storageRoots[0]?.path).toBe("G:/xihe/blobs");
    });

    it("sends both the revision and the strong ETag on a write", async () => {
        request.mockResolvedValue({ ...view, revision: 10, sha256: "d".repeat(64) });
        await patchInstanceManifest(
            {
                expectedRevision: 9,
                expectedSha256: SHA,
                storageRoots: view.storageRoots,
            },
            `"${SHA}"`,
        );
        expect(request).toHaveBeenCalledWith("/instance/manifest", {
            method: "PATCH",
            headers: { "If-Match": `"${SHA}"` },
            body: JSON.stringify({
                expectedRevision: 9,
                expectedSha256: SHA,
                storageRoots: view.storageRoots,
            }),
        });
    });

    it("fails closed when the manifest envelope or a nested root is malformed", async () => {
        request.mockResolvedValueOnce({});
        await expect(getInstanceManifest()).rejects.toMatchObject({
            name: "ApiPayloadValidationError",
            code: "API_PAYLOAD_INVALID",
            boundary: "instance-manifest",
        });

        request.mockResolvedValueOnce({
            ...view,
            storageRoots: [{ ...view.storageRoots[0], quotaBytes: "1024" }],
        });
        await expect(getInstanceManifest()).rejects.toMatchObject({
            name: "ApiPayloadValidationError",
            code: "API_PAYLOAD_INVALID",
            boundary: "instance-manifest",
        });
    });

    it("normalizes Windows separators before comparing paths", () => {
        expect(normalizeManifestPath("G:\\xihe\\blobs\\")).toBe("G:/xihe/blobs");
        expect(normalizeManifestPath("G://xihe///blobs//")).toBe("G:/xihe/blobs");
    });

    it("flags duplicates, a missing/disabled default, bad quota and overlapping paths", () => {
        const roots = [
            {
                rootId: "default",
                kind: "local",
                path: "G:/blobs",
                quotaBytes: 1,
                priority: 0,
                enabled: false,
            },
            {
                rootId: "extra",
                kind: "local",
                path: "g:/BLOBS/child",
                quotaBytes: 0,
                priority: 1,
                enabled: true,
            },
            {
                rootId: "extra",
                kind: "local",
                path: "relative/path",
                quotaBytes: 1,
                priority: 2,
                enabled: true,
            },
            {
                rootId: "bad id",
                kind: "local",
                path: "G:/../escape",
                quotaBytes: 1,
                priority: 3,
                enabled: true,
            },
        ];
        const issues = validateStorageRoots(roots);
        expect(issues.map((issue) => issue.code)).toEqual(
            expect.arrayContaining([
                "default-disabled",
                "quota-not-positive",
                "root-id-duplicate",
                "path-overlap",
                "root-id-format",
                "path-parent-segment",
            ]),
        );
        expect(validateStorageRoots([{ ...roots[0]!, enabled: true }])).toEqual([]);
    });
});
