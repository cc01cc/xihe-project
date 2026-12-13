import {
  CliError,
  confirmAction,
  normalizeScope,
  requestJson,
  requireOption,
} from './provider-http.mts';
import {
  DEFAULT_CONNECTION_KEY,
  connectionResult,
  createConnection,
  findMatchingConnections,
  getProviderCatalog,
  listConnections,
  readApiKey,
  resolveModelSettings,
  safeConnection,
  validateConnectionKey,
  validateProviderBaseUrl,
  verificationFailureSuffix,
  verifyConnection,
} from './provider-account.mts';

export async function addProvider({ apiBase, fetchImpl, env, options, positionals, token, promptSecret }: any) {
  if (positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'provider add requires one provider ID.');
  const providerId = positionals[0];
  const scope = normalizeScope(options['--scope']);
  const label = requireOption(options, '--label');
  // Validated before the catalog fetch on purpose: an illegal slug is a usage error (exit 2) and
  // must not cost a round trip, so the user learns about it without any request being sent.
  const connectionKey = options['--connection-key'] ?? DEFAULT_CONNECTION_KEY;
  validateConnectionKey(connectionKey);
  const catalogEntries = await getProviderCatalog({ apiBase, fetchImpl, token });
  const catalog = catalogEntries.find((entry) => entry?.id === providerId);
  if (!catalog) throw new CliError('UNSUPPORTED_PROVIDER', 'Provider ID is not present in the CP catalog.');
  const modelSettings = resolveModelSettings(catalog, options);
  validateProviderBaseUrl(catalog, options['--base-url']);
  const apiKey = catalog.credential?.required === false
    ? undefined
    : await readApiKey(providerId, options, env, promptSecret);

  let created;
  try {
    created = await createConnection({ apiBase, fetchImpl, token, providerId, scope, label, apiKey, baseUrl: options['--base-url'], catalog, connectionKey, ...modelSettings });
  } catch (error) {
    if (error.code === 'OPERATION_OUTCOME_UNKNOWN') {
      let matches = [];
      try { matches = findMatchingConnections(await listConnections({ apiBase, fetchImpl, token }), providerId, scope); } catch { /* preserve unknown outcome */ }
      throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'Create response was lost; inspect provider list before retrying.', { matches: matches.map((item) => item.id) });
    }
    if (error.code === 'PROVIDER_CONNECTION_LABEL_CONFLICT') {
      throw new CliError(
        'PROVIDER_CONNECTION_LABEL_CONFLICT',
        'Another connection for this provider already uses this label; choose a different --label.',
        { field: 'label' },
      );
    }
    if (error.code === 'PROVIDER_CONNECTION_KEY_CONFLICT') {
      // Never silently rename: the key is the identity other surfaces (bindings, profiles, model
      // selection) resolve against, so a quiet substitution would leave the user with a connection
      // that does not match what they asked for. Name the next step instead.
      throw new CliError(
        'PROVIDER_CONNECTION_KEY_CONFLICT',
        `A connection for this provider already uses connection key "${connectionKey}". `
        + 'Pass --connection-key <slug> to create an additional connection under a different key.',
        { field: 'connectionKey', connectionKey },
      );
    }
    if (error.status === 400 || error.code === 'PROVIDER_CONNECTION_INVALID') {
      throw new CliError('PROVIDER_CONNECTION_CREATE_REJECTED', 'CP rejected connection creation; check provider list and use provider update only with its explicit ID.');
    }
    throw error;
  }

  try {
    return connectionResult(await verifyConnection({ apiBase, fetchImpl, token, id: created.id }), 'created-and-verified');
  } catch (error) {
    throw new CliError(
      'PROVIDER_VERIFY_FAILED',
      `Connection was created but did not verify${verificationFailureSuffix(error, created)}; `
      + 'it was kept for explicit recovery.',
      {
        connection: created,
        providerErrorCode: error.details?.providerErrorCode ?? error.code,
      },
    );
  }
}

export async function updateProvider({ apiBase, fetchImpl, env, options, positionals, token, promptSecret }: any) {
  if (positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'provider update requires one connection ID.');
  const id = positionals[0];
  const current = (await listConnections({ apiBase, fetchImpl, token })).find((item) => item.id === id);
  if (!current) throw new CliError('NOT_FOUND', 'Provider connection is not visible to the authenticated user.');
  const catalog = (await getProviderCatalog({ apiBase, fetchImpl, token })).find((entry) => entry?.id === current.providerId);
  if (!catalog) throw new CliError('UNSUPPORTED_PROVIDER', 'Connection provider is not present in the CP catalog.');
  validateProviderBaseUrl(catalog, options['--base-url']);
  const fields: any = {};
  if (options['--label']) fields.label = options['--label'];
  if (options['--base-url']) fields.baseUrl = options['--base-url'];
  if (options['--models'] !== undefined) {
    const settings = resolveModelSettings(catalog, options);
    fields.manualModels = settings.manualModels;
  }
  if (Object.hasOwn(options, '--api-key-env')) {
    fields.apiKey = await readApiKey(current.providerId, options, env, promptSecret);
  }
  if (typeof fields.apiKey === 'string' && fields.apiKey.trim() === '') {
    throw new CliError('API_KEY_REQUIRED', 'Provider API key must not be empty.');
  }
  if (Object.keys(fields).length === 0) {
    throw new CliError('INVALID_ARGUMENT', 'Provide --label, --base-url, --models, or --api-key-env to update the connection.');
  }

  let updated;
  try {
    const response = await requestJson(`/api/v1/provider-connections/${encodeURIComponent(id)}`, {
      apiBase, fetchImpl, token, method: 'PATCH', body: fields,
    });
    updated = safeConnection(response);
  } catch (error) {
    if (error.code === 'PROVIDER_CONNECTION_LABEL_CONFLICT') {
      throw new CliError(
        'PROVIDER_CONNECTION_LABEL_CONFLICT',
        'Another connection for this provider already uses this label; choose a different --label.',
        { field: 'label' },
      );
    }
    // A 400 here is a rejected request (for example an invalid
    // label), not "CP accepted the update but returned an invalid view".
    if (error.status === 400 || error.code === 'PROVIDER_CONNECTION_INVALID') {
      throw new CliError(
        'PROVIDER_CONNECTION_UPDATE_REJECTED',
        'CP rejected the connection update; no change was applied. Check the field values and retry.',
      );
    }
    if (error.code === 'OPERATION_OUTCOME_UNKNOWN') {
      let current;
      try { current = (await listConnections({ apiBase, fetchImpl, token })).find((item) => item.id === id); } catch { /* preserve unknown outcome */ }
      throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'Update response was lost; inspect the listed connection and verify it explicitly. The update was not replayed.', { connection: current ?? { id } });
    }
    throw error;
  }

  try {
    return connectionResult(await verifyConnection({ apiBase, fetchImpl, token, id }), 'updated-and-verified');
  } catch (error) {
    throw new CliError(
      'PROVIDER_VERIFY_FAILED',
      `Connection was updated but did not verify${verificationFailureSuffix(error, updated)}; `
      + 'it was kept for explicit recovery.',
      {
        connection: updated,
        providerErrorCode: error.details?.providerErrorCode ?? error.code,
      },
    );
  }
}

export async function listProviderConnections({ apiBase, fetchImpl, options, token }: any) {
  let connections = await listConnections({ apiBase, fetchImpl, token });
  if (options['--scope']) {
    const scope = normalizeScope(options['--scope']);
    connections = connections.filter((connection) => connection.scope === scope);
  }
  return { connections };
}

export async function initProvider({ apiBase, fetchImpl, env, options, positionals, token, promptSecret }: any) {
  if (positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'Use --provider and --scope with dev init.');
  const providerId = requireOption(options, '--provider');
  const scope = normalizeScope(options['--scope']);
  const connectionKey = options['--connection-key'] ?? DEFAULT_CONNECTION_KEY;
  validateConnectionKey(connectionKey);
  const matches = findMatchingConnections(await listConnections({ apiBase, fetchImpl, token }), providerId, scope);
  if (matches.length > 1) throw new CliError('CONNECTION_MATCH_AMBIGUOUS', 'More than one visible connection matched provider and scope.');
  if (matches.length === 1) {
    const warnings = options['--api-key-env'] || options['--label'] || options['--base-url']
      || options['--models'] || options['--connection-key']
      ? ['Existing connection was reused unchanged; use provider update <id> to change it.'
        + ' A connection key is immutable identity, so a different key needs provider add --connection-key <slug>.']
      : [];
    return connectionResult(await verifyConnection({ apiBase, fetchImpl, token, id: matches[0].id }), 'reused-and-verified', warnings);
  }

  const label = requireOption(options, '--label');
  const catalogEntries = await getProviderCatalog({ apiBase, fetchImpl, token });
  const catalog = catalogEntries.find((entry) => entry?.id === providerId);
  if (!catalog) throw new CliError('UNSUPPORTED_PROVIDER', 'Provider ID is not present in the CP catalog.');
  const modelSettings = resolveModelSettings(catalog, options);
  validateProviderBaseUrl(catalog, options['--base-url']);
  const apiKey = catalog.credential?.required === false
    ? undefined
    : await readApiKey(providerId, options, env, promptSecret);

  let created;
  try {
    created = await createConnection({ apiBase, fetchImpl, token, providerId, scope, label, apiKey, baseUrl: options['--base-url'], catalog, connectionKey, ...modelSettings });
  } catch (error) {
    // dev init is the idempotent bootstrap, so a 409 key conflict usually means a concurrent init
    // won the race: reconcile by reuse instead of failing. provider add is create-only and reports
    // the conflict instead (see addProvider), which is why the two paths answer differently.
    if (error.code === 'OPERATION_OUTCOME_UNKNOWN' || error.status === 400 || error.status === 409
      || error.code === 'PROVIDER_CONNECTION_KEY_CONFLICT' || error.code === 'PROVIDER_CONNECTION_INVALID') {
      let concurrent = [];
      try { concurrent = findMatchingConnections(await listConnections({ apiBase, fetchImpl, token }), providerId, scope); } catch { /* preserve create failure */ }
      if (concurrent.length === 1) {
        return connectionResult(await verifyConnection({ apiBase, fetchImpl, token, id: concurrent[0].id }), 'reused-after-create-conflict', [
          'A matching connection appeared during create; it was reused and not updated.',
        ]);
      }
      if (error.code === 'OPERATION_OUTCOME_UNKNOWN') {
        throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'Create response was lost and no matching connection could be confirmed; inspect provider list before retrying.', { matches: concurrent.map((item) => item.id) });
      }
      if (error.code === 'PROVIDER_CONNECTION_KEY_CONFLICT' && concurrent.length === 0) {
        throw new CliError(
          'PROVIDER_CONNECTION_KEY_CONFLICT',
          `Connection key "${connectionKey}" is already taken by a connection that is not visible for reuse for this scope. `
          + 'Run provider add --connection-key <slug> to create one under a different key.',
          { field: 'connectionKey', connectionKey },
        );
      }
    }
    throw error;
  }
  try {
    return connectionResult(await verifyConnection({ apiBase, fetchImpl, token, id: created.id }), 'created-and-verified');
  } catch (error) {
    throw new CliError(
      'PROVIDER_VERIFY_FAILED',
      `Connection was created but did not verify${verificationFailureSuffix(error, created)}; `
      + 'rerun dev init or use provider verify.',
      {
        connection: created,
        providerErrorCode: error.details?.providerErrorCode ?? error.code,
      },
    );
  }
}

// Delete-impact first, explicit confirmation, then DELETE.
// Only structural fields are projected from the impact view so arbitrary CP
// internals never reach the terminal.
export function deleteImpactView(impact) {
  const view: any = {};
  for (const field of ['connectionId', 'providerId', 'connectionKey', 'bindingCount', 'profileCount', 'sessionCount', 'blocked']) {
    const value = impact?.[field];
    if (typeof value === 'string' && value.length <= 128) view[field] = value;
    else if (typeof value === 'number' && Number.isSafeInteger(value)) view[field] = value;
    else if (typeof value === 'boolean') view[field] = value;
  }
  if (Array.isArray(impact?.bindingUserScopes)) view.bindingUserScopeCount = impact.bindingUserScopes.length;
  if (Array.isArray(impact?.profileScopes)) view.profileScopeCount = impact.profileScopes.length;
  return view;
}

export async function deleteProvider({
  apiBase,
  fetchImpl,
  token,
  id,
  yes = false,
  confirm = confirmAction,
  stdin,
  stderr = process.stderr,
  stdout = process.stdout,
  json = false,
}: any) {
  const impact = await requestJson(`/api/v1/provider-connections/${encodeURIComponent(id)}/delete-impact`, {
    apiBase,
    fetchImpl,
    token,
  });
  const view: any = deleteImpactView(impact);
  if (!json) {
    stdout.write(`Delete impact ${view.connectionId ?? id}: provider=${view.providerId ?? 'unknown'} `
      + `bindings=${view.bindingCount ?? 0} profiles=${view.profileCount ?? 0} `
      + `sessions=${view.sessionCount ?? 0} blocked=${view.blocked === true}\n`);
  }
  if (!yes) {
    await confirm({
      message: `Delete provider connection ${view.connectionId ?? id} `
        + `(bindings=${view.bindingCount ?? 0}, sessions=${view.sessionCount ?? 0})?`,
      stdin,
      output: stderr,
    });
  }
  try {
    await requestJson(`/api/v1/provider-connections/${encodeURIComponent(id)}`, {
      apiBase,
      fetchImpl,
      token,
      method: 'DELETE',
      problemFields: ['sessionCount', 'connectionId'],
    });
  } catch (error) {
    if (error.code === 'CONNECTION_IN_USE') {
      throw new CliError('CONNECTION_IN_USE', 'The provider connection is still referenced; nothing was deleted.', {
        status: error.details?.status,
        requestId: error.details?.requestId,
        sessionCount: error.details?.sessionCount,
        connectionId: error.details?.connectionId,
      });
    }
    throw error;
  }
  return { action: 'deleted', connectionId: id, impact: view };
}

// CLI core and the login/connection surface live in provider-http.mts / provider-account.mts;
// re-exported here so `./provider.mts` stays the single import surface for every command module.
export {
  CliError,
  PROVIDER_CONNECTION_STATUS_READY,
  confirmAction,
  createDataClient,
  exitCodeFor,
  getApiBase,
  normalizeScope,
  parseOptions,
  parsePositiveInt,
  parseRetryAfterMs,
  readResponseText,
  requestJson,
  requestText,
  requireOption,
  resolveBaseUrl,
  safeProblemFields,
} from './provider-http.mts';
export {
  CONNECTION_KEY_PATTERN,
  DEFAULT_CONNECTION_KEY,
  connectionResult,
  createConnection,
  findMatchingConnections,
  getProviderCatalog,
  listConnections,
  login,
  parseManualModels,
  promptSecret,
  readApiKey,
  safeConnection,
  validateBaseUrl,
  validateConnectionKey,
  verifyConnection,
} from './provider-account.mts';
