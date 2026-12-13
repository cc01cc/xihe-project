/**
 * 表单字段校验：把 `formFieldRules.ts` 的 valibot 判据接成组件可直接消费的状态。
 *
 * <p>本文件只做三件产品层的事，判据一概不在这里：</p>
 *
 * <ol>
 *   <li>把 valibot 的 issue 折成 i18n 文案（`message` 就是 `FieldIssueCode`，未登记即抛）；</li>
 *   <li>把「已输入 / 已 touched」变成「要不要显示红字」的开关（`showError`）；</li>
 *   <li>把服务端错误码折回**同一份**规则表，让两侧对「哪个字段、说哪句话」结论一致。</li>
 * </ol>
 *
 * <p>即时求值、没有 blur 门槛：非法值立即返回错误态并禁用提交；是否渲染红字才是 `showError`。</p>
 */
import { safeParse } from "valibot";

import { hasOwn } from "./hasOwn";
import {
    FORM_FIELD_RULES,
    type FieldIssueCode,
    type FieldRuleSpec,
    type FormFieldRuleId,
} from "./formFieldRules";
import type { I18nKey } from "@/i18n/generated/I18nKey";

export type { FieldIssueCode, FieldRuleSpec, FormFieldRuleId } from "./formFieldRules";
export { FORM_FIELD_RULES } from "./formFieldRules";

/** 受控输入接入共享校验器时带的标记。 */
export const FORM_FIELD_ATTRIBUTE = "data-form-field";

/** schema 的 issue `message` 只允许这几个值；用真值表做类型收窄，读侧不需要 `as`。 */
const ISSUE_CODES = {
    required: true,
    whitespace: true,
    invalid: true,
    "max-length": true,
    pattern: true,
    "control-character": true,
    duplicate: true,
    mismatch: true,
} satisfies Record<FieldIssueCode, true>;

function isFieldIssueCode(value: string): value is FieldIssueCode {
    return hasOwn(ISSUE_CODES, value);
}

export interface FieldIssue {
    code: FieldIssueCode;
    messageKey: I18nKey;
}

export interface FieldValidation {
    ruleId: FormFieldRuleId;
    valid: boolean;
    issues: FieldIssue[];
    primaryIssue: FieldIssue | null;
    normalizedValue: string;
    submitDisabled: boolean;
    /** 是否应显示字段错误态（非法 + 已输入或已 touched）。 */
    showError: boolean;
}

interface FieldValidationContext {
    /** 跨字段比对的目标值（确认口令 vs 口令）；规则未声明 `compare` 时忽略。 */
    compareValue?: string;
    /** 同作用域内已有的值，供规则表声明了 `unique` 的字段判重。 */
    existingValues?: readonly string[];
    touched?: boolean;
}

function issueFor(rule: FieldRuleSpec, code: FieldIssueCode): FieldIssue {
    const messageKey = rule.messages[code];
    if (!messageKey) {
        throw new Error(`Form rule ${rule.id} has no message for ${code}`);
    }
    return { code, messageKey };
}

/** 服务端 invalid 折回的同源文案：规则表缺文案属于配置错误，直接抛而不是静默给空串。 */
function serverInvalidMessageKey(rule: FieldRuleSpec): I18nKey {
    const key = rule.messages.invalid ?? rule.messages.pattern;
    if (!key) throw new Error(`Form rule ${rule.id} has no server-invalid message`);
    return key;
}

/** 服务端 duplicate 折回的重名文案：同上，缺文案即配置错误。 */
function serverDuplicateMessageKey(rule: FieldRuleSpec): I18nKey {
    const key = rule.unique?.messageKey;
    if (!key) throw new Error(`Form rule ${rule.id} has no server-duplicate message`);
    return key;
}

export function validateField(
    ruleId: FormFieldRuleId,
    value: unknown,
    context: FieldValidationContext = {},
): FieldValidation {
    const rule = FORM_FIELD_RULES[ruleId] as FieldRuleSpec | undefined;
    if (!rule) throw new Error(`Unknown form field rule: ${ruleId}`);
    const raw = typeof value === "string" ? value : value === true ? "true" : "";
    const candidate = rule.trim ? raw.trim() : raw;
    const issues: FieldIssue[] = [];

    // 一个字段只提示一句话：只取管道里最靠前的失败项，不让多条判据叠成多条红字。
    const parsed = safeParse(rule.schema, raw, { abortPipeEarly: true });
    if (!parsed.success) {
        const message = parsed.issues[0]?.message ?? "";
        if (!isFieldIssueCode(message)) {
            throw new Error(`Form rule ${rule.id} emitted unknown issue code: ${message}`);
        }
        issues.push(issueFor(rule, message));
    }

    if (rule.unique && candidate) {
        const normalize = rule.unique.normalize ?? ((item: string) => item);
        const normalized = normalize(candidate);
        const existing = context.existingValues ?? [];
        if (existing.some((item) => normalize(item) === normalized)) {
            issues.push(issueFor(rule, "duplicate"));
        }
    }

    // 跨字段比对：只在调用方显式给了对照值时才判（否则每位调用方都得传一遍）。
    if (rule.compare && context.compareValue !== undefined && candidate !== context.compareValue) {
        issues.push({ code: "mismatch", messageKey: rule.compare.messageKey });
    }

    const primaryIssue = issues[0] ?? null;
    const showError = primaryIssue !== null && (context.touched === true || raw.length > 0);

    return {
        ruleId,
        valid: issues.length === 0,
        issues,
        primaryIssue,
        normalizedValue: candidate,
        submitDisabled: issues.length > 0,
        showError,
    };
}

export interface FormFieldInput {
    /** 表单内的稳定字段名（用于把结果回传给调用方）。 */
    name: string;
    ruleId: FormFieldRuleId;
    value: unknown;
    existingValues?: readonly string[];
    touched?: boolean;
}

export interface FormValidation {
    fields: Record<string, FieldValidation>;
    submitDisabled: boolean;
}

/** 一次性校验整张表单；任一字段非法 ⇒ 禁用提交。 */
export function validateForm(fields: readonly FormFieldInput[]): FormValidation {
    const result: Record<string, FieldValidation> = {};
    let submitDisabled = false;
    for (const field of fields) {
        const validation = validateField(field.ruleId, field.value, {
            existingValues: field.existingValues,
            touched: field.touched,
        });
        result[field.name] = validation;
        submitDisabled ||= validation.submitDisabled;
    }
    return { fields: result, submitDisabled };
}

export interface ServerFieldProblem {
    code?: string | null;
    field?: string | null;
}

export interface ServerFieldIssue {
    ruleId: FormFieldRuleId;
    kind: "invalid" | "duplicate";
    messageKey: I18nKey;
    serverCode: string;
}

/**
 * 把服务端错误码折回同一规则表。
 *
 * 只映射规则表声明过的 code；未登记的错误码返回 `null`，调用方继续走通用错误面。
 * 返回结果与本地预判共享 `ruleId` 与 `messageKey`，因此两侧的「哪个字段 / 说什么」一致。
 */
export function serverProblemToFieldIssue(problem: ServerFieldProblem): ServerFieldIssue | null {
    const code = (problem.code ?? "").trim();
    if (!code) return null;
    for (const rule of Object.values(FORM_FIELD_RULES)) {
        if (rule.server?.invalid === code) {
            return {
                ruleId: rule.id,
                kind: "invalid",
                messageKey: serverInvalidMessageKey(rule),
                serverCode: code,
            };
        }
        if (rule.server?.duplicate === code) {
            return {
                ruleId: rule.id,
                kind: "duplicate",
                messageKey: serverDuplicateMessageKey(rule),
                serverCode: code,
            };
        }
    }
    return null;
}
