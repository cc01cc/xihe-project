
const ensureObject = (value) => (value && typeof value === 'object' && !Array.isArray(value) ? value : {});
const isPid = (value) => Number.isInteger(value) && value > 0;
const nonEmpty = (value) => typeof value === 'string' && value !== '';

export function buildAdoptedRecord({
  stackId,
  projectRoot,
  listeners = [],
  ports = {},
  services = [],
  previous = null,
  now = new Date(),
  isAlive = () => true,
} = {}) {
  const prev = ensureObject(previous);
  const record = {
    stackId,
    projectRoot,
    startedAt: nonEmpty(prev.startedAt) ? prev.startedAt : now.toISOString(),
    pgStarted: Boolean(prev.pgStarted),
    services: {},
  };
  for (const [service, entry] of Object.entries(ensureObject(prev.services))) {
    if (!services.includes(service)) continue;
    if (!isPid(entry?.pid) || !isAlive(entry.pid)) continue;
    record.services[service] = { ...entry };
  }
  for (const service of services) {
    const listener =
      listeners.find((entry) => entry?.service === service) ??
      listeners.find((entry) => entry?.port === ports[service]);
    if (!isPid(listener?.pid)) continue;
    record.services[service] = {
      pid: listener.pid,
      port: Number.isInteger(listener.port) ? listener.port : ports[service],
      startedAt: nonEmpty(listener.startedAt) ? listener.startedAt : now.toISOString(),
    };
  }
  return record;
}

export function deadRecordedServices({ record = null, services = [], isAlive = () => true } = {}) {
  const dead = [];
  for (const service of services) {
    const pid = record?.services?.[service]?.pid ?? null;
    if (!isPid(pid)) continue;
    if (!isAlive(pid)) dead.push({ service, pid });
  }
  return dead;
}
