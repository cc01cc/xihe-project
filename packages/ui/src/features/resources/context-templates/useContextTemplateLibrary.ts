import { ref } from "vue";
import { request } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { useAuthStore } from "../../../stores/auth";
import { useSessionStore } from "../../../stores/session";
import {
    buildContextTemplateFamilies,
    collectContextTemplateBindings,
    isContextTemplateLayer,
    parseContextTemplateLayer,
    type ContextTemplateBinding,
    type ContextTemplateFamily,
    type ContextTemplateLayer,
    type ContextTemplateLayerData,
    type ContextTemplateSessionPin,
} from "./contextTemplateLibrary";

export type ContextTemplateReadScope = ContextTemplateLayer | "sessions";
export type ContextTemplateSkipReason = "permission" | "workspace";

export interface ContextTemplateReadFailure {
    scope: ContextTemplateReadScope;
    cause: unknown;
}

export interface ContextTemplateReadSkip {
    scope: ContextTemplateLayer;
    reason: ContextTemplateSkipReason;
}

interface ConfigEntriesResponse {
    entries?: Record<string, string>;
}

export function useContextTemplateLibrary() {
    const auth = useAuthStore();
    const loading = ref(false);
    const loadCause = ref<unknown | null>(null);
    const failures = ref<ContextTemplateReadFailure[]>([]);
    const skipped = ref<ContextTemplateReadSkip[]>([]);
    const parseIssues = ref<string[]>([]);
    const families = ref<ContextTemplateFamily[]>([]);
    const bindings = ref<ContextTemplateBinding[]>([]);
    const sessionsLoaded = ref(false);
    let generation = 0;

    async function load(explicitWorkspaceId = ""): Promise<void> {
        const token = ++generation;
        loading.value = true;
        loadCause.value = null;
        failures.value = [];
        skipped.value = [];
        parseIssues.value = [];

        const workspaceId = explicitWorkspaceId.trim();
        const layerSpecs: Array<{
            layer: ContextTemplateLayer;
            read: () => Promise<Record<string, string>>;
        }> = [];
        if (auth.canReadInstanceContent) {
            layerSpecs.push({
                layer: "instance",
                read: () => readGlobalLayer("instance"),
            });
            layerSpecs.push({
                layer: "workspace-default",
                read: () => readGlobalLayer("workspace-default"),
            });
        } else {
            skipped.value.push({ scope: "instance", reason: "permission" });
            skipped.value.push({ scope: "workspace-default", reason: "permission" });
        }
        layerSpecs.push({ layer: "user", read: () => readGlobalLayer("user") });
        if (workspaceId) {
            layerSpecs.push({
                layer: "workspace",
                read: () => readWorkspaceLayer(workspaceId),
            });
        } else {
            skipped.value.push({ scope: "workspace", reason: "workspace" });
        }

        const [layerSettled, sessionResult] = await Promise.all([
            Promise.allSettled(layerSpecs.map((spec) => spec.read())),
            loadVisibleSessions(workspaceId).then(
                (value) => ({ ok: true as const, value }),
                (cause: unknown) => ({ ok: false as const, cause }),
            ),
        ]);
        if (token !== generation) return;

        const layerData: ContextTemplateLayerData[] = [];
        layerSettled.forEach((result, index) => {
            const spec = layerSpecs[index];
            if (!spec) return;
            if (result.status === "fulfilled") {
                layerData.push(parseContextTemplateLayer(result.value, spec.layer));
                return;
            }
            failures.value.push({ scope: spec.layer, cause: result.reason });
        });

        if (layerData.length === 0) {
            const firstFailure = layerSettled.find((result) => result.status === "rejected");
            loadCause.value =
                firstFailure?.status === "rejected"
                    ? firstFailure.reason
                    : new Error("No context template layer could be read");
            families.value = [];
            bindings.value = [];
            sessionsLoaded.value = false;
            loading.value = false;
            return;
        }

        let sessions: ContextTemplateSessionPin[] = [];
        if (sessionResult.ok) {
            sessions = sessionResult.value;
            sessionsLoaded.value = true;
        } else {
            sessionsLoaded.value = false;
            failures.value.push({ scope: "sessions", cause: sessionResult.cause });
        }

        families.value = buildContextTemplateFamilies(layerData);
        bindings.value = collectContextTemplateBindings(layerData, sessions);
        parseIssues.value = layerData.flatMap((data) => data.issues);
        for (const failure of failures.value) {
            logger.warn(`Context template read failed: ${failure.scope}`, failure.cause);
        }
        loading.value = false;
    }

    return {
        loading,
        loadCause,
        failures,
        skipped,
        parseIssues,
        families,
        bindings,
        sessionsLoaded,
        load,
    };
}

async function readGlobalLayer(layer: ContextTemplateLayer): Promise<Record<string, string>> {
    const query = new URLSearchParams({ layer, includeMeta: "true" });
    const body = await request<ConfigEntriesResponse>(`/config/context-templates?${query}`);
    return body.entries ?? {};
}

async function readWorkspaceLayer(workspaceId: string): Promise<Record<string, string>> {
    const query = new URLSearchParams({ layer: "workspace", includeMeta: "true" });
    const body = await request<ConfigEntriesResponse>(
        `/workspaces/${encodeURIComponent(workspaceId)}/config/context-templates?${query}`,
    );
    return body.entries ?? {};
}

/**
 * Session pins are an optional projection. No workspace context means the workspace-scoped
 * session list would answer `409 WORKSPACE_CONTEXT_REQUIRED` and the global handler would
 * navigate back to the workbench; use the workspaceless scope instead. With a workspace, the
 * optional read suppresses the global redirect and degrades to a partial-failure banner.
 */
async function loadVisibleSessions(workspaceId: string): Promise<ContextTemplateSessionPin[]> {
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

    const pins: ContextTemplateSessionPin[] = [];
    for (const session of rows) {
        if (!session.contextTemplateId || session.contextTemplateVersion == null) continue;
        if (!isContextTemplateLayer(session.contextTemplateLayer)) continue;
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
