/**
 * task-852（W2）：核心面「页面根 + 代表性容器」双轴横向溢出判据（纯函数）。
 *
 * 只读页面根会漏掉被 `overflow-x: hidden|auto` 静默裁剪的面板：根仍
 * `scrollWidth <= innerWidth`，容器却可以 4012/1910。task-844 在
 * `packages/ui/e2e/mock/helpers/face-overflow.ts` 里钉了同一口径；本模块是
 * `scripts/webui-face-audit.mjs` 侧的无浏览器镜像，供 `--dry-run` 审计与单测共用。
 *
 * 判据（不放宽、不设面级豁免）：
 *   1. `documentElement.scrollWidth <= window.innerWidth`；
 *   2. 每个代表性容器都存在且 `scrollWidth <= clientWidth + 1`（1px 吸收子像素）；
 *   3. 容器 `overflow-x !== "scroll"`（常驻横向滚动条）。
 *
 * 容器列表为空按 fail-closed 处理：没有容器就没有可复核的第二轴，不能算绿。
 */
export const OVERFLOW_TOLERANCE_PX = 1;

/**
 * @param {{
 *   docScrollWidth: number,
 *   innerWidth: number,
 *   containers: Array<{
 *     selector: string,
 *     found: boolean,
 *     tag?: string,
 *     cls?: string,
 *     scrollWidth?: number,
 *     clientWidth?: number,
 *     overflowX?: string,
 *     widest?: {tag: string, cls: string, width: number} | null,
 *   }>,
 * }} reading
 * @param {number} [tolerance]
 * @returns {{
 *   rootPass: boolean,
 *   containers: Array<{selector: string, pass: boolean, reason: string}>,
 *   pass: boolean,
 * }}
 */
export function judgeOverflowAxis(reading, tolerance = OVERFLOW_TOLERANCE_PX) {
    const containers = (reading.containers ?? []).map((item) => {
        if (!item.found) {
            return { selector: item.selector, pass: false, reason: "container-missing" };
        }
        if (Number(item.scrollWidth) > Number(item.clientWidth) + tolerance) {
            return {
                selector: item.selector,
                pass: false,
                reason:
                    `scrollWidth=${item.scrollWidth} > clientWidth=${item.clientWidth}` +
                    ` + tolerance=${tolerance}`,
            };
        }
        if (item.overflowX === "scroll") {
            return { selector: item.selector, pass: false, reason: "overflow-x=scroll" };
        }
        return { selector: item.selector, pass: true, reason: "ok" };
    });
    const rootPass = Number(reading.docScrollWidth) <= Number(reading.innerWidth);
    return {
        rootPass,
        containers,
        pass: rootPass && containers.length > 0 && containers.every((item) => item.pass),
    };
}

/** 失败时可读的容器读数；成功时也写进 faces.json 的 check detail。 */
export function describeContainers(reading) {
    return (reading.containers ?? [])
        .map((item) => {
            if (!item.found) return `${item.selector}=<missing>`;
            const widest = item.widest
                ? ` widest=<${item.widest.tag} class="${item.widest.cls}"> ${item.widest.width}px`
                : "";
            return (
                `${item.selector}=<${item.tag} class="${item.cls}"> ` +
                `${item.scrollWidth}/${item.clientWidth} overflow-x=${item.overflowX}${widest}`
            );
        })
        .join(" | ");
}
