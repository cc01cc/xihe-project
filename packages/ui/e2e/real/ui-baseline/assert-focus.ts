import { expect } from "@playwright/test";
import {
    FOCUS_RING_MAX_LAYERS,
    type BaselineViewportContext,
    type FocusReading,
} from "./contracts";
import { readFocusChain, tabToChatInput } from "./focus-reader";

export async function runFocusAssertions(
    ctx: BaselineViewportContext,
): Promise<FocusReading | null> {
    const { page, vp, tag, testInfo } = ctx;
    // ④ 焦点环层数（B1；只用键盘进入，现状 border 1px + ring 2px 双层）
    let focus: FocusReading | null = null;
    if (vp.name === "1920x1080") {
        await page.locator('[data-testid="chat-input"]').click();
        await page.locator("body").click({ position: { x: 2, y: 2 } });
        const presses = await tabToChatInput(page);
        // task-102 F-1：旧写法把「未到达」写成 presses >= 0，而 tabToChatInput 未到达时返回 -1
        // ⇒ 旧分支恒真（假绿），现在无条件判「至少 1 次 Tab 就到得了 chat-input」。
        expect
            .soft(
                presses,
                `${tag} ④键盘 Tab 到达 chat-input 用了 ${presses} 次（实测 ${presses}，阈值 ≥1；-1 表示未到达 归属卡 task-102 F-1）`,
            )
            .toBeGreaterThanOrEqual(1);
        if (presses < 0) {
            // 不用 test.fixme(true)：运行期调用会立刻终止本条 test，读数落盘全丢；只记注解
            testInfo.annotations.push({
                type: "fixme",
                description: "待用户确认：键盘 Tab 站点顺序里未到达 chat-input，焦点环断言未覆盖",
            });
        } else {
            // 环有 transition；等 400ms 让 box-shadow/outline 稳定后再读，否则读到过渡前的空值
            await page.waitForTimeout(400);
            const chain = await readFocusChain(page);
            focus = { presses, ...chain };
            // task-102 F-2：旧写法在链为空时 maxRingLayers 恒为 0 ⇒ 环层数断言恒绿（假绿）。
            // 先判「链里至少有一层」，再判层数上限。
            const nonEmptyLayers = chain.chain.filter((layer) => layer !== null);
            expect
                .soft(
                    nonEmptyLayers.length,
                    `${tag} ④焦点链为空（active=${String(chain.activeTid)}，层数 ${nonEmptyLayers.length}；阈值 >0 归属卡 task-102 F-2）`,
                )
                .toBeGreaterThan(0);
            // 焦点指示必须可见：要么有 alpha>0 的环层，要么有生效的 outline（style 非 none 且宽度>0）
            const hasRing = chain.chain.some((layer) => layer !== null && layer.ringLayers > 0);
            const hasOutline = chain.chain.some((layer) => {
                if (!layer) return false;
                const width = Number.parseFloat(layer.outline) || 0;
                return width > 0 && !/\bnone\b/.test(layer.outline);
            });
            expect
                .soft(
                    hasRing || hasOutline,
                    `${tag} ④焦点指示不可见（ring 层=0 且 outline 未生效）链：${chain.chain.map((l) => (l ? `${l.tid ?? l.tag}[${l.outline}]` : "null")).join(" ← ")}`,
                )
                .toBe(true);
            const ringer = chain.chain.find((layer) => layer && layer.ringLayers > 0) ?? null;
            const maxRingLayers = Math.max(
                0,
                ...chain.chain.map((layer) => layer?.ringLayers ?? 0),
            );
            expect
                .soft(
                    maxRingLayers,
                    `${tag} ④焦点环层数=${maxRingLayers}（期望≤${FOCUS_RING_MAX_LAYERS}）active=${String(chain.activeTid)} 链：${chain.chain
                        .map((layer) =>
                            layer
                                ? `${layer.tid ?? layer.tag}[border ${layer.borderTop}, ring ${layer.ringLayers}]`
                                : "null",
                        )
                        .join(" ← ")}`,
                )
                .toBeLessThanOrEqual(FOCUS_RING_MAX_LAYERS);
            expect
                .soft(
                    ringer ? ringer.borderWidthPx : 0,
                    `${tag} ④焦点环容器同时带边框（border ${ringer?.borderTop ?? "n/a"}，shadow ${ringer?.boxShadow ?? "n/a"}）`,
                )
                .toBe(0);
            // B2（doc:38 前半）：--ring 必须**等于** --primary —— 这是 DSD-1462 裁定的设计意图，不是把判据放宽。
            //    为什么「相等」才是真判据（DSD-1462 / 2026-11-11 用户裁定「统一 5 个官方 base color」）：
            //      · 官方默认 --ring = oklch(0.708 0 0)，对 --background 只有 2.58–2.63:1，低于焦点指示要求的 3:1；
            //      · 统一到 --primary 后（src 内 10 处定义全部 var(--primary)），浅色主题焦点环对比约 17:1，反而更满足可见性；
            //      · 因此判据从「两者不等」翻转成「两者相等」：有人把 --ring 改回官方灰、或只调其中一个不同步，本条立刻红。
            //    非恒真：先断言两边都非空（token 未定义 / 读不到也会红），再断言相等；阈值没有抹成`assert(true)`。
            //    后半「ring 对比 ≥3.0」归 src/styles/__tests__/tokenContrast.spec.ts（vitest），不在本 spec 判。
            const ringTokens = await page.evaluate(() => {
                const style = getComputedStyle(document.documentElement);
                const read = (name: string) => style.getPropertyValue(name).trim();
                return { ring: read("--ring"), primary: read("--primary") };
            });
            expect
                .soft(
                    ringTokens.ring,
                    `${tag} ④B2 --ring 读不到值（实测 --ring=${ringTokens.ring || "空"}，--primary=${ringTokens.primary || "空"}；DSD-1462 要求 --ring 统一为 var(--primary)，两边都必须有值）`,
                )
                .not.toBe("");
            expect
                .soft(
                    ringTokens.ring,
                    `${tag} ④B2 --ring 必须等于 --primary（DSD-1462：焦点环统一到 primary；实测 --ring=${ringTokens.ring || "空"}，--primary=${ringTokens.primary || "空"}）`,
                )
                .toBe(ringTokens.primary);
        }
    }
    return focus;
}
