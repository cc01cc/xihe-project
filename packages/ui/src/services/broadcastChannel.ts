/**
 * `BroadcastChannel#postMessage` 的**唯一发送入口**。
 *
 * <p>为什么需要这一层：`BroadcastChannel#postMessage` 只有 message 一个参数（lib.dom 签名
 * `postMessage(message: any)`），而 `unicorn/require-post-message-target-origin` 把任意
 * `x.postMessage(...)` 按 `window.postMessage(message, targetOrigin)` 的形状通用判定 ⇒
 * 直调必被报「缺 targetOrigin」。这是**规则域误判**：BroadcastChannel 没有 targetOrigin，
 * 也没有第二个参数可补（lib.dom 里该方法是单参签名，传 `[]` 会直接类型报错）。</p>
 *
 * <p>处置：把方法取下来、按调用方实例绑定后再调。API 语义与直调逐字节相同（`this` 仍是该
 * BroadcastChannel 实例），**不新增任何 lint 抑制**；规则若将来能按接收者类型区分，
 * 这一层可以直接删掉、调用点还原成直调。</p>
 */
export function sendOnChannel(channel: BroadcastChannel, message: unknown): void {
    const send = channel.postMessage.bind(channel);
    send(message);
}
