# UI 设计系统与状态表现

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`ui`  
> Owner：UI owner  
> 消费者：UI 组件、页面、视觉/交互审查者  
> 来源：PLAN-0388、DEV-010/011/012、reka-ui/shadcn-vue 约定  
> 更新日期：2026-12-03

## 范围

通用状态表达、注意力预算、组件模式、字阶/对比度与行业基线以根池 `ui-review` skill 为准。
本文只冻结 XH 的 token、组件选择、状态语义、响应式断点与 Chat/Workspace 组件边界，
不创建第二套设计系统。

## XH token 与组件

- 颜色、间距、圆角、焦点环、选中态一律使用 XH token；禁止组件内私定色值和魔数。
- 组件优先 `reka-ui` 与 `src/components/ui/` 的 shadcn-vue vendor 层；禁止手写近似实现。
- 新增图标优先 `@lucide/vue`；动态图标不得用 `i-lucide-*` CSS 类。
- Chat message/tool/diagnostic/artifact 使用既有 `MessagePart`/`ToolCall` 类型；设计系统不重命名 wire 字段。
- 设置区、工作台、会话右栏的新组件先从既有组件族选型；答不出“现有组件为什么不能用”才允许新增。
- 不引入 React 组件、完整外部设计系统或第二套 Tailwind 配置。

## 状态表达

| 状态 | XH 视觉表达 | 行为约束 |
|---|---|---|
| loading | spinner/skeleton/status text | 相关 control disabled |
| error | inline error + Toast 或 alert region | 文案含稳定 code 与恢复路径 |
| warning | non-blocking notice | 不伪装成 success/error |
| success | visible result/status | 以服务端响应为依据 |
| reconnecting | subtle status region | 不重复创建 ChatRun |
| dispatch_unknown | warning/status + request/run context | 禁止直接二次提交 decision |
| disabled | contrast + disabled/inert 语义 | 必须解释原因 |
| empty | 说明 + 唯一主动作 | 空集合与加载中区分 |

`dispatch_unknown` 不等于 approved/rejected；状态语义与允许动作以 `interaction-model.md` 为准。

## 响应式与移动面

- XH 断点：767 / 1023 / 1024。
- ≤767px 不挂载对话列；会话经 MobileChatSheet 进入。
- 移动端文件树用 Sheet、Chat 用 bottom Sheet、编辑器全屏；不得删除键盘/读屏替代路径。
- 桌面代表视口 1440px，移动代表视口 390px；发布截图另按宣发口径取 1920×1200。
- 任何视口都不得出现页面级横向溢出；折叠后必须有可回入口。

## 语言

- UI locale 规范值只有 `zh-Hans` 与 `en`；`zh-CN`/`en-US` 只作为 `normalizeLocale` 的输入别名。
- 组件文案必须走 `t()`；不得硬编码中文或英文句子。
- 语言切换后布局不得因英文长词撑破；日期、数字、时区格式随 locale 变化。

## 验证映射

- 通用组件模式、状态通道、字号/对比度：根池 `ui-review` skill。
- 视觉清单：`DEV-011`。
- 当前状态/并发边界：PLAN-0388 `evidence/current-state.md`。
- action-after screenshot、computed style 和 viewport 验证：PLAN-0388 V5/V6。
