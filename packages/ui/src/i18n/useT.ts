/**
 * 类型化的翻译入口：`t()` 的键参数收窄为派生的 `I18nKey` 联合。
 *
 * <p>为什么需要它：vue-i18n 的 composer `t` 签名是
 * `<Key extends string>(key: Key | ResourceKeys | number)` —— 任意字符串都合法 `[源码]`，
 * 所以直接 `useI18n()` 拿到的 `t` 不会拒绝未知键。这里把参数收窄一次，规范就由编译器执行：
 * 写错键、运行期拼键都在 `vue-tsc` 当场红（模板里的 `{{ t("…") }}` 同样在检查面内）。</p>
 *
 * <p>用法：`const t = useT();`（禁止再 `const { t } = useI18n()`）。需要运行期拼键的场景
 * 必须先把键收成 `as const` 表或联合类型，让类型仍可判定；不许用 `as any` 绕。</p>
 */
import { useI18n } from "vue-i18n";

import type { I18nKey } from "./generated/I18nKey";

/** vue-i18n 的具名插值参数。 */
export type TranslateParams = Record<string, unknown>;

/** 类型化 `t`：键必须来自派生联合；第二参支持具名插值与复数。 */
export interface TypedTranslate {
    (key: I18nKey, params?: TranslateParams): string;
    (key: I18nKey, plural: number): string;
}

/** 旧式翻译签名：仍按 `(key: string) => string` 声明的消费者用。 */
export type LegacyTranslate = (key: string, ...args: unknown[]) => string;

/**
 * 把类型化 `t` 交给尚未收窄的消费者（键生产者自己拼键，收窄前先过这道显式桥）。
 * 这是类型层**唯一**的放宽入口：比 `as any` 可检索、可计数，也不假装键已经被检查。
 * 每个调用点都自带收口 TODO；消费者逐个类型化后，此桥应随迁移一起消失。
 */
export function widenTranslate(t: TypedTranslate): LegacyTranslate {
    return t as unknown as LegacyTranslate;
}

export function useT(): TypedTranslate {
    const composer = useI18n();
    // 断言依据：composer `t` 的运行时行为不变，这里只把参数类型从 `string` 收窄成派生联合；
    // 被收窄掉的正是"任意拼串"这类形态，这是本文件的全部目的。
    return composer.t as unknown as TypedTranslate;
}
