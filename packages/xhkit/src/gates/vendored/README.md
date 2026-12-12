# vendored/ — 本地 canonical（上游已退役）

`internal/A03-xihe/scripts/*` 已于 one@`40a204c25`（2026-11-30）整体删除。
本目录的 9 个门与 5 个测试是当前唯一实现，不再是「待同步的副本」。

- header 里的 `upstream:` / `sha256:` / 「禁止手改」已退役，改为 `origin:` + 本地分叉说明。
- 直接修改本目录文件；没有上游同步命令，也不存在「改上游后重跑」。
- `check:vendored-freshness` 只扫 `*/scripts/vendored/*.mjs`，不覆盖本目录。
  这是有意的：这些文件已不属于 vendored 语义，而是 A03 自己的判据。
- 新增文件沿用 `local canonical` header，并写清 origin 与分叉点。
