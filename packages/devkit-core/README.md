# devkit-core

公开可见的工具内核（kernel）与产品门注册表骨架。本包随 A03 公开仓发布源码，但**不发布 npm**（`private: true`），
只供本仓脚本以相对路径导入。

## 边界

- 只收与产品运行时无关的工具原语：子进程、参数解析、退出码命名、文件系统与路径守卫。
- 不收任何宿主绝对路径、内部流程术语或产品数据。
- `src/` 的边界由 `test/kernel-public-surface.test.mjs` 机器断言（不是靠人看）。
- 本包是库，不是 CLI；不新增 `bin`，不承载 `xhkit` 命令。
- 未来的 `xhkit` 应独立成包，依赖方向只能是 `xhkit -> devkit-core`。

## 入口

| 入口 | 目标 | 状态 |
| --- | --- | --- |
| `./kernel` | `src/kernel/index.mts` | 本包交付四件套 |
| `./ratchet` | `src/ratchet/index.mts` | 基线棘轮引擎（被 UI 门直接导入） |

`gates.registry.json` 是门清单唯一源（`schema=devkit-gates/2`）。
门数由 `node packages/xhkit/src/cli.mts gate list` 给出，不在这里维护第二份计数。

## 使用

```js
import { run, parse, describe, assertWithin } from '@xihe/devkit-core/kernel';
```

包内自测（Node 24，无第三方依赖）：

```sh
node --test packages/devkit-core/test
```

## 约定

- `run()` 默认 `windowsHide: true`、`encoding: 'utf8'`，始终把真实退出码返回给调用方；
  传 `allowFail: false` 才在非零退出或启动失败时抛错。
- `writeJson()` 输出 UTF-8 无 BOM、LF 结尾。
- `assertWithin(root, target)` 在 `resolve` 之后比较，逃逸即抛 `PathEscapeError`。
