# `src/components/ui` 组件来源清单（VENDOR）

本目录除 Xihe 自有组件外，收录以 shadcn-vue 注册表件为起点的组件族，上游风格为 reka-ui 的 `reka-nova`。
这些族不是本仓库原创：升级与重取只走上游注册表，再按下文流程重放本地改动。

本清单登记三件事：收录范围与接线、上游来源与取件指纹、重新取件时必须重做的改动。

## 1. 收录范围

| 组件目录 | 上游名 | 注册表文件数 | 接线情况 |
| --- | --- | --- | --- |
| `select/` | `select` | 12 | 已接线：设置页与模型发现字段等多处调用点 |
| `tabs/` | `tabs` | 5 | 已接线：工作台页签条、日历与决策页 |
| `popover/` | `popover` | 8 | 已接线：工作台状态栏 |
| `dropdown-menu/` | `dropdown-menu` | 15 | 已接线：二级导航、会话列表、成员列表 |
| `combobox/` | `combobox` | 12 | 已接线：配置锁与成员候选框（依赖 `input-group`） |
| `input-group/` | `input-group` | 7 | 传递依赖：由 `combobox/` 消费 |
| `message-scroller/` | `message-scroller` | 7 | 已接线：聊天消息流滚动容器 |
| `accordion/` | `accordion` | 5 | 未接业务页 |
| `hover-card/` | `hover-card` | 4 | 未接业务页 |
| `toggle/` | `toggle` | 2 | 未接业务页 |
| `slider/` | `slider` | 2 | 未接业务页 |

合计 79 个注册表文件。`combobox/` 另有两个本仓库自有文件，不计入上表。

## 2. 自有件与本地改动

`combobox/` 在注册表件之上有两个自有文件：

- `SearchableCombobox.vue`：组合搜索、选择与清空的业务组件。
- `types.ts`：该组件的选项类型。

下列 19 个文件在取件后有过本地修改（不止格式化），重取上游时必须重放；其余 60 个注册表文件取件后未改动。

- `select/`：`SelectContent.vue`、`SelectItem.vue`、`SelectTrigger.vue`、`SelectValue.vue`
- `tabs/`：`TabsTrigger.vue`
- `popover/`：`PopoverContent.vue`
- `dropdown-menu/`：`DropdownMenuContent.vue`、`DropdownMenuItem.vue`、`DropdownMenuSubContent.vue`
- `combobox/`：`ComboboxItem.vue`、`ComboboxList.vue`、`ComboboxTrigger.vue`、`ComboboxViewport.vue`、`index.ts`
- `hover-card/`：`HoverCardContent.vue`
- `message-scroller/`：`MessageScrollerButton.vue`、`MessageScrollerItem.vue`
- `message-scroller/`（续）：`MessageScrollerProvider.vue`、`MessageScrollerViewport.vue`

§6 记录当前内容的指纹。重取上游后先按指纹比对，指纹不同的文件就是需要重放本地改动的位置。

## 3. 上游来源与版本

- 注册表端点：`https://shadcn-vue.com/r/styles/reka-nova/<name>.json`
- 端点由 `packages/ui/components.json` 的 `"style": "reka-nova"` 决定；`r/<name>.json` 会 404。
- 上游仓库：[`unovue/shadcn-vue`](https://github.com/unovue/shadcn-vue)，默认分支 `dev`。
- 取件时上游 HEAD：`d1bf1b3a2d1a824b19f32d7253a28a43797b8253`。
- 许可证：MIT。
- 注册表 JSON 快照不入库，仅登记大小与前 16 位 SHA256：

| 快照 | 大小 | SHA256[0:16] |
| ---- | ---- | ---- |
| `select.reka-nova.json` | 12662 B | `DFDAA7621E5969F1` |
| `tabs.reka-nova.json` | 6132 B | `617CCB1930B23053` |
| `popover.reka-nova.json` | 5348 B | `5C0DD4C5783DDD24` |
| `toggle.reka-nova.json` | 2913 B | `896C875877BC3AAB` |
| `dropdown-menu.reka-nova.json` | 16582 B | `EF4EF416D50ABE38` |
| `combobox.reka-nova.json` | 12047 B | `FBE5E77D4DBEE65A` |
| `slider.reka-nova.json` | 2698 B | `8342C7FF50661A1E` |
| `accordion.reka-nova.json` | 5107 B | `D98414F53C97F469` |
| `hover-card.reka-nova.json` | 3178 B | `0DF83C4F6F8C0DC8` |
| `input-group.reka-nova.json` | 8016 B | `128D4C1D4A279152` |

## 4. 运行时依赖

组件只依赖 `packages/ui` 已有的依赖：`reka-ui`、`@lucide/vue`、`@vueuse/core`（`reactiveOmit`）、
`class-variance-authority`，以及本仓库的 `@/lib/utils`（`cn`）。本目录不新增依赖。

`reka-ui` 声明与锁定版本均为 `2.11.0`，并带本地 patch `patches/reka-ui@2.11.0.patch`。
组件按 `2.11.0` 的导出与内部行为核验；升级 `reka-ui` 时须同批复核 §7 的行为陷阱。

## 5. 重取上游时必须重做的改动

1. `from 'cn'` → `from "@/lib/utils"`：注册表把 `cn` 当作外部包名，本仓库没有该包。
2. `@/styles/reka-nova/ui/<name>` → `@/components/ui/<name>`：注册表按上游站点根写跨族 import，
   本仓组件在 `src/components/ui/`。命中处含 `input-group/` 的 button/input/textarea 引用与
   `combobox/ComboboxInput.vue` 对 `input-group` 的引用。
3. `oxfmt` 统一格式化：4 空格缩进、`printWidth: 100`、双引号、分号；只动空白与引号。
4. 保守保留上游的惰性类名：`cn-menu-target`、`cn-menu-translucent`、`cn-font-heading`、`cn-tabs`、
   `cn-card` 在本仓 `src/styles/` 下没有定义，属上游其他 style 的残留。保留是为了与上游 diff 可读，
   不要把它们当作既有 token 或新设计语言使用。
5. 重放 §2 登记的本地改动，并按 §6 重新生成指纹。

## 6. 逐文件指纹

下表是本目录当前内容的指纹（字节数与 SHA256 前 12 位），用于重取上游后定位需要重放改动的文件。

`select/`（12）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 710 B | `CDB286FB2B98` |
| `Select.vue` | 460 B | `271A1C82572D` |
| `SelectContent.vue` | 3180 B | `8F84A427F655` |
| `SelectGroup.vue` | 585 B | `3843112C6FC8` |
| `SelectItem.vue` | 3396 B | `B8E142185BEE` |
| `SelectItemText.vue` | 308 B | `C53184A58F54` |
| `SelectLabel.vue` | 480 B | `ACA7A29A5DC8` |
| `SelectScrollDownButton.vue` | 978 B | `767909C8487D` |
| `SelectScrollUpButton.vue` | 962 B | `0D0D21C0ABA9` |
| `SelectSeparator.vue` | 600 B | `F05493F6C378` |
| `SelectTrigger.vue` | 2824 B | `C5D141172F0F` |
| `SelectValue.vue` | 602 B | `C3863567AB2A` |

`tabs/`（5）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 916 B | `26C9716A44C7` |
| `Tabs.vue` | 844 B | `BC3E4871AC93` |
| `TabsContent.vue` | 597 B | `CB723788065D` |
| `TabsList.vue` | 851 B | `1F370B8CFB59` |
| `TabsTrigger.vue` | 2328 B | `47FB838B57C7` |

`popover/`（8）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 448 B | `709A53026DD0` |
| `Popover.vue` | 468 B | `3CB2F74ECB39` |
| `PopoverAnchor.vue` | 301 B | `48E326C0206C` |
| `PopoverContent.vue` | 1759 B | `65D6FF67D6F7` |
| `PopoverDescription.vue` | 324 B | `578977AC8E49` |
| `PopoverHeader.vue` | 331 B | `4543B4FB028C` |
| `PopoverTitle.vue` | 328 B | `49D1F9231117` |
| `PopoverTrigger.vue` | 307 B | `E92974A7B74A` |

`dropdown-menu/`（15）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `DropdownMenu.vue` | 509 B | `136AA4B6AD8F` |
| `DropdownMenuCheckboxItem.vue` | 1680 B | `18CC3D19531C` |
| `DropdownMenuContent.vue` | 1934 B | `B5F4E9BAD3A6` |
| `DropdownMenuGroup.vue` | 326 B | `2A9FF6231CB4` |
| `DropdownMenuItem.vue` | 1728 B | `9BF82D682334` |
| `DropdownMenuLabel.vue` | 848 B | `DED59F0DB162` |
| `DropdownMenuRadioGroup.vue` | 525 B | `E19600C78D23` |
| `DropdownMenuRadioItem.vue` | 1654 B | `1FC12C87B314` |
| `DropdownMenuSeparator.vue` | 630 B | `775F53972A38` |
| `DropdownMenuShortcut.vue` | 509 B | `AF21D9A3B0E1` |
| `DropdownMenuSub.vue` | 506 B | `92BD6FDE209B` |
| `DropdownMenuSubContent.vue` | 1455 B | `249AA07D3C22` |
| `DropdownMenuSubTrigger.vue` | 1318 B | `C0B7BA16B480` |
| `DropdownMenuTrigger.vue` | 412 B | `79A70E1F6A44` |
| `index.ts` | 1113 B | `BC31C0DA4040` |

`combobox/`（12 个注册表件 + 2 个自有件）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `Combobox.vue` | 476 B | `D4C9C2D719AA` |
| `ComboboxAnchor.vue` | 623 B | `4E56F9709786` |
| `ComboboxEmpty.vue` | 765 B | `3D2703DDE915` |
| `ComboboxGroup.vue` | 813 B | `2E4EBC304289` |
| `ComboboxInput.vue` | 1240 B | `4258F1C4EC96` |
| `ComboboxItem.vue` | 1214 B | `235CD7AC2788` |
| `ComboboxItemIndicator.vue` | 840 B | `20547108044D` |
| `ComboboxList.vue` | 2973 B | `C2511F96A5D9` |
| `ComboboxSeparator.vue` | 631 B | `BD24717F6241` |
| `ComboboxTrigger.vue` | 981 B | `0A609EDCEB89` |
| `ComboboxViewport.vue` | 2253 B | `70B51B098C50` |
| `index.ts` | 900 B | `9D10911021D7` |
| `SearchableCombobox.vue` | 5502 B | `4693BB508927` |
| `types.ts` | 330 B | `36CFC4063AAE` |

`toggle/`（2）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 1578 B | `2BF8C2D648EA` |
| `Toggle.vue` | 1087 B | `7CD67E888DD1` |

`slider/`（2）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 50 B | `C94ACAE44CF7` |
| `Slider.vue` | 2342 B | `FCBDD169A0FB` |

`accordion/`（5）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `Accordion.vue` | 792 B | `C057F080BE80` |
| `AccordionContent.vue` | 949 B | `6AE9B14D5483` |
| `AccordionItem.vue` | 719 B | `338219AD2587` |
| `AccordionTrigger.vue` | 1825 B | `0090B92C91C6` |
| `index.ts` | 260 B | `C080FE8A6F4F` |

`hover-card/`（4）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `HoverCard.vue` | 485 B | `6F7FBDEDAECE` |
| `HoverCardContent.vue` | 1490 B | `0D2226293C77` |
| `HoverCardTrigger.vue` | 320 B | `554B85D7AC2D` |
| `index.ts` | 196 B | `1C4223AD6386` |

`message-scroller/`（7）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 615 B | `5D8D544DD96F` |
| `MessageScroller.vue` | 698 B | `B5C4E5370FC0` |
| `MessageScrollerButton.vue` | 2962 B | `198A1285A488` |
| `MessageScrollerContent.vue` | 2212 B | `D8AC515974A6` |
| `MessageScrollerItem.vue` | 1870 B | `3F751B87EAAC` |
| `MessageScrollerProvider.vue` | 1252 B | `6B5D74ACE1DD` |
| `MessageScrollerViewport.vue` | 2518 B | `8BFA6A10EB29` |

`__tests__/MessageScrollerItem.spec.ts` 与 `__tests__/firstReplyVisibility.spec.ts` 是本仓库自测，
不属注册表件，不计入上表。

`input-group/`（7）

| 文件 | 大小 | SHA256[0:12] |
| ---- | ---- | ---- |
| `index.ts` | 2397 B | `D3B5BD733B08` |
| `InputGroup.vue` | 1519 B | `7B5F8BD53450` |
| `InputGroupAddon.vue` | 1074 B | `E9B7DDF82CB5` |
| `InputGroupButton.vue` | 563 B | `B5C686BCF651` |
| `InputGroupInput.vue` | 595 B | `1B0D23DBC98F` |
| `InputGroupText.vue` | 475 B | `DD0C38B72008` |
| `InputGroupTextarea.vue` | 621 B | `5DBCFF160BF0` |

## 7. 接线时的行为陷阱（reka-ui 2.11.0）

- **`SelectValue` 的关闭态文案**来自已挂载的 `SelectItemText`；弹层从未打开过时是空串。
  ⇒ 调用点必须自带 label，例如 `ProviderHub.vue` 用同一份选项数据经 `SelectValue` 插槽渲染。
- **`SelectTrigger`** 靠 `pointerdown`（要求 `button === 0`）或 `OPEN_KEYS`（Enter / Space / 方向键）打开。
  `SelectContentImpl` 挂 `role="listbox"`，`SelectItem` 是 `role="option"`；
  Enter/Space 由**获得焦点的 option** 处理，不是 listbox 本身。
- **`TabsTrigger`** 在 `mousedown` 上切换（另有 Enter/Space 与 focus 自动激活），没有 click 处理。
  一次真实鼠标手势里 mousedown 改 v-model、click 又会进调用点自己的 handler，因此
  `WorkspaceTabBar.vue` 保留显式 `@click` 并加 `requestedPath` 幂等守卫，使一次手势只 `router.push` 一次。
  不要把这个守卫当冗余删掉。
- **`RovingFocusGroup` 的 tab stop 在 list 容器上**（容器 `tabindex="0"`，trigger 恒为 `-1`）。
  Tab 进入后由容器把焦点转给当前激活 trigger；断言键盘可达性时看容器，不要看 trigger。
- **`SelectItem` 的 `value` 不能是空串**：reka 直接抛错，空串语义是「清空选择/显示 placeholder」。
- **jsdom 没有 `scrollIntoView`**：`src/components/__tests__/Select.spec.ts` 在 `beforeAll` 里按文件局部
  stub，`afterAll` 还原。不要改成全局 patch。

## 8. 原生 `<select>` 与 E2E 触点

新代码选下拉优先用 `select/`；仓库里仍有未替换的原生 `<select>`，不做批量替换。

reka `Select` 不响应原生表单语义，`selectOption` / `toHaveValue` 对它无效。E2E 走两个 testid：
先点触发器 `provider-connection-field-discovery`，再点选项 `provider-connection-discovery-option-<value>`。
单测侧用 `src/test-utils/select.ts` 的 `setSelectValue` / `setSelectWithin`。

## 9. 验证与重取流程

改本目录后至少跑：

```bash
pnpm exec vitest run src/components/__tests__/Select.spec.ts \
  src/features/workspace/components/__tests__/WorkspaceTabBar.spec.ts \
  src/components/settings/__tests__/ProviderHub.spec.ts
pnpm run typecheck
pnpm run lint
```

重取上游：按 §3 端点取 JSON（不要用 `r/<name>.json`），落实 §5 的改动清单，重放 §2 的本地改动，
按 §6 重新生成指纹，再跑上面三条命令。

已知缺口：页签条与下拉在真实浏览器里的键盘/视觉走查（Tab / 方向键 / Esc，以及 `after:hidden`、
`data-active:*` 这类覆盖类是否生效）不在单测覆盖内。改动这两族后需人工走查一遍。
