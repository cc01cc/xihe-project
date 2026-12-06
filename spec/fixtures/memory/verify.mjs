#!/usr/bin/env node
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const manifest = JSON.parse(readFileSync(join(HERE, 'manifest.json'), 'utf8'));
const cases = JSON.parse(readFileSync(join(HERE, manifest.files.cases), 'utf8'));

const fail = (message) => {
  console.error(`memory fixture check FAIL: ${message}`);
  process.exit(1);
};

if (manifest.contract !== 'memory-evaluation') fail('manifest contract');
if (cases.contract !== 'memory-evaluation/cases') fail('case file contract');
if (manifest.version !== 1 || cases.version !== manifest.version) fail('version mismatch');

const seen = new Set();
const byCategory = new Map();
const allowedModes = new Set(['match', 'observed-gap']);
for (const testCase of cases.cases) {
  if (!testCase.id || seen.has(testCase.id)) fail(`duplicate or blank case id: ${testCase.id}`);
  seen.add(testCase.id);
  if (!allowedModes.has(testCase.mode)) fail(`${testCase.id}: unknown mode ${testCase.mode}`);
  if (!testCase.assertion) fail(`${testCase.id}: missing assertion entry`);
  byCategory.set(testCase.category, (byCategory.get(testCase.category) ?? 0) + 1);
  if (testCase.mode === 'observed-gap') {
    if (!testCase.gap) fail(`${testCase.id}: observed-gap missing gap note`);
    if (!testCase.observed) fail(`${testCase.id}: observed-gap missing observed result`);
    if (JSON.stringify(testCase.expect) === JSON.stringify(testCase.observed)) {
      fail(`${testCase.id}: expect and observed must differ for an observed-gap`);
    }
  } else if (!testCase.expect) {
    fail(`${testCase.id}: match case missing expect`);
  }
}

for (const category of manifest.requiredCoverage) {
  if (!byCategory.has(category)) fail(`required category missing: ${category}`);
}

const budget = manifest.budgetContract;
const floor = Math.round((budget.windowTokens * budget.floorPercent) / 100);
const cap = Math.round((budget.windowTokens * budget.capPercent) / 100);
if (budget.floorTokens !== floor) fail(`floor tokens expected ${floor}, got ${budget.floorTokens}`);
if (budget.capTokens !== cap) fail(`cap tokens expected ${cap}, got ${budget.capTokens}`);
for (const testCase of cases.cases.filter((entry) => entry.category === 'budget')) {
  const maxTokens = testCase.evaluation.maxTokens;
  if (maxTokens !== floor && maxTokens !== cap) {
    fail(`${testCase.id}: budget must use the 2% floor or 4% cap, got ${maxTokens}`);
  }
}

console.log(
  `memory fixtures PASS cases=${cases.cases.length} categories=${byCategory.size} `
  + `gaps=${cases.cases.filter((entry) => entry.mode === 'observed-gap').length}`,
);
