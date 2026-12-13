/**
 * 数组顺序工具 —— 本包 `tsconfig.json` 的 `lib` 锁在 ES2020，没有
 * `Array#toReversed` / `Array#findLast`（ES2023）。
 *
 * <p>为什么不能就近写 `reverse()`：`reverse()` **就地改原数组**，拿它当「倒序副本」用会把调用方
 * 的入参也翻过来（`[...list].reverse()` 只是先复制再翻，两跳）。`toReversed()` 才是副本语义，
 * 但它不在 ES2020 的 `lib` 里 —— 所以这两件事收口到本模块，不在各处手写循环。</p>
 */
export function reversedCopy<T>(list: readonly T[]): T[] {
    const out: T[] = [];
    for (let index = list.length - 1; index >= 0; index -= 1) out.push(list[index]);
    return out;
}

/** 从尾部往前找第一个命中项 —— 等价 `reversedCopy(list).find(predicate)`，但不建临时数组。 */
export function findLastMatch<T>(
    list: readonly T[],
    predicate: (item: T) => boolean,
): T | undefined {
    for (let index = list.length - 1; index >= 0; index -= 1) {
        if (predicate(list[index])) return list[index];
    }
    return undefined;
}
