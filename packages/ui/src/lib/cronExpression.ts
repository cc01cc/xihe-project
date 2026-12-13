/**
 * cron 表达式的**唯一**形状判据。
 *
 * <p>本仓不手写 cron 解析器（语法判定归 CP 的 `INVALID_CRON_EXPR`）；前端只需要一条
 * 与提交面一致的**形状**约束：trim 后非空、且恰好 5 段（分 时 日 月 周）。原来这段判断
 * 只写在 `ScheduledTaskCreateDialog.vue` 的 `validateCron` 里，规则表接不进来，于是重构成
 * 一份实现、两处调用（组件 `FieldRoot` 与规则表 `scheduledTask.cronExpression`）。</p>
 */
export const CRON_FIELD_COUNT = 5;

/**
 * 判据结果：`null` 合法，否则给 `FieldIssueCode` 里的一档。
 *
 * <p>只回 issue code 而不是文案：文案归规则表/i18n，调用方各自取自己那份。</p>
 */
export function cronExpressionIssue(value: string): "required" | "pattern" | null {
    const raw = value.trim();
    if (!raw) return "required";
    if (raw.split(/\s+/).length !== CRON_FIELD_COUNT) return "pattern";
    return null;
}
