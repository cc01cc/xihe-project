import type { Route } from "@playwright/test";

/**
 * Mock 车道里 `route.fulfill` 的统一出口。
 *
 * <p>没有这两层之前，151 处假响应各自手写 4 行 `{ status, contentType, body: JSON.stringify(...) }`；
 * 日志里的差别只有 status 与 header，却要每处重复一遍协议细节。这些入口只做"把已有意图写成
 * Playwright 的调用"，**不改变意图**：调用点传什么，帧里就是什么。</p>
 *
 * <p>刻意保持薄：不做 pattern 匹配、不做 fixture 装载、不认识业务路由。Mock 的 route 表仍由
 * 各 helper/spec 自己注册（`page.route(...)`），这里只负责"回应体怎么落地"。</p>
 */

/** `fulfilJson` 的可选项；默认 200 + `application/json`，与绝大多数假响应一致。 */
export interface JsonStubOptions {
    status?: number;
    headers?: Record<string, string>;
    /** 直接给原始字符串（不再 `JSON.stringify`），用于已经是序列化结果的场景。 */
    raw?: boolean;
}

/**
 * 回一个 JSON 响应。
 *
 * <p>`raw: true` 时 `payload` 必须是字符串：有些桩已经有序列化好的文本（含固定空格/键序），
 * 二次序列化会改字节，那些地方必须走 raw。</p>
 */
export async function fulfilJson(
    route: Route,
    payload: unknown,
    options: JsonStubOptions = {},
): Promise<void> {
    await route.fulfill({
        status: options.status ?? 200,
        contentType: "application/json",
        headers: options.headers,
        body: options.raw ? String(payload) : JSON.stringify(payload),
    });
}

/** 回一个纯文本 / 非 JSON 的响应（导出、日志、错误页）。 */
export async function fulfilText(
    route: Route,
    body: string,
    options: Omit<JsonStubOptions, "raw"> & { contentType?: string } = {},
): Promise<void> {
    await route.fulfill({
        status: options.status ?? 200,
        contentType: options.contentType ?? "text/plain; charset=utf-8",
        headers: options.headers,
        body,
    });
}

/**
 * 回一个 SSE 流。
 *
 * <p>`frames` 里每项是**完整的**一帧（已含 `event:`/`data:` 行与空行分隔）——分帧语义留在调用点，
 * 因为不同族的帧顺序是断言的一部分，合并层不该重排。</p>
 */
export async function fulfilSse(
    route: Route,
    frames: readonly string[] | string,
    options: Omit<JsonStubOptions, "raw"> = {},
): Promise<void> {
    await route.fulfill({
        status: options.status ?? 200,
        contentType: "text/event-stream",
        headers: { "cache-control": "no-cache", ...options.headers },
        body: typeof frames === "string" ? frames : frames.join(""),
    });
}

/** 空响应（204 / 无正文），避免每处再写一遍 `body: ""` 与 status。 */
export async function fulfilEmpty(route: Route, status = 204): Promise<void> {
    await route.fulfill({ status, body: "" });
}

/** 错误信封：CP 的 RFC 7807 形状（`code` + `detail`），status 由调用点给。 */
export async function fulfilProblem(
    route: Route,
    problem: { code: string; detail?: string; status?: number },
): Promise<void> {
    await fulfilJson(
        route,
        {
            code: problem.code,
            detail: problem.detail ?? problem.code,
        },
        { status: problem.status ?? 400 },
    );
}
