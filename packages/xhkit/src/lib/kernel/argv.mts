/**
 * Declarative `--flag` parser.
 *
 * Covers the shapes hand-written parsers repeat across the repo:
 * `--flag`, `--key value`, `--key=value`, `-k value`, `--no-flag`, `--`
 * terminator, and repeated flags collected into an array.
 */

export interface ArgvErrorDetails {
    code?: string;
    flag?: string;
}

export class ArgvError extends Error {
    code: string;
    flag?: string;

    constructor(message: string, details: ArgvErrorDetails = {}) {
        super(message);
        this.name = 'ArgvError';
        this.code = details.code ?? 'E_ARGV';
        if (details.flag !== undefined) this.flag = details.flag;
    }
}

function asSet(list: readonly string[] | undefined, label: string): Set<string> {
    if (list === undefined) return new Set<string>();
    if (!Array.isArray(list)) throw new TypeError(`parse(argv, spec.${label}): expected an array`);
    return new Set(list);
}

export interface ArgvSpec {
    strings?: readonly string[];
    booleans?: readonly string[];
    repeat?: readonly string[];
    aliases?: Readonly<Record<string, string>>;
    defaults?: Record<string, unknown>;
}

export interface ArgvResult {
    values: Record<string, unknown>;
    positionals: string[];
    rest: string[];
}

/**
 * @param {string[]} argv
 * @param {{strings?: string[], booleans?: string[], repeat?: string[], aliases?: Record<string,string>, defaults?: object}} [spec]
 * @returns {{values: Record<string, unknown>, positionals: string[], rest: string[]}}
 */
export function parse(argv: readonly string[], spec: ArgvSpec = {}): ArgvResult {
    if (!Array.isArray(argv)) throw new TypeError('parse(argv): argv must be an array');
    const strings = asSet(spec.strings, 'strings');
    const booleans = asSet(spec.booleans, 'booleans');
    const repeated = asSet(spec.repeat, 'repeat');
    const aliases = spec.aliases ?? {};
    const values = { ...spec.defaults };
    const positionals = [];

    const overlap = [...strings].filter((name) => booleans.has(name));
    if (overlap.length > 0) {
        throw new TypeError(`parse(argv, spec): ${overlap.join(', ')} declared both string and boolean`);
    }

    const assign = (name: string, value: unknown): void => {
        if (repeated.has(name)) {
            const current = values[name];
            if (current === undefined) values[name] = [value];
            else if (Array.isArray(current)) current.push(value);
            else values[name] = [current, value];
            return;
        }
        values[name] = value;
    };

    const resolveName = (raw: string): string => {
        const name = Object.hasOwn(aliases, raw) ? aliases[raw] : raw;
        if (!strings.has(name) && !booleans.has(name) && !repeated.has(name)) {
            throw new ArgvError(`unknown flag --${raw}`, { code: 'E_UNKNOWN_FLAG', flag: `--${raw}` });
        }
        return name;
    };

    for (let i = 0; i < argv.length; i += 1) {
        const token = argv[i];
        if (token === '--') {
            return { values, positionals, rest: argv.slice(i + 1) };
        }
        if (!token.startsWith('-') || token === '-') {
            positionals.push(token);
            continue;
        }

        const isLong = token.startsWith('--');
        const body = token.slice(isLong ? 2 : 1);
        if (body.length === 0) throw new ArgvError('bare "--" is the terminator and must be handled first');

        const eq = body.indexOf('=');
        const rawName = eq === -1 ? body : body.slice(0, eq);
        const inlineValue = eq === -1 ? undefined : body.slice(eq + 1);

        const declaredLiteral =
            strings.has(rawName) || booleans.has(rawName) || repeated.has(rawName);
        if (!declaredLiteral && rawName.startsWith('no-') && inlineValue === undefined) {
            const name = resolveName(rawName.slice(3));
            if (!booleans.has(name)) {
                throw new ArgvError(`--no-${name} is only valid for boolean flags`, {
                    code: 'E_NEGATED_NON_BOOLEAN',
                    flag: `--no-${name}`,
                });
            }
            assign(name, false);
            continue;
        }

        const name = resolveName(rawName);
        if (booleans.has(name) && !repeated.has(name)) {
            if (inlineValue !== undefined && inlineValue !== 'true' && inlineValue !== 'false') {
                throw new ArgvError(`--${name} expects true/false, got "${inlineValue}"`, {
                    code: 'E_BAD_BOOLEAN',
                    flag: `--${name}`,
                });
            }
            assign(name, inlineValue === undefined ? true : inlineValue === 'true');
            continue;
        }

        if (inlineValue !== undefined) {
            assign(name, inlineValue);
            continue;
        }
        const next = argv[i + 1];
        if (next === undefined || (next.startsWith('-') && next !== '-')) {
            throw new ArgvError(`--${name} expects a value`, { code: 'E_MISSING_VALUE', flag: `--${name}` });
        }
        assign(name, next);
        i += 1;
    }

    return { values, positionals, rest: [] };
}
