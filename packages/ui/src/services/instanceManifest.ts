import { request } from "../composables/api";
import { parseInstanceManifestPayload } from "./apiPayloadValidation";
import type { components } from "../types/generated/openapi";

/**
 * task-2032: the typed client for task-2031's launcher-owned instance manifest.
 *
 * <p>This module never reads `instance.json`: the control plane projects the launcher's
 * canonical manifest and enforces compare-and-set. The client only carries the revision /
 * ETag the caller just read, and refuses to invent one.</p>
 */

type ManifestWire = components["schemas"];

export type ManifestStorageRoot = ManifestWire["InstanceManifestStorageRoot"];
export type ManifestStorageRootAdd = ManifestWire["InstanceManifestStorageRootPatch"];

export type InstanceManifestView = Omit<
    ManifestWire["InstanceManifestView"],
    "dataRoot" | "labels" | "notes"
>;

/**
 * Only these fields are writable through the typed endpoint. `instanceId`, `dataRoot`,
 * `ports` and `versions` are deliberately absent: the launcher schema keeps them immutable.
 * The read type also omits `dataRoot`, so a settings page cannot render a host path it has
 * no business showing.
 */
export interface InstanceManifestPatch {
    expectedRevision: number;
    expectedSha256: string;
    storageRoots?: ManifestStorageRootAdd[];
    removeStorageRootIds?: string[];
}

export interface ManifestRead {
    view: InstanceManifestView;
    etag: string;
}

export const MANIFEST_STORAGE_ROOT_FIELDS = [
    "rootId",
    "kind",
    "path",
    "quotaBytes",
    "priority",
    "enabled",
] as const;

const ROOT_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;

export type ManifestValidationIssue =
    | { code: "root-id-format"; index: number }
    | { code: "root-id-duplicate"; index: number }
    | { code: "default-missing" }
    | { code: "default-disabled" }
    | { code: "quota-not-positive"; index: number }
    | { code: "path-empty"; index: number }
    | { code: "path-not-absolute"; index: number }
    | { code: "path-parent-segment"; index: number }
    | { code: "path-overlap"; index: number; other: number };

/** Windows paths may arrive with backslashes; comparisons use `/` and a case-folded key. */
export function normalizeManifestPath(value: string): string {
    const slashed = value.trim().split("\\").join("/");
    const collapsed = slashed.replace(/\/+/g, "/");
    return collapsed.length > 1 ? collapsed.replace(/\/$/, "") : collapsed;
}

export function manifestPathKey(value: string): string {
    return normalizeManifestPath(value).toLowerCase();
}

function isAbsolutePath(value: string): boolean {
    const normalized = normalizeManifestPath(value);
    return /^[A-Za-z]:\//.test(normalized) || normalized.startsWith("/");
}

/**
 * Client-side preflight for the fields the endpoint and launcher both reject. It is not a
 * substitute for the launcher's realpath/junction check or the cross-instance overlap scan:
 * those stay server-side, and a save must still go through the typed endpoint.
 */
export function validateStorageRoots(
    roots: readonly ManifestStorageRoot[],
): ManifestValidationIssue[] {
    const issues: ManifestValidationIssue[] = [];
    const ids = new Set<string>();
    let hasDefault = false;
    for (const [index, root] of roots.entries()) {
        const rootId = root.rootId.trim();
        if (!ROOT_ID.test(rootId)) {
            issues.push({ code: "root-id-format", index });
        } else if (ids.has(rootId)) {
            issues.push({ code: "root-id-duplicate", index });
        } else {
            ids.add(rootId);
        }
        if (rootId === "default") {
            hasDefault = true;
            if (!root.enabled) issues.push({ code: "default-disabled" });
        }
        if (!Number.isInteger(root.quotaBytes) || root.quotaBytes <= 0) {
            issues.push({ code: "quota-not-positive", index });
        }
        const path = normalizeManifestPath(root.path);
        if (path === "") {
            issues.push({ code: "path-empty", index });
            continue;
        }
        if (!isAbsolutePath(path)) issues.push({ code: "path-not-absolute", index });
        if (path.split("/").includes("..")) issues.push({ code: "path-parent-segment", index });
    }
    if (!hasDefault) issues.push({ code: "default-missing" });
    const keys = roots.map((root) => manifestPathKey(root.path));
    for (let left = 0; left < keys.length; left += 1) {
        for (let right = left + 1; right < keys.length; right += 1) {
            const a = keys[left]!;
            const b = keys[right]!;
            if (a === "" || b === "") continue;
            if (a === b || a.startsWith(`${b}/`) || b.startsWith(`${a}/`)) {
                issues.push({ code: "path-overlap", index: right, other: left });
            }
        }
    }
    return issues;
}

/** The view shape the UI consumes: host-only fields such as `dataRoot` are dropped. */
function toView(raw: unknown): InstanceManifestView {
    const manifest = parseInstanceManifestPayload(raw);
    return {
        schemaVersion: manifest.schemaVersion,
        instanceId: manifest.instanceId,
        purpose: manifest.purpose,
        description: manifest.description,
        versions: manifest.versions,
        ports: manifest.ports,
        storageRoots: manifest.storageRoots,
        revision: manifest.revision,
        sha256: manifest.sha256,
        createdAt: manifest.createdAt,
        updatedAt: manifest.updatedAt,
    };
}

export async function getInstanceManifest(): Promise<ManifestRead> {
    const response = await request<unknown>("/instance/manifest");
    const view = toView(response);
    return { view, etag: `"${view.sha256}"` };
}

export async function patchInstanceManifest(
    patch: InstanceManifestPatch,
    etag: string,
): Promise<ManifestRead> {
    const response = await request<unknown>("/instance/manifest", {
        method: "PATCH",
        headers: { "If-Match": etag },
        body: JSON.stringify(patch),
    });
    const view = toView(response);
    return { view, etag: `"${view.sha256}"` };
}
