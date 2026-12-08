import { beforeEach, describe, expect, it, vi } from "vitest";
import { effectScope, nextTick, ref } from "vue";
import { useUserLayoutState } from "../useUserLayout";
import {
    patchUserLayout,
    getUserLayout,
    userLayoutScopeKey,
    type UserLayoutPreferenceView,
    type UserLayoutScope,
} from "../../services/userLayouts";

import type * as UserLayoutsModule from "../../services/userLayouts";

vi.mock("../../services/userLayouts", async (importOriginal) => {
    const actual = await importOriginal<typeof UserLayoutsModule>();
    return {
        ...actual,
        getUserLayout: vi.fn<typeof actual.getUserLayout>(),
        patchUserLayout: vi.fn<typeof actual.patchUserLayout>(),
    };
});

const getUserLayoutMock = vi.mocked(getUserLayout);
const patchUserLayoutMock = vi.mocked(patchUserLayout);

function view(scope: UserLayoutScope, revision = 0): UserLayoutPreferenceView {
    return {
        scope: scope.kind,
        workspaceId: scope.kind === "workspace" ? scope.workspaceId : null,
        navWidth: null,
        treeWidth: null,
        dockWidth: null,
        orgTreeWidth: null,
        sessionOrder: [],
        pinnedPanelViews: [],
        mainFloorHintShown: false,
        schemaVersion: 1,
        revision,
    };
}

beforeEach(() => {
    vi.clearAllMocks();
    getUserLayoutMock.mockImplementation(async (scope) => view(scope));
    patchUserLayoutMock.mockImplementation(async (scope, patch) =>
        view(scope, (patch.expectedRevision ?? 0) + 1),
    );
});

describe("useUserLayoutState scope safety", () => {
    it("keeps a pending coalesced write on its originating workspace", async () => {
        const scope = ref<UserLayoutScope>({ kind: "workspace", workspaceId: "workspace-a" });
        const effect = effectScope();
        const state = effect.run(() =>
            useUserLayoutState({ scope: () => scope.value, autoLoad: false }),
        )!;
        state.preview({ treeWidth: 260, expectedRevision: 0 });
        scope.value = { kind: "workspace", workspaceId: "workspace-b" };
        await nextTick();
        await state.flush();

        expect(patchUserLayoutMock).toHaveBeenCalledTimes(1);
        expect(patchUserLayoutMock.mock.calls[0]?.[0]).toEqual({
            kind: "workspace",
            workspaceId: "workspace-a",
        });
        expect(patchUserLayoutMock.mock.calls[0]?.[1]).toMatchObject({ treeWidth: 260 });
        effect.stop();
    });

    it("retries a revision conflict once with the current revision", async () => {
        patchUserLayoutMock
            .mockRejectedValueOnce({
                problem: { code: "LAYOUT_REVISION_CONFLICT", currentRevision: 7 },
            })
            .mockResolvedValueOnce(view({ kind: "global" }, 8));
        getUserLayoutMock.mockImplementationOnce(async (scope) => view(scope, 7));

        const effect = effectScope();
        const state = effect.run(() =>
            useUserLayoutState({ scope: () => ({ kind: "global" }), autoLoad: false }),
        )!;
        state.preview({ navWidth: 320, expectedRevision: 0 });
        await state.flush();

        expect(patchUserLayoutMock).toHaveBeenCalledTimes(2);
        expect(patchUserLayoutMock.mock.calls[1]?.[1]?.expectedRevision).toBe(7);
        effect.stop();
    });

    it("reloads after a scope change without leaking the old dirty fields", async () => {
        const scope = ref<UserLayoutScope>({ kind: "workspace", workspaceId: "workspace-a" });
        const effect = effectScope();
        const state = effect.run(() => useUserLayoutState({ scope: () => scope.value }))!;
        await state.reload();

        scope.value = { kind: "workspace", workspaceId: "workspace-b" };
        await nextTick();
        await state.reload();

        const loadedScopes = getUserLayoutMock.mock.calls.map(([current]) =>
            userLayoutScopeKey(current),
        );
        expect(loadedScopes).toContain("workspace:workspace-a");
        expect(loadedScopes).toContain("workspace:workspace-b");
        expect(state.values.value?.treeWidth).toBeNull();
        effect.stop();
    });

    it("does not start a write when a dirty field is reverted before flushing", async () => {
        const effect = effectScope();
        const state = effect.run(() =>
            useUserLayoutState({
                scope: () => ({ kind: "global" }),
                autoLoad: false,
            }),
        )!;
        state.preview({ navWidth: null, expectedRevision: 0 });
        await state.flush();
        expect(patchUserLayoutMock).not.toHaveBeenCalled();
        effect.stop();
    });
});
