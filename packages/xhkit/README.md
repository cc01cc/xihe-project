# @xihe/xhkit

`xhkit` 是 A03 的开发命令入口：

```text
xhkit gate list [--json]
xhkit gate run <id>... [--json] [--concurrency <n>] [--fail-fast]
xhkit gate run --all [--json] [--concurrency <n>] [--fail-fast]
xhkit e2e <command> [args...]
xhkit perf <command> [args...]
xhkit l2 <command> [args...]    # 含 batch-plan（只读规划，不启动栈）
xhkit log [--run <id> | --request <id> | --session <id>] [options]
```

## 边界

- 门清单唯一来源：`packages/devkit-core/gates.registry.json`。
- `xhkit` 只执行注册表中的命令，不复制门判据、不维护第二份清单。
- 加载 registry 时校验 `executor.file` 存在；缺失直接 exit 2，不再出现“能 list 不能 run”。
- `@xihe/devkit-core` 仍是库，不加 `bin`；依赖方向固定为 `xhkit -> devkit-core`。
- `xhkit` 不接管 A03 产品 API、登录或部署命令；那些仍归 `@xihe/cli`。
- 长期性能、L2、E2E 与日志关联工具归对应 `xhkit` 子命令，不再在 `scripts/` 下另留入口。

## 执行

- 直接运行：`node packages/xhkit/src/cli.mts gate list`。
- 在 mise 任务内运行：直接执行，不再嵌套 `mise run`。
- 在普通终端运行：检测到 `mise.toml` 时通过 `mise exec --` 加载工具环境。
- 每个门按注册表的 `dir` 执行；注册表命令失败返回 1，结构/启动错误返回 2。
- `report-only` 仍会输出真实退出码；是否阻断由门命令自身决定，聚合器不擅自改写判据。

## 开发

```powershell
node --test "packages/xhkit/src/**/*.test.mts" "packages/xhkit/test/**/*.test.mts"
node packages/xhkit/src/cli.mts gate list --json
```

Node 24 直接运行 `.mts`，不生成构建产物；类型检查脚本使用 A03 UI 已安装的 TypeScript。

## 类型迁移

- `src/` 与 `test/` 统一使用 `.mts`，不再新增 `.mjs`。
- 迁移期 `tsconfig.json` 只检查已收口的 CLI 壳层；`checks/`、`l2/`、`perf/`、`log.mts` 等历史实现先完成扩展名迁移，再按域补类型。
- 未纳入 `tsconfig.json` 的目录保持未类型检查状态，按域补 `.mts` 与类型后再扩大 include。
