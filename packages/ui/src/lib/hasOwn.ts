/**
 * 自有属性判定 —— 本包 `tsconfig.json` 的 `lib` 锁在 ES2020，没有 `Object.hasOwn`（ES2022）。
 *
 * <p>为什么用 `Reflect` 而不是 `in`：`hasOwnProperty.call` 只认**自有**属性，`in` 会命中原型链，
 * 换成 `in` 是语义降级。`Reflect.getOwnPropertyDescriptor(target, key) !== undefined` 与
 * `Object.prototype.hasOwnProperty.call(target, key)` 逐值等价（对 null 原型对象、
 * 被遮蔽的 `hasOwnProperty` 也成立），且在 ES2020 的 `lib` 里有类型定义。</p>
 *
 * <p>模块内已有两份同口径副本（`composables/api/_normalize.ts#hasField`、
 * `i18n/shard-merge.ts#hasOwn`），它们各自服务于自己的域；**新调用方走这里**，不要再各写一份。</p>
 */
export function hasOwn(target: object, key: string): boolean {
    return Reflect.getOwnPropertyDescriptor(target, key) !== undefined;
}
