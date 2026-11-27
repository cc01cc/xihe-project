#!/usr/bin/env node
// Thin launcher for the packaged CLI. Everything lives in `@xihe/cli` (scripts/xihe-cli/);
// this file only preserves the documented `node scripts/xihe.mjs <cmd>` entry point.
import { main } from './xihe-cli/index.mts';

await main();
