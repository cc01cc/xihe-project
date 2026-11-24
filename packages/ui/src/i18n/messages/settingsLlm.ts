/**
 * task-1024：LLM 连接相关的新文案独立域。
 *
 * 为什么不写回 `messages/settings.ts`：该文件已 3072 行（i18n 阈值 1200 error），
 * 按用户铁律「代码超长会放大并行冲突、禁止为绿灯放宽阈值」，新增文案另立域文件。
 *
 * 顶层根键刻意用 `settingsLlm` 而不是 `settings`：`check-i18n-key-invariant` 的
 * `E_TOP_LEVEL_COLLISION` 按 `locale::顶层根键` 判重，与 settings.ts 共用 `settings`
 * 会被判整棵覆盖（task-1059 / task-1035 的失明形态）。
 */
export const messages = {
    "zh-CN": {
        settingsLlm: {
            providerHub: {
                verifyTimeout: "验证超时，请重试",
            },
        },
    },
    "en-US": {
        settingsLlm: {
            providerHub: {
                verifyTimeout: "Verification timed out; please retry",
            },
        },
    },
};
