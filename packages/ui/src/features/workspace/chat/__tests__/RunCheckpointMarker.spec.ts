import { describe, it, expect, vi, beforeEach } from "vitest";
import { mount } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import RunCheckpointMarker from "../components/RunCheckpointMarker.vue";
import { api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { useCheckpointStore } from "../../../../stores/checkpoint";

const WORKSPACE_ID = "workspace-a",
    RUN_ID = "run-a",
    SESSION_ID = "session-a";
const SLICE_REF = "refs/xihe/workspace/slice-a";
vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listWorkspaceCheckpoints: vi.fn<typeof api.listWorkspaceCheckpoints>(),
        },
    };
});
const mockedApi = vi.mocked(api);
const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            chat: {
                checkpointMarkerChangedPrefix: "This slice changed",
                checkpointMarkerChangedUnit: "file(s)",
                checkpointMarkerRollbackable: "restore available",
                checkpointMarkerRevertEntry: "Restore",
                checkpointMarkerReverted: "Restored",
                checkpointCountRestored: "restored",
                checkpointCountDeleted: "deleted",
                checkpointCountFailed: "failed",
                checkpointReasonUnavailable: "Unavailable",
                checkpointReasonGitUnavailable: "Git unavailable",
                checkpointReasonGitTooOld: "Git too old",
                checkpointReasonGitFailed: "Git failed",
                checkpointReasonWorkspaceUnknown: "Workspace unknown",
                checkpointReasonNestedRepoLimit: "Nested repo limit",
                checkpointReasonInvalidRequest: "Invalid request",
                checkpointReasonExpired: "Expired",
                checkpointMarkerUnrollable: "Unavailable",
                checkpointMarkerNoSnapshot: "No slice",
                checkpointMarkerSnapshotId: "Snapshot #{id}",
            },
        },
    },
});

function mountMarker() {
    return mount(RunCheckpointMarker, {
        props: { runId: RUN_ID, sessionId: SESSION_ID },
        global: {
            plugins: [i18n],
            stubs: { ArchiveRestore: true, CircleAlert: true, Clock: true, RotateCcw: true },
        },
    });
}
function checkpoint(overrides: Record<string, unknown> = {}) {
    return {
        id: "checkpoint-a",
        sliceRef: SLICE_REF,
        capturedAt: "2026-09-15T10:00:00Z",
        sourceRunId: RUN_ID,
        sourceSessionId: SESSION_ID,
        predecessorRef: null,
        state: "captured" as const,
        changedCount: 3,
        changedFiles: [{ status: "M", path: "src/a.ts" }],
        opaqueNestedRepos: [],
        unrollableReason: null,
        truncated: false,
        revert: null,
        ...overrides,
    };
}
beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    mockedApi.listWorkspaceCheckpoints.mockResolvedValue([]);
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem("xihe-user", JSON.stringify({ id: "user-a", workspaceId: WORKSPACE_ID }));
    sessionStorage.setItem(
        "xihe-workspace",
        JSON.stringify({ id: WORKSPACE_ID, name: "Workspace A" }),
    );
});

describe("RunCheckpointMarker", () => {
    it("does not invent a snapshot when a successful run has no checkpoint record", () => {
        const wrapper = mount(RunCheckpointMarker, {
            props: { runId: RUN_ID, sessionId: SESSION_ID, runStatus: "succeeded" },
            global: { plugins: [i18n] },
        });
        expect(wrapper.find('[data-testid="run-checkpoint-marker"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("restore available");
        expect(wrapper.text()).not.toContain("Snapshot #");
    });

    it("renders a captured slice marker with restore entry", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "captured" as const,
            changedCount: 3,
            sliceRef: SLICE_REF,
        });
        const wrapper = mountMarker();
        expect(
            wrapper
                .find('[data-testid="run-checkpoint-marker"]')
                .attributes("data-checkpoint-kind"),
        ).toBe("captured");
        expect(wrapper.find('[data-testid="run-checkpoint-revert-entry"]').exists()).toBe(true);
    });

    it("emits the opaque sliceRef", async () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "captured" as const,
            changedCount: 1,
            sliceRef: SLICE_REF,
        });
        const wrapper = mountMarker();
        await wrapper.find('[data-testid="run-checkpoint-revert-entry"]').trigger("click");
        expect(wrapper.emitted("revert")).toEqual([[SLICE_REF]]);
    });

    it("keeps a zero-difference capture as an audit fact without a false restore entry", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "captured" as const,
            changedCount: 0,
            sliceRef: SLICE_REF,
        });
        const wrapper = mountMarker();
        expect(wrapper.find('[data-testid="run-checkpoint-marker"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="run-checkpoint-revert-entry"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("restore available");
        expect(wrapper.find('[data-testid="run-checkpoint-slice-ref"]').text()).toBe(
            "Snapshot #slice-a",
        );
    });

    it("shows a short snapshot id, not the internal store ref", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "captured" as const,
            changedCount: 1,
            sliceRef: SLICE_REF,
        });
        const wrapper = mountMarker();
        const badge = wrapper.find('[data-testid="run-checkpoint-slice-ref"]');
        expect(badge.text()).toBe("Snapshot #slice-a");
        expect(badge.attributes("title")).toBe(SLICE_REF);
    });

    it("stays out of the transcript for a successful run with no snapshot", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "degraded",
            changedCount: 0,
            unrollableReason: "GIT_UNAVAILABLE",
        });
        const wrapper = mount(RunCheckpointMarker, {
            props: { runId: RUN_ID, sessionId: SESSION_ID, runStatus: "succeeded" },
            global: {
                plugins: [i18n],
                stubs: { ArchiveRestore: true, CircleAlert: true, Clock: true, RotateCcw: true },
            },
        });
        expect(wrapper.find('[data-testid="run-checkpoint-marker"]').exists()).toBe(false);
    });

    it("renders a degraded checkpoint as a secondary status without dominating the run", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "degraded",
            changedCount: 0,
            unrollableReason: "GIT_UNAVAILABLE",
        });
        const wrapper = mountMarker();
        expect(
            wrapper
                .find('[data-testid="run-checkpoint-marker"]')
                .attributes("data-checkpoint-kind"),
        ).toBe("degraded");
        expect(
            wrapper
                .find('[data-testid="run-checkpoint-marker"]')
                .attributes("data-checkpoint-level"),
        ).toBe("secondary");
        expect(wrapper.find('[data-testid="run-checkpoint-revert-entry"]').exists()).toBe(false);
        // checkpoint 能力异常是次级状态：中性、无主错误色，不遮蔽 run 正文。
        expect(
            wrapper.find('[data-testid="run-checkpoint-unavailable"]').classes().join(" "),
        ).not.toContain("text-foreground");
        expect(
            wrapper.find('[data-testid="run-checkpoint-unavailable"]').classes().join(" "),
        ).not.toContain("amber");
        const badge = wrapper.find('[data-testid="run-checkpoint-unavailable"]');
        expect(badge.text()).toBe("Unavailable");
        expect(badge.attributes("title")).toBe("Git unavailable");
    });

    it("keeps a partial revert as the warning level", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "captured" as const,
            changedCount: 3,
            sliceRef: SLICE_REF,
            revert: {
                state: "partial" as const,
                at: "2026-12-04T00:00:00Z",
                counts: { restored: 2, deleted: 0, failed: 1 },
                ref: null,
            },
        });
        const wrapper = mountMarker();
        expect(
            wrapper
                .find('[data-testid="run-checkpoint-marker"]')
                .attributes("data-checkpoint-level"),
        ).toBe("warning");
    });

    it.each([
        ["GIT_UNAVAILABLE", "Git unavailable"],
        ["GIT_TOO_OLD", "Git too old"],
        ["GIT_FAILED", "Git failed"],
        ["WORKSPACE_UNKNOWN", "Workspace unknown"],
        ["NESTED_REPO_LIMIT", "Nested repo limit"],
        ["INVALID_REQUEST", "Invalid request"],
    ])("maps known checkpoint reason %s", (reason, label) => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "degraded",
            changedCount: 0,
            unrollableReason: reason,
        });
        const wrapper = mountMarker();
        const badge = wrapper.find('[data-testid="run-checkpoint-unavailable"]');
        expect(badge.text()).toBe("Unavailable");
        expect(badge.attributes("title")).toBe(label);
    });

    it("falls back to generic copy and exposes the raw code only in title", () => {
        useCheckpointStore().mergeEvent({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            state: "degraded",
            changedCount: 0,
            unrollableReason: "FUTURE_REASON",
        });
        const wrapper = mountMarker();
        const badge = wrapper.find('[data-testid="run-checkpoint-unavailable"]');
        expect(badge.text()).toBe("Unavailable");
        expect(badge.text()).not.toContain("FUTURE_REASON");
        expect(badge.attributes("title")).toBe("FUTURE_REASON");
    });

    it("loads the workspace list when context is known", async () => {
        mockedApi.listWorkspaceCheckpoints.mockResolvedValueOnce([checkpoint()]);
        const wrapper = mountMarker();
        await wrapper.vm.$nextTick();
        await Promise.resolve();
        await wrapper.vm.$nextTick();
        expect(mockedApi.listWorkspaceCheckpoints).toHaveBeenCalledWith(WORKSPACE_ID);
        expect(wrapper.find('[data-testid="run-checkpoint-marker"]').exists()).toBe(true);
    });
});
