#!/usr/bin/env node
// [dev-stack] runnable entry: module evaluation order, initContext() and the subcommand dispatch.
// All mutable state lives in ./dev-stack/context.mts; this file only wires and dispatches.
import { ensureEnvFromUser } from './lib/env.mts';
import { CARGO_TARGET_ROOT_ENV } from './lib/stack-cargo-target.mts';
import { ctx, initContext } from './dev-stack/context.mts';
import { start } from './dev-stack/start.mts';
import { status, statusAll, stop, acquire, release } from './dev-stack/lifecycle.mts';
import { gc, gcOrphans, janitor } from './dev-stack/ops.mts';
import { gcStacks } from './dev-stack/janitor.mts';
import { selftest } from './dev-stack/activity.mts';

await new Promise((resolve) => setTimeout(resolve, 0));

ensureEnvFromUser(CARGO_TARGET_ROOT_ENV);

export { classifyIdleTier, isReservedName, IN_USE_CMD_RE, isInUseByAncestor, stackActivityFacts, newestMtimeMs } from './dev-stack/activity.mts';

initContext(process.argv.slice(2));

try {
  if (!process.env[CARGO_TARGET_ROOT_ENV]) {
    console.warn(
      `[dev-stack] WARN: ${CARGO_TARGET_ROOT_ENV} 未注入（当前 shell 不继承 User 级 env，且 User 级也未配置）；` +
        `cargo 会回落 <one>/.tmp/cargo-target。请用 \`mise run dev:stack -- --stack ${ctx.args.stack ?? process.env.XIHE_STACK_ID ?? '1'}\` 启动。`,
    );
  }
  if (ctx.args.action === 'start') await start();
  else if (ctx.args.action === 'status') {
    if (ctx.args.all) await statusAll();
    else await status();
  } else if (ctx.args.action === 'stop') await stop();
  else if (ctx.args.action === 'acquire') await acquire();
  else if (ctx.args.action === 'release') await release();
  else if (ctx.args.action === 'janitor') await janitor();
  else if (ctx.args.action === 'selftest') selftest();
  else if (ctx.args.action === 'gc' && ctx.args.orphans) gcOrphans();
  else if (ctx.args.action === 'gc' && ctx.args.stacks) await gcStacks();
  else await gc();
} catch (error) {
  console.error(`[dev-stack] ERROR: ${error.message}`);
  process.exit(2);
}
