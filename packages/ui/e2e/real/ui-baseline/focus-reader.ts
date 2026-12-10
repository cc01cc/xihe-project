import type { Page } from "@playwright/test";
import type { FocusReading } from "./contracts";

/** 只用键盘 Tab 站到 chat-input，避免脚本 focus() 造出产品里不存在的焦点态。 */
export async function tabToChatInput(page: Page, maxPresses = 400): Promise<number> {
    for (let i = 1; i <= maxPresses; i += 1) {
        await page.keyboard.press("Tab");
        const tid = await page.evaluate(
            () => document.activeElement?.getAttribute("data-testid") ?? null,
        );
        if (tid === "chat-input") return i;
    }
    return -1;
}

export async function readFocusChain(page: Page): Promise<Omit<FocusReading, "presses">> {
    const reading = await page.evaluate(() => {
        // 环层 = box-shadow 里非透明、非 elevation 的层（旧探针 classifyRing 的简化版）
        const ringLayers = (shadow: string): number => {
            if (!shadow || shadow === "none") return 0;
            return shadow
                .split(/,(?![^(]*\))/)
                .map((part) => part.trim())
                .filter((part) => part.length > 0)
                .filter((part) => !/\btransparent\b/i.test(part))
                .filter((part) => {
                    // 颜色可能在前也可能在后：先判 alpha=0（rgba 第四参 / oklab|color 的 / a）
                    const rgba = part.match(/rgba?\(([^)]*)\)/i);
                    if (rgba) {
                        const args = rgba[1].split(",").map((v) => v.trim());
                        if (args.length === 4 && Number.parseFloat(args[3]) === 0) return false;
                    }
                    const slashAlpha = part.match(/\/\s*([\d.]+)\s*\)/);
                    if (slashAlpha && Number.parseFloat(slashAlpha[1]) === 0) return false;
                    // 再判「零偏移 + 零 blur + 零 spread」的空层（Chrome 计算值会带 4 个 0px）
                    const lengths = (part.match(/-?\d*\.?\d+px/g) ?? []).map(
                        (v) => Number.parseFloat(v) || 0,
                    );
                    if (lengths.length > 0 && lengths.every((v) => v === 0)) return false;
                    return true;
                }).length;
        };
        const layer = (el: Element) => {
            const cs = getComputedStyle(el);
            const widths = [
                cs.borderTopWidth,
                cs.borderRightWidth,
                cs.borderBottomWidth,
                cs.borderLeftWidth,
            ].map((w) => Number.parseFloat(w) || 0);
            return {
                tid: el.getAttribute("data-testid"),
                tag: el.tagName.toLowerCase(),
                borderTop: cs.borderTopWidth,
                borderWidthPx: Math.max(...widths),
                outline: cs.outlineWidth + " " + cs.outlineStyle + " " + cs.outlineColor,
                focusWithin: el.matches(":focus-within"),
                boxShadow: cs.boxShadow,
                ringLayers: ringLayers(cs.boxShadow),
            };
        };
        const chain: (ReturnType<typeof layer> | null)[] = [];
        let node: Element | null = document.activeElement;
        for (let i = 0; i < 4 && node; i += 1) {
            chain.push(layer(node));
            node = node.parentElement;
        }
        return {
            activeTid: document.activeElement?.getAttribute("data-testid") ?? null,
            activeTag: document.activeElement?.tagName.toLowerCase() ?? null,
            chain,
        };
    });
    return reading as Omit<FocusReading, "presses">;
}
