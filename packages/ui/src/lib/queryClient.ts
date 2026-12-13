/**
 * Vue Query 的唯一构造点：应用与单测都从这里取 client。
 *
 * <p>默认值不是照抄官方示例，而是**与现有手写取数的行为对齐**，否则迁移一个 composable
 * 就会顺手改掉产品行为：</p>
 *
 * - `retry: false`：现有 composable 一旦失败就落到错误态、由界面给重试按钮；
 *   自动重试会让错误晚几拍才出现，与 `presentCauseError` 的即时呈现冲突。
 * - `refetchOnWindowFocus: false`：切回窗口静默重取会让正在阅读的列表跳动，也会打乱
 *   「写后重取」这条唯一刷新路径（J5 禁乐观更新，刷新必须显式）。
 * - `staleTime: 30s` + `gcTime: 5min`：结构性字典（组织单元、模型服务目录）一次会话内几乎不变；
 *   写路径用 `invalidateQueries` 显式失效，不靠时间猜。`gcTime` 取比 `staleTime` 大，
 *   保证面板开关之间不重复走树，又不至于把整棵树永远留在内存。
 */
import { QueryClient, VueQueryPlugin } from "@tanstack/vue-query";

export function createQueryClient(): QueryClient {
    return new QueryClient({
        defaultOptions: {
            queries: {
                retry: false,
                refetchOnWindowFocus: false,
                staleTime: 30_000,
                gcTime: 5 * 60_000,
            },
        },
    });
}

/** 生产 app 用的单例。单测**不用**它：每个 mount 自己 new，避免用例之间串缓存。 */
export const appQueryClient = createQueryClient();

/**
 * 测试用插件：**每次 install 都新建 client**。
 *
 * <p>Vue Query 的缓存是 app 级的，复用单例会让「加载中」这类断言读到上一个用例的缓存。
 * 它必须能被各 spec 的 `config.global.plugins` 列表带上 —— 有 spec 会**整表覆盖**而不是追加，
 * 所以给成品插件对象，比在每个 spec 里重写 install 更稳，也保证只有一处实现。</p>
 */
export function createQueryClientPlugin() {
    return {
        install(app: { use: (plugin: typeof VueQueryPlugin, options: unknown) => void }) {
            app.use(VueQueryPlugin, { queryClient: createQueryClient() });
        },
    };
}
