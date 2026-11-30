#!/usr/bin/env node
import assert from 'node:assert/strict';
import { basename, dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import {
  AGENT_API_INPUT_TYPES_DEST_DIR,
  AGENT_API_INPUT_TYPES_SOURCE,
  assertFileSha256Matches,
  renderSpec,
  sha256FileStrict,
} from '../build-agent-payload.mjs';

const BUILD_SCRIPT = fileURLToPath(new URL('../build-agent-payload.mjs', import.meta.url));

test('PyInstaller spec maps the sole Agent registry source beside api_request', () => {
  const spec = renderSpec({
    name: 'xihe-agent-onedir',
    entryPath: join('spec', 'agent-entry.py'),
    srcPath: join('repo', 'packages', 'agent', 'src'),
  });

  assert.ok(
    spec.includes(
      `datas = [(${JSON.stringify(AGENT_API_INPUT_TYPES_SOURCE)}, ${JSON.stringify(AGENT_API_INPUT_TYPES_DEST_DIR)})]`,
    ),
  );
  assert.equal(AGENT_API_INPUT_TYPES_DEST_DIR, join('xihe_agent', 'llm'));
  assert.equal(basename(AGENT_API_INPUT_TYPES_SOURCE), 'api-input-types.json');
  assert.equal((spec.match(/api-input-types\.json/g) ?? []).length, 1);
});

test('build assertion accepts the shipped source and rejects missing or different files', () => {
  const sha256 = sha256FileStrict(AGENT_API_INPUT_TYPES_SOURCE);
  assert.match(sha256, /^[a-f0-9]{64}$/);
  assert.deepEqual(
    assertFileSha256Matches(AGENT_API_INPUT_TYPES_SOURCE, AGENT_API_INPUT_TYPES_SOURCE),
    {
      sourceSha256: sha256,
      destinationSha256: sha256,
    },
  );
  assert.throws(
    () =>
      assertFileSha256Matches(
        AGENT_API_INPUT_TYPES_SOURCE,
        join(dirname(AGENT_API_INPUT_TYPES_SOURCE), 'missing-api-input-types.json'),
      ),
    /missing or unreadable/,
  );
  assert.throws(
    () => assertFileSha256Matches(AGENT_API_INPUT_TYPES_SOURCE, BUILD_SCRIPT),
    /sha256 mismatch/,
  );
});
