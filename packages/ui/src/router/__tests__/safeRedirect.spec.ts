import { describe, expect, it } from "vitest";
import { loginRedirectTarget, safeRedirect } from "../safeRedirect";

/**
 * task-224 档 4：`safeRedirect` 的反向用例。
 *
 * 这四条对应任务卡点名要拒的输入（`/login` 开头、嵌套 `redirect=`、超长、正常路径），
 * 另补 `//host`（协议相对 URL）与被回收的空白/非字符串入参 —— 它们都会让"回跳"变成
 * "被带到任意站点"或"再套一层"。
 */
describe("safeRedirect", () => {
    it("拒入口页自己（/login 开头）", () => {
        expect(safeRedirect("/login")).toBe("/workbench");
        expect(safeRedirect("/login?redirect=/workspace")).toBe("/workbench");
        expect(safeRedirect("/register")).toBe("/workbench");
        expect(safeRedirect("/onboarding")).toBe("/workbench");
        // 前缀相同但不是入口页，必须放行（别把 /loginx 误伤成入口）
        expect(safeRedirect("/loginx")).toBe("/loginx");
    });

    it("拒已嵌套 redirect= 的串", () => {
        expect(safeRedirect("/login?redirect=/login?redirect=/workspace")).toBe("/workbench");
        expect(safeRedirect("/workspace?redirect=%2Flogin")).toBe("/workbench");
    });

    it("拒超长目标", () => {
        const long = `/workspace/${"a".repeat(4096)}`;
        expect(long.length).toBeGreaterThan(2048);
        expect(safeRedirect(long)).toBe("/workbench");
        // 恰好在上限内的正常路径要放行
        expect(safeRedirect(`/workspace/${"b".repeat(100)}`)).not.toBe("/workbench");
    });

    it("正常站内路径原样返回", () => {
        expect(safeRedirect("/workspace/ws-1/sessions")).toBe("/workspace/ws-1/sessions");
        expect(safeRedirect("/workspace/ws-1/sessions?s=abc")).toBe(
            "/workspace/ws-1/sessions?s=abc",
        );
        expect(safeRedirect("/settings/user/provider")).toBe("/settings/user/provider");
    });

    it("拒站外/协议相对/非法入参", () => {
        expect(safeRedirect("//evil.example.com/")).toBe("/workbench");
        expect(safeRedirect("https://evil.example.com/")).toBe("/workbench");
        expect(safeRedirect("javascript:alert(1)")).toBe("/workbench");
        expect(safeRedirect("")).toBe("/workbench");
        expect(safeRedirect(undefined)).toBe("/workbench");
        expect(safeRedirect(null)).toBe("/workbench");
        expect(safeRedirect(["a", "b"])).toBe("/workbench");
    });

    /**
     * task-2165 / WUI-013：入口守卫只能写入**单层** redirect。
     *
     * <p>复现：清 localStorage 后访问 `/workbench/<id>` ⇒ 守卫记下 target；浏览器入口
     * 在 `?redirect=` 上把整串 URL 再套一次就变成 `login?redirect=/login?redirect=…`。
     * 守卫侧的取值必须先规范化，消费侧的 `safeRedirect` 只是第二道闸。</p>
     */
    it("守卫写入的 redirect 恒为单层且不含 login", () => {
        expect(loginRedirectTarget("/workbench/ws-1")).toBe("/workbench/ws-1");
        // 如果上一跳已经是登录页，守卫不能把整串再写进下一层 redirect。
        expect(loginRedirectTarget("/login?redirect=/workbench/ws-1")).toBe("/workbench");
        expect(loginRedirectTarget("/login")).toBe("/workbench");
        // 两层：`login?redirect=/login?redirect=/workbench/<id>` 也必须整串丢弃，
        // 不允许「只剥一层」后把内层的 login 再写出去。
        expect(loginRedirectTarget("/login?redirect=/login?redirect=/workbench/ws-1")).toBe(
            "/workbench",
        );
        // 编码形态：查询参数被外层 encode 一次时同样命中 `redirect=` 闸。
        expect(loginRedirectTarget("/login?redirect=%2Flogin%3Fredirect%3D%2Fworkbench")).toBe(
            "/workbench",
        );
        expect(loginRedirectTarget("/workbench/ws-1/session/s-1")).toBe(
            "/workbench/ws-1/session/s-1",
        );
    });
});
