---
title: DEV-020 - E2E 测试策略
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 20
status: active
created: 2026-07-10
updated: 2026-11-30
doc_type: standard
---

# DEV-020: E2E 测试策略

E2E 的价值是证明“真实进程、真实浏览器、真实传输”至少有一条链路能走通。它也因此更慢、更容易受环境影响，所以不能替代单元和集成测试，也不能因为一次绿就当成整个系统完成。

本册只讲 E2E 的分层、断言纪律和证据要求；单元与 Mock 见 DEV-022，集成见 DEV-021，运行命令总表见 DEV-045。

## 1. 三条 E2E 车道

| 层 | 入口 | 范围 | 何时使用 |
|---|---|---|---|
| mock | `test:mock` | 不起后端，覆盖 UI 状态与路由 | 日常快车道 |
| host | `test:e2e:host` | 自举隔离 CP/Agent/Runtime/UI | 里程碑与 L2 |
| real provider | `test:e2e:host:real` | 真实模型调用，产生费用 | 专项 |

host lane 每轮创建独立 PostgreSQL、构建 target、host root 与日志目录；成功、失败、中断都要收尾。复用已有栈时用 `--persistent` 或 `XIHE_E2E_EXTERNAL_SERVER=1`。

## 2. 断言纪律

- 选元素优先用 `data-testid`、role、`aria-*`；文案断言取 i18n 同源常量。
- 不手写标点敏感的字面量；加载中优先用不含标点的稳定前缀。
- Vue 布尔属性写 `:attr="cond || undefined"`；单测断言假态下属性不存在。
- redirect 路由先确认是否透传 query；迁移期直接指向最终地址。
- 弹窗确认动作不要交给会自动关闭的组件；先取 payload，再关，再提交。

## 3. 视觉回归

基线只在 Linux 比对。Windows 上的“通过”等于未比对，报告必须写“Linux lane 未跑”。

截图文件名与批次目录带时间戳；每批单独目录，不覆盖历史。审阅门槛见 DEV-011 §7：每份证据至少四行“维 + 现象 + 读数 + 分档”。

## 4. 运行与排障

```powershell
mise run test:e2e:host
pnpm exec playwright test --config e2e/playwright.config.ts --workers=4 <spec…>
mise run test:e2e:fixtures
```

- `XIHE_UI_PORT` 必须显式设置，且不能落在 12630 到 12633。
- 默认不要求停 dev 栈；构建 target 已隔离。
- host lane 失败先看 `.tmp/` 下的日志和 teardown 反查。
- 整条用例自动重试关闭；失败后由操作者决定是否重跑。

## 5. 夹具与漂移

fake LLM 只证明受控 provider 行为，不能替代真实链路。mode 门控 spec 必须有夹具前提；否则 skip 会腐烂成“报表像通过”。

E2E in-page fetch 必须有 `fixture-only` 或 `read-only` 标注，或进 allowlist。块注释里不得写通配路由的星号斜杠组合，避免提前闭合注释。

## 6. 证据

每轮 E2E 证据落 `evidence/<日期>-<批次>/`：

```text
README.md          # 结论与四行以上审阅
readings.json      # 机器读数
shots/             # 截图
logs/              # 失败日志与 teardown 反查
```

README 必须写批次、commit、视口、通过/失败/跳过数，以及 Linux lane 是否真跑。
