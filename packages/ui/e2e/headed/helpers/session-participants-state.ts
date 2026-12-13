/**
 * spState：跨 step 共享的可变指针（拆分前是 spec 顶部的 `let`）。
 *
 * <p>拆成 helper 模块后由 spec 与模块共读同一个对象，避免 ESM 导入绑定不可赋值；
 * 对象键名与非简写字段由 `state-obj.mjs` 统一改写，简写属性已展开为显式键值。
 */
export const spState = {
    shotSeq: 0,
    workspaceId: "",
    sessionId: "",
    agentParticipantId: "",
    agentRowParticipantId: "",
    agentDisplayName: "",
    humanParticipantId: "",
    humanDisplayName: "",
};
