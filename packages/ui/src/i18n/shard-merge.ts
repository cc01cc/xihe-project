/**
 * task-1062 · i18n 分片合并的唯一实现。
 *
 * <p>为什么必须有这个模块：`messages/settings.ts` / `messages/workspace.ts` 每 locale 只有
 * **一个顶层键根**（`settings` / `workspace`），下含数百个第二层键。把它们切成多个平铺兄弟
 * 分片后，每个分片都只声明根下的一部分，消费者若继续用浅展开（`{...a, ...b}`）就会让后片
 * 整棵覆盖前片，**静默丢键且各门仍绿**（task-1031 实测 `settings` 丢 712 个叶子）。</p>
 *
 * <p>因此合并语义改为逐层深合并：对象与对象继续下钻；同一路径上出现两个叶子（或叶子撞对象）
 * ⇒ 抛 {@link I18nMergeConflictError} 并点名冲突路径，禁止「后者覆盖前者」。</p>
 *
 * <p>两个覆盖点（构建期 `flatten-keys.ts` 与运行时 `index.ts`）都调用本模块，不复制第二份
 * 实现：复制两份必然在下次改判据时分叉。本模块**不依赖 Node 内建模块**，浏览器侧可直接打包。</p>
 */

export type I18nTree = { [key: string]: string | I18nTree };

export interface I18nMessageSource {
    /** 分片根：本片内容挂在哪个顶层键之下（普通域文件不填，自带根）。 */
    root?: string;
    messages: Record<string, unknown>;
}

export class I18nMergeConflictError extends Error {
    readonly path: string;

    constructor(path: string, root: string | undefined) {
        super(
            "[i18n] 分片合并冲突：" +
                path +
                "（来源 " +
                (root ?? "<域文件>") +
                "）。同一路径只能由一个分片声明；请把该键整体归到其中一个语义族。",
        );
        this.name = "I18nMergeConflictError";
        this.path = path;
    }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

function hasOwn(target: Record<string, unknown>, key: string): boolean {
    // `Object.hasOwn` 不在本包 `lib`（ES2020）里，见 `runStateView.hasOwn` 同类注释；
    // 用 `Reflect` 保持「只查自有意属」语义，不降级成 `in`（会命中原型链）。
    return Reflect.getOwnPropertyDescriptor(target, key) !== undefined;
}

interface MergePath {
    prefix: string;
    root: string | undefined;
}

function mergeInto(target: I18nTree, source: Record<string, unknown>, at: MergePath): I18nTree {
    for (const [key, value] of Object.entries(source)) {
        const path = at.prefix ? at.prefix + "." + key : key;
        const exists = hasOwn(target, key);
        if (typeof value === "string") {
            if (exists) throw new I18nMergeConflictError(path, at.root);
            target[key] = value;
            continue;
        }
        if (isPlainObject(value)) {
            if (exists) {
                if (!isPlainObject(target[key])) throw new I18nMergeConflictError(path, at.root);
                mergeInto(target[key] as I18nTree, value, {
                    prefix: path,
                    root: at.root,
                });
            } else {
                target[key] = mergeInto({}, value, { prefix: path, root: at.root });
            }
            continue;
        }
        throw new Error("[i18n] 不支持的分片叶子类型（只允许 string 与对象）：" + path);
    }
    return target;
}

/**
 * 深合并若干分片。`root` 存在时先包一层 `{ [root]: messages }`，使平铺分片能拼回单根形态。
 */
export function mergeMessages(sources: readonly I18nMessageSource[]): I18nTree {
    const merged: I18nTree = {};
    for (const source of sources) {
        if (source.root === undefined) {
            mergeInto(merged, source.messages, { prefix: "", root: undefined });
        } else {
            mergeInto(
                merged,
                { [source.root]: source.messages },
                {
                    prefix: "",
                    root: source.root,
                },
            );
        }
    }
    return merged;
}
