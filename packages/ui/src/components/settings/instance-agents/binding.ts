/**
 * 模型意图草稿（task-1123：从 `InstanceAgentsPanel.vue` 切出的纯函数，创建与编辑共用）。
 * 只描述「用户选了什么」，与 `AgentModelBindingFields` 的 v-model 形状结构一致。
 */
export interface ModelBindingDraft {
    provider: string;
    connectionId: string;
    model: string;
    restrict: boolean;
}

/** 空白草稿：三段皆空（沿用平台默认），不限制白名单。 */
export function emptyBinding(): ModelBindingDraft {
    return { provider: "", connectionId: "", model: "", restrict: false };
}

/** 半组选择不是合法载荷：要么三个都空，要么三个都有。 */
export function bindingComplete(binding: ModelBindingDraft): boolean {
    const picked = [binding.provider, binding.connectionId, binding.model].filter(Boolean);
    return picked.length === 0 || picked.length === 3;
}

/** 创建载荷的模型三键：省略 = 不限制（沿用平台默认）；勾选才是白名单。 */
export function modelIntentOf(binding: ModelBindingDraft): {
    defaultModelProvider: string;
    defaultModelName: string;
    allowedModels?: Array<{ provider: string; model: string }>;
} {
    return {
        defaultModelProvider: binding.provider,
        defaultModelName: binding.model,
        ...(binding.restrict
            ? { allowedModels: [{ provider: binding.provider, model: binding.model }] }
            : {}),
    };
}
