/**
 * 行高占位缓存：挂在行身份上，不挂在元素上。
 *
 * 背景：`MessageScrollerItem.vue` 用 `[contain-intrinsic-size:auto_10rem]`（占位 160 px）加
 * `[content-visibility:auto]`，而真实行高是 78–662 px 不等。行被重测量时浏览器滚动锚定会补偿
 * `scrollTop`，于是同一次上滚里出现 502 = 662 − 160 之类的漂移。
 *
 * 为什么必须是行身份：`contain-intrinsic-size: auto <length>` 的「记住上次尺寸」是逐元素的，
 * 虚拟化卸载行会替换元素并丢掉记忆，每次重挂载都重演 160 → 真实的翻转。这里把测量结果按行 key
 * （由 messageId 派生）存在模块级单例里，比列表实例活得久：重挂载时直接给出上次实测值。
 *
 * 首次测量没有缓存，占位仍是 160 而实测可能到 675，尺寸变化真实存在，浏览器原生锚定照样会把
 * scrollTop 补回去。因此 chat 视口就地加 `[overflow-anchor:none]`（`MessageList.vue`，不是全局），
 * 与库钩子一起才能让上滚序列稳定。
 *
 * 反应式：`MessageList` 模板里读 `rowHeightOf(row.key)` 给 `contain-intrinsic-size` 绑内联样式，
 * 读到的值必须被追踪，否则行重挂载时占位不会更新。
 */
import { reactive } from "vue";

/** 占位下限：0/负值会让 `contain-intrinsic-size` 退化成 0（比 160 更糟，布局会塌）。 */
export const MIN_ROW_HEIGHT_PX = 1;
/** 占位上限：防御性钳制，避免异常测量（例如 1e9）把占位撑爆。 */
export const MAX_ROW_HEIGHT_PX = 20000;
/**
 * 条目上限：缓存是模块级单例（跨列表实例存活），长会话滚动会不断加新行，
 * 必须有界；超限按**插入顺序**淘汰最旧的（`Map` 保序，重写已存在的 key 前先 delete 以维持 LRU 语义）。
 */
export const MAX_ROW_HEIGHT_CACHE_ENTRIES = 5000;

const heights = reactive(new Map<string, number>());

/** 记下一次实测行高；非法值（NaN/Infinity/≤0）一律丢弃，保留旧值。 */
export function rememberRowHeight(key: string, height: number): void {
    if (!key || !Number.isFinite(height) || height < MIN_ROW_HEIGHT_PX) return;
    // 重写已存在的 key：先删后插，保持「最久未更新」在 Map 头部。
    heights.delete(key);
    heights.set(key, Math.min(Math.round(height), MAX_ROW_HEIGHT_PX));
    while (heights.size > MAX_ROW_HEIGHT_CACHE_ENTRIES) {
        const oldest = heights.keys().next().value;
        if (oldest === undefined) break;
        heights.delete(oldest);
    }
}

/** 读某行的占位高；没测过返回 undefined（调用方退回 CSS 类里的 160 px）。 */
export function rowHeightOf(key: string): number | undefined {
    return heights.get(key);
}

/** 行彻底消失（会话切换/消息删除）时清掉，避免缓存无界增长。 */
export function forgetRowHeight(key: string): void {
    heights.delete(key);
}

/** 会话级重置（切换会话/登出）。 */
export function clearRowHeights(): void {
    heights.clear();
}

/** 测试/调试用：缓存条目数。 */
export function rowHeightCacheSize(): number {
    return heights.size;
}
