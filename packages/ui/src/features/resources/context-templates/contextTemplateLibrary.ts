export const CONTEXT_TEMPLATE_LAYERS = [
    "instance",
    "user",
    "workspace-default",
    "workspace",
] as const;

export type ContextTemplateLayer = (typeof CONTEXT_TEMPLATE_LAYERS)[number];
export type ContextTemplateBindingKind =
    | "instance-default"
    | "user-default"
    | "provider-model-default"
    | "session-pin";

export const CONTEXT_TEMPLATE_LAYER_LABEL_KEYS: Record<ContextTemplateLayer, string> = {
    instance: "resources.contextTemplates.layerInstance",
    user: "resources.contextTemplates.layerUser",
    "workspace-default": "resources.contextTemplates.layerWorkspaceDefault",
    workspace: "resources.contextTemplates.layerWorkspace",
};

export const CONTEXT_TEMPLATE_BINDING_LABEL_KEYS: Record<ContextTemplateBindingKind, string> = {
    "instance-default": "resources.contextTemplates.refKindInstanceDefault",
    "user-default": "resources.contextTemplates.refKindUserDefault",
    "provider-model-default": "resources.contextTemplates.refKindProviderModelDefault",
    "session-pin": "resources.contextTemplates.refKindSessionPin",
};

export interface ContextTemplateComponent {
    instanceId: string;
    type: string;
    enabled: boolean;
    config: Record<string, unknown>;
}

export interface ContextTemplateRevision {
    id: string;
    version: number;
    name: string;
    description: string;
    document: string;
    components: ContextTemplateComponent[];
}

export interface ContextTemplateRow extends ContextTemplateRevision {
    layer: ContextTemplateLayer;
}

export interface ContextTemplateRef {
    layer: string;
    templateId: string;
    version: number;
}

export interface ProviderModelContextDefault extends ContextTemplateRef {
    provider: string;
    model: string;
}

export interface ContextTemplateLayerData {
    layer: ContextTemplateLayer;
    rows: ContextTemplateRow[];
    defaultTemplate: ContextTemplateRef | null;
    userDefault: ContextTemplateRef | null;
    providerModelDefaults: ProviderModelContextDefault[];
    issues: string[];
}

export interface ContextTemplateFamily {
    key: string;
    id: string;
    layer: ContextTemplateLayer;
    name: string;
    revisions: ContextTemplateRow[];
    latest: ContextTemplateRow;
}

export interface ContextTemplateBinding {
    kind: ContextTemplateBindingKind;
    bindingLayer: ContextTemplateLayer;
    templateLayer: ContextTemplateLayer;
    templateId: string;
    version: number;
    provider?: string;
    model?: string;
    sessionId?: string;
    sessionTitle?: string;
}

export interface ContextTemplateSessionPin {
    id: string;
    title?: string;
    layer: ContextTemplateLayer;
    templateId: string;
    version: number;
}

interface ParseContext {
    layer: ContextTemplateLayer;
    issues: string[];
}

interface ComponentParseContext extends ParseContext {
    templateId: string;
    version: number;
}

export function isContextTemplateLayer(value: unknown): value is ContextTemplateLayer {
    return (
        typeof value === "string" && (CONTEXT_TEMPLATE_LAYERS as readonly string[]).includes(value)
    );
}

export function contextTemplateFamilyKey(row: Pick<ContextTemplateRow, "layer" | "id">): string {
    return `${row.layer}:${row.id}`;
}

export function parseContextTemplateLayer(
    entries: Record<string, string> | undefined,
    layer: ContextTemplateLayer,
): ContextTemplateLayerData {
    const issues: string[] = [];
    const context: ParseContext = { layer, issues };
    const templateValue = readJson(entries?.templates, "templates", context);
    const rows: ContextTemplateRow[] = [];
    if (Array.isArray(templateValue)) {
        templateValue.forEach((value, index) => {
            const parsed = parseRevision(value, index, context);
            if (parsed) rows.push(parsed);
        });
    } else if (templateValue !== undefined) {
        issues.push(`${layer}.templates is not an array`);
    }

    const defaultTemplate = parseRef(
        readJson(entries?.defaultTemplate, "defaultTemplate", context),
        "defaultTemplate",
        context,
    );
    const userDefault = parseRef(
        readJson(entries?.userDefault, "userDefault", context),
        "userDefault",
        context,
    );
    const providerValue = readJson(
        entries?.providerModelDefaults,
        "providerModelDefaults",
        context,
    );
    const providerModelDefaults: ProviderModelContextDefault[] = [];
    if (Array.isArray(providerValue)) {
        providerValue.forEach((value, index) => {
            const parsed = parseProviderDefault(value, index, context);
            if (parsed) providerModelDefaults.push(parsed);
        });
    } else if (providerValue !== undefined) {
        issues.push(`${layer}.providerModelDefaults is not an array`);
    }

    return {
        layer,
        rows,
        defaultTemplate,
        userDefault,
        providerModelDefaults,
        issues,
    };
}

export function buildContextTemplateFamilies(
    layers: readonly ContextTemplateLayerData[],
): ContextTemplateFamily[] {
    const grouped = new Map<string, ContextTemplateRow[]>();
    for (const data of layers) {
        for (const row of data.rows) {
            const key = contextTemplateFamilyKey(row);
            const revisions = grouped.get(key) ?? [];
            revisions.push(row);
            grouped.set(key, revisions);
        }
    }

    const families: ContextTemplateFamily[] = [];
    for (const [key, unsorted] of grouped) {
        const revisions = [...unsorted].sort((left, right) => right.version - left.version);
        const latest = revisions[0];
        if (!latest) continue;
        families.push({
            key,
            id: latest.id,
            layer: latest.layer,
            name: latest.name,
            revisions,
            latest,
        });
    }

    return families.sort((left, right) => {
        const layer = layerRank(left.layer) - layerRank(right.layer);
        if (layer !== 0) return layer;
        const name = left.name.localeCompare(right.name);
        return name !== 0 ? name : left.id.localeCompare(right.id);
    });
}

export function collectContextTemplateBindings(
    layers: readonly ContextTemplateLayerData[],
    sessions: readonly ContextTemplateSessionPin[] = [],
): ContextTemplateBinding[] {
    const bindings: ContextTemplateBinding[] = [];
    for (const data of layers) {
        if (data.layer === "instance" && data.defaultTemplate) {
            bindings.push(fromRef(data.defaultTemplate, "instance-default", "instance"));
        }
        if (data.layer === "user" && data.userDefault) {
            bindings.push(fromRef(data.userDefault, "user-default", "user"));
        }
        if (data.layer === "user") {
            for (const providerDefault of data.providerModelDefaults) {
                bindings.push({
                    ...fromRef(providerDefault, "provider-model-default", "user"),
                    provider: providerDefault.provider,
                    model: providerDefault.model,
                });
            }
        }
    }

    for (const session of sessions) {
        bindings.push({
            kind: "session-pin",
            bindingLayer: session.layer,
            templateLayer: session.layer,
            templateId: session.templateId,
            version: session.version,
            sessionId: session.id,
            sessionTitle: session.title,
        });
    }
    return bindings;
}

export function bindingsForRevision(
    bindings: readonly ContextTemplateBinding[],
    row: Pick<ContextTemplateRow, "layer" | "id" | "version">,
): ContextTemplateBinding[] {
    return bindings.filter(
        (binding) =>
            binding.templateLayer === row.layer &&
            binding.templateId === row.id &&
            binding.version === row.version,
    );
}

export function bindingsForFamily(
    bindings: readonly ContextTemplateBinding[],
    family: Pick<ContextTemplateFamily, "layer" | "id" | "revisions">,
): ContextTemplateBinding[] {
    return bindings.filter(
        (binding) =>
            binding.templateLayer === family.layer &&
            binding.templateId === family.id &&
            family.revisions.some((revision) => revision.version === binding.version),
    );
}

export function bindingCountsByFamily(
    bindings: readonly ContextTemplateBinding[],
): Map<string, number> {
    const counts = new Map<string, number>();
    for (const binding of bindings) {
        const key = `${binding.templateLayer}:${binding.templateId}`;
        counts.set(key, (counts.get(key) ?? 0) + 1);
    }
    return counts;
}

export function bindingCountsByRevision(
    bindings: readonly ContextTemplateBinding[],
    family: ContextTemplateFamily,
): Map<number, number> {
    const counts = new Map<number, number>();
    for (const revision of family.revisions) {
        counts.set(revision.version, bindingsForRevision(bindings, revision).length);
    }
    return counts;
}

export function prettyContextTemplateRevision(revision: ContextTemplateRevision): string {
    return JSON.stringify(revision, null, 2);
}

function fromRef(
    ref: ContextTemplateRef,
    kind: ContextTemplateBindingKind,
    bindingLayer: ContextTemplateLayer,
): ContextTemplateBinding {
    return {
        kind,
        bindingLayer,
        templateLayer: isContextTemplateLayer(ref.layer) ? ref.layer : bindingLayer,
        templateId: ref.templateId,
        version: ref.version,
    };
}

function parseRevision(
    value: unknown,
    index: number,
    context: ParseContext,
): ContextTemplateRow | null {
    if (!isRecord(value)) {
        context.issues.push(`${context.layer}.templates[${index}] is not an object`);
        return null;
    }
    const id = readString(value.id);
    const version = readPositiveInteger(value.version);
    if (!id || version === null) {
        context.issues.push(`${context.layer}.templates[${index}] has no valid id/version`);
        return null;
    }
    const components: ContextTemplateComponent[] = [];
    if (Array.isArray(value.components)) {
        value.components.forEach((component, componentIndex) => {
            const parsed = parseComponent(component, componentIndex, {
                ...context,
                templateId: id,
                version,
            });
            if (parsed) components.push(parsed);
        });
    } else {
        context.issues.push(`${context.layer}.templates[${index}].components is not an array`);
    }

    return {
        id,
        version,
        name: readString(value.name) ?? id,
        description: readString(value.description) ?? "",
        document: readString(value.document) ?? "",
        components,
        layer: context.layer,
    };
}

function parseComponent(
    value: unknown,
    index: number,
    context: ComponentParseContext,
): ContextTemplateComponent | null {
    if (!isRecord(value)) {
        context.issues.push(
            `${context.layer}:${context.templateId}@${context.version}.components[${index}] is not an object`,
        );
        return null;
    }
    const instanceId = readString(value.instanceId);
    const type = readString(value.type);
    if (!instanceId || !type) {
        context.issues.push(
            `${context.layer}:${context.templateId}@${context.version}.components[${index}] has no instanceId/type`,
        );
        return null;
    }
    return {
        instanceId,
        type,
        enabled: value.enabled === true,
        config: isRecord(value.config) ? value.config : {},
    };
}

function parseRef(value: unknown, key: string, context: ParseContext): ContextTemplateRef | null {
    if (value === undefined) return null;
    if (!isRecord(value)) {
        context.issues.push(`${context.layer}.${key} is not an object`);
        return null;
    }
    const refLayer = readString(value.layer);
    const templateId = readString(value.templateId);
    const version = readPositiveInteger(value.version);
    if (!refLayer || !templateId || version === null) {
        context.issues.push(`${context.layer}.${key} has no valid layer/templateId/version`);
        return null;
    }
    return { layer: refLayer, templateId, version };
}

function parseProviderDefault(
    value: unknown,
    index: number,
    context: ParseContext,
): ProviderModelContextDefault | null {
    if (!isRecord(value)) {
        context.issues.push(`${context.layer}.providerModelDefaults[${index}] is not an object`);
        return null;
    }
    const provider = readString(value.provider);
    const model = readString(value.model);
    const templateId = readString(value.templateId);
    const version = readPositiveInteger(value.version);
    if (!provider || !model || !templateId || version === null) {
        context.issues.push(
            `${context.layer}.providerModelDefaults[${index}] has no valid provider/model/templateId/version`,
        );
        return null;
    }
    return { layer: context.layer, templateId, version, provider, model };
}

function readJson(value: string | undefined, key: string, context: ParseContext): unknown {
    if (value === undefined) return undefined;
    try {
        return JSON.parse(value) as unknown;
    } catch {
        context.issues.push(`${context.layer}.${key} is not valid JSON`);
        return undefined;
    }
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

function readString(value: unknown): string | null {
    return typeof value === "string" && value.trim() !== "" ? value : null;
}

function readPositiveInteger(value: unknown): number | null {
    return typeof value === "number" && Number.isInteger(value) && value >= 1 ? value : null;
}

function layerRank(layer: ContextTemplateLayer): number {
    return CONTEXT_TEMPLATE_LAYERS.indexOf(layer);
}
