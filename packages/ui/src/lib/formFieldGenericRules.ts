/**
 * 表单字段的**通用规则族**。
 *
 * <p>判据只有「必填 / trim / 长度档 / 值类型」，不绑定产品语义：一个产品字段只要能归到其中一档，
 * 就不必再往具名规则表里加一行。产品专属约束（connection key 的 kebab 形态、名额上限、
 * 服务端错误码映射）仍然写在 `formFieldRules.ts` 的具名规则里。</p>
 */
import { check, pipe, regex, string, trim } from "valibot";

import type { FieldRuleSpec, FormFieldRuleId } from "./formFieldRules";
import {
    codePointMax,
    customCheck,
    noControl,
    nonEmpty,
    textareaControl,
} from "./formFieldRulePrimitives";

/** 通用族 11 条；键集必须落在 `FormFieldRuleId` 里（`satisfies` 在类型层兜住）。 */
export const GENERIC_FIELD_RULES = {
    // 判据只有「必填 / trim / 长度档 / 值类型」，不绑定产品语义；
    // 产品专属约束（connection key 的 kebab 形态、名额上限、服务端错误码映射）仍走具名规则。
    "text.required.short": {
        id: "text.required.short",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(64)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongShort",
            invalid: "validation.fieldInvalid",
        },
    },
    "text.required.medium": {
        id: "text.required.medium",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(200)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongMedium",
            invalid: "validation.fieldInvalid",
        },
    },
    "text.required.long": {
        id: "text.required.long",
        schema: pipe(string(), trim(), nonEmpty(), noControl(), codePointMax(2000)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    "text.optional.medium": {
        id: "text.optional.medium",
        schema: pipe(string(), trim(), noControl(), codePointMax(200)),
        trim: true,
        messages: {
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongMedium",
            invalid: "validation.fieldInvalid",
        },
    },
    "text.optional.long": {
        id: "text.optional.long",
        schema: pipe(string(), trim(), noControl(), codePointMax(2000)),
        trim: true,
        messages: {
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    "email.required": {
        id: "email.required",
        schema: pipe(
            string(),
            trim(),
            nonEmpty(),
            noControl(),
            regex(/^[^\s@]+@[^\s@]+\.[^\s@]+$/, "pattern"),
        ),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            pattern: "validation.emailInvalid",
            "control-character": "validation.controlCharacter",
            invalid: "validation.fieldInvalid",
        },
    },
    "email.optional": {
        id: "email.optional",
        schema: pipe(
            string(),
            trim(),
            noControl(),
            customCheck((value) =>
                value === "" || /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(value) ? null : "pattern",
            ),
        ),
        trim: true,
        messages: {
            pattern: "validation.emailInvalid",
            "control-character": "validation.controlCharacter",
            invalid: "validation.fieldInvalid",
        },
    },
    "url.optional": {
        id: "url.optional",
        schema: pipe(
            string(),
            trim(),
            noControl(),
            customCheck((value) => {
                if (value === "") return null;
                try {
                    const url = new URL(value);
                    return url.protocol === "http:" || url.protocol === "https:" ? null : "invalid";
                } catch {
                    return "invalid";
                }
            }),
        ),
        trim: true,
        messages: {
            invalid: "validation.urlInvalid",
            "control-character": "validation.controlCharacter",
        },
    },
    "number.integer.required": {
        id: "number.integer.required",
        schema: pipe(string(), trim(), nonEmpty(), regex(/^\d+$/, "pattern")),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            pattern: "validation.numberInvalid",
            invalid: "validation.fieldInvalid",
        },
    },
    "number.integer.optional": {
        id: "number.integer.optional",
        schema: pipe(
            string(),
            trim(),
            customCheck((value) => (value === "" || /^\d+$/.test(value) ? null : "pattern")),
        ),
        trim: true,
        messages: {
            pattern: "validation.numberInvalid",
            invalid: "validation.fieldInvalid",
        },
    },
    "select.required": {
        id: "select.required",
        schema: pipe(string(), trim(), nonEmpty()),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
        },
    },
    // ── 多行文本 / 布尔 ──
    // 判定差异只有两点：允许多行（换行与制表合法）、长度档按后端上限（2000 / 20000）。
    "textarea.required.2000": {
        id: "textarea.required.2000",
        schema: pipe(string(), trim(), nonEmpty(), textareaControl(), codePointMax(2000)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    "textarea.required.20000": {
        id: "textarea.required.20000",
        schema: pipe(string(), trim(), nonEmpty(), textareaControl(), codePointMax(20000)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongHuge",
            invalid: "validation.fieldInvalid",
        },
    },
    "textarea.optional.2000": {
        id: "textarea.optional.2000",
        schema: pipe(string(), trim(), textareaControl(), codePointMax(2000)),
        trim: true,
        messages: {
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    "textarea.optional.20000": {
        id: "textarea.optional.20000",
        schema: pipe(string(), trim(), textareaControl(), codePointMax(20000)),
        trim: true,
        messages: {
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongHuge",
            invalid: "validation.fieldInvalid",
        },
    },
    "boolean.required": {
        id: "boolean.required",
        schema: pipe(string(), trim(), regex(/^(true|false)$/, "pattern")),
        trim: true,
        messages: {
            pattern: "validation.fieldInvalid",
        },
    },
    "boolean.optional": {
        id: "boolean.optional",
        schema: pipe(
            string(),
            // 复选框未勾选时 validateField 把布尔折成空串（formValidation.ts:97），
            // 所以「空 = 合法」必须进判据，否则默认 false 的开关会一直判红。
            customCheck((value) =>
                value === "" || value === "true" || value === "false" ? null : "pattern",
            ),
        ),
        trim: true,
        messages: {
            pattern: "validation.fieldInvalid",
        },
    },
    "password.required": {
        id: "password.required",
        schema: pipe(string(), nonEmpty(), noControl(), codePointMax(2000)),
        // 口令不 trim：前后空格都是合法口令字符，trim 会静默改掉提交值。
        trim: false,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    // 技能导入这类「一次粘贴整批」的字段：真实边界在既有解析器里（批内 ≤64 条、
    // 单条 body ≤262144），这里的体积档只防病理粘贴，不重复表达批内规则。
    "textarea.required.262144": {
        id: "textarea.required.262144",
        schema: pipe(string(), trim(), nonEmpty(), textareaControl(), codePointMax(262144)),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongSkillBody",
            invalid: "validation.fieldInvalid",
        },
    },
    "textarea.required.bulk": {
        id: "textarea.required.bulk",
        schema: pipe(
            string(),
            trim(),
            nonEmpty(),
            textareaControl(),
            codePointMax(16 * 1024 * 1024),
        ),
        trim: true,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongBulk",
            invalid: "validation.fieldInvalid",
        },
    },
    // 确认口令：判据与 password.required 同源，另加「与口令一致」的跨字段比对。
    "password.confirmMatch": {
        id: "password.confirmMatch",
        schema: pipe(string(), nonEmpty(), noControl(), codePointMax(2000)),
        trim: false,
        compare: { messageKey: "common.passwordMismatch" },
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            "max-length": "validation.fieldTooLongLong",
            invalid: "validation.fieldInvalid",
        },
    },
    // 口令策略 8–128：镜像 UI 与 CP 同批确认过的既有约束（首启改写账号口令），
    // 登录/注册面**不要**用它（那些面后端只判非空，套上会拒掉合法短口令）。
    "password.policy": {
        id: "password.policy",
        schema: pipe(
            string(),
            nonEmpty(),
            noControl(),
            check((value: string) => Array.from(value).length >= 8, "pattern"),
            codePointMax(128),
        ),
        trim: false,
        messages: {
            required: "validation.fieldRequired",
            "control-character": "validation.controlCharacter",
            pattern: "validation.passwordPolicy",
            "max-length": "validation.fieldTooLongShort",
            invalid: "validation.fieldInvalid",
        },
    },
} satisfies Partial<Record<FormFieldRuleId, FieldRuleSpec>>;
