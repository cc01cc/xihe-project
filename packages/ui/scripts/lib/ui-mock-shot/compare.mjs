/**
 * ui-mock-shot 的截图像素差分与稳定性比较。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
export const COMPOSITING_MAX_LSB_SAME = 1;
export const COMPOSITING_MAX_LSB_CROSS = 2;
export const COMPOSITING_MAX_PIXEL_RATIO = 0.0001;
// 布局守卫阈值：任何布局/内容漂移必产生 >8 的大差（实测 rail 位移 maxΔ245）⇒ diff>8 像素数必须 0。
export const LAYOUT_DIFF_THRESHOLD = 8;
export function isCompositingDiff(stats, maxLsb = COMPOSITING_MAX_LSB_SAME) {
    if (!stats || stats.sizeMismatch) return false;
    // **硬不变量（防滑坡关键）**：layoutPixels（diff>8 的像素数）必须 0 —— 布局漂移必红，
    // 与 maxLsb 档位无关；合成级 AA 只产生亚阈值小差，绝不含 >8 的像素。
    if (stats.layoutPixels !== 0) return false;
    if (stats.maxDelta > maxLsb) return false;
    const cap = Math.max(1, Math.floor(stats.totalPixels * COMPOSITING_MAX_PIXEL_RATIO));
    return stats.diffPixels <= cap;
}

// 浏览器 canvas 原生 PNG 解码逐像素比（成熟解码器，非手写 parser、零新依赖）。
// 在 page.evaluate 里跑：两张 base64 PNG → Image → canvas → getImageData → 统计差异像素与最大通道差。
export async function comparePngPixels([b64a, b64b, layoutThreshold]) {
    const load = (b64) =>
        new Promise((resolve, reject) => {
            const img = new Image();
            img.onload = () => resolve(img);
            img.onerror = () => reject(new Error("PNG 解码失败"));
            img.src = "data:image/png;base64," + b64;
        });
    const [ia, ib] = await Promise.all([load(b64a), load(b64b)]);
    const w = ia.width;
    const h = ia.height;
    if (ib.width !== w || ib.height !== h) {
        return {
            sizeMismatch: true,
            diffPixels: -1,
            maxDelta: -1,
            layoutPixels: -1,
            totalPixels: w * h,
        };
    }
    const ca = document.createElement("canvas");
    ca.width = w;
    ca.height = h;
    const cb = document.createElement("canvas");
    cb.width = w;
    cb.height = h;
    const xa = ca.getContext("2d", { willReadFrequently: true });
    const xb = cb.getContext("2d", { willReadFrequently: true });
    xa.drawImage(ia, 0, 0);
    xb.drawImage(ib, 0, 0);
    const da = xa.getImageData(0, 0, w, h).data;
    const db = xb.getImageData(0, 0, w, h).data;
    let diffPixels = 0;
    let maxDelta = 0;
    let layoutPixels = 0;
    for (let i = 0; i < da.length; i += 4) {
        const d = Math.max(
            Math.abs(da[i] - db[i]),
            Math.abs(da[i + 1] - db[i + 1]),
            Math.abs(da[i + 2] - db[i + 2]),
        );
        if (d > 0) {
            diffPixels += 1;
            if (d > maxDelta) maxDelta = d;
        }
        // layoutThreshold 由 Node 侧 LAYOUT_DIFF_THRESHOLD 经 evaluate args 传入（SSOT）——
        // 本函数在 page.evaluate 浏览器上下文跑，取不到 Node 模块常量，故走参数而非闭包引用。
        if (d > layoutThreshold) layoutPixels += 1;
    }
    return { sizeMismatch: false, diffPixels, maxDelta, layoutPixels, totalPixels: w * h };
}

export function compareStability(
    first,
    second,
    { pixelStats = new Map(), maxLsb = COMPOSITING_MAX_LSB_SAME } = {},
) {
    const byId = new Map(second.map((item) => [item.id, item]));
    const shots = [];
    const mismatches = [];
    for (const a of first) {
        const b = byId.get(a.id);
        const bottomEqual = (a.bottom?.sha256_16 ?? null) === (b?.bottom?.sha256_16 ?? null);
        const byteEqual = !!b && a.sha256_16 === b.sha256_16 && bottomEqual;
        let compositingEquivalent = false;
        let stats = null;
        if (!byteEqual && b) {
            stats = pixelStats.get(a.id) ?? null;
            // 合成级等价仅当主图像素差达判据**且 bottom 逐字节一致**（保守，防借合成级之名放布局漂移）。
            compositingEquivalent = bottomEqual && isCompositingDiff(stats, maxLsb);
        }
        const equal = byteEqual || compositingEquivalent;
        const classification = byteEqual
            ? "byteEqual"
            : compositingEquivalent
              ? "compositingEquivalent"
              : "drift";
        shots.push({
            id: a.id,
            firstSha: a.sha256_16,
            secondSha: b ? b.sha256_16 : null,
            byteEqual,
            compositingEquivalent,
            classification,
            equal,
            ...(stats ? { diffPixels: stats.diffPixels, maxDelta: stats.maxDelta } : {}),
        });
        if (!equal)
            mismatches.push({ id: a.id, first: a.sha256_16, second: b ? b.sha256_16 : null });
    }
    return {
        verified: true,
        equal: mismatches.length === 0,
        byteEqualCount: shots.filter((s) => s.byteEqual).length,
        compositingEquivalentCount: shots.filter((s) => s.compositingEquivalent).length,
        shots,
        mismatches,
    };
}
