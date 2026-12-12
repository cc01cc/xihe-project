/**
 * Filesystem and path primitives.
 *
 * JSON writing is deterministic: UTF-8 without BOM, LF endings, one trailing
 * newline. Path containment is checked after `resolve`, so `..` cannot escape.
 */

import fs from 'node:fs';
import path from 'node:path';

export interface PathEscapeDetails {
    root?: string;
    target?: string;
}

export class PathEscapeError extends Error {
    code: 'E_PATH_ESCAPE';
    root?: string;
    target?: string;

    constructor(message: string, details: PathEscapeDetails = {}) {
        super(message);
        this.name = 'PathEscapeError';
        this.code = 'E_PATH_ESCAPE';
        if (details.root !== undefined) this.root = details.root;
        if (details.target !== undefined) this.target = details.target;
    }
}

export function toPosix(value: string): string {
    return String(value).replaceAll('\\', '/');
}

export function toLf(value: string): string {
    return String(value).replace(/\r\n?/g, '\n');
}

function stripBom(text: string): string {
    return text.charCodeAt(0) === 0xfeff ? text.slice(1) : text;
}

/**
 * @param {string} file
 * @returns {unknown}
 */
export function readJson(file: string): unknown {
    return JSON.parse(stripBom(fs.readFileSync(file, 'utf8')));
}

export interface WriteJsonOptions {
    indent?: number;
    trailingNewline?: boolean;
}

/**
 * @param {string} file
 * @param {unknown} value
 * @param {{indent?: number, trailingNewline?: boolean}} [options]
 * @returns {string} the exact text written
 */
export function writeJson(file: string, value: unknown, options: WriteJsonOptions = {}): string {
    const indent = options.indent ?? 2;
    const trailingNewline = options.trailingNewline ?? true;
    const text = `${toLf(JSON.stringify(value, null, indent))}${trailingNewline ? '\n' : ''}`;
    fs.mkdirSync(path.dirname(path.resolve(file)), { recursive: true });
    fs.writeFileSync(file, text, 'utf8');
    return text;
}

/**
 * @param {string} root
 * @param {string} target
 * @returns {boolean}
 */
export function isWithin(root: string, target: string): boolean {
    const rootAbs = path.resolve(root);
    const targetAbs = path.resolve(rootAbs, target);
    const rel = path.relative(rootAbs, targetAbs);
    if (rel === '') return true;
    return !rel.startsWith('..') && !path.isAbsolute(rel);
}

/**
 * @param {string} root
 * @param {string} target
 * @returns {string} absolute target path
 */
export function assertWithin(root: string, target: string): string {
    const rootAbs = path.resolve(root);
    const targetAbs = path.resolve(rootAbs, target);
    const rel = path.relative(rootAbs, targetAbs);
    const escaped = rel !== '' && (rel.startsWith('..') || path.isAbsolute(rel));
    if (escaped) {
        throw new PathEscapeError(`path escapes root: ${target}`, { root: rootAbs, target: targetAbs });
    }
    return targetAbs;
}
