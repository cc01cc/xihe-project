import { ref } from "vue";
import { request } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { readTemplateConfig } from "../../../services/apiRequestTemplates";
import { listProviderConnections } from "../../../services/providerConnectionService";
import { useSessionStore } from "../../../stores/session";
import type { ProviderConnection } from "../../../types/providerConnection";
import {
    attachConnectionLabels,
    buildFamilies,
    collectReferences,
    isTemplateSourceLayer,
    parseTemplateRows,
    type TemplateFamily,
    type TemplateLayerEntries,
    type TemplateReference,
    type TemplateSessionPin,
    type TemplateSourceLayer,
} from "./templateLibrary";

export type TemplateReadScope = TemplateSourceLayer | "connections" | "sessions";

export interface TemplateReadFailure {
    scope: TemplateReadScope;
    cause: unknown;
}

interface ConfigEntriesResponse {
    entries?: Record<string, string>;
}

export function useModelRequestTemplateLibrary() {
    const loading = ref(false);
    const loadCause = ref<unknown | null>(null);
    const failures = ref<TemplateReadFailure[]>([]);
    const families = ref<TemplateFamily[]>([]);
    const references = ref<TemplateReference[]>([]);
    const connections = ref<ProviderConnection[]>([]);
    const sessionsLoaded = ref(false);
    let generation = 0;

    async function load(explicitWorkspaceId = ""): Promise<void> {
        const token = ++generation;
        loading.value = true;
        loadCause.value = null;
        failures.value = [];

        const workspaceId = explicitWorkspaceId.trim();
        const layerSpecs: Array<{
            layer: TemplateSourceLayer;
            read: () => Promise<Record<string, string>>;
        }> = [
            { layer: "instance", read: () => readTemplateConfig("instance") },
            { layer: "user", read: () => readTemplateConfig("user") },
            {
                layer: "workspace-default",
                read: () => readGlobalLayer("workspace-default"),
            },
        ];
        if (workspaceId) {
            layerSpecs.push({
                layer: "workspace",
                read: () => readWorkspaceLayer(workspaceId),
            });
        }

        const [layerSettled, connectionResult, sessionResult] = await Promise.all([
            Promise.allSettled(layerSpecs.map((spec) => spec.read())),
            listProviderConnections().then(
                (value) => ({ ok: true as const, value }),
                (cause: unknown) => ({ ok: false as const, cause }),
            ),
            loadVisibleSessions(workspaceId).then(
                (value) => ({ ok: true as const, value }),
                (cause: unknown) => ({ ok: false as const, cause }),
            ),
        ]);
        if (token !== generation) return;

        const layerEntries: TemplateLayerEntries[] = [];
        let succeeded = 0;
        layerSettled.forEach((result, index) => {
            const spec = layerSpecs[index];
            if (!spec) return;
            if (result.status === "fulfilled") {
                succeeded += 1;
                layerEntries.push({ layer: spec.layer, entries: result.value });
                return;
            }
            failures.value.push({ scope: spec.layer, cause: result.reason });
        });

        if (succeeded === 0) {
            const firstFailure = layerSettled.find((result) => result.status === "rejected");
            loadCause.value =
                firstFailure?.status === "rejected"
                    ? firstFailure.reason
                    : new Error("No model request template layer could be read");
            families.value = [];
            references.value = [];
            connections.value = [];
            sessionsLoaded.value = false;
            loading.value = false;
            return;
        }

        let loadedConnections: ProviderConnection[] = [];
        if (connectionResult.ok) {
            loadedConnections = connectionResult.value.connections;
        } else {
            failures.value.push({ scope: "connections", cause: connectionResult.cause });
        }

        let sessions: TemplateSessionPin[] = [];
        if (sessionResult.ok) {
            sessions = sessionResult.value;
            sessionsLoaded.value = true;
        } else {
            sessionsLoaded.value = false;
            failures.value.push({ scope: "sessions", cause: sessionResult.cause });
        }

        const rows = layerEntries.flatMap(({ layer, entries }) =>
            parseTemplateRows(entries, layer),
        );
        families.value = buildFamilies(rows);
        references.value = attachConnectionLabels(
            collectReferences(layerEntries, sessions),
            loadedConnections.map((connection) => ({
                id: connection.id,
                label: connection.label,
            })),
        );
        connections.value = loadedConnections;
        for (const failure of failures.value) {
            logger.warn(`Model request template read failed: ${failure.scope}`, failure.cause);
        }
        loading.value = false;
    }

    return {
        loading,
        loadCause,
        failures,
        families,
        references,
        connections,
        sessionsLoaded,
        load,
    };
}

async function readGlobalLayer(layer: "workspace-default"): Promise<Record<string, string>> {
    const query = new URLSearchParams({ layer, includeMeta: "true" });
    const body = await request<ConfigEntriesResponse>(`/config/model-config?${query}`);
    return body.entries ?? {};
}

async function readWorkspaceLayer(workspaceId: string): Promise<Record<string, string>> {
    const query = new URLSearchParams({ layer: "workspace", includeMeta: "true" });
    const body = await request<ConfigEntriesResponse>(
        `/workspaces/${encodeURIComponent(workspaceId)}/config/model-config?${query}`,
    );
    return body.entries ?? {};
}

/**
 * Session pins are an optional projection. When the tab has no workspace the workspace-scoped
 * session list answers `409 WORKSPACE_CONTEXT_REQUIRED`; read the dedicated workspaceless scope
 * instead. Even with a workspace, this optional call suppresses the global picker redirect so a
 * failed projection only degrades the reference list instead of taking the whole page away.
 */
async function loadVisibleSessions(workspaceId: string): Promise<TemplateSessionPin[]> {
    const store = useSessionStore();
    let rows: typeof store.sessions;
    if (!workspaceId) {
        rows = await store.loadWorkspacelessSessions();
    } else {
        if (store.sessions.length === 0) {
            await store.loadSessions({ suppressWorkspaceContextRecovery: true });
        }
        rows = store.sessions;
    }

    const pins: TemplateSessionPin[] = [];
    for (const session of rows) {
        if (!session.contextTemplateId) continue;
        if (session.contextTemplateVersion == null) continue;
        if (!isTemplateSourceLayer(session.contextTemplateLayer)) continue;
        pins.push({
            id: session.id,
            title: session.title,
            layer: session.contextTemplateLayer,
            templateId: session.contextTemplateId,
            version: session.contextTemplateVersion,
        });
    }
    return pins;
}
