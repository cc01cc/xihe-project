import type { ApiRequestTemplate } from "../../../services/apiRequestTemplates";
import { parseTemplates } from "../../../services/apiRequestTemplates";

/**
 * Read-side projection for the model API request template library.
 *
 * <p>Storage stays in `model-config`: templates come from the `templates` entry,
 * references come from `connectionDefaultTemplates` / `providerModelBindings`, and
 * Session pins come from the Session projection. This module deliberately does not
 * resolve the runtime precedence order; CP's ApiRequestTemplateService remains the
 * owner of that contract.</p>
 */
export const TEMPLATE_SOURCE_LAYERS = [
    "instance",
    "workspace-default",
    "user",
    "workspace",
] as const;

export type TemplateSourceLayer = (typeof TEMPLATE_SOURCE_LAYERS)[number];
export type TemplateBindingLayer = TemplateSourceLayer | "session";
export type TemplateReferenceKind = "connection-default" | "model-binding" | "session-pin";

export const TEMPLATE_LAYER_LABEL_KEYS: Record<TemplateSourceLayer, string> = {
    instance: "resources.modelTemplates.sourceInstance",
    "workspace-default": "resources.modelTemplates.sourceWorkspaceDefault",
    user: "resources.modelTemplates.sourceUser",
    workspace: "resources.modelTemplates.sourceWorkspace",
};

export const TEMPLATE_REFERENCE_LABEL_KEYS: Record<TemplateReferenceKind, string> = {
    "connection-default": "resources.modelTemplates.refKindConnectionDefault",
    "model-binding": "resources.modelTemplates.refKindModelBinding",
    "session-pin": "resources.modelTemplates.refKindSessionPin",
};

export interface TemplateRow extends ApiRequestTemplate {
    layer: TemplateSourceLayer;
    /** Context components carried by the same request-template revision. */
    components?: unknown[];
}

export interface TemplateFamily {
    key: string;
    id: string;
    layer: TemplateSourceLayer;
    name: string;
    revisions: TemplateRow[];
    latest: TemplateRow;
    latestPublished: TemplateRow | null;
    builtin: boolean;
    apiTypeId: string;
    apiTypeVersion: number;
}

const BUILTIN_TEMPLATE_DESCRIPTION_KEYS: Readonly<Record<string, string>> = {
    "Built-in API Request Template (read-only). Copy it to create your own editable template.":
        "resources.modelTemplates.editorBuiltinReadonly",
};

/**
 * Known platform descriptions are wire data but user-facing copy. Translate only the exact
 * published built-in strings; every custom template keeps its own description unchanged.
 */
export function builtinTemplateDescriptionKey(
    row: Pick<TemplateRow, "layer" | "status" | "description">,
): string | null {
    if (row.layer !== "instance" || row.status !== "published") return null;
    const description = row.description?.trim();
    return description ? (BUILTIN_TEMPLATE_DESCRIPTION_KEYS[description] ?? null) : null;
}

export interface TemplateReference {
    kind: TemplateReferenceKind;
    /** Where the binding is stored. Session pins are stored on the Session row. */
    bindingLayer: TemplateBindingLayer;
    /** Where the pinned template definition lives. */
    templateLayer: TemplateSourceLayer;
    templateId: string;
    version: number;
    connectionId?: string;
    connectionLabel?: string;
    model?: string;
    sessionId?: string;
    sessionTitle?: string;
}

export interface TemplateLayerEntries {
    layer: TemplateSourceLayer;
    entries: Record<string, string>;
}

export interface TemplateSessionPin {
    id: string;
    title?: string;
    layer: TemplateSourceLayer;
    templateId: string;
    version: number;
}

export interface ConnectionLabelSource {
    id: string;
    label: string;
}

export interface NewTemplateDraftInput {
    source: TemplateRow;
    name: string;
    description: string;
    bodySource: string;
    status: ApiRequestTemplate["status"];
    /** Copy may explicitly confirm or change the API type; omitted keeps the source type. */
    apiTypeId?: string;
    apiTypeVersion?: number;
    components?: unknown[];
    id?: string;
}

export interface TemplateCopyTypeOption {
    apiTypeId: string;
    apiTypeVersion: number;
    /** Default body for this type, copied from its built-in template. */
    bodySource: string;
    /** Components shipped by the same built-in revision, if any. */
    components?: unknown[];
}

export interface DiffBaseOption {
    id: "previous" | "builtin";
    row: TemplateRow;
    family: TemplateFamily;
}

interface WireTemplateRef {
    layer: TemplateSourceLayer;
    templateId: string;
    version: number;
}

export function isTemplateSourceLayer(value: unknown): value is TemplateSourceLayer {
    return (
        typeof value === "string" && (TEMPLATE_SOURCE_LAYERS as readonly string[]).includes(value)
    );
}

export function templateFamilyKey(row: Pick<TemplateRow, "layer" | "id">): string {
    return `${row.layer}:${row.id}`;
}

export function parseTemplateRows(
    entries: Record<string, string> | undefined,
    layer: TemplateSourceLayer,
): TemplateRow[] {
    return parseTemplates(entries?.templates).map((item) => {
        const components = (item as { components?: unknown }).components;
        const row: TemplateRow = {
            id: item.id,
            version: item.version,
            name: item.name,
            description: item.description,
            apiTypeId: item.apiTypeId,
            apiTypeVersion: item.apiTypeVersion,
            bodySource: item.bodySource,
            status: item.status,
            layer,
        };
        if (Array.isArray(components)) row.components = components;
        return row;
    });
}

export function buildFamilies(rows: readonly TemplateRow[]): TemplateFamily[] {
    const grouped = new Map<string, TemplateRow[]>();
    for (const row of rows) {
        if (!row.id) continue;
        const key = templateFamilyKey(row);
        const list = grouped.get(key) ?? [];
        list.push(row);
        grouped.set(key, list);
    }

    const families: TemplateFamily[] = [];
    for (const [key, list] of grouped) {
        const revisions = [...list].sort((left, right) => right.version - left.version);
        const latest = revisions[0];
        if (!latest) continue;
        const latestPublished = revisions.find((item) => item.status === "published") ?? null;
        families.push({
            key,
            id: latest.id,
            layer: latest.layer,
            name: latest.name,
            revisions,
            latest,
            latestPublished,
            builtin: latest.layer === "instance" && latestPublished !== null,
            apiTypeId: latest.apiTypeId,
            apiTypeVersion: latest.apiTypeVersion,
        });
    }

    return families.sort((left, right) => {
        const source = sourceRank(left.layer) - sourceRank(right.layer);
        if (source !== 0) return source;
        const name = left.name.localeCompare(right.name);
        return name !== 0 ? name : left.id.localeCompare(right.id);
    });
}

export function familyGroupKey(
    layer: TemplateSourceLayer,
): "builtin" | "workspaceDefault" | "mine" | "workspace" {
    if (layer === "instance") return "builtin";
    if (layer === "workspace-default") return "workspaceDefault";
    if (layer === "workspace") return "workspace";
    return "mine";
}

export function collectReferences(
    layers: readonly TemplateLayerEntries[],
    sessions: readonly TemplateSessionPin[] = [],
): TemplateReference[] {
    const references: TemplateReference[] = [];
    for (const { layer, entries } of layers) {
        const defaults = parseJsonRecord(entries.connectionDefaultTemplates);
        for (const [connectionId, value] of Object.entries(defaults)) {
            const ref = normalizeTemplateRef(value);
            if (!ref) continue;
            references.push({
                kind: "connection-default",
                bindingLayer: layer,
                templateLayer: ref.layer,
                templateId: ref.templateId,
                version: ref.version,
                connectionId,
            });
        }

        const bindings = parseJsonRecord(entries.providerModelBindings);
        for (const [connectionId, value] of Object.entries(bindings)) {
            const models = parseJsonRecord(value);
            for (const [model, refValue] of Object.entries(models)) {
                const ref = normalizeTemplateRef(refValue);
                if (!ref) continue;
                references.push({
                    kind: "model-binding",
                    bindingLayer: layer,
                    templateLayer: ref.layer,
                    templateId: ref.templateId,
                    version: ref.version,
                    connectionId,
                    model,
                });
            }
        }
    }

    for (const session of sessions) {
        references.push({
            kind: "session-pin",
            bindingLayer: "session",
            templateLayer: session.layer,
            templateId: session.templateId,
            version: session.version,
            sessionId: session.id,
            sessionTitle: session.title,
        });
    }
    return references;
}

export function attachConnectionLabels(
    references: readonly TemplateReference[],
    connections: readonly ConnectionLabelSource[],
): TemplateReference[] {
    const labels = new Map(connections.map((connection) => [connection.id, connection.label]));
    return references.map((reference) => {
        if (!reference.connectionId) return reference;
        const label = labels.get(reference.connectionId);
        if (!label) return reference;
        return {
            kind: reference.kind,
            bindingLayer: reference.bindingLayer,
            templateLayer: reference.templateLayer,
            templateId: reference.templateId,
            version: reference.version,
            connectionId: reference.connectionId,
            connectionLabel: label,
            model: reference.model,
            sessionId: reference.sessionId,
            sessionTitle: reference.sessionTitle,
        };
    });
}

export function templateReferenceKey(
    layer: TemplateSourceLayer,
    templateId: string,
    version: number,
): string {
    return `${layer}:${templateId}:${version}`;
}

export function indexReferences(
    references: readonly TemplateReference[],
): Map<string, TemplateReference[]> {
    const index = new Map<string, TemplateReference[]>();
    for (const reference of references) {
        const key = templateReferenceKey(
            reference.templateLayer,
            reference.templateId,
            reference.version,
        );
        const list = index.get(key) ?? [];
        list.push(reference);
        index.set(key, list);
    }
    return index;
}

export function refsForRevision(
    index: ReadonlyMap<string, TemplateReference[]>,
    row: Pick<TemplateRow, "layer" | "id" | "version">,
): TemplateReference[] {
    return index.get(templateReferenceKey(row.layer, row.id, row.version)) ?? [];
}

export function refsForFamily(
    index: ReadonlyMap<string, TemplateReference[]>,
    family: TemplateFamily,
): TemplateReference[] {
    const out: TemplateReference[] = [];
    for (const revision of family.revisions) out.push(...refsForRevision(index, revision));
    return out;
}

export function previousRevision(
    family: TemplateFamily,
    row: Pick<TemplateRow, "version">,
): TemplateRow | null {
    const index = family.revisions.findIndex((revision) => revision.version === row.version);
    if (index < 0) return null;
    return family.revisions[index + 1] ?? null;
}

export function findBuiltinFamily(
    families: readonly TemplateFamily[],
    input: { apiTypeId: string; apiTypeVersion: number; excludeKey?: string },
): TemplateFamily | null {
    const candidates = families.filter(
        (family) =>
            family.builtin &&
            family.key !== input.excludeKey &&
            family.latestPublished !== null &&
            family.apiTypeId === input.apiTypeId &&
            family.apiTypeVersion === input.apiTypeVersion,
    );
    candidates.sort(
        (left, right) =>
            (right.latestPublished?.version ?? 0) - (left.latestPublished?.version ?? 0),
    );
    return candidates[0] ?? null;
}

/**
 * Diff bases are discovery aids, not a second resolution order: "previous" compares
 * two revisions of the same family, "builtin" compares a custom row with the newest
 * published platform row for the same API type.
 */
export function diffBaseOptions(
    family: TemplateFamily,
    row: TemplateRow,
    families: readonly TemplateFamily[],
): DiffBaseOption[] {
    const options: DiffBaseOption[] = [];
    const previous = previousRevision(family, row);
    if (previous) options.push({ id: "previous", row: previous, family });
    const builtin = findBuiltinFamily(families, {
        apiTypeId: row.apiTypeId,
        apiTypeVersion: row.apiTypeVersion,
        excludeKey: family.key,
    });
    if (builtin?.latestPublished) {
        options.push({ id: "builtin", row: builtin.latestPublished, family: builtin });
    }
    return options;
}

export function prettyBody(bodySource: string | undefined = ""): string {
    if (!bodySource.trim()) return bodySource;
    try {
        return JSON.stringify(JSON.parse(bodySource), null, 2);
    } catch {
        return bodySource;
    }
}

export function createTemplateDraft(
    input: NewTemplateDraftInput,
): ApiRequestTemplate & { components?: unknown[] } {
    const description = input.description.trim();
    const components = input.components ?? input.source.components;
    return {
        id: input.id ?? createTemplateId(),
        version: 1,
        name: input.name.trim(),
        ...(description ? { description } : {}),
        apiTypeId: input.apiTypeId ?? input.source.apiTypeId,
        apiTypeVersion: input.apiTypeVersion ?? input.source.apiTypeVersion,
        bodySource: input.bodySource,
        status: input.status,
        ...(Array.isArray(components) ? { components } : {}),
    };
}

export function withTemplateRow(
    rows: readonly ApiRequestTemplate[],
    draft: ApiRequestTemplate,
): ApiRequestTemplate[] {
    return [
        ...rows.filter((row) => !(row.id === draft.id && row.version === draft.version)),
        draft,
    ];
}

export function createTemplateId(): string {
    const cryptoApi = globalThis.crypto;
    if (typeof cryptoApi?.randomUUID === "function") return cryptoApi.randomUUID();
    const bytes = new Uint8Array(16);
    if (typeof cryptoApi?.getRandomValues === "function") cryptoApi.getRandomValues(bytes);
    else
        for (let index = 0; index < bytes.length; index += 1)
            bytes[index] = Math.floor(Math.random() * 256);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = [...bytes].map((value) => value.toString(16).padStart(2, "0")).join("");
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function sourceRank(layer: TemplateSourceLayer): number {
    switch (layer) {
        case "instance":
            return 0;
        case "workspace-default":
            return 1;
        case "user":
            return 2;
        case "workspace":
            return 3;
        default:
            return 4;
    }
}

function parseJsonRecord(value: unknown): Record<string, unknown> {
    if (value === undefined || value === null) return {};
    if (typeof value === "string") {
        if (!value.trim()) return {};
        try {
            const parsed: unknown = JSON.parse(value);
            return asRecord(parsed);
        } catch {
            return {};
        }
    }
    return asRecord(value);
}

function asRecord(value: unknown): Record<string, unknown> {
    return value && typeof value === "object" && !Array.isArray(value)
        ? (value as Record<string, unknown>)
        : {};
}

function normalizeTemplateRef(value: unknown): WireTemplateRef | null {
    const record = asRecord(value);
    if (!isTemplateSourceLayer(record.layer)) return null;
    if (typeof record.templateId !== "string" || !record.templateId) return null;
    if (
        typeof record.version !== "number" ||
        !Number.isInteger(record.version) ||
        record.version < 1
    ) {
        return null;
    }
    return {
        layer: record.layer,
        templateId: record.templateId,
        version: record.version,
    };
}
