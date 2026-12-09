import { setupServer } from "msw/node";

/**
 * task-1327 · 全局默认 handler 集合为**空**，与接线前保持一致的行为面。
 *
 * <p>为什么全局默认 handler 集合为空：把整批夹具设成全局默认，等于给**所有没有显式
 * 打桩的 spec** 悄悄换上一份假数据。早年的整批夹具已随 legacy sweep 删除。
 * 实测代价：`WorkspaceSessionGroups.standalone.spec.ts` 有一条用例依赖「未打桩的
 * `getWorkspacelessSessions` 抛错」这条既有路径；接上默认 handler 后它拿到假响应、
 * 被 D4 当成 malformed 丢掉 ⇒ 分组变空 ⇒ 用例红。那是**测试侧假装置**，不是产品缺陷。</p>
 *
 * <p>因此接线只负责**让 server 活着**（`listen`/`resetHandlers`/`close`），谁要 mock 谁
 * 在 spec 里 `server.use(...)` 显式登记 —— 显式优于隐式，也避免测试行为被一次接线悄悄改写。</p>
 */
export const server = setupServer();
