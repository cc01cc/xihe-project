import { describe, it, expect, beforeEach } from "vitest";
import { nextTick } from "vue";
import { useTheme } from "../useTheme";
import { THEME_STORAGE_KEY, themeStorage } from "../../stores/settings";

/**
 * 明暗持久化（回归判据）。
 *
 * 契约是**磁盘上只允许裸值**（`dark` / `light` / `system` 三种字面量），
 * 并有负断言钉住 —— 出现 JSON 引号形态（`"dark"`）就是回归。
 */

const readRaw = () => localStorage.getItem(THEME_STORAGE_KEY);

beforeEach(() => {
    localStorage.clear();
    document.documentElement.className = "";
    // 模块级单例需要在用例间复位（它不会被 localStorage.clear() 自动重置）
    themeStorage.value = "system";
    document.documentElement.classList.remove("dark");
});

describe("useTheme：基本行为", () => {
    it("默认 system，且非深色系统偏好时 theme=light", () => {
        const { colorMode, theme } = useTheme();
        expect(colorMode.value).toBe("system");
        expect(theme.value).toBe("light");
    });

    it("setColorMode(dark) 同时切换 ref 与 html.dark", async () => {
        const { colorMode, setColorMode, theme } = useTheme();

        setColorMode("dark");
        await nextTick();

        expect(colorMode.value).toBe("dark");
        expect(theme.value).toBe("dark");
        expect(document.documentElement.className).toContain("dark");
    });

    it("setColorMode(light) 移除 html.dark，setColorMode(system) 回到 system", async () => {
        const { colorMode, setColorMode } = useTheme();

        setColorMode("dark");
        await nextTick();
        setColorMode("light");
        await nextTick();
        expect(colorMode.value).toBe("light");
        expect(document.documentElement.className).not.toContain("dark");

        setColorMode("system");
        await nextTick();
        expect(colorMode.value).toBe("system");
    });
});

describe("useTheme：持久化契约", () => {
    it("写盘只有一种形态：JSON 字符串（不是裸值）", async () => {
        const { setColorMode } = useTheme();

        setColorMode("dark");
        await nextTick();

        expect(readRaw()).toBe("dark");
        expect(readRaw()?.startsWith('"')).toBe(false);
    });

    it("负断言：连续切换 light/dark/system，磁盘形态恒为 JSON（不出现两者交替）", async () => {
        const { setColorMode } = useTheme();
        const shapes: string[] = [];

        for (const mode of ["dark", "light", "system", "dark"] as const) {
            setColorMode(mode);
            await nextTick();
            const raw = readRaw() ?? "";
            // 形态标记：以 `"` 开头 = JSON（本应永不出现）；否则 = 裸值（唯一合法形态）
            shapes.push(raw.startsWith('"') ? "json" : "raw");
            expect(raw).toBe(mode);
        }

        expect(shapes).toEqual(["raw", "raw", "raw", "raw"]);
    });

    it("重新挂载后 html.dark 仍在（本 bug 的直接回归）", async () => {
        // 模拟"上一次会话选了深色并落盘"：写 JSON
        localStorage.setItem(THEME_STORAGE_KEY, "dark");
        themeStorage.value = "dark";
        document.documentElement.classList.remove("dark");

        // 重新挂载 = 新的 composable 实例（`immediate` 必须立刻把类加上）
        const { theme } = useTheme();
        await nextTick();

        expect(theme.value).toBe("dark");
        expect(document.documentElement.className).toContain("dark");
        // 类由 SSOT 施加，不靠"上次残留"
        expect(readRaw()).toBe("dark");
    });

    it("磁盘读不到时落默认 system（VueUse 会写入默认值，形态仍是裸值）", () => {
        useTheme();
        // 行为记录，而不是期望：`useLocalStorage` 在键缺失时会写下默认值。
        // 关键判据是**形态**（裸值），不是"有没有写"。
        expect(readRaw()).toBe("system");
        expect(readRaw()?.startsWith('"')).toBe(false);
    });
});
