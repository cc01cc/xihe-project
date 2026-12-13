import type { components } from "../types/generated/openapi";
import { request } from "../composables/api";
import { sendOnChannel } from "./broadcastChannel";

export type UserLayoutPreferenceView = components["schemas"]["UserLayoutPreferenceView"];
export type UserLayoutPatch = components["schemas"]["UserLayoutPatch"];

export type UserLayoutScope =
    | { readonly kind: "global" }
    | { readonly kind: "workspace"; readonly workspaceId: string };

export type UserLayoutDurableField =
    | "navWidth"
    | "treeWidth"
    | "dockWidth"
    | "orgTreeWidth"
    | "sessionOrder"
    | "pinnedPanelViews"
    | "mainFloorHintShown";

export type UserLayoutChangedFields = readonly UserLayoutDurableField[];

export const LAYOUT_BROADCAST_CHANNEL = "xihe-layout";
export const LAYOUT_DEFAULT_REVISION = 0;

export function userLayoutScopeKey(scope: UserLayoutScope): string {
    return scope.kind === "global" ? "global" : `workspace:${scope.workspaceId}`;
}

export function sameUserLayoutScope(left: UserLayoutScope, right: UserLayoutScope): boolean {
    return userLayoutScopeKey(left) === userLayoutScopeKey(right);
}

function userLayoutPath(scope: UserLayoutScope): string {
    return scope.kind === "global"
        ? "/user-layouts/global"
        : `/user-layouts/workspaces/${encodeURIComponent(scope.workspaceId)}`;
}

export async function getUserLayout(scope: UserLayoutScope): Promise<UserLayoutPreferenceView> {
    return request<UserLayoutPreferenceView>(userLayoutPath(scope));
}

export async function patchUserLayout(
    scope: UserLayoutScope,
    patch: UserLayoutPatch,
): Promise<UserLayoutPreferenceView> {
    return request<UserLayoutPreferenceView>(userLayoutPath(scope), {
        method: "PATCH",
        body: JSON.stringify(patch),
    });
}

export function isLayoutRevisionConflict(cause: unknown): cause is {
    problem: { code: "LAYOUT_REVISION_CONFLICT"; currentRevision?: number };
} {
    return (
        typeof cause === "object" &&
        cause !== null &&
        "problem" in cause &&
        typeof (cause as { problem?: { code?: unknown } }).problem?.code === "string" &&
        (cause as { problem: { code: string } }).problem.code === "LAYOUT_REVISION_CONFLICT"
    );
}

export interface UserLayoutChangeMessage {
    readonly scope: string;
    readonly revision: number;
    readonly changedFields: UserLayoutChangedFields;
}

export function broadcastUserLayoutChange(message: UserLayoutChangeMessage): void {
    if (typeof BroadcastChannel === "undefined") return;
    let channel: BroadcastChannel;
    try {
        channel = new BroadcastChannel(LAYOUT_BROADCAST_CHANNEL);
    } catch {
        return;
    }
    sendOnChannel(channel, message);
    channel.close();
}
