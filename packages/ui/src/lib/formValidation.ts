/**
 * 表单字段的**共享校验器**与规则表。
 *
 * 为什么要有这一层：同一约束容易散落在三处 —— 输入框的 `pattern` / `maxlength`、
 * helper text 里的自然语言、提交函数里的 if。三者任何一处漂移，用户就会看到
 * 「提示写着规则、输入非法却没有任何反馈」。这里把规则收成**一份可执行表**：
 * - `FORM_FIELD_RULES` 是字段规则的单一来源（格式、长度、必填、重名预判、服务端错误码）；
 * - `validateField` / `validateForm` 在**每次输入**时求值，返回错误文案 key 与提交禁用态；
 * - `FORM_RULE_HINTS` 给 helper text 提供同源文案，`formValidation.spec.ts` 钉住
 *   i18n 里的 helper text 与规则表逐字一致（不一致即红）。
 *
 * 本地只做**能做的预判**（格式/长度/已加载集合内重名），服务端仍是最终权威。
 * `serverProblemToFieldIssue` 把服务端错误码折回同一规则，保证两侧结论指向同一个字段与
 * 同一条文案；本地预判永远不会替代服务端的唯一性检查。
 */

import type {
    FieldIssueCode,
    FieldRuleHint,
    FieldRuleSpec,
    FormFieldRuleId,
} from "./formFieldRules";
import { FORM_FIELD_RULES } from "./formFieldRules";
import type { I18nKey } from "@/i18n/generated/I18nKey";

export type {
    FieldIssueCode,
    FieldRuleHint,
    FieldRuleSpec,
    FormFieldRuleId,
} from "./formFieldRules";
export { FORM_FIELD_RULES } from "./formFieldRules";

export const FORM_FIELD_ATTRIBUTE = "data-form-field";

interface FieldValidationContext {
    /** 已加载集合内的同名候选（调用方负责按 Provider/作用域过滤）。 */
    existingValues?: readonly string[];
    /**
     * 是否已经与用户交互过。非法值无论 touched 与否都会禁用提交；未 touched 的空必填
     * 字段不提前弹红字（但仍禁用提交）。
     */
    touched?: boolean;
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
    /** 非空且合法时可直接提交的规范化值（label 会 trim；其余原样返回）。 */
    normalizedValue: string;
    /** 非法值 ⇒ true，调用方据此禁用提交。 */
    submitDisabled: boolean;
    /** 是否应显示字段错误态（非法 + 已输入或已 touched）。 */
    showError: boolean;
}

function codePointLength(value: string): number {
    return Array.from(value).length;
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

function measureLength(rule: FieldRuleSpec, value: string): number {
    return rule.maxLengthUnit === "code-point" ? codePointLength(value) : value.length;
}

/**
 * 即时求值（没有 blur 门槛）：非法值立即返回错误态与禁用提交。
 *
 * 空必填值也会禁用提交；是否渲染红字由 `showError` 决定（未 touched 的空字段不提前弹）。
 */
// eslint-disable-next-line no-control-regex -- 这里就是要拦 C0/C1 与 Unicode 行/段分隔符
const CONTROL_CHARACTERS = /[\u0000-\u001f\u007f\u2028\u2029]/;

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

    if (rule.custom) {
        const customCode = rule.custom(candidate);
        if (customCode) issues.push(issueFor(rule, customCode));
    } else {
        if (!candidate) {
            if (rule.required) issues.push(issueFor(rule, "required"));
        } else {
            if (rule.forbidControlCharacters && CONTROL_CHARACTERS.test(candidate)) {
                issues.push(issueFor(rule, "control-character"));
            } else if (
                rule.maxLength !== undefined &&
                measureLength(rule, candidate) > rule.maxLength
            ) {
                issues.push(issueFor(rule, "max-length"));
            } else if (rule.pattern && !rule.pattern.test(candidate)) {
                issues.push(issueFor(rule, "pattern"));
            }
        }
    }

    if (rule.unique && candidate) {
        const normalize = rule.unique.normalize ?? ((item: string) => item);
        const normalized = normalize(candidate);
        const existing = context.existingValues ?? [];
        if (existing.some((item) => normalize(item) === normalized)) {
            issues.push(issueFor(rule, "duplicate"));
        }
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

/** 规则表声明的 helper text（i18n 的 key + 逐字文案；测试钉住两侧一致）。 */
export const FORM_RULE_HINTS = (Object.values(FORM_FIELD_RULES) as FieldRuleSpec[])
    .filter((rule): rule is typeof rule & { hintKey: string; hint: FieldRuleHint } =>
        Boolean(rule.hintKey && rule.hint),
    )
    .map((rule) => ({ ruleId: rule.id, hintKey: rule.hintKey, hint: rule.hint }));
