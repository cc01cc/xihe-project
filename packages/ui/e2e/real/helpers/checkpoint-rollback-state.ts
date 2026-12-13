/**
 * rollbackState：跨 step 共享的可变指针。
 *
 * <p>拆分前它们是 spec 内的 `let`；拆成 helper 模块后由 spec 与各模块共读同一个对象，
 * 避免 ESM 导入绑定不可赋值的问题。
 */
export const rollbackState = {
    agentBindingWorkspaceId: "",
    rollbackSessionId: "",
};
