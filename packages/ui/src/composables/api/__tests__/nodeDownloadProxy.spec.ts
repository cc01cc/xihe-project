import { describe, expect, it } from "vitest";
import { normalizeNodeDownloadProxy } from "../nodeDownloadProxy";

/**
 * `GET/PUT /api/v1/instance/mcp/runtimes/node/proxy` 的载荷兜底（task-2322）。
 *
 * <p>现场：桩/CP 少给一个 `noProxy` 时，`loadNodeProxy` 里的 `noProxy.join(", ")` 与卡片渲染期的
 * `nodeProxy.noProxy.length` 会抛未处理异常，整页（管理员的下载安装入口）在渲染期炸掉。
 * 规范化把"缺字段"变成"中性默认值"，异常只留在 `nodeProxyCause` 这一条可展示的通道里。</p>
 */
describe("normalizeNodeDownloadProxy", () => {
    it("把缺 noProxy/approvedProxyKeys 的载荷补成空数组，而不是留 undefined", () => {
        const view = normalizeNodeDownloadProxy({ source: "direct", selection: "direct" });

        expect(view.noProxy).toEqual([]);
        expect(view.approvedProxyKeys).toEqual([]);
        // 渲染期直接解引用的两个式子现在都安全：
        expect(view.noProxy.length).toBe(0);
        expect(view.noProxy.join(", ")).toBe("");
    });

    it("host/port/credentialId 缺失时落 null（面板显示 — 而不是崩）", () => {
        const view = normalizeNodeDownloadProxy({ source: "instance" });

        expect(view.host).toBeNull();
        expect(view.port).toBeNull();
        expect(view.credentialId).toBeNull();
        expect(view.allowDirect).toBeNull();
        expect(view.revision).toBe(0);
    });

    it("非对象/空载荷不抛，落成 direct 中性态", () => {
        expect(normalizeNodeDownloadProxy(null).source).toBe("direct");
        expect(normalizeNodeDownloadProxy(undefined).noProxy).toEqual([]);
        expect(normalizeNodeDownloadProxy("oops").approvedProxyKeys).toEqual([]);
    });

    it("保留完整载荷的语义（不覆盖已知值）", () => {
        const view = normalizeNodeDownloadProxy({
            source: "environment",
            selection: "proxy:corp",
            proxyKey: "corp",
            protocol: "http",
            host: "10.0.0.2",
            port: 3128,
            credentialId: "cred-1",
            noProxy: ["localhost", "*.internal"],
            environment: "prod",
            direct: false,
            instanceDefaultSelection: "proxy:corp",
            approvedProxyKeys: ["corp"],
            allowDirect: true,
            revision: 7,
            configError: null,
        });

        expect(view.host).toBe("10.0.0.2");
        expect(view.port).toBe(3128);
        expect(view.noProxy).toEqual(["localhost", "*.internal"]);
        expect(view.approvedProxyKeys).toEqual(["corp"]);
        expect(view.allowDirect).toBe(true);
        expect(view.revision).toBe(7);
        expect(view.instanceDefaultSelection).toBe("proxy:corp");
    });

    it("数组里混入非字符串时只保留字符串（防御脏载荷）", () => {
        const view = normalizeNodeDownloadProxy({ noProxy: ["a", 2, null, "b"] });

        expect(view.noProxy).toEqual(["a", "b"]);
    });
});
