// Human-readable rendering for the credential group. `printResult` calls this
// before the generic branches so `--json` stays the single machine contract.
export function formatCredentialResult(data) {
  const lines = [];
  switch (data?.kind) {
    case 'credential-list':
      lines.push(`${data.count} credential(s)`);
      for (const credential of data.credentials) {
        lines.push(`  ${credential.id} ${credential.kind} ${credential.ownerType}:${credential.ownerId} `
          + `label=${JSON.stringify(credential.label)} status=${credential.status} revision=${credential.revision} `
          + `refs=${credential.referenceCount ?? 0} fingerprint=${credential.fingerprint ?? 'unknown'}`);
      }
      return lines.join('\n');
    case 'credential-references':
      lines.push(`credential ${data.credentialId}: ${data.references.length} reference(s)`);
      for (const reference of data.references) {
        lines.push(`  ${reference.source} ${reference.subjectType}:${reference.subjectId} `
          + `${reference.actionClass}@${reference.resource}`);
      }
      return lines.join('\n');
    case 'credential-events':
      lines.push(`credential ${data.credentialId}: ${data.events.length} event(s)`);
      for (const event of data.events) {
        lines.push(`  ${event.createdAt ?? 'unknown'} ${event.eventType} actor=${event.actor ?? 'unknown'}`);
      }
      return lines.join('\n');
    case 'credential-precheck':
      lines.push(`precheck: ${data.uncovered.length} uncovered permission(s)`);
      for (const item of data.uncovered) lines.push(`  ${item}`);
      return lines.join('\n');
    case 'credential-created':
    case 'credential-replaced': {
      const c = data.credential;
      lines.push(`${data.kind === 'credential-created' ? 'created' : 'replaced'} credential ${c.id} `
        + `kind=${c.kind} owner=${c.ownerType}:${c.ownerId} status=${c.status} revision=${c.revision}`);
      return lines.join('\n');
    }
    case 'credential-delete':
      lines.push(`deleted credential ${data.credentialId}; references before=${data.previewReferences.length} `
        + `reported=${data.references.length}`);
      return lines.join('\n');
    case 'credential-bindings':
      lines.push(`${data.action} credential=${data.credentialId} workspace=${data.workspaceId} `
        + `agents=${data.agentPrincipalIds.length} bound=${data.bound}`);
      return lines.join('\n');
    case 'credential-reveal':
      if (data.mode === 'file') {
        lines.push(`revealed credential ${data.credentialId} to ${data.file.path} (${data.file.bytes} bytes, revision=${data.revision ?? 'unknown'})`);
        return lines.join('\n');
      }
      return null; // stdout mode prints the raw value in printResult
    default:
      return null;
  }
}
