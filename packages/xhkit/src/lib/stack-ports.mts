#!/usr/bin/env node

export const STACK_PORTS = Object.freeze({
  "stack-1": Object.freeze({ ui: 12630, cp: 12631, agent: 12632, runtime: 12633, postgres: 12634 }),
  "stack-2": Object.freeze({ ui: 12640, cp: 12641, agent: 12642, runtime: 12643, postgres: 12644 }),
  "stack-3": Object.freeze({ ui: 12650, cp: 12651, agent: 12652, runtime: 12653, postgres: 12654 }),
  "stack-4": Object.freeze({ ui: 12660, cp: 12661, agent: 12662, runtime: 12663, postgres: 12664 }),
  "stack-5": Object.freeze({ ui: 12700, cp: 12701, agent: 12702, runtime: 12703, postgres: 12704 }),
  "stack-6": Object.freeze({ ui: 12710, cp: 12711, agent: 12712, runtime: 12713, postgres: 12714 }),
  "stack-7": Object.freeze({ ui: 12730, cp: 12731, agent: 12732, runtime: 12733, postgres: 12734 }),
  "stack-8": Object.freeze({ ui: 12740, cp: 12741, agent: 12742, runtime: 12743, postgres: 12744 }),
});

export const STACK_IDS = Object.freeze(Object.keys(STACK_PORTS));
export const DEFAULT_STACK_ID = "stack-1";

export const PG_DATABASE_ENV = "XIHE_PG_DATABASE";
const PG_DATABASE_RE = /^[a-z][a-z0-9_]{0,62}$/;

export function deriveStack(stackId = DEFAULT_STACK_ID) {
  if (typeof stackId !== "string" || !Object.hasOwn(STACK_PORTS, stackId)) {
    throw new Error(`invalid XIHE_STACK_ID ${JSON.stringify(stackId)}; expected one of ${STACK_IDS.join(", ")}`);
  }
  const index = Number(stackId.slice("stack-".length));
  const ports = { ...STACK_PORTS[stackId] };
  const isDefault = index === 1;
  const suffix = String(index);
  const database = `xihe_${suffix}`;
  const derived = {
    stackId,
    index,
    base: ports.ui,
    ports,
    composeProject: isDefault ? "a03-xihe" : `xihe-stack-${suffix}`,
    containerPrefix: isDefault ? "xihe-workspace-ws_" : `xihe-ws-s${suffix}-ws_`,
    database,
    hostRoot: isDefault ? ".xihe-workspaces" : `.xihe-stacks/${suffix}/workspaces`,
    logDir: isDefault ? "logs" : `.xihe-stacks/${suffix}/logs`,
    runtimeStateDir: isDefault ? ".xihe-state" : `.xihe-stacks/${suffix}/state`,
  };
  derived.env = {
    XIHE_STACK_ID: stackId,
    XIHE_UI_PORT: String(ports.ui),
    XIHE_CP_PORT: String(ports.cp),
    XIHE_AGENT_PORT: String(ports.agent),
    XIHE_RUNTIME_PORT: String(ports.runtime),
    XIHE_PG_PORT: String(ports.postgres),
    XIHE_CP_URL: `http://localhost:${ports.cp}`,
    XIHE_CP_BASE_URL: `http://localhost:${ports.cp}`,
    XIHE_CP_CORS_ALLOWED_ORIGINS: `http://localhost:${ports.ui},http://127.0.0.1:${ports.ui}`,
    XIHE_AGENT_URL: `http://localhost:${ports.agent}/internal/v1/agent/chat`,
    XIHE_RUNTIME_URL: `http://localhost:${ports.runtime}`,
    XIHE_CP_DATASOURCE_URL: `jdbc:postgresql://localhost:${ports.postgres}/${database}`,
    XIHE_PG_DSN: `postgresql+psycopg://xihe:@localhost:${ports.postgres}/${database}`,
    XIHE_WORKSPACE_HOST_ROOT: derived.hostRoot,
    XIHE_LOG_DIR: derived.logDir,
    XIHE_RUNTIME_STATE_DIR: derived.runtimeStateDir,
    XIHE_COMPOSE_PROJECT: derived.composeProject,
    XIHE_SANDBOX_CONTAINER_PREFIX: derived.containerPrefix,
    XIHE_SANDBOX_STACK_ID: stackId,
    POSTGRES_DB: database,
  };
  return derived;
}

export function stackEnvDefaults(derived, env = process.env) {
  const applied = {};
  for (const [key, value] of Object.entries(derived.env)) {
    if (env[key] === undefined || env[key] === "") applied[key] = value;
  }
  return applied;
}

export function applyDatabaseOverride(derived, env = process.env) {
  const raw = env?.[PG_DATABASE_ENV];
  if (raw === undefined || raw === null || String(raw).trim() === "") {
    return derived;
  }
  const name = String(raw).trim();
  if (!PG_DATABASE_RE.test(name)) {
    throw new Error(
      `invalid ${PG_DATABASE_ENV} ${JSON.stringify(raw)}; expected a lowercase Postgres identifier /^[a-z][a-z0-9_]{0,62}$/`,
    );
  }
  if (name === derived.database) {
    return { ...derived, databaseSource: "derived" };
  }
  return {
    ...derived,
    database: name,
    databaseSource: "env",
    env: {
      ...derived.env,
      XIHE_CP_DATASOURCE_URL: `jdbc:postgresql://localhost:${derived.ports.postgres}/${name}`,
      XIHE_PG_DSN: `postgresql+psycopg://xihe:@localhost:${derived.ports.postgres}/${name}`,
      POSTGRES_DB: name,
    },
  };
}

export function normalizeStackArg(raw) {
  if (raw === undefined) return DEFAULT_STACK_ID;
  const value = String(raw).trim();
  return /^\d+$/.test(value) ? `stack-${value}` : value;
}
