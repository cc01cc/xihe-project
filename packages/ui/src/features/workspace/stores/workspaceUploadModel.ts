const TEXT_EXTENSIONS = new Set([
    "md",
    "txt",
    "csv",
    "json",
    "yaml",
    "yml",
    "toml",
    "xml",
    "svg",
    "ts",
    "tsx",
    "js",
    "jsx",
    "mjs",
    "cjs",
    "py",
    "rs",
    "java",
    "go",
    "vue",
    "svelte",
    "css",
    "scss",
    "html",
    "sh",
    "bash",
    "sql",
    "log",
    "gitignore",
]);

export function isTextualFile(file: File): boolean {
    if (file.type.startsWith("text/")) return true;
    if (
        file.type === "application/json" ||
        file.type === "application/xml" ||
        file.type === "application/yaml" ||
        file.type === "application/javascript" ||
        file.type === "application/x-yaml"
    )
        return true;
    const ext = file.name.split(".").pop()?.toLowerCase() || "";
    return TEXT_EXTENSIONS.has(ext);
}
