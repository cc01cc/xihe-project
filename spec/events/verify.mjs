import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const failures = [];
const schemaCache = new Map();
let schemaRefCount = 0;

const eventActions = new Set([
  'advise',
  'notify_human',
  'wake_agent',
  'start_agent_run',
  'start_workspace_job',
]);
const automationActions = new Set([
  'notify_human',
  'wake_agent',
  'start_agent_run',
  'start_workspace_job',
]);
const secretKeyPattern = /^(secret|token|password|passwd|api[_-]?key|authorization|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key|credential[_-]?value)$/i;
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const dateTimePattern = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/;

function fail(message) {
  failures.push(message);
}

function check(condition, message) {
  if (!condition) {
    fail(message);
  }
}

function readJson(absolutePath) {
  return JSON.parse(fs.readFileSync(absolutePath, 'utf8'));
}

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function sameJson(left, right) {
  return JSON.stringify(left) === JSON.stringify(right);
}

function loadSchema(absolutePath) {
  if (schemaCache.has(absolutePath)) {
    return schemaCache.get(absolutePath);
  }
  if (!fs.existsSync(absolutePath)) {
    throw new Error(`schema file missing: ${absolutePath}`);
  }
  const document = readJson(absolutePath);
  const entry = { document, file: absolutePath };
  schemaCache.set(absolutePath, entry);
  return entry;
}

function pointerValue(document, fragment) {
  if (fragment === '' || fragment === '#') {
    return document;
  }
  const raw = fragment.startsWith('#') ? fragment.slice(1) : fragment;
  if (!raw.startsWith('/')) {
    throw new Error(`unsupported JSON pointer fragment: ${fragment}`);
  }
  return raw
    .slice(1)
    .split('/')
    .map(part => part.replaceAll('~1', '/').replaceAll('~0', '~'))
    .reduce((value, part) => {
      if (!isObject(value) && !Array.isArray(value)) {
        throw new Error(`JSON pointer does not traverse object: ${fragment}`);
      }
      return value[part];
    }, document);
}

function resolveRef(reference, baseFile) {
  const hashIndex = reference.indexOf('#');
  const filePart = hashIndex >= 0 ? reference.slice(0, hashIndex) : reference;
  const fragment = hashIndex >= 0 ? reference.slice(hashIndex + 1) : '';
  const targetFile = filePart
    ? path.resolve(path.dirname(baseFile), filePart)
    : baseFile;
  const schema = loadSchema(targetFile).document;
  const target = pointerValue(schema, fragment);
  if (target === undefined) {
    throw new Error(`missing $ref target: ${reference}`);
  }
  return {
    file: targetFile,
    key: `${targetFile}#${fragment}`,
    schema: target,
  };
}

function walkRefs(value, file, seen) {
  if (Array.isArray(value)) {
    for (const item of value) {
      walkRefs(item, file, seen);
    }
    return;
  }
  if (!isObject(value)) {
    return;
  }
  if (typeof value.$ref === 'string') {
    const resolved = resolveRef(value.$ref, file);
    schemaRefCount += 1;
    if (!seen.has(resolved.key)) {
      seen.add(resolved.key);
      walkRefs(resolved.schema, resolved.file, seen);
    }
  }
  for (const [key, child] of Object.entries(value)) {
    if (key !== '$ref') {
      walkRefs(child, file, seen);
    }
  }
}

function matchesType(value, typeName) {
  if (typeName === 'null') {
    return value === null;
  }
  if (typeName === 'object') {
    return isObject(value);
  }
  if (typeName === 'array') {
    return Array.isArray(value);
  }
  if (typeName === 'integer') {
    return Number.isInteger(value);
  }
  if (typeName === 'number') {
    return typeof value === 'number' && Number.isFinite(value);
  }
  return typeof value === typeName;
}

function formatFailure(value, format) {
  if (typeof value !== 'string') {
    return null;
  }
  if (format === 'uuid') {
    return uuidPattern.test(value) ? null : 'expected uuid';
  }
  if (format === 'date-time') {
    return dateTimePattern.test(value) ? null : 'expected date-time';
  }
  return null;
}

function validate(value, schema, file, location, refStack = new Set()) {
  const errors = [];
  if (schema === true || schema === undefined) {
    return errors;
  }
  if (schema === false) {
    return [`${location}: rejected by false schema`];
  }
  if (!isObject(schema)) {
    return [`${location}: schema is not an object`];
  }

  if (typeof schema.$ref === 'string') {
    const resolved = resolveRef(schema.$ref, file);
    if (refStack.has(resolved.key)) {
      return errors;
    }
    const nextStack = new Set(refStack);
    nextStack.add(resolved.key);
    errors.push(...validate(value, resolved.schema, resolved.file, location, nextStack));
  }

  if (schema.type !== undefined) {
    const types = Array.isArray(schema.type) ? schema.type : [schema.type];
    if (!types.some(typeName => matchesType(value, typeName))) {
      errors.push(`${location}: expected type ${types.join('|')}`);
      return errors;
    }
  }

  if (Object.hasOwn(schema, 'const') && !sameJson(value, schema.const)) {
    errors.push(`${location}: expected const ${JSON.stringify(schema.const)}`);
  }

  if (Array.isArray(schema.enum) && !schema.enum.some(candidate => sameJson(value, candidate))) {
    errors.push(`${location}: value is not in enum`);
  }

  if (schema.allOf) {
    for (const child of schema.allOf) {
      errors.push(...validate(value, child, file, location, refStack));
    }
  }

  if (schema.anyOf) {
    const matches = schema.anyOf.filter(child => validate(value, child, file, location, refStack).length === 0);
    if (matches.length === 0) {
      errors.push(`${location}: no anyOf branch matched`);
    }
  }

  if (schema.oneOf) {
    const matches = schema.oneOf.filter(child => validate(value, child, file, location, refStack).length === 0);
    if (matches.length !== 1) {
      errors.push(`${location}: expected exactly one oneOf branch, got ${matches.length}`);
    }
  }

  if (schema.not) {
    if (validate(value, schema.not, file, location, refStack).length === 0) {
      errors.push(`${location}: matched forbidden not schema`);
    }
  }

  if (schema.if) {
    const conditionMatches = validate(value, schema.if, file, location, refStack).length === 0;
    if (conditionMatches && schema.then) {
      errors.push(...validate(value, schema.then, file, location, refStack));
    }
    if (!conditionMatches && schema.else) {
      errors.push(...validate(value, schema.else, file, location, refStack));
    }
  }

  if (typeof value === 'string') {
    if (schema.minLength !== undefined && value.length < schema.minLength) {
      errors.push(`${location}: shorter than minLength ${schema.minLength}`);
    }
    if (schema.maxLength !== undefined && value.length > schema.maxLength) {
      errors.push(`${location}: longer than maxLength ${schema.maxLength}`);
    }
    if (schema.pattern !== undefined) {
      let pattern = null;
      try {
        pattern = new RegExp(schema.pattern);
      } catch (error) {
        errors.push(`${location}: invalid pattern ${schema.pattern}`);
      }
      if (pattern && !pattern.test(value)) {
        errors.push(`${location}: does not match pattern`);
      }
    }
    if (schema.format !== undefined) {
      const formatError = formatFailure(value, schema.format);
      if (formatError) {
        errors.push(`${location}: ${formatError}`);
      }
    }
  }

  if (typeof value === 'number') {
    if (schema.minimum !== undefined && value < schema.minimum) {
      errors.push(`${location}: below minimum ${schema.minimum}`);
    }
    if (schema.maximum !== undefined && value > schema.maximum) {
      errors.push(`${location}: above maximum ${schema.maximum}`);
    }
    if (schema.exclusiveMinimum !== undefined && value <= schema.exclusiveMinimum) {
      errors.push(`${location}: not above exclusiveMinimum ${schema.exclusiveMinimum}`);
    }
    if (schema.exclusiveMaximum !== undefined && value >= schema.exclusiveMaximum) {
      errors.push(`${location}: not below exclusiveMaximum ${schema.exclusiveMaximum}`);
    }
  }

  if (Array.isArray(value)) {
    if (schema.minItems !== undefined && value.length < schema.minItems) {
      errors.push(`${location}: fewer than minItems ${schema.minItems}`);
    }
    if (schema.maxItems !== undefined && value.length > schema.maxItems) {
      errors.push(`${location}: more than maxItems ${schema.maxItems}`);
    }
    if (schema.uniqueItems === true) {
      const seen = new Set();
      for (const item of value) {
        const key = JSON.stringify(item);
        if (seen.has(key)) {
          errors.push(`${location}: duplicate array item`);
          break;
        }
        seen.add(key);
      }
    }
    if (schema.items !== undefined) {
      value.forEach((item, index) => {
        errors.push(...validate(item, schema.items, file, `${location}[${index}]`, refStack));
      });
    }
  }

  if (isObject(value)) {
    if (schema.minProperties !== undefined && Object.keys(value).length < schema.minProperties) {
      errors.push(`${location}: fewer than minProperties ${schema.minProperties}`);
    }
    if (schema.maxProperties !== undefined && Object.keys(value).length > schema.maxProperties) {
      errors.push(`${location}: more than maxProperties ${schema.maxProperties}`);
    }
    for (const requiredKey of schema.required || []) {
      if (!Object.hasOwn(value, requiredKey)) {
        errors.push(`${location}: missing required property ${requiredKey}`);
      }
    }
    const properties = schema.properties || {};
    for (const [key, child] of Object.entries(properties)) {
      if (Object.hasOwn(value, key)) {
        errors.push(...validate(value[key], child, file, `${location}.${key}`, refStack));
      }
    }
    const additionalKeys = Object.keys(value).filter(key => !Object.hasOwn(properties, key));
    if (schema.additionalProperties === false) {
      for (const key of additionalKeys) {
        errors.push(`${location}: additional property ${key} is not allowed`);
      }
    } else if (isObject(schema.additionalProperties)) {
      for (const key of additionalKeys) {
        errors.push(...validate(value[key], schema.additionalProperties, file, `${location}.${key}`, refStack));
      }
    }
  }

  return errors;
}

function scanSecrets(value, location, errors) {
  if (Array.isArray(value)) {
    value.forEach((item, index) => scanSecrets(item, `${location}[${index}]`, errors));
    return;
  }
  if (!isObject(value)) {
    return;
  }
  for (const [key, child] of Object.entries(value)) {
    if (secretKeyPattern.test(key)) {
      errors.push(`${location}.${key}: secret-bearing field is forbidden`);
    }
    scanSecrets(child, `${location}.${key}`, errors);
  }
}

function renderDedupeKey(template, event) {
  const context = { ...event, ...(isObject(event.payload) ? event.payload : {}) };
  let missing = false;
  const rendered = template.replaceAll(/\{([A-Za-z0-9_]+)\}/g, (match, key) => {
    if (!Object.hasOwn(context, key) || context[key] === null || context[key] === undefined) {
      missing = true;
      return match;
    }
    return String(context[key]);
  });
  return missing ? null : rendered;
}

function eventSemanticErrors(event, channel) {
  const errors = [];
  if (isObject(event.subject)
    && event.subject.revision !== undefined
    && event.subject.revision !== event.revision) {
    errors.push(`$.subject.revision: expected envelope revision ${event.revision}, got ${event.subject.revision}`);
  }
  if ((event.eventType === 'schedule.due' || event.eventType === 'calendar.event.starting_soon')
    && !event.occurrenceKey) {
    errors.push('$.occurrenceKey: event type requires occurrenceKey');
  }
  if (event.eventType === 'workspace.file.changed'
    && (!isObject(event.payload) || typeof event.payload.sourceEventId !== 'string')) {
    errors.push('$.payload.sourceEventId: file events require a durable sourceEventId');
  }
  if (event.eventType === 'workspace_task.completed'
    && (!isObject(event.payload) || event.payload.taskId !== event.subject?.id)) {
    errors.push('$.payload.taskId: task event must identify the subject');
  }
  if (event.eventType === 'webhook.received'
    && isObject(event.payload)
    && typeof event.payload.body === 'string'
    && Buffer.byteLength(event.payload.body, 'utf8') > 131072) {
    errors.push('$.payload.body: webhook body exceeds 131072 UTF-8 bytes');
  }
  const expected = renderDedupeKey(channel['x-xh-dedupe-template'], event);
  if (expected === null) {
    errors.push('$.dedupeKey: template references a missing field');
  } else if (expected !== event.dedupeKey) {
    errors.push(`$.dedupeKey: expected ${expected}, got ${event.dedupeKey}`);
  }
  return errors;
}

function subscriptionSemanticErrors(subscription, channelsByType) {
  const errors = [];
  const handlerKind = subscription.handler?.kind;
  const actionKind = subscription.action?.kind;
  const eventTypes = subscription.eventTypes || [];
  if (handlerKind === 'advice') {
    if (eventTypes.length !== 1 || eventTypes[0] !== 'approval.requested') {
      errors.push('$.eventTypes: advice subscriptions only accept approval.requested');
    }
    if (actionKind !== 'advise') {
      errors.push('$.action.kind: advice subscriptions require advise');
    }
  }
  if (handlerKind === 'automation' && eventTypes.includes('approval.requested')) {
    errors.push('$.eventTypes: approval.requested is advice-only');
  }
  for (const eventType of eventTypes) {
    const channel = channelsByType.get(eventType);
    if (!channel) {
      errors.push(`$.eventTypes: unknown event type ${eventType}`);
      continue;
    }
    const allowed = channel['x-xh-actions'] || [];
    if (actionKind !== 'advise' && !allowed.includes(actionKind)) {
      errors.push(`$.action.kind: ${actionKind} is not allowed for ${eventType}`);
    }
  }
  const filter = subscription.filter || {};
  if ((filter.pathPrefixes?.length || filter.changeTypes?.length)
    && !eventTypes.includes('workspace.file.changed')) {
    errors.push('$.filter: pathPrefixes/changeTypes require workspace.file.changed');
  }
  return errors;
}

function validateEventFixture(value, channelsByType, eventSchemaByType) {
  const errors = [];
  const channel = channelsByType.get(value.eventType);
  if (!channel) {
    errors.push(`$.eventType: unknown event type ${value.eventType}`);
    return errors;
  }
  const eventSchema = eventSchemaByType.get(value.eventType);
  if (!eventSchema) {
    errors.push(`$.eventType: no event schema definition for ${value.eventType}`);
    return errors;
  }
  errors.push(...validate(value, eventSchema.schema, eventSchema.file, '$'));
  errors.push(...eventSemanticErrors(value, channel));
  scanSecrets(value, '$', errors);
  return errors;
}

function validateEntry(entry, manifest, schemaFiles, channelsByType, eventSchemaByType) {
  const absoluteFile = path.resolve(here, 'fixtures', entry.file);
  const value = readJson(absoluteFile);
  let errors;
  if (entry.schema === 'event') {
    errors = validateEventFixture(value, channelsByType, eventSchemaByType);
  } else {
    const schemaPath = path.resolve(here, 'fixtures', manifest.schemas[entry.schema]);
    const schema = loadSchema(schemaPath);
    errors = validate(value, schema.document, schema.file, '$');
    if (entry.schema === 'subscription') {
      errors.push(...subscriptionSemanticErrors(value, channelsByType));
    }
    scanSecrets(value, '$', errors);
  }
  return errors;
}

function assertSchemaReferences(schemaFiles, asyncapiFile) {
  const seen = new Set();
  for (const schemaFile of schemaFiles) {
    walkRefs(loadSchema(schemaFile).document, schemaFile, seen);
  }
  walkRefs(readJson(asyncapiFile), asyncapiFile, seen);
}

function loadEventSchemaMap(asyncapi, asyncapiFile) {
  const eventSchemaByType = new Map();
  const channelsByType = new Map();
  const channelEntries = Object.entries(asyncapi.channels || {});
  check(channelEntries.length === 8, `asyncapi.channels: expected 8 channels, got ${channelEntries.length}`);

  for (const [channelName, channel] of channelEntries) {
    const eventType = channel['x-xh-event-type'];
    check(typeof eventType === 'string' && eventType.length > 0, `${channelName}.x-xh-event-type`);
    check(!channelsByType.has(eventType), `${channelName}: duplicate event type ${eventType}`);
    const messageNames = Object.keys(channel.messages || {});
    check(messageNames.length === 1, `${channelName}: expected one message`);
    const messageRef = channel.messages?.[messageNames[0]]?.$ref;
    check(typeof messageRef === 'string', `${channelName}: missing message ref`);
    if (typeof messageRef !== 'string') {
      continue;
    }
    const message = resolveRef(messageRef, asyncapiFile).schema;
    check(message.contentType === 'application/json', `${channelName}: contentType`);
    check(typeof message.payload?.$ref === 'string', `${channelName}: missing payload schema ref`);
    if (typeof message.payload?.$ref !== 'string') {
      continue;
    }
    const eventSchema = resolveRef(message.payload.$ref, asyncapiFile);
    eventSchemaByType.set(eventType, eventSchema);
    channelsByType.set(eventType, channel);
    const allowedActions = channel['x-xh-actions'];
    check(Array.isArray(allowedActions) && allowedActions.length > 0, `${channelName}.x-xh-actions`);
    for (const actionName of allowedActions || []) {
      check(eventActions.has(actionName), `${channelName}: unknown action ${actionName}`);
    }
    if (channel['x-xh-delivery'] === 'advice') {
      check(eventType === 'approval.requested', `${channelName}: advice must be approval.requested`);
      check(allowedActions.length === 1 && allowedActions[0] === 'advise',
        `${channelName}: advice channel must only allow advise`);
    } else {
      check(channel['x-xh-delivery'] === 'automation', `${channelName}: unknown delivery channel`);
      check(!allowedActions.includes('advise'), `${channelName}: automation cannot allow advise`);
      check(allowedActions.every(actionName => automationActions.has(actionName)),
        `${channelName}: automation action outside fixed set`);
    }
    check(typeof channel['x-xh-dedupe-template'] === 'string'
      && channel['x-xh-dedupe-template'].includes('{'),
    `${channelName}: dedupe template must contain placeholders`);
    check(channel['x-xh-status'] === 'active' || channel['x-xh-status'] === 'reserved',
      `${channelName}: invalid status`);
  }

  check(Object.keys(asyncapi.components?.messages || {}).length === 8,
    'asyncapi.components.messages: expected 8 messages');
  check(Object.keys(asyncapi.operations || {}).length === 8,
    'asyncapi.operations: expected 8 operations');
  for (const [operationName, operation] of Object.entries(asyncapi.operations || {})) {
    check(operation.action === 'receive', `${operationName}.action`);
    const channel = resolveRef(operation.channel?.$ref, asyncapiFile).schema;
    check(isObject(channel), `${operationName}.channel`);
    for (const messageRef of operation.messages || []) {
      check(isObject(resolveRef(messageRef.$ref, asyncapiFile).schema), `${operationName}.messages`);
    }
  }
  return { channelsByType, eventSchemaByType };
}

function checkCatalogSchemas(manifest, channelsByType) {
  const eventEnvelopePath = path.join(here, 'schemas', 'event-envelope.schema.json');
  const eventSchemaPath = path.join(here, 'schemas', 'event.schema.json');
  const subscriptionSchemaPath = path.resolve(here, 'fixtures', manifest.schemas.subscription);
  const actionSchemaPath = path.resolve(here, 'fixtures', manifest.schemas.action);
  const deliverySchemaPath = path.resolve(here, 'fixtures', manifest.schemas.delivery);
  const envelope = loadSchema(eventEnvelopePath).document;
  const eventSchema = loadSchema(eventSchemaPath).document;
  const subscription = loadSchema(subscriptionSchemaPath).document;
  const action = loadSchema(actionSchemaPath).document;
  const delivery = loadSchema(deliverySchemaPath).document;

  const envelopeEventTypes = envelope.properties?.eventType?.enum || [];
  const subscriptionEventTypes = subscription.properties?.eventTypes?.items?.enum || [];
  const channelEventTypes = [...channelsByType.keys()];
  check(sameJson([...envelopeEventTypes].sort(), [...channelEventTypes].sort()),
    'event-envelope eventType enum must match AsyncAPI channels');
  check(sameJson([...subscriptionEventTypes].sort(), [...channelEventTypes].sort()),
    'subscription eventTypes enum must match AsyncAPI channels');
  check(Object.keys(eventSchema.$defs || {}).length >= 8, 'event.schema.json must define all events');
  check(Object.keys(action.$defs || {}).length === 5, 'action.schema.json must define five actions');
  check(delivery.properties?.channel?.const === 'automation', 'delivery.channel must be automation');
  check(subscription.properties?.handler !== undefined, 'subscription.handler');
  check(subscription.properties?.action !== undefined, 'subscription.action');
  for (const requiredField of [
    'eventId',
    'eventType',
    'payloadVersion',
    'occurredAt',
    'workspaceId',
    'origin',
    'actor',
    'subject',
    'refs',
    'revision',
    'dedupeKey',
    'visibility',
    'automationDepth',
    'payload',
  ]) {
    check(envelope.required?.includes(requiredField), `event envelope missing required ${requiredField}`);
  }
}

function checkDedupeCases(manifest) {
  for (const dedupeCase of manifest.dedupeCases || []) {
    const keys = new Set();
    for (const delivery of dedupeCase.deliveries || []) {
      check(typeof delivery.subscriptionId === 'string' && delivery.subscriptionId.length > 0,
        `${dedupeCase.id}.subscriptionId`);
      check(typeof delivery.dedupeKey === 'string' && delivery.dedupeKey.length > 0,
        `${dedupeCase.id}.dedupeKey`);
      keys.add(`${delivery.subscriptionId}\u0000${delivery.dedupeKey}`);
    }
    check(keys.size === dedupeCase.expectedSideEffects,
      `${dedupeCase.id}: expected ${dedupeCase.expectedSideEffects} side effects, got ${keys.size}`);
  }
}

function checkFixtureOutcome(entry, errors) {
  if (entry.schema === 'event' && entry.file.includes('workspace-task-revision-mismatch')) {
    check(errors.some(error => error.includes('subject.revision')), `${entry.file}: revision mismatch not detected`);
  }
}

const asyncapiFile = path.join(here, 'asyncapi.json');
const asyncapi = readJson(asyncapiFile);
check(asyncapi.asyncapi?.startsWith('3.'), 'asyncapi.version must be 3.x');
check(asyncapi.info?.version === '1.0.0', 'asyncapi.info.version');

const { channelsByType, eventSchemaByType } = loadEventSchemaMap(asyncapi, asyncapiFile);
const manifest = readJson(path.join(here, 'fixtures', 'manifest.json'));
check(manifest.contract === 'event-catalog', 'fixtures.manifest.contract');
check(manifest.status === 'frozen', 'fixtures.manifest.status');

const schemaFiles = [
  path.join(here, 'schemas', 'event-envelope.schema.json'),
  path.join(here, 'schemas', 'event.schema.json'),
  path.resolve(here, 'fixtures', manifest.schemas.subscription),
  path.resolve(here, 'fixtures', manifest.schemas.action),
  path.resolve(here, 'fixtures', manifest.schemas.delivery),
];
assertSchemaReferences(schemaFiles, asyncapiFile);
checkCatalogSchemas(manifest, channelsByType);

for (const entry of manifest.valid || []) {
  const errors = validateEntry(entry, manifest, schemaFiles, channelsByType, eventSchemaByType);
  check(errors.length === 0, `${entry.file}: valid fixture rejected:\n  ${errors.join('\n  ')}`);
}

for (const entry of manifest.invalid || []) {
  const errors = validateEntry(entry, manifest, schemaFiles, channelsByType, eventSchemaByType);
  check(errors.length > 0, `${entry.file}: invalid fixture unexpectedly passed (${entry.reason})`);
  checkFixtureOutcome(entry, errors);
}

checkDedupeCases(manifest);

if (failures.length > 0) {
  console.error(`event contract check FAILED (${failures.length})`);
  for (const failure of failures) {
    console.error(`- ${failure}`);
  }
  process.exit(1);
}

console.log('event contract check PASS');
console.log(`events=${channelsByType.size} fixtures=${(manifest.valid || []).length + (manifest.invalid || []).length}`);
console.log(`dedupeCases=${(manifest.dedupeCases || []).length} schemaRefs=${schemaRefCount}`);
