import type { SharedLeaderDeps } from "../../../composables/useSharedEventLeader";
import type { WorkspaceEvent } from "@/types";
import { EventKeys } from "../chat/eventKeys";

export interface WorkspaceSSEOptions {
    onEvent?: (event: WorkspaceEvent) => void | Promise<void>;
    /**
     * PLAN-0676 T2：可选的连接身份标注头 `X-Workspace-SSE-Client`。
     * 默认不发（`undefined`）。**纯身份、不参与授权、不改变配额**——它只用于 CLI / 桌面浮窗 /
     * 排障时区分来源，服务端也不得据此放宽任何门。
     */
    clientTag?: string;
    /**
     * 测试缝：把 leader 层的浏览器依赖（locks/storage/channel/clock）注进来，用来覆盖
     * "无 Web Locks 降级"、"无 BroadcastChannel 退化"、"并发两页只开一条连接" 等分支。
     * 生产调用方不传。
     */
    leaderDeps?: SharedLeaderDeps;
}

/** 横幅三态（`SseSubscriberLimitNotice` 的 `state`）；`null` = 不显示。 */
export type WorkspaceSseNoticeState = "limit" | "disconnected" | "reconnecting" | null;

/**
 * PLAN-0691 T1.6-C1：插件绑定事件 kind（attach / detach）。
 *
 * <p>**跨 lane 的 wire 字面量**：与 CP `WorkspaceEventManager.KIND_PLUGIN_BINDING`、lane A
 * 的 binding 端点共用同一个字符串 `plugin_binding`，测试里钉死了它——改名必须让测试红，
 * 而不是让两侧静默错位。</p>
 */
export const PLUGIN_BINDING_EVENT_KIND = EventKeys.PLUGIN_BINDING.key;
