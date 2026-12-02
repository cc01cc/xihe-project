import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const failures = [];

function check(condition, message) {
  if (!condition) {
    failures.push(message);
  }
}

function readJson(name) {
  return JSON.parse(fs.readFileSync(path.join(here, name), 'utf8'));
}

function rejectUnknownFields(object, allowed, where) {
  for (const key of Object.keys(object)) {
    check(allowed.has(key), `${where}: unknown field '${key}'`);
  }
}

function requireString(value, where) {
  check(typeof value === 'string' && value.length > 0, `${where}: expected a non-empty string`);
}

function requireArray(value, where) {
  check(Array.isArray(value), `${where}: expected an array`);
}

const manifest = readJson('manifest.json');
const jwt = readJson('jwt-vectors.json');
const bcrypt = readJson('bcrypt-vectors.json');
const atoms = readJson('atom-decisions.json');

check(manifest.contract === 'auth-policy', 'manifest.contract');
check(jwt.contract === 'auth-policy/jwt', 'jwt.contract');
check(bcrypt.contract === 'auth-policy/bcrypt', 'bcrypt.contract');
check(atoms.contract === 'auth-policy/atom-decisions', 'atoms.contract');
check(
  manifest.version === jwt.version && manifest.version === bcrypt.version && manifest.version === atoms.version,
  'all fixture files must share the manifest version',
);
check(manifest.status === 'frozen', 'manifest.status must be frozen');

const allIds = new Map();
function registerId(id, file) {
  requireString(id, `${file}.case.id`);
  check(!allIds.has(id), `duplicate case id '${id}' in ${file} and ${allIds.get(id)}`);
  allIds.set(id, file);
}

const gaps = new Set((manifest.knownGaps || []).map(gap => gap.id));
check(gaps.size === (manifest.knownGaps || []).length, 'knownGaps ids must be unique');

// ---------- JWT ----------
const jwtCaseFields = new Set([
  'id', 'category', 'kind', 'expect', 'reason', 'note', 'user', 'claims', 'signingKey',
  'algorithm', 'timeMode', 'tokenLiteral', 'gapId', 'problemCode',
]);
const jwtUserFields = new Set(['exists', 'status', 'deleted', 'tokenVersion', 'sessionVersion']);
const jwtClaimFields = new Set([
  'sub', 'email', 'role', 'tv', 'sv', 'type', 'iss', 'aud', 'workspace_id',
  'iatOffsetSeconds', 'nbfOffsetSeconds', 'expOffsetSeconds',
]);
const jwtCategories = new Set();
const accessKey = Buffer.from(jwt.testKeys.access_hmac_sha256, 'utf8');
const wrongAccessKey = Buffer.from(jwt.testKeys.wrong_access_hmac_sha256, 'utf8');
const wrongAlgKey = Buffer.from(jwt.testKeys.wrong_alg_hmac_sha512, 'utf8');
const refreshKey = Buffer.from(`${jwt.testKeys.access_hmac_sha256}-refresh`, 'utf8');
const fixedNowMs = jwt.evaluationClock.epochSecond * 1000;
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function base64urlJson(value) {
  return Buffer.from(JSON.stringify(value), 'utf8').toString('base64url');
}

function signHs256(header, payload, key) {
  return crypto.createHmac('sha256', key)
    .update(`${header}.${payload}`, 'utf8')
    .digest('base64url');
}

function signHs512(header, payload, key) {
  return crypto.createHmac('sha512', key)
    .update(`${header}.${payload}`, 'utf8')
    .digest('base64url');
}

function buildJwt(testCase, nowMs) {
  if (testCase.tokenLiteral) {
    return testCase.tokenLiteral;
  }
  const claims = testCase.claims || {};
  const payload = {};
  for (const key of ['sub', 'email', 'role', 'tv', 'sv', 'type', 'iss', 'aud', 'workspace_id']) {
    if (key in claims) {
      payload[key] = claims[key];
    }
  }
  const nowSeconds = Math.floor(nowMs / 1000);
  for (const [claim, offsetKey] of [
    ['iat', 'iatOffsetSeconds'],
    ['nbf', 'nbfOffsetSeconds'],
    ['exp', 'expOffsetSeconds'],
  ]) {
    if (offsetKey in claims) {
      payload[claim] = nowSeconds + claims[offsetKey];
    }
  }
  const algorithm = testCase.algorithm || 'HS256';
  const header = base64urlJson({ alg: algorithm, typ: 'JWT' });
  const body = base64urlJson(payload);
  const signingKey = testCase.signingKey
    || (testCase.kind === 'refresh' ? 'refresh_hmac_sha256' : 'access_hmac_sha256');
  let key;
  if (signingKey === 'access_hmac_sha256') {
    key = accessKey;
  } else if (signingKey === 'wrong_access_hmac_sha256') {
    key = wrongAccessKey;
  } else if (signingKey === 'wrong_alg_hmac_sha512') {
    key = wrongAlgKey;
  } else if (signingKey === 'refresh_hmac_sha256') {
    key = refreshKey;
  } else {
    throw new Error(`unknown signingKey '${signingKey}'`);
  }
  const signature = algorithm === 'HS512'
    ? signHs512(header, body, key)
    : signHs256(header, body, key);
  return `${header}.${body}.${signature}`;
}

function decodePart(part, where) {
  try {
    return JSON.parse(Buffer.from(part, 'base64url').toString('utf8'));
  } catch {
    throw new Error(`${where}: malformed JSON part`);
  }
}

function verifyHs256(token, key, nowMs) {
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[2]) {
    return null;
  }
  const header = decodePart(parts[0], 'jwt.header');
  if (header.alg !== 'HS256') {
    return null;
  }
  const expected = Buffer.from(signHs256(parts[0], parts[1], key), 'base64url');
  const actual = Buffer.from(parts[2], 'base64url');
  if (expected.length !== actual.length || !crypto.timingSafeEqual(expected, actual)) {
    return null;
  }
  const payload = decodePart(parts[1], 'jwt.payload');
  if (typeof payload.exp === 'number' && nowMs > payload.exp * 1000) {
    return null;
  }
  if (typeof payload.nbf === 'number' && nowMs < payload.nbf * 1000) {
    return null;
  }
  return payload;
}

function userIsUsable(user) {
  return user
    && user.exists === true
    && user.status === 'ACTIVE'
    && user.deleted !== true;
}

function evaluateJwt(testCase) {
  const nowMs = testCase.timeMode === 'fixed' ? fixedNowMs : Date.now();
  const token = buildJwt(testCase, nowMs);
  const key = testCase.kind === 'refresh' ? refreshKey : accessKey;
  if (!verifyHs256(token, key, nowMs)) {
    return false;
  }
  const parts = token.split('.');
  const payload = decodePart(parts[1], `${testCase.id}.payload`);
  const user = testCase.user;
  if (!userIsUsable(user)) {
    return false;
  }
  if (testCase.kind === 'access') {
    if (typeof payload.sub !== 'string' || !uuidPattern.test(payload.sub)) {
      return false;
    }
    return typeof payload.tv === 'number' && payload.tv === user.tokenVersion;
  }
  if (payload.type !== 'refresh') {
    return false;
  }
  return typeof payload.sv === 'number' && payload.sv === user.sessionVersion;
}

for (const [index, testCase] of jwt.cases.entries()) {
  const where = `jwt.cases[${index}]`;
  requireString(testCase.id, where);
  registerId(testCase.id, 'jwt');
  rejectUnknownFields(testCase, jwtCaseFields, where);
  requireString(testCase.category, `${where}.category`);
  check(testCase.kind === 'access' || testCase.kind === 'refresh', `${where}.kind`);
  check(testCase.expect === 'accept' || testCase.expect === 'reject', `${where}.expect`);
  check(testCase.timeMode === 'relative' || testCase.timeMode === 'fixed', `${where}.timeMode`);
  check(testCase.algorithm === undefined || ['HS256', 'HS512', 'none'].includes(testCase.algorithm),
    `${where}.algorithm`);
  jwtCategories.add(testCase.category);
  if (testCase.gapId) {
    check(gaps.has(testCase.gapId), `${where}.gapId '${testCase.gapId}' is not declared in manifest.knownGaps`);
  }
  if (testCase.user) {
    rejectUnknownFields(testCase.user, jwtUserFields, `${where}.user`);
    check(testCase.user.status === 'ACTIVE' || testCase.user.status === 'DISABLED',
      `${where}.user.status`);
  }
  if (testCase.claims) {
    rejectUnknownFields(testCase.claims, jwtClaimFields, `${where}.claims`);
  }
  const actual = evaluateJwt(testCase) ? 'accept' : 'reject';
  check(actual === testCase.expect, `${testCase.id}: expected ${testCase.expect}, got ${actual}`);
  if (testCase.expect === 'reject' && testCase.problemCode !== undefined) {
    check(testCase.problemCode === 'AUTHORIZATION_REQUIRED', `${testCase.id}.problemCode`);
  }
}

// ---------- BCrypt ----------
const bcryptFields = new Set([
  'id', 'category', 'operation', 'password', 'hash', 'cost', 'expect', 'upgradeEncoding',
  'note', 'diagnosticCode', 'exception', 'encodedLength', 'encodedPrefix', 'passwordBytes',
]);
const bcryptCategories = new Set();
const bcryptById = new Map();
const bcryptHashPattern = /^\$2[aby]\$(\d{2})\$[./A-Za-z0-9]{53}$/;

for (const [index, vector] of bcrypt.vectors.entries()) {
  const where = `bcrypt.vectors[${index}]`;
  requireString(vector.id, where);
  registerId(vector.id, 'bcrypt');
  rejectUnknownFields(vector, bcryptFields, where);
  requireString(vector.category, `${where}.category`);
  check(vector.operation === 'matches' || vector.operation === 'encode', `${where}.operation`);
  bcryptCategories.add(vector.category);
  bcryptById.set(vector.id, vector);
  check(vector.expect === 'match' || vector.expect === 'mismatch' || vector.expect === 'accept'
    || vector.expect === 'error', `${where}.expect`);
  if (vector.operation === 'matches' && vector.hash) {
    const match = bcryptHashPattern.exec(vector.hash);
    if (vector.expect === 'match') {
      check(match !== null, `${vector.id}: expected a 60-character bcrypt hash`);
      if (match) {
        check(Number(match[1]) === vector.cost, `${vector.id}: hash cost does not match cost field`);
        const shouldUpgrade = Number(match[1]) < bcrypt.defaultStrength;
        check(vector.upgradeEncoding === shouldUpgrade, `${vector.id}: upgradeEncoding mismatch`);
      }
    }
  }
  if (vector.operation === 'encode') {
    check(typeof vector.password === 'string', `${vector.id}: encode password must be a string`);
    const bytes = Buffer.byteLength(vector.password || '', 'utf8');
    check(bytes === vector.passwordBytes, `${vector.id}: passwordBytes expected ${vector.passwordBytes}, got ${bytes}`);
    if (vector.expect === 'accept') {
      check(bytes <= bcrypt.maxInputBytes, `${vector.id}: accepted password exceeds maxInputBytes`);
      check(vector.encodedLength === 60, `${vector.id}: encodedLength`);
      check(typeof vector.encodedPrefix === 'string' && vector.encodedPrefix.startsWith('$2a$'),
        `${vector.id}: encodedPrefix`);
    } else {
      check(bytes > bcrypt.maxInputBytes, `${vector.id}: rejected password must exceed maxInputBytes`);
      check(vector.exception === 'IllegalArgumentException', `${vector.id}: exception`);
    }
  }
}

const cost10 = bcryptById.get('bcrypt.cost10.match');
const cost4 = bcryptById.get('bcrypt.cost4.match');
const prefix2b = bcryptById.get('bcrypt.2b-prefix');
check(cost10 && cost4 && prefix2b, 'bcrypt cost/prefix vectors are required');
if (cost10 && prefix2b) {
  check(prefix2b.hash === cost10.hash.replace('$2a$', '$2b$'),
    'bcrypt.2b-prefix must carry the same synthetic digest body as the cost-10 vector');
}
check(cost10 && cost10.upgradeEncoding === false, 'bcrypt cost-10 must not request upgrade');
check(cost4 && cost4.upgradeEncoding === true, 'bcrypt cost-4 must request upgrade');

// ---------- Atom decisions ----------
const atomCaseFields = new Set([
  'id', 'category', 'gate', 'expect', 'note', 'levels', 'request', 'diagnosticCode', 'problemCode',
  'atom', 'scopeType', 'resource', 'atoms', 'check', 'input', 'canonicalJson', 'sha256',
]);
const atomFields = new Set(['actionClass', 'resource']);
const levelFields = new Set(['name', 'atoms']);
const requestFields = new Set(['tool', 'actionClasses', 'resources', 'shape']);
const atomCategories = new Set();
const actionAtoms = new Set(atoms.actionAtoms);
const capabilityAtoms = new Set(atoms.capabilityAtoms);
const instanceOnlyActionAtoms = new Set(atoms.instanceOnlyActionAtoms || []);
const levelNames = new Set(atoms.levelNames);

function canonicalActionName(value) {
  if (typeof value !== 'string') {
    return null;
  }
  if (value.startsWith('action:')) {
    return value;
  }
  if (value.startsWith('cap:')) {
    return value;
  }
  return actionAtoms.has(value) ? `action:${value}` : null;
}

function canonicalResource(value) {
  return value === undefined || value === null || String(value).trim() === ''
    ? '*'
    : String(value).trim();
}

function globToRegex(pattern, shape) {
  const pathSemantics = shape === 'STRUCTURED';
  let regex = '';
  for (let i = 0; i < pattern.length; i += 1) {
    const char = pattern[i];
    if (char === '*') {
      const doubleStar = i + 1 < pattern.length && pattern[i + 1] === '*';
      if (doubleStar) {
        i += 1;
      }
      regex += doubleStar || !pathSemantics ? '.*' : '[^/]*';
    } else if ('\\.[]{}()+-^$|?'.includes(char)) {
      regex += `\\${char}`;
    } else {
      regex += char;
    }
  }
  return new RegExp(`^${regex}$`);
}

function resourceMatches(patternValue, resourceValue, shape) {
  const pattern = canonicalResource(patternValue);
  const resource = canonicalResource(resourceValue);
  if (pattern === '*') {
    return true;
  }
  if (pattern === resource) {
    return true;
  }
  if (pattern.startsWith('credential:') && pattern.endsWith(':*')) {
    return resource.startsWith(pattern.slice(0, -1));
  }
  if (pattern.startsWith('fs:') && resource.startsWith('fs:')) {
    if (!pattern.includes('*') && resource.startsWith(`${pattern}/`)) {
      return true;
    }
  }
  if (pattern.includes('*')) {
    return globToRegex(pattern, shape).test(resource);
  }
  return false;
}

function atomHolds(atom, actionClass, resource, shape) {
  const canonical = canonicalActionName(atom.actionClass);
  return canonical === actionClass
    && resourceMatches(atom.resource, resource, shape);
}

function evaluateAtomCase(testCase) {
  const request = testCase.request || {};
  const shape = request.shape || 'STRUCTURED';
  const actionClasses = (request.actionClasses || []).map(canonicalActionName);
  if (actionClasses.some(value => value === null) || actionClasses.length === 0) {
    return false;
  }
  const resources = request.resources || [];
  if (resources.length === 0) {
    return false;
  }
  const levels = testCase.levels || [];
  if (levels.length === 0) {
    return false;
  }
  for (const actionClass of actionClasses) {
    for (const resource of resources) {
      for (const level of levels) {
        if (!(level.atoms || []).some(atom => atomHolds(atom, actionClass, resource, shape))) {
          return false;
        }
      }
    }
  }
  return true;
}

function evaluateScopeCase(testCase) {
  const atom = testCase.atom;
  const canonical = canonicalActionName(atom);
  if (canonical === null) {
    return false;
  }
  if (capabilityAtoms.has(atom) || canonical.startsWith('cap:')) {
    return testCase.scopeType === 'instance';
  }
  return testCase.scopeType === 'instance'
    || !instanceOnlyActionAtoms.has(canonical.slice('action:'.length));
}

function evaluateParseCase(testCase) {
  for (const atom of testCase.atoms || []) {
    const canonical = canonicalActionName(atom.actionClass);
    if (!canonical) {
      return false;
    }
    if (canonical.startsWith('action:credential_')) {
      const resource = canonicalResource(atom.resource);
      if (resource !== 'credential:*' && !/^credential:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(resource)) {
        return false;
      }
    }
  }
  return true;
}

function grantabilityOf(resource) {
  const value = String(resource || '').trim();
  if (value === '*') {
    return 'GRANTABLE';
  }
  if (!value.includes(':')) {
    return 'GRANTABLE';
  }
  const namespace = value.slice(0, value.indexOf(':'));
  if (namespace === 'fs' || namespace === 'credential' || namespace === 'skill' || namespace === 'mcp') {
    return 'GRANTABLE';
  }
  if (namespace === 'phys') {
    return 'EVALUATION_ONLY';
  }
  if (namespace === 'workspace' || namespace === 'session') {
    return 'CONTEXT_RESERVED';
  }
  return 'UNKNOWN';
}

function evaluateGrantWriteCase(testCase) {
  if (testCase.check === 'unknownNamespace') {
    return grantabilityOf(testCase.resource) !== 'UNKNOWN';
  }
  if (testCase.check === 'grantability') {
    return grantabilityOf(testCase.resource) === 'GRANTABLE';
  }
  throw new Error(`unknown grant-write check '${testCase.check}'`);
}

function canonicalizeAtomCase(testCase) {
  const levels = (testCase.input.levels || []).slice().sort((a, b) => a.name.localeCompare(b.name));
  const canonicalLevels = levels.map(level => {
    const unique = new Map();
    for (const atom of level.atoms || []) {
      const actionClass = canonicalActionName(atom.actionClass);
      const resource = canonicalResource(atom.resource);
      unique.set(`${actionClass}\u0000${resource}`, { actionClass, resource });
    }
    const rows = [...unique.values()].sort((a, b) => {
      if (a.actionClass !== b.actionClass) {
        return a.actionClass < b.actionClass ? -1 : 1;
      }
      return a.resource < b.resource ? -1 : a.resource > b.resource ? 1 : 0;
    });
    return { atoms: rows, name: level.name };
  });
  const actions = [...new Set((testCase.input.request.actionClasses || []).map(canonicalActionName))].sort();
  const resources = [...new Set((testCase.input.request.resources || []).map(item => String(item).trim()))].sort();
  return {
    levels: canonicalLevels,
    request: {
      actionClasses: actions,
      resources,
      shape: testCase.input.request.shape,
    },
  };
}

for (const [index, testCase] of atoms.cases.entries()) {
  const where = `atoms.cases[${index}]`;
  requireString(testCase.id, where);
  registerId(testCase.id, 'atoms');
  rejectUnknownFields(testCase, atomCaseFields, where);
  requireString(testCase.category, `${where}.category`);
  atomCategories.add(testCase.category);
  check(['evaluate', 'scope', 'capability', 'parse', 'grant-write', 'canonical'].includes(testCase.gate),
    `${where}.gate`);
  if (testCase.levels) {
    requireArray(testCase.levels, `${where}.levels`);
    for (const [levelIndex, level] of testCase.levels.entries()) {
      rejectUnknownFields(level, levelFields, `${where}.levels[${levelIndex}]`);
      check(levelNames.has(level.name), `${where}.levels[${levelIndex}].name`);
      for (const [atomIndex, atom] of (level.atoms || []).entries()) {
        rejectUnknownFields(atom, atomFields, `${where}.levels[${levelIndex}].atoms[${atomIndex}]`);
        check(canonicalActionName(atom.actionClass) !== null,
          `${where}.levels[${levelIndex}].atoms[${atomIndex}].actionClass`);
      }
    }
  }
  if (testCase.request) {
    rejectUnknownFields(testCase.request, requestFields, `${where}.request`);
  }
  if (testCase.atoms && testCase.gate === 'parse') {
    for (const [atomIndex, atom] of testCase.atoms.entries()) {
      rejectUnknownFields(atom, atomFields, `${where}.atoms[${atomIndex}]`);
    }
  }
  let actual;
  if (testCase.gate === 'evaluate') {
    actual = evaluateAtomCase(testCase) ? 'allow' : 'deny';
  } else if (testCase.gate === 'scope') {
    actual = evaluateScopeCase(testCase) ? 'allow' : 'deny';
  } else if (testCase.gate === 'capability') {
    actual = capabilityAtoms.has(testCase.atom) || testCase.atom.startsWith('cap:') ? 'deny' : 'allow';
  } else if (testCase.gate === 'parse') {
    actual = evaluateParseCase(testCase) ? 'allow' : 'deny';
  } else if (testCase.gate === 'grant-write') {
    actual = evaluateGrantWriteCase(testCase) ? 'allow' : 'deny';
  } else {
    const canonical = canonicalizeAtomCase(testCase);
    const canonicalJson = JSON.stringify(canonical);
    const sha256 = crypto.createHash('sha256').update(canonicalJson, 'utf8').digest('hex');
    check(canonicalJson === testCase.canonicalJson, `${testCase.id}: canonicalJson mismatch`);
    check(sha256 === testCase.sha256, `${testCase.id}: sha256 mismatch`);
    actual = canonicalJson === testCase.canonicalJson && sha256 === testCase.sha256 ? 'match' : 'mismatch';
  }
  check(actual === testCase.expect, `${testCase.id}: expected ${testCase.expect}, got ${actual}`);
}

// ---------- Manifest coverage ----------
function checkCoverage(name, actual, required) {
  for (const category of required) {
    check(actual.has(category), `${name}: missing required category '${category}'`);
  }
}

checkCoverage('jwt', jwtCategories, manifest.requiredCoverage.jwt);
checkCoverage('bcrypt', bcryptCategories, manifest.requiredCoverage.bcrypt);
checkCoverage('atoms', atomCategories, manifest.requiredCoverage.atoms);

if (failures.length > 0) {
  console.error(`auth-policy fixture check FAILED (${failures.length})`);
  for (const failure of failures) {
    console.error(`- ${failure}`);
  }
  process.exit(1);
}

console.log('auth-policy fixture check PASS');
console.log(`version=${manifest.version}`);
console.log(`jwt=${jwt.cases.length} bcrypt=${bcrypt.vectors.length} atoms=${atoms.cases.length}`);
