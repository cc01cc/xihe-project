
export function assertEnvValues(env, label = "env") {
    if (env === null || typeof env !== "object" || Array.isArray(env)) {
        throw new TypeError(`${label}: env 必须是对象，收到 ${env === null ? "null" : Array.isArray(env) ? "array" : typeof env}`);
    }
    for (const [key, value] of Object.entries(env)) {
        if (typeof value === "string") continue;
        const shown = value === undefined ? "undefined" : value === null ? "null" : describeValue(value);
        throw new TypeError(
            `${label}: env[${JSON.stringify(key)}] 必须是 string，收到 ${value === null ? "null" : typeof value}` +
                `（${shown}）—— Node 会把它 String() 强转后传给子进程，正是 [object Object] 通道`,
        );
    }
    return env;
}

function describeValue(value) {
    if (Array.isArray(value)) return `array(length=${value.length})`;
    const ctor = value?.constructor?.name && value.constructor.name !== "Object" ? `${value.constructor.name} ` : "";
    const keys = Object.keys(value);
    const shown = keys.slice(0, 6).join(", ") + (keys.length > 6 ? `, …+${keys.length - 6}` : "");
    return `${ctor}object{${shown}}（不打印值）`;
}

export function makeChildEnv({ stackId, env = process.env, defaultEnv = "dev", extra = {} }) {
    const merged = Object.fromEntries(Object.entries(env).filter(([, value]) => value !== undefined));
    const built = {
        ...merged,
        XIHE_STACK_ID: stackId,
        XIHE_ENV: merged.XIHE_ENV ?? defaultEnv,
        ...extra,
    };
    return Object.freeze(assertEnvValues(built, `makeChildEnv(stackId=${stackId})`));
}
