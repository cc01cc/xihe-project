/**
 * 表单字段判据的公共原语。
 *
 * <p>具名规则表（`formFieldRules.ts`）与通用规则族（`formFieldGenericRules.ts`）共用这一份，
 * 免得「禁控制字符」「长度按码点计」这类判据在两个文件里各写一遍、慢慢漂移。</p>
 */
import { check, rawCheck } from "valibot";

import type { FieldIssueCode } from "./formFieldRules";

/** C0/C1 与控制行/段分隔符：表单不接受用户粘贴进来的不可见控制字符。 */
// eslint-disable-next-line no-control-regex -- 这里就是要拦 C0/C1 与 Unicode 行/段分隔符
const CONTROL_CHARACTERS = /[\u0000-\u001f\u007f\u2028\u2029]/;

/**
 * 判据动作一律**工厂函数**：`v.pipe` 只从内联调用里推断动作的输入类型，
 * 提成常量会把后续动作退化成 `unknown`，整条管道的输出类型就丢了。
 */
// 用 `v.check` 而不是 `v.nonEmpty`：后者的输入是 `LengthInput` 联合，提成工厂后与 `string` 管道对不上；
// 本表只处理字符串，判据写成字符串谓词，类型链才不会在中间退化成 `unknown`。
export const nonEmpty = () => check((value: string) => value.length > 0, "required");

/** 控制字符判定排在长度之前，与历史顺序一致（同一字段只提示最靠前的一条）。 */
export const noControl = () =>
    check((value: string) => !CONTROL_CHARACTERS.test(value), "control-character");

/** C0/C1 里**多行文本仍然非法**的那部分：排除换行（\u000a）与制表（\u0009）。
 *  单行输入的 `noControl()` 连换行一起拒（粘贴进来的换行不该留在单行框里）；
 *  多行文本域则相反：换行是内容，不是脏东西。
 */
// eslint-disable-next-line no-control-regex -- 这里就是要拦 C0/C1（换行/制表除外）
const TEXTAREA_CONTROL_CHARACTERS = /[\u0000-\u0008\u000b-\u001f\u007f]/;

/** 多行文本域的控制字符检查（换行与制表合法）。 */
export const textareaControl = () =>
    check((value: string) => !TEXTAREA_CONTROL_CHARACTERS.test(value), "control-character");

/**
 * 长度按 Unicode 码点计。
 *
 * <p>`v.maxLength` 数的是 UTF-16 长度（`String#length`），连接名称这类上限按码点算，
 * 所以这里单独用一个 raw check —— 判据仍是 valibot 的动作，不回到手写引擎。</p>
 */
export function codePointMax(max: number) {
    return rawCheck<string>(({ dataset, addIssue }) => {
        if (dataset.typed && Array.from(dataset.value).length > max) {
            addIssue({ message: "max-length" });
        }
    });
}

/** 交给既有单一实现（`principalName.ts`）的规则：`null` 合法，否则把错误码交给引擎取文案。 */
export function customCheck(predicate: (value: string) => FieldIssueCode | null) {
    return rawCheck<string>(({ dataset, addIssue }) => {
        if (!dataset.typed) return;
        const code = predicate(dataset.value);
        if (code) addIssue({ message: code });
    });
}
