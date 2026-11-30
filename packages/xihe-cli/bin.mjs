#!/usr/bin/env node
// Thin launcher for the packaged CLI. Everything lives in `@xihe/cli`.
import { main } from './index.mts';

await main();
