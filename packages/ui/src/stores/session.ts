import { defineStore } from "pinia";
import { ref, computed } from "vue";
import { api, type ApiSession, type SessionBindingPatch } from "../composables/api";
import type {
    Session,
    SessionContext,
    RAGContext,
    MCPContext,
    FileContext,
    AttachmentFile,
} from "../types";
import { i18n } from "../i18n";
import { useAgentStore } from "./agent";
import { useCheckpointStore } from "./checkpoint";

function getTimeGroup(dateStr: string): "today" | "yesterday" | "earlier" {
    const date = new Date(dateStr),
        now = new Date(),
        today = new Date(now.getFullYear(), now.getMonth(), now.getDate()),
        yesterday = new Date(today);
    yesterday.setDate(yesterday.getDate() - 1);

    if (date >= today) return "today";
    if (date >= yesterday) return "yesterday";
    return "earlier";
}

function createEmptyContext(): SessionContext {
    return {
        agents: [],
        ragContext: undefined,
        mcpContext: undefined,
        fileContext: undefined,
    };
}

function toSession(record: ApiSession): Session {
    const now = new Date().toISOString();
    return {
        id: record.id,
        title: record.title || "Untitled",
        createdAt: record.createdAt ?? now,
        updatedAt: record.updatedAt ?? record.createdAt ?? now,
        workspaceId: record.workspaceId,
        // task-2197: read-only projection of the Session's first default-TO Agent; never written back.
        agentPrincipalId: record.agentPrincipalId ?? null,
        // task-2197: owner comes from sessions.user_id, not a participant row; never written back.
        ownerUserId: record.ownerUserId ?? null,
        isolation: record.isolation,
        kind: record.kind ?? null,
        spawnedFromSessionId: record.spawnedFromSessionId ?? null,
        spawnedAt: record.spawnedAt ?? null,
        modelProvider: record.modelProvider,
        modelName: record.modelName,
        providerConnectionId: record.providerConnectionId,
        connectionRevision: record.connectionRevision,
        contextTemplateLayer: record.contextTemplateLayer,
        contextTemplateId: record.contextTemplateId,
        contextTemplateVersion: record.contextTemplateVersion,
        workingRootId: record.workingRootId,
        effectiveWorkingRootId: record.effectiveWorkingRootId,
        workingRootSource: record.workingRootSource,
        context: createEmptyContext(),
    };
}

export const useSessionStore = defineStore("session", () => {
    // Session metadata is a server projection. localStorage must not resurrect a
    // session after a user switch or make up an ID before the CP responds.
    const sessions = ref<Session[]>([]),
        currentSessionId = ref<string | null>(null),
        searchQuery = ref(""),
        loading = ref(false),
        error = ref<string | null>(null);
    let loadPromise: Promise<Session[]> | null = null,
        createPromise: Promise<Session> | null = null,
        storeGeneration = 0;

    /**
     * task-937 / R74：写后失效的**统一信号**。
     *
     * <p>约定：创建/改名/删除/发送等写动作成功后，读面必须**在同一次动作内**重读，禁止
     * 「只在 mount 或列表为空时读一次」的短路。写动作的收尾由调用方推进这个版本号；
     * 侧栏等读面 watch 它并强制重读（`WorkspaceSessionGroups.vue` 的 `readRevision` watcher）。
     * 定向读回（`applySessionRecord`）也推进它 —— 那条路径是「写动作之后把 durable 事实带回来」，
     * 对读面来说与写动作同义。</p>
     */
    const readRevision = ref(0),
        invalidateReadViews = (): void => {
            readRevision.value += 1;
        };

    // Cross-view state that is intentionally not persisted via localStorage.
    // PLAN-030 will implement the backend session-scoped attachment store.
    const attachments = ref<Record<string, AttachmentFile[]>>({});
    const fileContexts = ref<Record<string, FileContext>>({});

    const currentSession = computed(() => {
        if (!currentSessionId.value) return null;
        return sessions.value.find((s) => s.id === currentSessionId.value) ?? null;
    });

    const currentSessionContext = computed(() => {
        return currentSession.value?.context ?? createEmptyContext();
    });

    const currentSessionAttachments = computed(() => {
        if (!currentSessionId.value) return [];
        return attachments.value[currentSessionId.value] ?? [];
    });

    const currentSessionFileContext = computed(() => {
        if (!currentSessionId.value) return undefined;
        return fileContexts.value[currentSessionId.value];
    });

    const currentAgentIds = computed(() => currentSessionContext.value.agents);

    const filteredSessions = computed(() => {
        if (!searchQuery.value.trim()) return sessions.value;
        const q = searchQuery.value.toLowerCase();
        return sessions.value.filter((s) => s.title.toLowerCase().includes(q));
    });

    const groupedSessions = computed(() => {
        const groups: Record<string, Session[]> = { today: [], yesterday: [], earlier: [] };
        for (const session of filteredSessions.value) {
            const group = getTimeGroup(session.updatedAt);
            groups[group].push(session);
        }
        return groups;
    });

    function replaceFromServer(records: ApiSession[], preserveCurrentId?: string | null) {
        const preserved = preserveCurrentId
            ? sessions.value.find((session) => session.id === preserveCurrentId)
            : undefined;
        sessions.value = records.map(toSession);
        if (preserved && !sessions.value.some((session) => session.id === preserved.id)) {
            sessions.value.unshift(preserved);
        }
        if (
            currentSessionId.value &&
            !sessions.value.some((session) => session.id === currentSessionId.value)
        ) {
            currentSessionId.value = null;
        }
    }

    function resetForUserSwitch() {
        storeGeneration += 1;
        sessions.value = [];
        sessionsByWorkspace.value = {};
        workspacelessSessions.value = [];
        workspacelessLoaded.value = false;
        currentSessionId.value = null;
        error.value = null;
        attachments.value = {};
        fileContexts.value = {};
        useCheckpointStore().clearForUserSwitch();
    }

    async function loadSessions(
        options: { suppressWorkspaceContextRecovery?: boolean } = {},
    ): Promise<Session[]> {
        if (loadPromise) return loadPromise;
        const generation = storeGeneration,
            currentAtLoadStart = currentSessionId.value;
        loading.value = true;
        error.value = null;
        loadPromise = (async () => {
            try {
                const response = await api.getSessions(undefined, options);
                if (generation !== storeGeneration) return sessions.value;
                // A stale GET can finish after createSession has inserted a new local
                // session. Preserve that current session rather than clearing it.
                const currentAtLoadEnd = currentSessionId.value;
                const createdDuringLoad =
                    currentAtLoadEnd && currentAtLoadEnd !== currentAtLoadStart
                        ? currentAtLoadEnd
                        : null;
                replaceFromServer(response.sessions, createdDuringLoad);
                return sessions.value;
            } catch (cause) {
                if (generation === storeGeneration) {
                    error.value =
                        cause instanceof Error ? cause.message : "Failed to load sessions";
                }
                throw cause;
            } finally {
                if (generation === storeGeneration) loading.value = false;
            }
        })();
        try {
            return await loadPromise;
        } finally {
            loadPromise = null;
        }
    }

    /**
     * task-352 / `D-1206`：左栏按工作区分组，**展开某组才拉该组**。
     *
     * <p>三条约束（都写在卡面的反向读数里）：
     * ① 这个缓存按 workspace 分键，不覆盖当前工作区的 live 投影（`sessions`）；
     * ② 缓存命中就不再发请求 —— 「折叠再展开不重拉」靠的是 `has(workspaceId)`，不是节流；
     * ③ 归一化只有一条路：仍然走 `toSession`。另起一套映射会把「缺字段填默认值」这条
     *    静默归一化复制成两份（`task-42` §4 已记过同一形态）。</p>
     */
    const sessionsByWorkspace = ref<Record<string, Session[]>>({});
    async function loadWorkspaceSessions(workspaceId: string, force = false): Promise<Session[]> {
        if (!force && workspaceId in sessionsByWorkspace.value)
            return sessionsByWorkspace.value[workspaceId]!;
        const page = await api.getSessions(workspaceId);
        sessionsByWorkspace.value = {
            ...sessionsByWorkspace.value,
            [workspaceId]: page.sessions.map(toSession),
        };
        return sessionsByWorkspace.value[workspaceId]!;
    }

    /**
     * task-373 / `D-1228` + `D-1236`：独立会话（无工作区）的**独立投影**。
     *
     * <p>与 `sessionsByWorkspace` 同三条约束：不覆盖当前工作区的 live 投影、命中缓存不重拉、
     * 归一化只走 `toSession`。差别是它没有 workspace 键 —— 一个用户只有一份，且它**不属于**
     * 任何工作区分组（左栏**在最上**渲染，为 0 隐藏；`D-1754` ③ 已作废 `D-1221` ①「位置：列表末尾」，位置由 `WorkspaceSessionGroups.vue` 模板钉）。</p>
     */
    const workspacelessSessions = ref<Session[]>([]);
    const workspacelessLoaded = ref(false);
    async function loadWorkspacelessSessions(force = false): Promise<Session[]> {
        if (workspacelessLoaded.value && !force) return workspacelessSessions.value;
        const page = await api.getWorkspacelessSessions();
        workspacelessSessions.value = page.sessions.map(toSession);
        workspacelessLoaded.value = true;
        return workspacelessSessions.value;
    }

    /** 新建独立会话后立刻可见（不等下一次列表刷新）；CP 仍是权威，这里只是本地视图。 */
    function addWorkspacelessSession(record: ApiSession): Session {
        const session = toSession(record);
        workspacelessSessions.value = [
            session,
            ...workspacelessSessions.value.filter((item) => item.id !== session.id),
        ];
        workspacelessLoaded.value = true;
        invalidateReadViews();
        return session;
    }

    /**
     * task-373：离开工作区上下文（进独立会话页）前，把 live 投影存进按组缓存。
     * 不存的话那一组会立刻显示成「该组暂无会话」—— 数据还在，只是换了投影来源（假空态）。
     */
    function cacheLiveSessionsFor(workspaceId: string): void {
        if (workspaceId in sessionsByWorkspace.value) return;
        sessionsByWorkspace.value = {
            ...sessionsByWorkspace.value,
            [workspaceId]: [...sessions.value],
        };
    }

    async function loadSession(id: string): Promise<Session> {
        return applySessionRecord(await api.getSession(id));
    }

    /**
     * Apply a Session payload the caller already holds (e.g. a `PATCH …/api-request-template`
     * response, which returns the updated Session) into the projection, so every consumer
     * re-reads the new binding instead of a stale copy — no extra GET.
     */
    function applySessionRecord(record: ApiSession): Session {
        const session = toSession(record);
        upsertSession(session);
        invalidateReadViews();
        return session;
    }

    function upsertSession(session: Session) {
        const index = sessions.value.findIndex((item) => item.id === session.id);
        if (index >= 0) sessions.value.splice(index, 1, session);
        else sessions.value.unshift(session);
        // task-937：派生字段（标题/成员/委派血缘）在**所有**已读投影里同步，不能只改 live 投影。
        // 别组快照若已缓存，不在这里替换就会一直停在旧标题，直到用户展开-折叠或整页刷新。
        if (session.workspaceId) {
            const cached = sessionsByWorkspace.value[session.workspaceId];
            if (cached) {
                const cachedIndex = cached.findIndex((item) => item.id === session.id);
                sessionsByWorkspace.value = {
                    ...sessionsByWorkspace.value,
                    [session.workspaceId]:
                        cachedIndex >= 0
                            ? cached.map((item, i) => (i === cachedIndex ? session : item))
                            : [session, ...cached],
                };
            }
        } else {
            const standaloneIndex = workspacelessSessions.value.findIndex(
                (item) => item.id === session.id,
            );
            if (standaloneIndex >= 0) {
                workspacelessSessions.value = workspacelessSessions.value.map((item, i) =>
                    i === standaloneIndex ? session : item,
                );
            }
        }
    }

    /**
     * task-52 / batch-02（P1）：默认名 **不再用英文 `"New Chat"`**。
     *
     * <p>现象（截图 `.tmp/xh/b02-10-chat-full.png`）：中文界面上新建的会话在侧栏与顶栏都叫
     * `New Chat`，旁边其它会话是中文名 —— 中文界面里出现英文默认名。真因就在这一行：
     * **默认标题是前端硬编码**，CP 只在标题为空时兜底 `"Untitled"`（`SessionService.normalizeTitle`），
     * 而前端永远先填了 `"New Chat"` ⇒ 那个兜底根本没机会生效。所以修在**前端 i18n 层**，
     * 不动 CP（改 CP 的兜底值只会影响没走这条路径的创建者）。</p>
     *
     * <p>为什么用 `i18n.global.t` 而不是 `useI18n()`：store 是 setup 之外的单例，没有组件实例；
     * 语言的切换由 `applyLocale` 写进 `i18n.global.locale`，所以这里读到的**永远是当前语言**
     *（不是 store 初始化时那一版）。</p>
     */
    async function createSession(
        agentPrincipalId: string,
        title = i18n.global.t("workspace.sessionDefaultTitle"),
    ): Promise<Session> {
        if (createPromise) return createPromise;
        createPromise = (async () => {
            const response = await api.createSession(agentPrincipalId, title),
                session = toSession(response);
            upsertSession(session);
            invalidateReadViews();
            currentSessionId.value = session.id;
            error.value = null;
            return session;
        })();
        try {
            return await createPromise;
        } finally {
            createPromise = null;
        }
    }

    function ensureSession(id: string): Session | null {
        const session = sessions.value.find((s) => s.id === id);
        if (!session) return null;
        if (!session.context) {
            session.context = createEmptyContext();
        }
        return session;
    }

    async function deleteSession(id: string): Promise<void> {
        await api.deleteSession(id);
        useAgentStore().clearSession(id);
        const index = sessions.value.findIndex((s) => s.id === id);
        if (index >= 0) {
            sessions.value.splice(index, 1);
            if (currentSessionId.value === id) {
                currentSessionId.value = sessions.value[0]?.id ?? null;
            }
        }
        // task-937：别组快照与独立会话投影也要同步删除，否则分组里会留一条幽灵行。
        for (const [workspaceId, cached] of Object.entries(sessionsByWorkspace.value)) {
            if (!cached.some((session) => session.id === id)) continue;
            sessionsByWorkspace.value = {
                ...sessionsByWorkspace.value,
                [workspaceId]: cached.filter((session) => session.id !== id),
            };
        }
        workspacelessSessions.value = workspacelessSessions.value.filter(
            (session) => session.id !== id,
        );
        invalidateReadViews();
    }

    async function updateSession(id: string, patch: SessionBindingPatch): Promise<Session> {
        const updated = toSession(await api.updateSession(id, patch));
        upsertSession(updated);
        invalidateReadViews();
        return updated;
    }

    async function renameSession(id: string, title: string): Promise<Session> {
        return updateSession(id, { title });
    }

    function selectSession(id: string) {
        currentSessionId.value = id;
    }

    function clearCurrentSession() {
        currentSessionId.value = null;
    }

    async function updateSessionTitle(id: string, title: string): Promise<Session> {
        return renameSession(id, title);
    }

    function updateSessionContext(id: string, context: Partial<SessionContext>) {
        const session = ensureSession(id);
        if (!session) return;
        const base = session.context ?? createEmptyContext();
        session.context = { ...base, ...context };
        session.updatedAt = new Date().toISOString();
    }

    function setSessionAgents(id: string, agentIds: string[]) {
        updateSessionContext(id, { agents: agentIds });
    }

    function setRAGContext(id: string, ragContext: RAGContext) {
        updateSessionContext(id, { ragContext });
    }

    function setMCPContext(id: string, mcpContext: MCPContext) {
        updateSessionContext(id, { mcpContext });
    }

    function setFileContext(id: string, fileContext: FileContext) {
        const session = ensureSession(id);
        if (session) {
            fileContexts.value[id] = { ...fileContexts.value[id], ...fileContext };
            updateSessionContext(id, { fileContext });
        }
    }

    function getAttachments(id: string): AttachmentFile[] {
        return attachments.value[id] ?? [];
    }

    function addAttachment(id: string, attachment: AttachmentFile) {
        if (!attachments.value[id]) {
            attachments.value[id] = [];
        }
        attachments.value[id].push(attachment);
    }

    function removeAttachment(id: string, attachmentId: string) {
        const list = attachments.value[id];
        if (!list) return;
        attachments.value[id] = list.filter((a) => a.id !== attachmentId);
    }

    function clearAttachments(id: string) {
        delete attachments.value[id];
    }

    return {
        sessions,
        currentSessionId,
        searchQuery,
        loading,
        error,
        currentSession,
        currentSessionContext,
        currentSessionAttachments,
        currentSessionFileContext,
        currentAgentIds,
        filteredSessions,
        groupedSessions,
        readRevision,
        invalidateReadViews,
        loadSessions,
        sessionsByWorkspace,
        loadWorkspaceSessions,
        workspacelessSessions,
        workspacelessLoaded,
        loadWorkspacelessSessions,
        cacheLiveSessionsFor,
        addWorkspacelessSession,
        loadSession,
        applySessionRecord,
        createSession,
        ensureSession,
        deleteSession,
        renameSession,
        selectSession,
        clearCurrentSession,
        updateSessionTitle,
        updateSession,
        updateSessionContext,
        setSessionAgents,
        setRAGContext,
        setMCPContext,
        setFileContext,
        getAttachments,
        addAttachment,
        removeAttachment,
        clearAttachments,
        resetForUserSwitch,
    };
});
