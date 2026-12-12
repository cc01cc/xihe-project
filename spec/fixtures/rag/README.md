# RAG persistence fixtures

本目录定义 Java、Go、MoonBit 可共读的 RAG 数据面样例。
它只定义 canonical IDs、partition tuple、RLS 结果与维度边界，不复制生产 schema。

## 文件

| 文件 | 内容 |
| --- | --- |
| `rag-seed.json` | workspace/user/profile/doc/chunk canonical IDs、分区元组、正反例 |
| `seed.sql` | 只依赖 `document_chunks` 的隔离库 seed 与两条可见性探针 |
| `rag-seed.schema.json` | fixture 的机器可读形状 |

## 读取约定

- 文件编码 UTF-8，JSON 遵循 RFC 8259；未知字段、重复 case id 都是错误。
- `version` 与 `spec/persistence/persistence-manifest.json` 的 fixture hash 必须匹配。
- `profileScope=user` 是当前 `embedding.profile` 可写层内的 canonical 选择；
  不把尚未落地的 workspace 层当成事实。
- `embedding.recipe` 只描述 fixture 向量如何生成；实现不得把它当作生产向量格式。
- `visibleDocIds` 是查询结果集合，不是数据库总行数。
- 跨 workspace 搜索返回空集合是正确结果；不得用 404 隐藏正常的空检索。
- 跨 workspace 删除必须返回 `RAG_DOCUMENT_NOT_FOUND`，不得暴露目标行是否存在。
- 缺失 workspace 上下文必须在 SQL 前失败，错误码 `WORKSPACE_CONTEXT_REQUIRED`。
- `dimension` 只接受 768；1536、截断向量和 NaN/Infinity 都必须拒绝。
- RLS 探针必须在 `xihe_cp_app` 或等价的非 owner 角色下运行，并确认
  `ENABLE ROW LEVEL SECURITY`、`FORCE ROW LEVEL SECURITY` 与 workspace policy 同时存在。
- audit 探针只检查 action 与禁止字段，不保存正文、向量、凭据或 provider payload。

## 隔离库重放

只允许在临时 PostgreSQL 17 + pgvector 数据库中执行，且该库已建好 `document_chunks`。
不要在开发库、安装器库或任何有真实数据的工作区执行。

```powershell
psql $env:XIHE_RAG_TEST_DSN -v ON_ERROR_STOP=1 -f spec/fixtures/rag/seed.sql
```

预期读数：`alpha_visible_chunks=2`，`beta_visible_chunks=2`。
随后以 alpha 上下文查询 beta 的 `doc_id`，预期 `0` 行；删除 beta 的 `doc_id`，预期
`RAG_DOCUMENT_NOT_FOUND`。

## 边界

- 不新增生产 migration、表、角色或 dual-write。
- 不把 fixture 当权限源；生产判定仍以 CP 的 atom/grant/RLS 为准。
- 不存真实凭据、真实向量或大文件；四个 chunk 的向量由 one-hot recipe 现场生成。
