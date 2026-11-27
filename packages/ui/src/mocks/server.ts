import { setupServer } from "msw/node";

/**
 * task-1327 · 全局默认 handler 集合为**空**，与接线前保持一致的行为面。
 *
 * <p>为什么不用 `setupServer(...handlers)`：`handlers.ts` 是一套**遗留夹具**
 * （登录 / 会话 CRUD / SSE 的假响应），早于 spec 普遍改用 `vi.mock` + `vi.spyOn`。
 * 把它设成全局默认，等于给**所有没有显式打桩的 spec** 悄悄换上一份假数据。
 * 实测代价：`WorkspaceSessionGroups.standalone.spec.ts` 有一条用例依赖「未打桩的
 * `getWorkspacelessSessions` 抛错」这条既有路径；接上默认 handler 后它拿到假响应、
 * 被 D4 当成 malformed 丢掉 ⇒ 分组变空 ⇒ 用例红。那是**测试侧假装置**，不是产品缺陷。</p>
 *
 * <p>因此接线只负责**让 server 活着**（`listen`/`resetHandlers`/`close`），谁要 mock 谁
 * 在 spec 里 `server.use(...)` 显式登记 —— 显式优于隐式，也避免测试行为被一次接线悄悄改写。
 * `handlers` 保留导出，供需要整批夹具的 spec 自行 `server.use(...handlers)`。</p>
 */
export const server = setupServer();

/** 遗留整批夹具；需要它的 spec 自行 `server.use(...handlers)`。 */
export { handlers } from "./handlers";
