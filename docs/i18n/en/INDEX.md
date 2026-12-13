---
title: xihe Documentation
category: dev-guide
lang: en
sidebar_group: "Project Overview"
skip_doc_render: true
---

# xihe Documentation

General-purpose multi-agent collaboration platform.

## Developer Guides

### Basic

- [DEV-001: System Architecture](DEV-001-system-architecture.md)
- [DEV-002: Developer Guide](DEV-002-developer-guide.md)
- [DEV-004: Logging](DEV-004-logging.md)
- [DEV-028: Project Overview](DEV-028-project-overview.md)
- [DEV-043: Runtime Modes and Parallel Stacks](DEV-043-runtime-modes.md)
- [DEV-044: Full-stack Debugging](DEV-044-fullstack-debugging.md)
- [DEV-045: Test Entry Points](DEV-045-test-entry-points.md)
- [DEV-046: Build Cache, Versioning, and Worktree](DEV-046-build-version-and-worktree.md)

### Modules

- [DEV-010: UI Architecture](DEV-010-ui-architecture.md)
- [DEV-011: UI Visual Checklist](DEV-011-ui-checklist.md)
- [DEV-016: MCP Architecture](DEV-016-mcp-architecture.md)
- [DEV-017: Session Architecture](DEV-017-session-architecture.md)
- [DEV-018: Known Issues](DEV-018-known-issues.md)
- [DEV-024: Module Authentication and Key Matrix](DEV-024-authentication-matrix.md)
- [RFC-001: Session Domain Model](RFC-001-session-domain-model.md)
- [ADR-001: Session Store Boundary](ADR-001-session-store-boundary.md)

### Testing

- [DEV-020: E2E Test Strategy](DEV-020-e2e-test-strategy.md)
- [DEV-021: Integration Test Strategy](DEV-021-integration-test-strategy.md)
- [DEV-022: Unit Test Strategy](DEV-022-unit-test-strategy.md)

### Standards

- [DEV-030: Documentation Layout and Frontmatter](DEV-030-documentation-layout-and-frontmatter.md)
- [DEV-031: Sandbox Backend Contract](DEV-031-sandbox-backend-contract.md)
- [DEV-032: Terminology (Polysemy and Synonyms)](DEV-032-terminology.md)
- [DEV-033: First Run (Gold Path)](DEV-033-first-run-gold-path.md)
- [DEV-034: Contract Map for the Four Spec Surfaces](DEV-034-spec-contract-map.md)
- [DEV-035: API Design Standard](DEV-035-api-design.md)
- [DEV-037: Authorization Model](DEV-037-authorization-model.md)
- [DEV-038: Authorization Vocabulary](DEV-038-authorization-vocabulary.md)
- [DEV-039: Principal Orchestration](DEV-039-principal-orchestration.md)
- [DEV-040: Agent Identity (principal model, credential chain, gap list)](DEV-040-agent-identity.md)

## Project SPEC (Agent/GitHub-only)

- `spec/README.md`: XH project contract entry at repository root; excluded from the documentation site
- `spec/writing-guide.md`: Chinese-first SPEC writing, profiles, Mermaid/ASCII, and verification rules

### Chinese-only guides (not translated yet)

These guides exist only as Chinese originals in [`zh-Hans`](../zh-Hans/) today. Where an English page needs one, it links to the Chinese file with a `(zh)` marker instead of keeping a stale English stub — that is the convention this tree follows (see DEV-033 and DEV-034 for examples). Gap census and per-document decisions live in this index itself: every Chinese-only guide must be
listed below, and there is no automated cross-language drift gate (a proposed `check:dev-i18n-drift`
was never built), so keeping this list true is a review duty.

- [DEV-003: Configuration Management](../zh-Hans/DEV-003-config-management.md)
- [DEV-019: Database Schema](../zh-Hans/DEV-019-database-schema.md)

These are the only two pages that exist in Chinese without an English counterpart. Earlier versions
of this list also named DEV-012, DEV-013, DEV-014, DEV-015, DEV-025, DEV-041 and DEV-042; those files
do not exist in `zh-Hans/` at all (checked with `git ls-files docs/i18n/zh-Hans` on 2026-12-14), so
the entries were inventing documents rather than tracking translation debt.

Repository READMEs are GitHub entry points, not documentation-site pages: the English one is the root `README.md` and the Chinese one is root `README.zh-Hans.md`. Both live outside `docs/i18n/`, carry no frontmatter, and are never scanned by the site (DEV-030 §1).

**English-only guides (no Chinese counterpart)** — English originals that have no Chinese page. The
ADR/RFC series is an English-first design record, so a `zh-Hans` page would be a second original
rather than a translation; the DEV pages below simply have not been translated yet. Nothing verifies
this list automatically (there is no `check:dev-i18n-drift` gate), so it is maintained by review.

- [DEV-004: Logging](DEV-004-logging.md)
- [DEV-011: UI Visual Checklist](DEV-011-ui-checklist.md)
- [DEV-016: MCP Architecture](DEV-016-mcp-architecture.md)
- [DEV-017: Session Architecture](DEV-017-session-architecture.md)
- [DEV-021: Integration Test Strategy](DEV-021-integration-test-strategy.md)
- [DEV-022: Unit Test Strategy](DEV-022-unit-test-strategy.md)
- [DEV-032: Terminology (Polysemy and Synonyms)](DEV-032-terminology.md)
- [DEV-033: First Run (Gold Path)](DEV-033-first-run-gold-path.md)
- [DEV-034: Contract Map for the Four Spec Surfaces](DEV-034-spec-contract-map.md)
- [DEV-035: API Design Standard](DEV-035-api-design.md)
- [DEV-037: Authorization Model](DEV-037-authorization-model.md)
- [DEV-038: Authorization Vocabulary](DEV-038-authorization-vocabulary.md)
- [DEV-039: Principal Orchestration](DEV-039-principal-orchestration.md)
- [DEV-040: Agent Identity](DEV-040-agent-identity.md)
- [DEV-043: Runtime Modes and Parallel Stacks](DEV-043-runtime-modes.md)
- [DEV-044: Full-stack Debugging](DEV-044-fullstack-debugging.md)
- [DEV-045: Test Entry Points](DEV-045-test-entry-points.md)
- [DEV-046: Build Cache, Versioning, and Worktree](DEV-046-build-version-and-worktree.md)

- [ADR-001: Session Store Boundary](ADR-001-session-store-boundary.md)
- [RFC-001: Session Domain Model](RFC-001-session-domain-model.md) — deprecated; kept as the historical design record, not translated.

## Contract Entry

- [API OpenAPI](../../../spec/protocol/http/openapi.yaml) and [API inventory](../../api/inventory.md) are the canonical contract for current public/internal routes and JSON fields.
- Approval, checkpoint and revert evidence for lives in M3 evidence (private archive, not published); this index does not duplicate design details.
- The sandbox backend contract (DEV-031) and terminology (DEV-032) are listed under "Standards"; PLAN narrative wording follows DEV-032.

## User Guide

- [USER-001: User Guide](USER-001-user-guide.md)

## Engineering Blog (narrative)

- [blog/](blog/README.md): design rationale and post-mortems (date-named, no DEV numbering)
