# MoonBit PostgreSQL probe

Research-only probe for task-1766. It is not part of the production control
plane, is not wired into the default package build, and does not alter the
main `moon.mod`.

The probe uses `moonbit-community/postgres@0.1.4`, a pure-MoonBit PostgreSQL
wire client. No C ABI or FFI is introduced.

Run from the package root with an isolated database and a PostgreSQL 17 image
that provides pgvector:

```powershell
./scripts/pg-probe.ps1
```

The script creates a temporary database in the named container, runs the
native probe, writes `conformance/results/pg-probe.json`, and drops the
temporary database.

The default container is `xihe-stack-8-postgres-1`; pass `-Container` to use a
different pgvector-enabled PostgreSQL 17 container. The current probe uses
plaintext localhost auth and `SET ROLE` for RLS. TLS, SCRAM, a separate
non-superuser login and production Flyway schema remain unverified.
