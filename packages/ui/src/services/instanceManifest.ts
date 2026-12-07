import { request } from "../composables/api";

/**
 * task-2032: the typed client for task-2031's launcher-owned instance manifest.
 *
 * <p>This module never reads `instance.json`: the control plane projects the launcher's
 * canonical manifest and enforces compare-and-set. The client only carries the revision /
 * ETag the caller just read, and refuses to invent one.</p>
 */

export interface ManifestStorageRoot {
    rootId: string;
    kind: string;
    path: string;
    quotaBytes: number;
    priority: number;
    enabled: boolean;
}

export interface InstanceManifestView {
    schemaVersion: number;
    instanceId: string;
    purpose: string;
    description: string;
    versions: { app: string; pg: string; node: string; mxc: string };
    ports: { ui: number; cp: number; agent: number; runtime: number; pg: number };
    storageRoots: ManifestStorageRoot[];
    revision: number;
    sha256: string;
    createdAt: string;
    updatedAt: string;
}

/**
 * Only these fields are writable through the typed endpoint. `instanceId`, `dataRoot`,
 * `ports` and `versions` are deliberately absent: the launcher schema keeps them immutable.
 * The read type also omits `dataRoot`, so a settings page cannot render a host path it has
 * no business showing.
 */
export interface InstanceManifestPatch {
    expectedRevision: number;
    expectedSha256: string;
    storageRoots?: ManifestStorageRoot[];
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
    const value = raw as Partial<InstanceManifestView> & { storageRoots?: unknown };
    const roots = Array.isArray(value.storageRoots)
        ? value.storageRoots.map((entry) => {
              const root = entry as Partial<ManifestStorageRoot>;
              return {
                  rootId: String(root.rootId ?? ""),
                  kind: String(root.kind ?? "local"),
                  path: String(root.path ?? ""),
                  quotaBytes: Number(root.quotaBytes ?? 0),
                  priority: Number(root.priority ?? 0),
                  enabled: Boolean(root.enabled),
              };
          })
        : [];
    return {
        schemaVersion: Number(value.schemaVersion ?? 0),
        instanceId: String(value.instanceId ?? ""),
        purpose: String(value.purpose ?? ""),
        description: String(value.description ?? ""),
        versions: {
            app: String(value.versions?.app ?? ""),
            pg: String(value.versions?.pg ?? ""),
            node: String(value.versions?.node ?? ""),
            mxc: String(value.versions?.mxc ?? ""),
        },
        ports: {
            ui: Number(value.ports?.ui ?? 0),
            cp: Number(value.ports?.cp ?? 0),
            agent: Number(value.ports?.agent ?? 0),
            runtime: Number(value.ports?.runtime ?? 0),
            pg: Number(value.ports?.pg ?? 0),
        },
        storageRoots: roots,
        revision: Number(value.revision ?? 0),
        sha256: String(value.sha256 ?? ""),
        createdAt: String(value.createdAt ?? ""),
        updatedAt: String(value.updatedAt ?? ""),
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
