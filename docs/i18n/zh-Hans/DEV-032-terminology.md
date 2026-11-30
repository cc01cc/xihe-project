---
title: DEV-032 - 术语规范
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 32
status: active
created: 2026-09-20
updated: 2026-11-30
doc_type: reference
---

# DEV-032: 术语规范

> 定位：一词多义分义、多词一义归一、推荐搭配与禁用说法。
> 只在需要定名时查；具体模块词汇见各模块文档。

## 0. 总规则

1. 一个概念一个正名；首次出现给中英对照，之后只用正名。
2. 同形不同义必须分义，不得靠上下文猜。
3. 同义多词必须归一，别名只登记在本文或模块词表。
4. 产品词优先于实现词；实现词只在契约、审计与源码锚点使用。

## 1. 分义正名

同一个词在不同语境下表达不同对象时，必须分开命名。下表只处理容易撞义的词；模块内部的更细词汇放在对应模块文档。

| 原词 | 分义 | 正名 | 禁用 |
|---|---|---|---|
| session | 对话容器 | Session | 会话（在需要与「对话消息」区分时） |
| run | 一次执行 | ChatRun | 任务、job（除非指 Workspace Job） |
| job | 后台任务 | Workspace Job | 任务、run |
| scope | 授权分区 | grant scope | 作用域、scope（裸用） |
| scope | 可见范围 | visibility scope | 作用域、scope（裸用） |
| workspace | 工作区 | Workspace | 项目、空间 |
| workbench | 工作台 | Workbench | 工作区 |
| pane | 内容列 | Pane | 栏、面板 |
| panel | 页签内容 | Panel | 容器 |
| container | 两栏之一 | Container | 面板 |
| principal | 主体 | principal | 用户（当含 agent 时） |
| agent | 智能体 | Agent | 机器人、助手（作主体时） |
| provider | 模型提供方 | Provider | 供应商（产品文案统一用提供商） |

## 2. 多词一义

反向的情况是多个说法指同一对象。别名只用于理解，不应继续写进新文档；新文档一律使用正名。

| 别名 | 正名 |
|---|---|
| 会话页、聊天页、对话页 | 会话页面 |
| 承载页、承接页 | 会话页面 |
| 左栏、侧边栏、sidebar | 导航面板 |
| 右栏、侧栏、dock | 右栏容器 |
| 中间标签栏、顶部页签 | 工作台页签栏 |
| 全局条、rail 栏 | 全局导航 |
| 二级导航带、工作区 tab | 工作区导航 |
| 设置菜单、设置侧栏 | 设置导航 |

## 3. 推荐搭配

中英混写时，推荐搭配用于保持同一概念在文档、界面和代码里指向一致。它不是强制翻译表，遇到协议字段或既有标识符时保留原文。

| 中文 | 英文 |
|---|---|
| 工作区 | workspace |
| 工作台 | workbench |
| 会话 | session |
| 轮次 | run |
| 主体 | principal |
| 能力原子 | capability atom |
| 动作原子 | action atom |
| 授权 | authorization |
| 审批 | approval |
| 检查点 | checkpoint |
| 沙箱 | sandbox |

## 4. 授权词汇

交集授权的禁用词是 `RBAC`、`基于角色的权限系统` 和裸用“作用域”。只有在与成熟模型对比时才允许用 `RBAC`；平时使用它会让读者把交集授权误读成角色并集。

`grant scope` 与 `visibility scope` 必须写全；裸 `scope` 视为术语缺陷。原因是这两个词分别回答“哪一档授权”和“能看见什么”，合并成一个词会直接丢失判据。

## 5. 写作规则

- 不把实现名直接上屏；界面文案走展示名函数。
- 不在用户正文写内部票号、类名、文件行号。
- 新增术语先查本表；命中就复用，不造第二套。
- 退役术语保留一行说明，不静默删除，否则旧文档和新读者会各自猜一个含义。
