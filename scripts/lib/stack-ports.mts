#!/usr/bin/env node

/** 一个栈的 5 个服务端口。 */
export interface StackPorts {
  ui: number;
  cp: number;
  agent: number;
  runtime: number;
  postgres: number;
}

/** `deriveStack` 的产物：一整套自洽的 stack 标识与派生值。 */
export interface DerivedStack {
  stackId: string;
  index: number;
  base: number;
  ports: StackPorts;
  composeProject: string;
  containerPrefix: string;
  database: string;
  hostRoot: string;
  logDir: string;
  runtimeStateDir: string;
  env: Record<string, string>;
  /** 只有 `applyDatabaseOverride` 写这个键：库名是派生的还是被 env 覆盖的。 */
  databaseSource?: "derived" | "env";
}

/** 环境变量表：`process.env`、测试夹具与 launch 期派生表都满足它。 */
export type EnvLike = Record<string, string | undefined | null>;

export const STACK_PORTS: Readonly<Record<string, Readonly<StackPorts>>> = Object.freeze({
  "stack-1": Object.freeze({ ui: 12630, cp: 12631, agent: 12632, runtime: 12633, postgres: 12634 }),
  "stack-2": Object.freeze({ ui: 12640, cp: 12641, agent: 12642, runtime: 12643, postgres: 12644 }),
  "stack-3": Object.freeze({ ui: 12650, cp: 12651, agent: 12652, runtime: 12653, postgres: 12654 }),
  "stack-4": Object.freeze({ ui: 12660, cp: 12661, agent: 12662, runtime: 12663, postgres: 12664 }),
  "stack-5": Object.freeze({ ui: 12700, cp: 12701, agent: 12702, runtime: 12703, postgres: 12704 }),
  "stack-6": Object.freeze({ ui: 12710, cp: 12711, agent: 12712, runtime: 12713, postgres: 12714 }),
  "stack-7": Object.freeze({ ui: 12730, cp: 12731, agent: 12732, runtime: 12733, postgres: 12734 }),
  "stack-8": Object.freeze({ ui: 12740, cp: 12741, agent: 12742, runtime: 12743, postgres: 12744 }),
});

export const STACK_IDS: readonly string[] = Object.freeze(Object.keys(STACK_PORTS));
export const DEFAULT_STACK_ID = "stack-1";

export const PG_DATABASE_ENV = "XIHE_PG_DATABASE";
const PG_DATABASE_RE = /^[a-z][a-z0-9_]{0,62}$/;

export function deriveStack(stackId: unknown = DEFAULT_STACK_ID): DerivedStack {
  if (typeof stackId !== "string" || !Object.hasOwn(STACK_PORTS, stackId)) {
    throw new Error(`invalid XIHE_STACK_ID ${JSON.stringify(stackId)}; expected one of ${STACK_IDS.join(", ")}`);
  }
  const index = Number(stackId.slice("stack-".length));
  const ports: StackPorts = { ...STACK_PORTS[stackId] };
  const isDefault = index === 1;
  const suffix = String(index);
  const database = `xihe_${suffix}`;
  const composeProject = isDefault ? "a03-xihe" : `xihe-stack-${suffix}`;
  const containerPrefix = isDefault ? "xihe-workspace-ws_" : `xihe-ws-s${suffix}-ws_`;
  const hostRoot = isDefault ? ".xihe-workspaces" : `.xihe-stacks/${suffix}/workspaces`;
  const logDir = isDefault ? "logs" : `.xihe-stacks/${suffix}/logs`;
  const runtimeStateDir = isDefault ? ".xihe-state" : `.xihe-stacks/${suffix}/state`;
  const env: Record<string, string> = {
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
    XIHE_WORKSPACE_HOST_ROOT: hostRoot,
    XIHE_LOG_DIR: logDir,
    XIHE_RUNTIME_STATE_DIR: runtimeStateDir,
    XIHE_COMPOSE_PROJECT: composeProject,
    XIHE_SANDBOX_CONTAINER_PREFIX: containerPrefix,
    XIHE_SANDBOX_STACK_ID: stackId,
    POSTGRES_DB: database,
  };
  return {
    stackId,
    index,
    base: ports.ui,
    ports,
    composeProject,
    containerPrefix,
    database,
    hostRoot,
    logDir,
    runtimeStateDir,
    env,
  };
}

export function stackEnvDefaults(derived: DerivedStack, env: EnvLike = process.env): Record<string, string> {
  const applied: Record<string, string> = {};
  for (const [key, value] of Object.entries(derived.env)) {
    if (env[key] === undefined || env[key] === "") applied[key] = value;
  }
  return applied;
}

export function applyDatabaseOverride(derived: DerivedStack, env: EnvLike = process.env): DerivedStack {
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

export function normalizeStackArg(raw: string | null | undefined): string {
  if (raw === undefined) return DEFAULT_STACK_ID;
  const value = String(raw).trim();
  return /^\d+$/.test(value) ? `stack-${value}` : value;
}
