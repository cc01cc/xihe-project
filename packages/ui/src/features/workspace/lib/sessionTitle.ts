import { shardMessages } from "../../../i18n/messages/workspace-shell";

/**
 * Session defaults are materialised at creation time in the creating locale and persisted by
 * CP, so a session created in Chinese keeps `"未命名会话"` even after the UI switches to
 * English. Rendering that raw value leaks one locale into another. Treat every registered
 * default as "no user title yet" and render the current locale's default instead.
 *
 * The set is derived from the locale messages so a new locale cannot silently escape the
 * guard; `"Untitled"` is CP's `SessionService.normalizeTitle` fallback and is not a UI leaf.
 */
const DEFAULT_SESSION_TITLES = new Set<string>([
    "Untitled",
    ...Object.values(shardMessages).map((locale) => locale.sessionDefaultTitle),
]);

export function isDefaultSessionTitle(title: string | null | undefined): boolean {
    const trimmed = title?.trim();
    return !trimmed || DEFAULT_SESSION_TITLES.has(trimmed);
}

export function sessionDisplayTitle(
    title: string | null | undefined,
    localizedDefault: string,
): string {
    return isDefaultSessionTitle(title) ? localizedDefault : title!.trim();
}
