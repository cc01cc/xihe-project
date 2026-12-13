// `api` spec 共用的 policy 夹具：多个 spec 文件（api.policy / api.workspace-jobs）都用到，
// 因此从 spec 文件抽到这里，避免跨文件重复定义或跨 describe 依赖。
export const RULE_ID = "77777777-7777-4777-8777-777777777777",
    FACE_ID = "88888888-8888-4888-8888-888888888888";

// safe policy summary 的规范投影：effect 'allow' 配非空 allowedBy；ask 规则留在 matchedRule。
// `reused` 是可空注解（null = 不适用；行里完全省略该键也是合法输入）。
export const OPERATION_POLICY = {
    effect: "allow",
    sourceLayer: "builtin",
    matchedRule: '{ write, "*", ask }',
    reason: "requires approval for domain write",
    mode: "auto",
    allowedBy: "auto@session",
    actionClass: "write",
    shape: "structured",
    reused: null,
};
