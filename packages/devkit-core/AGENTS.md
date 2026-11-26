# Package: @xihe/devkit-core

公开安全的脚本内核与门注册表骨架 — Node ESM，零第三方依赖。

## 职责边界

- 只收与产品运行时无关的通用工具原语：子进程、参数解析、退出码命名、文件系统与路径守卫。
- 不收宿主绝对路径、内部流程术语、产品数据或凭据。
- 本包随 A03 公开仓发布源码，但 `private: true`，**不发布 npm**；仓内脚本以相对路径导入。

## Commands

- 包内自测（在仓根执行）：`node --test packages/devkit-core/test`
- 单文件：`node --test packages/devkit-core/test/kernel-argv.test.mjs`
- 无安装前置（无第三方依赖），不需要先跑 `pnpm install`。

## Project Structure

```text
src/kernel/          # argv / exit-codes / fs / proc 四件套 + index
src/ratchet/         # 产品门注册表的棘轮骨架（占位）
test/                # node:test 自测；kernel-public-surface 是导出面的机器断言
gates.registry.json  # schema=devkit-gates 的空骨架，由后续任务填充
```

## Key Conventions

- **导出面由测试断言**：`test/kernel-public-surface.test.mjs` 是 `src/` 公共面的唯一判据。新增或删除导出必须同批改该测试，不接受「先导出、后补测试」。
- `run()` 默认 `windowsHide: true`、`encoding: 'utf8'`，始终把真实退出码返回给调用方；只有传 `allowFail: false` 才在非零退出或启动失败时抛错。
- `writeJson()` 输出 UTF-8 无 BOM、LF 结尾。
- `assertWithin(root, target)` 先 `resolve` 再比较，逃逸即抛 `PathEscapeError`；禁止改成字符串前缀比较。
- 只用 `node:` 内置模块。新增第三方依赖属架构决定，须先获批。
- 门注册表只登记门 id 与判据元数据，不含执行逻辑。

## Permissions

### Allowed

- 修改 `src/`、`test/`、`package.json`、`gates.registry.json`

### Require Approval

- 新增第三方依赖
- 改 `exports` 面（影响全仓脚本的导入路径）

## Where to Look

- 包说明：`README.md`
- 上层规则：`../../AGENTS.md`
- 工程约定：`../../docs/i18n/zh-Hans/DEV-002-developer-guide.md`
