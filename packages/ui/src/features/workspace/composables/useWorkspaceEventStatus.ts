import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { useWorkspaceConnectionStore } from "../../../stores/workspaceConnection";

/**
 * 工作区「文件事件连接」四态 —— **单一实现**。
 *
 * <p><b>为什么只有一处派生</b>：底部状态栏（`WorkspaceStatusBar`）要四态
 * （未订阅 / 连接中 / 已连接 / 未连接），聊天页徽标（`WorkspaceView.vue` 的
 * `workspace-event-status`）只能读同一份结论。两个组件对同一个 `connected=false` 若各自
 * 归因，就会同时对屏幕说出「文件事件重连中」与「本页未订阅文件事件」两句互相矛盾的话
 * ⇒ 收敛为一条派生链，两个使用点只负责各自的视觉（文字/圆点）。</p>
 *
 * <p><b>派生顺序有语义，两层都必须保持</b>：</p>
 * <ol>
 *   <li>`subscribed` 判在最前：本页没有订阅方时 `connected/connecting`
 *       恒为默认 false —— 那是「没订阅」不是「断了」。若读成 disconnected，用户会去查网络。</li>
 *   <li>订阅页内部 `connecting` 优先于 `connected`：重连过程中 `isConnected` 可能仍是上一轮的
 *       true，先判 connecting 才不会把「正在重连」读成「已连接」。</li>
 * </ol>
 *
 * <p>读数来自 `useWorkspaceConnectionStore`（页面侧 `useWorkspaceSSE` 以 `immediate` watch 发布，
 * 首帧即有值，不会先闪一个错态）。</p>
 */
export type WorkspaceEventState =
    | "unsubscribed"
    | "connecting"
    | "connected"
    | "error"
    | "disconnected";

export function useWorkspaceEventStatus() {
    const { t } = useI18n();
    const connection = useWorkspaceConnectionStore();

    const state = computed<WorkspaceEventState>(() => {
        if (!connection.subscribed) return "unsubscribed";
        if (connection.error) return "error";
        if (connection.connecting) return "connecting";
        if (connection.connected) return "connected";
        return "disconnected";
    });

    const label = computed(() => {
        switch (state.value) {
            case "unsubscribed":
                return t("workspace.eventsUnsubscribed");
            case "connecting":
                return t("workspace.eventsConnecting");
            case "connected":
                return t("workspace.eventsConnected");
            case "error":
                return t("workspace.eventsDisconnected");
            default:
                return t("workspace.eventsDisconnected");
        }
    });

    return { state, label, error: computed(() => connection.error) };
}
