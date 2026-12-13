/**
 * 表单字段的**通用规则族**。
 *
 * <p>判据只有「必填 / trim / 长度档 / 值类型」，不绑定产品语义：一个产品字段只要能归到其中一档，
 * 就不必再往具名规则表里加一行。产品专属约束（connection key 的 kebab 形态、名额上限、
 * 服务端错误码映射）仍然写在 `formFieldRules.ts` 的具名规则里。</p>
 */
import { pipe, regex, string, trim } from "valibot";

import type { FieldRuleSpec, FormFieldRuleId } from "./formFieldRules";
import { codePointMax, customCheck, noControl, nonEmpty } from "./formFieldRulePrimitives";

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
} satisfies Partial<Record<FormFieldRuleId, FieldRuleSpec>>;
