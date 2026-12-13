/**
 * The single CLI error type: code + bounded details + optional explicit exit code.
 * Split out of provider-http.mts so the unified data client can import it without a
 * module cycle; provider-http.mts re-exports it as the CLI core surface.
 */

export class CliError extends Error {
  code: string;
  details: Record<string, unknown>;
  exitCode?: number;

  constructor(code: string, message: string, details: Record<string, unknown> = {}, exitCode?: number) {
    super(message);
    this.name = 'CliError';
    this.code = code;
    this.details = details;
    if (Number.isInteger(exitCode)) this.exitCode = exitCode;
  }
}
