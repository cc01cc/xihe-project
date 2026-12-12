# X 宣传图文/截图出图通道（demo lane）runbook

本文件是 demo lane 的唯一说明：人工出图通道，产出 X 宣传卡 PNG、单文件 HTML 长图文与演示截图，
供发布与宣传使用。

它不是回归面：mock 全量里 4 条用例默认 skip（`x-demo-card`、`x-demo-html-selfcheck`、
`x-demo-to-cc`、`x-demo-real-to-cc`）。默认不跑是设计，不是被遗忘的覆盖。

## 1. 门控变量

| 变量 | 作用 | 示例 |
| --- | --- | --- |
| `XIHE_E2E_DEMO` | mock 变体总开关（card / html-selfcheck / to-cc） | `1` |
| `XIHE_E2E_DEMO_REAL` | real 变体开关（real-to-cc；card 与 html-selfcheck 也认它） | `1` |
| `XIHE_E2E_DEMO_DIR` | 产物目录；card 与 html-selfcheck 读它的**上一级**放 HTML；`to-cc` 未设即抛错 | `<产物目录>/shots` |
| `DEMO_VARIANT` | 变体：`mock`（默认）/ `en` / `real`；html-selfcheck 另认 `real-en` | `en` |
| `XIHE_UI_PORT` | UI dev server 端口；缺省 `12750`（非栈段） | `12750` |
| `XIHE_E2E_EXTERNAL_SERVER` | 设 `1` 时复用已在跑的 dev server，不由 Playwright 起 | `1` |
| `XIHE_DEMO_STATE_FILE` | 仅 real：demo 账号状态 JSON（token / sessionId / workspaceId / connectionId；只读不打印） | — |
| `XIHE_CP_PORT` | 仅 real：CP 端口（默认 `12631`；spec 内固定 `127.0.0.1`） | `12631` |
| `XIHE_E2E_BROWSER_CHANNEL` | 浏览器通道；出图固定 Chrome Beta | `chrome-beta` |

mock 变体复用真组件加 mock 数据，不写任何 CP 数据。页面由 Playwright 起的 `pnpm dev` 渲染，
端口取 `XIHE_UI_PORT`；要用手工起的 dev server，设 `XIHE_E2E_EXTERNAL_SERVER=1` 并让端口指向它。

## 2. 输入契约

`card` 与 `html-selfcheck` 读的是**已生成的 HTML**，位置固定为 `dirname(XIHE_E2E_DEMO_DIR)`：

| spec | 需要的输入 HTML |
| --- | --- |
| `x-demo-card` | `xh-to-cc-card.html` / `xh-to-cc-card-en.html` / `xh-to-cc-card-real.html` |
| `x-demo-html-selfcheck` | `xh-to-cc-multi-principal.html` / `-en.html` / `-real.html` / `-real-en.html` |

这些 HTML **不在本仓库**，仓内也没有生成器。目录被清理后两条 spec 缺输入就跑不了（直接读文件失败）。
重新出图时把输入 HTML 放到可追溯的位置，不要让证据指针指向一个被忽略的路径。

## 3. 三步顺序

1. **起 UI dev server**：让 Playwright 自己起（默认），或先手工起一个再设
   `XIHE_E2E_EXTERNAL_SERVER=1`。确认 `XIHE_UI_PORT` 指向它。
2. **出截图或卡片**（产物落 `XIHE_E2E_DEMO_DIR`）：
   - `x-demo-to-cc` ⇒ `01-to-cc-chips.png`、`02-delivery-header.png`、`03-members-panel.png`、
     `04-run-grouping-actor.png`、`05-delegation-dag.png`、`06-card-visual.png`
   - `x-demo-card` ⇒ `card.png` / `card-en.png` / `card-real.png`（1600×1200 单帧，零外链）
3. **自测长图文**：`x-demo-html-selfcheck` 用 `file://` 打开输入 HTML，断言零外链、
   内嵌截图全部 `naturalWidth > 0`、打印媒体不塌。无产物，只断言。

real 变体另计 token 预算：一个会话最多 2 条正式消息，提示词写死短答；
构图问题只重截不重发。它需要 demo 账号、`XIHE_DEMO_STATE_FILE` 与真栈（UI 与 CP 各一端口）。

## 4. 示例命令

在 `packages/ui` 下：

```powershell
$env:XIHE_E2E_DEMO = '1'
$env:XIHE_E2E_DEMO_DIR = '<产物目录>/shots'      # card / html-selfcheck 读它的上一级
$env:XIHE_UI_PORT = '12750'
$env:XIHE_E2E_BROWSER_CHANNEL = 'chrome-beta'     # 有头单窗口，见 playwright skill

pnpm exec playwright test --config e2e/playwright.config.ts e2e/mock/x-demo-to-cc.spec.ts --workers=1
pnpm exec playwright test --config e2e/playwright.config.ts e2e/mock/x-demo-card.spec.ts --workers=1
pnpm exec playwright test --config e2e/playwright.config.ts e2e/mock/x-demo-html-selfcheck.spec.ts --workers=1
```

有头跑法用 `XIHE_E2E_HEADED=1`；有头全机单窗口，跑前确认没有其它有头会话。

## 5. 已知缺口与约束

- **输入 HTML 在仓外且无生成器**：通道可复现性依赖一个被忽略的目录，属「只有当事人知道怎么跑」的
  慢性丢失风险。
- **只改展示层**：允许声明文案、裁空白、加竖线这类 HTML/CSS 改动；不为取景改产品代码。
  重拍已发布素材前先确认这次是否被授权，别把冻结素材覆盖掉。
- 冻结的是「重拍」这件事，不是这条通道本身。解冻时先核对已发布素材是否还在。
