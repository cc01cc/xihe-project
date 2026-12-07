import {
    ApiError,
    apiErrorFromResponse,
    normalizeWorkspaceEvent,
    workspaceHeaders,
} from "../../../composables/api";
import { logger } from "@/lib/logger";
import { chatTransport } from "@/services/chatTransport";
import type { WorkspaceEvent } from "@/types";
import type { SharedLeaderConnectionContext } from "../../../composables/useSharedEventLeader";
import {
    clearSseSubscriberLimit,
    reportSseSubscriberLimit,
    workspaceSseChannel,
} from "./sseSubscriberLimit";

export interface WorkspaceSseStreamTarget {
    workspaceId: string;
    clientTag?: string;
    isActive: () => boolean;
    onConnectionError: (message: string | null, code: string | null) => void;
    emit: (event: WorkspaceEvent) => void;
}

/** 打开一条 workspace SSE 上游；只负责 wire 生命周期，不持有页面/租约状态。 */
export function openWorkspaceSseStream(
    target: WorkspaceSseStreamTarget,
    context: SharedLeaderConnectionContext,
) {
    const id = target.workspaceId;
    const channel = workspaceSseChannel(id);
    const key = `workspace:${id}`;
    let active = true;
    const isActive = () => active && target.isActive();
    const headers: Record<string, string> = {
        ...workspaceHeaders(id),
        Accept: "text/event-stream",
    };
    if (target.clientTag) {
        headers["X-Workspace-SSE-Client"] = target.clientTag;
    }
    target.onConnectionError(null, null);
    void chatTransport
        .sendMessages(key, {
            url: `/api/v1/workspaces/${encodeURIComponent(id)}/events`,
            headers,
            onopen: async (response) => {
                if (!isActive()) return;
                if (!response.ok) {
                    try {
                        await apiErrorFromResponse(response);
                    } catch (error) {
                        const code =
                            error instanceof ApiError ? (error.problem.code ?? null) : null;
                        target.onConnectionError(
                            error instanceof Error ? error.message : String(error),
                            code,
                        );
                        reportSseSubscriberLimit(code, channel);
                        throw error;
                    }
                }
                context.setConnected(true);
                target.onConnectionError(null, null);
                clearSseSubscriberLimit(undefined, channel);
            },
            onmessage: async (message) => {
                if (!isActive()) return;
                let payload: unknown;
                try {
                    payload = JSON.parse(message.data) as unknown;
                } catch (error) {
                    logger.warn("workspace_sse_invalid_json", {
                        workspaceId: id,
                        event: message.event,
                        error,
                    });
                    return;
                }
                const event = normalizeWorkspaceEvent(payload, id, message.event);
                if (!event) {
                    logger.warn("workspace_sse_invalid_event", {
                        workspaceId: id,
                        event: message.event,
                    });
                    return;
                }
                target.emit(event);
            },
            onerror: (error) => {
                if (!isActive()) return;
                context.setConnected(false);
                const code = error instanceof ApiError ? (error.problem.code ?? null) : null;
                target.onConnectionError(error.message, code);
                reportSseSubscriberLimit(code, channel);
            },
            onclose: () => {
                if (!isActive()) return;
                context.setConnected(false);
            },
        })
        .catch((error: unknown) => {
            if (!isActive()) return;
            context.setConnected(false);
            const code = error instanceof ApiError ? (error.problem.code ?? null) : null;
            target.onConnectionError(error instanceof Error ? error.message : String(error), code);
            reportSseSubscriberLimit(code, channel);
        });
    return {
        close: () => {
            active = false;
            chatTransport.stop(key);
        },
    };
}
