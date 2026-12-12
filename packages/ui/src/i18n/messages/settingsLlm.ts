/**
 * LLM 连接相关文案的独立域。
 *
 * <p>不写回 settings 命名空间：那个域已接近单文件行数上限，另立域文件可减少并行冲突。</p>
 *
 * <p>顶层根键用 `settingsLlm` 而不是 `settings`：`gate:i18n-key-invariant` 的
 * `E_TOP_LEVEL_COLLISION` 按 `locale::顶层根键` 判重，与 settings 域共用 `settings`
 * 会被判整棵覆盖。</p>
 */
export const messages = {
    "zh-Hans": {
        settingsLlm: {
            providerHub: {
                verifyTimeout: "验证超时，请重试",
            },
        },
    },
    en: {
        settingsLlm: {
            providerHub: {
                verifyTimeout: "Verification timed out; please retry",
            },
        },
    },
};
