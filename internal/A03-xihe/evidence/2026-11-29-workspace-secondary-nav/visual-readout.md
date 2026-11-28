# 工作区二级导航视觉读数

日期：2026-11-29

## 范围

- 只实现 `WorkspaceSecondaryNav.vue` 的视觉变化。
- 未改路由、标签键、导航清单或图标映射。
- 页面清单与激活判定仍由现有路由元数据和 `route.name` 派生。
- 导航带高度保持 `h-8`（32px），未增加导航项高度。
- 选中态使用统一 CSS 变量定义浅底色与左侧指示条。
- 每项继续读取路由元数据图标；窄屏保留单行横向滚动。

## 顺序补丁清单

目标顺序：概览 → 工作台 → 成员 → 资源 → 自动化任务 → 环境 → 设置。

建议相对序号为 `10/20/30/40/50/60/70`。概览的最小序号由 task-1564 添加。
下面行号是 task-1564 改路由前现场读数；合并 task-1564 后按 `workspacePage.id`
重新定位并同批更新路由注释。

- `packages/ui/src/router/index.ts:132`：`sessions`，`order: 10` → `20`。
- `packages/ui/src/router/index.ts:160`：`environment`，`order: 20` → `60`。
- `packages/ui/src/router/index.ts:174`：`scheduled-tasks`，`order: 30` → `50`。
- `packages/ui/src/router/index.ts:198`：`resources`，`order: 35` → `40`。
- `packages/ui/src/router/index.ts:214`：`settings`，`order: 40` → `70`。
- `packages/ui/src/router/index.ts:230`：`members`，`order: 45` → `30`。
- task-1564 新增概览项：设置为最小序号 `10`。
- `packages/ui/src/router/index.ts:196-197`：替换旧的“成员预留 45、不重排既有序号”注释，
  改为说明概览/工作台/成员/资源/自动化任务/环境/设置的新顺序。

顺序理由：成员与资源是日常协作入口；自动化任务其次；环境用于低频排障；
设置最低频且包含危险操作，放在末尾。

## 真栈读数

- UI 地址：`http://127.0.0.1:12700`；未重启或重编译任何服务。
- 当前导航仍来自 task-1564 落地前的六项清单：会话、环境、自动化任务、资源、设置、成员。
- 1440×900：导航内容宽度 `1317/1317`，所有标签同一行，选中项 1 个。
- 1024×768：导航内容宽度 `901/901`，所有标签同一行，选中项 1 个。
- 375×812：导航内容宽度 `472/355`，单行横向滚动，标签没有换行，选中项 1 个。
- 三档选中项均为“会话”；计算样式均含主题色浅底与主题色左侧指示条。
- 根页 `workspace-nav-*` 计数为 6；打开真实会话页后计数为 0。
- 三档浏览器页面错误数均为 0。

## 检查门

- `pnpm exec vue-tsc --noEmit`：exit 0。
- `pnpm exec oxfmt --check .`：exit 0。
- `pnpm exec oxlint --deny-warnings src/features/workspace/components/WorkspaceSecondaryNav.vue`：exit 0。
- `node scripts/check-select-hygiene.mjs`：exit 0；`new=0`，其余为既有基线告警。
- 未运行测试；未改 i18n，因此未运行 i18n key invariant。

## 截图

“改前”图在相同真栈页面上按旧导航样式恢复，作为视觉基线回放；
“改后”图来自当前热更新后的真实 UI。

### 1440×900

![改前视觉基线 1440×900](before-1440x900.png)

![改后 1440×900](after-1440x900.png)

### 1024×768

![改前视觉基线 1024×768](before-1024x768.png)

![改后 1024×768](after-1024x768.png)

### 375×812

![改前视觉基线 375×812](before-375x812.png)

![改后 375×812](after-375x812.png)
