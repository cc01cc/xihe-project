/**
 * 消息历史分页信封的测试夹具：契约 `SessionMessagePage`（`{messages, limit, truncated, nextCursor?}`）。
 *
 * <p>`api.getMessages` 只在**带分页参数**时被调用（`limit` 是必填），所以响应恒为信封；
 * 测试里不再拿裸数组当响应，避免把「两种外壳」重新写回断言。</p>
 */
import type { ApiSessionMessage, ApiSessionMessagePage } from "../composables/api/sessionMessage";

export function messagePage(
    messages: ApiSessionMessage[],
    page: { limit?: number; truncated?: boolean; nextCursor?: string } = {},
): ApiSessionMessagePage {
    const result: ApiSessionMessagePage = {
        messages,
        limit: page.limit ?? 50,
        truncated: page.truncated ?? false,
    };
    if (page.nextCursor !== undefined) result.nextCursor = page.nextCursor;
    return result;
}
