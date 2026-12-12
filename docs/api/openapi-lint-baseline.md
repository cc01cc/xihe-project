# OpenAPI lint baseline

`check:openapi:lint` runs Redocly over the bundled contract. The gate is green only when the error
count is zero.

## Re-run

```powershell
cd A03-xihe
mise run check:openapi:lint
```

Direct invocation with a larger problem budget:

```powershell
cd packages/ui
pnpm exec redocly lint --config ../../.redocly.yaml ../../spec/protocol/http/openapi.yaml --max-problems 400
```

## Rule

- Errors: pinned at **0**. A change that adds one fails `check:openapi:lint` and `mise run validate`.
- Warnings: informational only; the gate does not pass `--max-warnings`.
- Fix the modular source under `spec/protocol/http/src/`, rebuild the bundle with
  `node packages/xhkit/src/gates/validate-openapi.mts --bundle`, then re-run the gate.
- Never hand-edit `spec/protocol/http/openapi.yaml`.
