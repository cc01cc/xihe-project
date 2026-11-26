# Directory: docs

公开仓的文档层 — 说给人看的架构解释、实现导航、运行命令与排错。

## 职责边界

本目录只放「读得懂的说明」，不放另外三类事实：

| 事实类型 | 权威位置 |
| --- | --- |
| 稳定领域契约 | `../spec/` |
| HTTP route / schema | `api/openapi.yaml` |
| 实测读数、原始日志、决策过程 | 内部证据库与决策台账（不随公开仓发布） |

## 目录结构

```text
api/           # openapi.yaml 与 API 盘点说明
i18n/zh-Hans/  # 中文 DEV 文档（主写作语言）
i18n/en/       # 英文镜像
research/      # 选型调研与外部资料笔记
```

## 写作规则

- 格式、frontmatter、编号与章节模板以 `i18n/zh-Hans/DEV-030-documentation-layout-and-frontmatter.md` 为准。
- 渐进披露：正文留结论与常用路径，考据、历史与全量清单进附录。
- 废止只写一行 supersede 指针，不复述废止过程；完整来龙去脉在内部台账。
- 单行不超过 200 列（代码块除外）；长表格改列表或拆表。
- 中文为主；代码符号、route、event、字段名、状态值与协议关键字保留英文。
- 不得写入宿主绝对路径，也不得引用内部治理目录的路径；需要指路时描述「内部证据库」即可。

## 双语镜像

- `zh-Hans/` 与 `en/` 按同名文件一一对应，改一侧必须同批改另一侧。
- 新增文档先在 `zh-Hans/` 落稿，同批补 `en/`；只落单侧视为未完成。
- 编号只增不改：`DEV-NNN` 一旦分配不复用；废弃的文档删除两侧同名文件，不留单侧残页。

## 与其他层的关系

- 契约正文的唯一权威是 `../spec/`；本目录只能指向，不能复制出第二份有冲突的正文。
- 文档索引见 `i18n/zh-Hans/INDEX.md`；跨语言一致性由 `check:dev-i18n-drift` 守。

## Where to Look

- 文档分工与写作规则：`../spec/README.md` §6、§7
- 文档布局与 frontmatter：`i18n/zh-Hans/DEV-030-documentation-layout-and-frontmatter.md`
- 上层规则：`../AGENTS.md`
