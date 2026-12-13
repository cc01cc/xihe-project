import { describe, expect, it } from "vitest";

import { cronExpressionIssue } from "../cronExpression";
import { validateField } from "../formValidation";

/**
 * 跨字段比对（`compare`）与口令两条规则的判据。
 *
 * <p>这三条规则是 2026-12 接入 152 处未校验字段时新增的：确认口令原本只能靠组件里手写
 * `password !== confirmPassword`，口令策略原本只写在首启页的 `minlength/maxlength` 上。
 * 放进规则表后它们是共享判据，所以要单独钉住边界，而不是靠某个页面的用例顺带覆盖。</p>
 */
describe("cross-field compare", () => {
    it("reports mismatch when the values differ", () => {
        const result = validateField("password.confirmMatch", "secret-b", {
            touched: true,
            compareValue: "secret-a",
        });
        expect(result.primaryIssue?.code).toBe("mismatch");
        expect(result.primaryIssue?.messageKey).toBe("common.passwordMismatch");
        expect(result.submitDisabled).toBe(true);
    });

    it("passes when the values match", () => {
        const result = validateField("password.confirmMatch", "secret-a", {
            touched: true,
            compareValue: "secret-a",
        });
        expect(result.issues).toEqual([]);
        expect(result.valid).toBe(true);
    });

    it("does not compare when the caller passes no compareValue", () => {
        // 只有显式声明 compare 的规则才判；没给对照值就只跑本字段判据（否则每个调用方都得传）。
        const result = validateField("password.confirmMatch", "secret-a", { touched: true });
        expect(result.issues).toEqual([]);
    });

    it("still reports the field's own problems before the comparison", () => {
        const result = validateField("password.confirmMatch", "", {
            touched: true,
            compareValue: "secret-a",
        });
        expect(result.primaryIssue?.code).toBe("required");
    });
});

describe("password rules", () => {
    it("keeps surrounding spaces (no trim) when judging presence", () => {
        // `" "` 是「只含空格」⇒ 非空判据认为有值；口令值本身不被 trim，提交时原样带走。
        const result = validateField("password.required", " ");
        expect(result.valid).toBe(true);
        expect(result.normalizedValue).toBe(" ");
    });

    it("enforces the 8–128 policy", () => {
        expect(validateField("password.policy", "1234567").primaryIssue?.code).toBe("pattern");
        expect(validateField("password.policy", "12345678").valid).toBe(true);
        expect(validateField("password.policy", "x".repeat(129)).primaryIssue?.code).toBe(
            "max-length",
        );
    });

    it("rejects control characters in passwords", () => {
        expect(validateField("password.required", "a\u0000b").primaryIssue?.code).toBe(
            "control-character",
        );
    });
});

describe("cron 表达式", () => {
    it("只看形状：trim 后非空且恰好 5 段", () => {
        expect(cronExpressionIssue("")).toBe("required");
        expect(cronExpressionIssue("   ")).toBe("required");
        expect(cronExpressionIssue("0 9 * *")).toBe("pattern");
        expect(cronExpressionIssue("0 9 * * * *")).toBe("pattern");
        expect(cronExpressionIssue(" 0 9 * * * ")).toBe(null);
    });

    it("规则表与组件 FieldRoot 用同一份判据", () => {
        // 语法正确性归 CP 的 INVALID_CRON_EXPR；这里只钉形状（交给 CP 前的唯一前置约束）。
        expect(validateField("scheduledTask.cronExpression", "0 9 * *").primaryIssue?.code).toBe(
            "pattern",
        );
        expect(validateField("scheduledTask.cronExpression", "0 9 * * *").valid).toBe(true);
    });
});

describe("optional boolean", () => {
    it("accepts the empty string that validateField folds a false checkbox into", () => {
        // `validateField` 把 `false` 折成 `""`（formValidation.ts:97）⇒ 「未勾选」必须合法，
        // 否则默认 false 的开关会永久判红。
        expect(validateField("boolean.optional", false).valid).toBe(true);
        expect(validateField("boolean.optional", "").valid).toBe(true);
    });

    it("accepts true/false and rejects anything else", () => {
        expect(validateField("boolean.optional", true).valid).toBe(true);
        expect(validateField("boolean.optional", "yes").primaryIssue?.code).toBe("pattern");
    });
});
