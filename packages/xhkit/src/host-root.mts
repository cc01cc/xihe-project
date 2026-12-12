import { isAbsolute, resolve } from "node:path";

export function resolveHostRoot(projectDir, raw) {
  const text = typeof raw === "string" ? raw.trim() : "";
  if (!text) {
    return { value: "", wasRelative: false };
  }
  const wasRelative = !isAbsolute(text);
  return {
    value: wasRelative ? resolve(projectDir, text) : resolve(text),
    wasRelative,
  };
}
