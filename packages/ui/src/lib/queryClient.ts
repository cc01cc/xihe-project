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
import { QueryClient } from "@tanstack/vue-query";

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
