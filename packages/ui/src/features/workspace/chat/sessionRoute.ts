/**
 * 进入某会话聊天的唯一路由形态（契约见 `spec/session/chat-session.md`）。
 *
 * 三处入口共用它：steer 来源深链、anchor 点击、DAG 节点点击。各写一份字面量
 * `{ name: "workbench-session", params: { sessionId } }` 就是「同一事实 N 份实现」；
 * 路由名或参数变化时这里只改一处。
 */
export function chatSessionRoute(sessionId: string): {
    name: "workbench-session";
    params: { sessionId: string };
} {
    return { name: "workbench-session", params: { sessionId } };
}
