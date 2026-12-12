/**
 * The single `escapeHtml` shared by CodeBlockToken and CodeBlock. Escape order matters: `&` first so
 * the other four replacements are not double-escaped.
 */
export function escapeHtml(text: string): string {
    return text
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;")
        .replace(/'/g, "&#039;");
}
