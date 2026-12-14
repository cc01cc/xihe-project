# WebUI Fresh Review Runbook

用于 XH WebUI 人机审查当天：全新栈 → 空连接 → 修复循环 → DeepSeek 连接 → 消息/收件人矩阵 → 19:00 停在工作台。
UI 判据用根池 `ui-review`；本文件只写执行顺序、机器读数与证据落点。

## 0. 硬边界

- `--fresh-review` 只允许冷槽位；`stack-1`、`stack-2`、`stack-5` 受保护，必须换槽。
- 端口、数据库、workspace root、runtime state 都按槽位派生；不要手改这些路径。
- 人机审查只用 Codex 内置浏览器；自动化 E2E 只用 Chrome Beta。
- 不输出 key/token/password；只报存在性、字符数、时间和 scope。
- 截图和结论必须绑定同一次启动、同一 HEAD、同一 dirty 状态；旧栈证据不得复用。
- 发现 P0 先停在该问题，不在坏栈上继续铺量。

## 1. 冻结现场

在 `A03-xihe` 根执行：

```powershell
Set-Location H:\zeogit\one\A03-xihe
$stack = 7
$evidence = ".local/evidence/2026-12-10-webui-human-review"
New-Item -ItemType Directory -Force $evidence, "$evidence/shots", "$evidence/logs" | Out-Null

git rev-parse HEAD | Tee-Object "$evidence/head.txt"
git status --short | Tee-Object "$evidence/git-status.txt"
node scripts/stack-run.mts env-json --stack $stack > "$evidence/status-before.json"
```

记录 `HEAD`、`dirty`、端口和当前槽位占用（`env-json` 给出槽位派生的端口、库名与 workspace root）。
工作树 dirty 时，结论只能写“该工作树”，不能写成 HEAD 验收。

## 2. 起全新栈

> `--fresh-review`（`packages/xhkit/src/dev-stack.mts start`）已随 `packages/xhkit` 退役删除。
> 现在用 `mise run dev:reset`（`scripts/dev-reset.ps1`，带 pg_dump 备份与 dry-run 预演）+ `mise run dev` 组合出全新栈。

```powershell
# 1) 预演（默认只读），再真正重置本槽位数据库（脚本自带备份到 $env:TEMP\xihe-dev-reset）
pwsh -NoProfile -File scripts/dev-reset.ps1 -DryRun
pwsh -NoProfile -File scripts/dev-reset.ps1 -Reset
# 2) 起栈，日志落 .xihe-stacks/<n>/logs/
mise run dev *> "$evidence/start.log"
$startCode = $LASTEXITCODE
Get-Content "$evidence/start.log" -Tail 80
if ($startCode -ne 0) { throw "fresh-review RED: do not review this stack" }
```

判定：

- `dev-reset` 输出必须出现 `database_backup_created`（含 `backupPath` 与 `bytes`），证明确实在重置前做了备份。
- 出现 `dev_reset_finished outcome=ok`（含 `removedContainers`），证明重置与沙箱容器清理完成。
- `start.log` 里四服务 `ready=true`；任一端口被外人占用时拒绝起栈，不要绕过。
- 旧栈仍被占用时，先确认归属；不要在别人正在用的槽位上跑 `dev:reset`。

槽位端口以 `stack-ports.mts` 为准；`stack-7` 为：

| 服务 | 端口 |
| --- | --- |
| UI | 12730 |
| CP | 12731 |
| Agent | 12732 |
| Runtime | 12733 |
| PostgreSQL | 12734 |

换槽时，后续命令里的 `12731` / `12734` 和 `xihe_7` 必须同步替换。

## 3. 默认数据验收（先于 UI）

`mise run dev` 起栈后的机器门检查完整默认数据（原 `start --fresh-review` 的 `freshReview.verification` 已随 xhkit 退役；现在须手工核对）：
`agentPrincipals=7`、`seededAgents=3`、`guardPrincipals=4`、`guardOrgMembers=4`、
`workspaceAgents=7`、`defaultWorkspaceAgents=7`、`guardWorkspaceAgents=4`，
并要求所有 `providerConnections` 的 `credential_id is null`。
以下手工 SQL 用于复核和留存证据。

```powershell
Invoke-RestMethod http://127.0.0.1:12731/api/v1/auth/seed-status |
  ConvertTo-Json -Depth 8 | Set-Content "$evidence/seed-status.json"

$pg = (docker ps --filter "publish=12734" --format "{{.ID}}").Trim()
$sql = @'
select json_build_object(
  'adminUsers', (select count(*) from users where email = 'admin@xihe.local'),
  'agentPrincipals', (select count(*) from agent_principals),
  'seededAgents', (select count(*) from agent_principals where name in ('Lead','WorkerA','WorkerB')),
  'guardPrincipals', (select count(*) from agent_principals where origin = 'SYSTEM_PRESET'),
  'guardOrgMembers', (select count(*) from org_unit_members m
    join agent_principals p on p.id = m.member_id
    where p.origin = 'SYSTEM_PRESET' and m.member_kind = 'agent_principal'),
  'skills', (select count(*) from skills),
  'seededSkills', (select count(*) from skills where name in ('create-skill','document-organizer','code-review')),
  'skillBindings', (select count(*) from skill_bindings),
  'providerConnections', (select count(*) from provider_connections),
  'credentiallessConnections', (select count(*) from provider_connections where credential_id is null),
  'unverifiedConnections', (select count(*) from provider_connections where status = 'UNVERIFIED'),
  'workspaces', (select count(*) from workspaces where deleted_at is null),
  'defaultWorkspaceAgents', (select count(*) from workspace_agents wa
    join workspaces w on w.id = wa.workspace_id
    where w.create_idempotency_key = 'first-run-seed-default-workspace'),
  'guardWorkspaceAgents', (select count(*) from workspace_agents wa
    join agent_principals p on p.id = wa.principal_id
    where p.origin = 'SYSTEM_PRESET')
);
'@
docker exec $pg psql -U xihe -d xihe_7 -tAc $sql |
  Set-Content "$evidence/seed-counts.json"
```

| 读数 | 期望 | 缺口判据 |
| --- | --- | --- |
| `adminUsers` | 1 | 没有种子管理员 |
| `seededAgents` | 3 | 少于 3 即红 |
| `guardPrincipals` | 4 | Decision/Context/Tool/SkillGuard |
| `guardOrgMembers` | 4 | 四 guard 都在中枢组 |
| `skills` / `seededSkills` | 3 / 3 | starter 技能缺失 |
| `skillBindings` | 3 | 都绑定到 Lead |
| `providerConnections` | 2 | deepseek + opencode-go |
| `credentiallessConnections` | 2 | 空连接阶段必须为 2 |
| `unverifiedConnections` | 2 | 初始状态必须是 UNVERIFIED |
| `workspaces` | 1 | 只允许默认工作区 |
| `defaultWorkspaceAgents` | 7 | 3 业务 Agent + 4 guard |
| `guardWorkspaceAgents` | 4 | guard 必须作为默认成员进入工作区 |

任一读数不符时停在启动阶段，不要进入 UI。
当前 owner：guard 放置与默认 roster 在 CP first-run seed；原机器门判据（`packages/xhkit/src/lib/fresh-review-stack.mts`）已随 xhkit 退役，改为按上表手工 SQL 核对。

## 4. 登录与空连接阶段

1. 用种子管理员登录：`admin@xihe.local`，口令在 `.local/dev/admin-password`。
2. 口令只放入剪贴板或输入框，不打印；用完执行 `Set-Clipboard -Value ''`。
3. 不要注册新账号；注册会把 onboarding 的 provider 向导标记写进浏览器 localStorage。
4. 如果被带到 `/onboarding?providerSetup=1`，点“改为前往设置”，不要粘贴 key。
5. 进入 `Default workspace`，确认连接页有 DeepSeek/OpenCode Go 两条，状态 `UNVERIFIED`，没有凭据。

空连接阶段按顺序检查：

1. 新建会话成功，成员包含 `Lead`、`WorkerA`、`WorkerB` 和四个 guard。
2. 不选 TO 直接发送：请求体不出现 `toParticipantIds`；消息只保存，不创建 run。
3. 界面出现“已保存到会话，未通知成员，也未启动智能体。”；这是正常结果，不是丢消息。
4. 只选缺连接的 Agent 发送：只报该目标错误；消息和其他目标不受影响。
5. 记录实际错误码；缺模型/连接常见为 `PROVIDER_REQUIRED`，默认 profile 缺失常见为 `LLM_NOT_CONFIGURED`。
6. 任何缺陷先截图、记录 URL/元素/动作/现象/网络与 console，再进入修复循环。

修复循环：

- 不在运行中的栈上热改产品代码。
- 修复 owner 改代码并补定向测试后，停栈、`mise run dev:reset` + `mise run dev`，从空连接阶段重走。
- 旧栈、旧截图、旧 HEAD 的结论不能带入新一轮。

## 5. 配置 DeepSeek key

key 来源是 `H:\zeogit\one\.env.local` 的 `XH_DEEPSEEK_API_KEY`，不是 `XIHE_DEEPSEEK_API_KEY`。
读取时只把值放入进程内存或剪贴板，不写命令行、不写日志、不回显。

```powershell
$envPath = 'H:\zeogit\one\.env.local'
$line = Get-Content -LiteralPath $envPath |
  Where-Object { $_ -match '^XH_DEEPSEEK_API_KEY=' } |
  Select-Object -First 1
if (-not $line) { throw 'XH_DEEPSEEK_API_KEY missing' }
$key = $line.Substring($line.IndexOf('=') + 1).Trim()
if (-not $key) { throw 'XH_DEEPSEEK_API_KEY empty' }
Set-Clipboard -Value $key
"XH_DEEPSEEK_API_KEY loaded: chars=$($key.Length)"
```

粘贴位置：

- 首装向导的 `DeepSeek API Key`；或
- 实例设置 → 模型配置 → provider hub → `deepseek/default` → API Key。

通过判据：

- 连接 `deepseek/default` verify 到 `READY`。
- 模型发现包含 `deepseek-flash`。
- 实例层默认 profile 指向 `deepseek/deepseek-flash`。
- 页面、浏览器存储、网络响应和日志都不回显 key。

失败时只记录错误码和连接状态，不把 key 放进 URL、query、argv 或报告。
完成后清空剪贴板。

## 6. 发送与收件人矩阵

每个用例都记录请求体中 `toParticipantIds` 是“省略”还是“显式空数组”，两者语义不同。

| # | 操作 | 期望 |
| --- | --- | --- |
| 1 | 不选 TO，直接发送 | 省略 `toParticipantIds`；message-only，无 run |
| 2 | 显式 TO `Lead` | `toParticipantIds=[Lead]`；创建 Lead run |
| 3 | 显式 TO `WorkerA` | WorkerA 自己开 run；失败只影响该目标 |
| 4 | 同时 TO `Lead` + `WorkerA` | 每个目标各自有 run/终态；部分失败不阻断其他目标 |
| 5 | 文本输入 `@Lead` 后发送 | Lead 自动进入 TO chip；发送后成为下一轮 TO |
| 6 | 文本输入 `@WorkerA` 后发送 | WorkerA 自动进入 TO chip；不是只进 CC |
| 7 | 先选 TO，再删光所有 TO chip | 请求体必须有 `toParticipantIds: []`，不能省略 |
| 8 | 上一轮发送后不重选，直接再发 | 上一轮 TO chip 仍在，载荷仍是同一组 TO |
| 9 | 清空 TO 后的下一轮 | 仍为 `[]`，不得复活上一轮 TO |

补充：

- `@Lead` / `@WorkerA` 是 Agent 提及，自动进 TO；人类提及才进 CC。
- `@all` 是 fan-out token，不落 TO chip；不要把它算作“上一轮 TO 继承”。
- 清空 TO 时保留 CC 的用例单独截图，确认 UI 没有把 CC 吞掉。

## 7. 多 Agent 与审批

- 多 TO 发送后逐个确认 run 归属、终态、错误和审批入口。
- 一个目标失败时，其他目标的结果必须仍可见；不要用全局 toast 掩盖目标级错误。
- 审批、拒绝、超时和不确定结果分别记录；审批弹窗打开时同时截背景页。
- Agent 运行中、完成、失败三种状态都要有截图或读数，不只截成功态。

## 8. 截图与证据

证据根：`.local/evidence/2026-12-10-webui-human-review/`（相对 `A03-xihe`，不提交截图）。

```text
README.md          # 批次、HEAD、dirty、浏览器、视口、通过/失败/跳过数
readings.json      # seed 计数、seed-status、请求体与 console/pageerror 读数
shots/             # 截图
logs/              # start/stop、console、失败日志
```

截图命名：

```text
shots/<YYYYMMDD-HHmm>-<viewport>-<phase>-<slug>.png
```

示例：`shots/20261210-1015-1920x1080-A-empty-connections.png`。

视口：

- `1920x1080` 必跑。
- `1366x768` 必跑，专查溢出、遮挡和双行顶栏。
- `390x844` 仅在移动端或抽屉被改动时跑。

每个问题至少记录：

- URL、元素、动作、期望、实际。
- console error / pageerror / 关键 HTTP 状态。
- 截图路径、HEAD、dirty、locale、主题、DPR。
- 严重度 `P0` / `P1` / `P2` / `OK`。

`README.md` 至少写 4 条带分档的审阅行；只有 `shots/` 没有结论不算证据。

## 9. 19:00 交付

- 18:45 停止新场景，收尾当前用例。
- 19:00 把浏览器停在 `/workbench`，不要停在设置页、弹窗或错误页。
- 不主动停栈；除非 Lead 明确要求。
- 汇报固定三段：
  1. 谁在跑：lane、HEAD、槽位、四服务状态。
  2. 等什么信号：等待用户指定页面/操作，或等待 P0 修复。
  3. 下一步动作：明确命令或复验路径。

若必须停栈：

```powershell
mise run dev:stop
```

`dev:stop`（`scripts/dev-host.ps1 -Stop`）不删除 PostgreSQL volume；`dev:reset` 的备份目录也不删除，恢复路径以 `dev-reset` 输出的 `backupPath` 为准。
