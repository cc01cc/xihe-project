import { server } from "./mocks/server";

/**
 * task-1327 · 本文件此前是**死文件**：`vite.config.ts` 的 `setupFiles` 只指向
 * `src/tests/setup.ts`，全仓无人 import 它 ⇒ `server.listen()` 从未执行，
 * task-1296 的 msw 3 `onUnhandledFrame` 迁移只在类型面生效。
 * 现在它与 `src/tests/setup.ts` 一起进 `setupFiles`（两个都跑）。
 *
 * <p>职责划分（避免两处各写一份）：本文件只管 **MSW 生命周期** 与 `matchMedia` 的
 * 设备默认值；`Teleport` 桩、canvas stub、`[SLOW TEST]` 日志与 body 复位仍留在
 * `src/tests/setup.ts`，不在这里重复声明。</p>
 */
/**
 * 为什么是 `"error"` 而不是 `"warn"`：
 *
 * <p>`warn` 在 msw 3 里的语义是**放行到真实网络**（`http-frame.ts` 的
 * `executeUnhandledFrameHandle(...).then(() => this.passthrough())`）。jsdom 里没有网络，
 * 于是「未打桩的请求」从接线前的**即时 TypeError（`Failed to parse URL`）**变成
 * **先做真实 DNS/TCP 尝试再失败**。两者都 reject，但后者耗时不定的几十~几百毫秒，
 * `await flushPromises()` 会在 rejection 落地前返回 ⇒ 断言读到中间态。
 * 实测：`WorkspaceSessionGroups.standalone.spec.ts` 的 `group-new 触控盒` 因此由绿转红。</p>
 *
 * <p>`error` 让未处理帧**当场 reject**（同一处 `.then(…, (error) => this.errorWith(error))`），
 * 恢复接线前的「即时失败、不触网」语义 —— 测试套件里未打桩的请求本来就该直接暴露，
 * 而不是悄悄放去连一个不存在的 CP。谁要 mock 谁显式 `server.use(...)`。</p>
 */
beforeAll(() => server.listen({ onUnhandledFrame: "error" }));
afterAll(() => server.close());
afterEach(() => server.resetHandlers());

Object.defineProperty(window, "matchMedia", {
    // 必须 configurable：多个 spec（`mobileSurrogatesBreakpoint`、`AppLayout`）
    // 会在用例内 `Object.defineProperty` / `vi.stubGlobal` 再定义一次以翻断点。
    // 不可配置时这里会变成「先定义者锁死」，后续 redefine 直接 TypeError。
    configurable: true,
    writable: true,
    value: vi.fn().mockImplementation((query: string) => ({
        matches: false,
        media: query,
        onchange: null,
        addListener: vi.fn(),
        removeListener: vi.fn(),
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
        dispatchEvent: vi.fn(),
    })),
});
