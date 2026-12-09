/**
 * task-2187：审批「策略依据」的唯一结论句。
 *
 * <p>旧界面把 `matchedRule=null` 渲染成「未命中具体规则」，又把 `sourceLayer=builtin` 渲染成
 * 「生效层 = 内置层」，两句并列让读者以为结论矛盾。实际来源只有三类，必须互斥：</p>
 *
 * <ol>
 *   <li><b>explicit</b>：命中显式规则（`matchedRule` 非空）；</li>
 *   <li><b>default</b>：没有显式规则，但有非内置层提供了默认策略（如用户/工作区默认）；</li>
 *   <li><b>builtin</b>：没有显式规则，也没有任何已配置层，按内置兜底。</li>
 * </ol>
 *
 * <p>结论句只说「按什么放行」，不重复状态机；`effect` 只用来把 allow/ask/deny 说成人话。</p>
 */

import type { ApprovalPolicy, ApprovalPolicyEffect } from "../../../../../types";

export type ApprovalPolicyConclusionKind = "explicit" | "default" | "builtin";

export interface ApprovalPolicyConclusion {
    kind: ApprovalPolicyConclusionKind;
    /** i18n 键：结论句。 */
    conclusionKey: string;
    /** i18n 键：依据行。 */
    basisKey: string;
    /** `layer` 是 CP 的层标识（`workspace-default` 也算合法），组件负责映射成层名。 */
    params: Record<string, string>;
}

const effectKeySuffix: Record<ApprovalPolicyEffect, string> = {
    allow: "Allow",
    ask: "Ask",
    deny: "Deny",
};

/** `workspace-default` 是 CP 的合法层值，但 UI 的 ApprovalPolicySourceLayer 尚未声明它。 */
function isBuiltinLayer(layer: string): boolean {
    return layer === "builtin";
}

export function presentPolicyConclusion(policy: ApprovalPolicy): ApprovalPolicyConclusion {
    const effect = effectKeySuffix[policy.effect];
    const shared = {
        layer: policy.sourceLayer,
        actionClass: policy.actionClass,
    };
    if (policy.matchedRule !== null && policy.matchedRule !== "") {
        return {
            kind: "explicit",
            conclusionKey: `chat.approvalConclusionExplicit${effect}`,
            basisKey: "chat.approvalBasisExplicit",
            params: { ...shared, rule: policy.matchedRule },
        };
    }
    if (!isBuiltinLayer(policy.sourceLayer)) {
        return {
            kind: "default",
            conclusionKey: `chat.approvalConclusionDefault${effect}`,
            basisKey: "chat.approvalBasisDefault",
            params: shared,
        };
    }
    return {
        kind: "builtin",
        conclusionKey: `chat.approvalConclusionBuiltin${effect}`,
        basisKey: "chat.approvalBasisBuiltin",
        params: shared,
    };
}
