# MoonBit PostgreSQL probe

A research-only probe. It is not part of the production control plane, is not wired into the
default package build, and does not alter the main `moon.mod`.

The probe uses `moonbit-community/postgres@0.1.4`, a pure-MoonBit PostgreSQL wire client.
No C ABI or FFI is introduced.

Run it from the package root against an isolated database in a PostgreSQL 17 container that
provides pgvector:

```powershell
./scripts/pg-probe.ps1
```

The script creates a temporary database in the named container, runs the native probe, writes
`conformance/results/pg-probe.json`, then drops the temporary database. It refuses a database name
outside its reserved prefix, so it cannot attach to an existing database by accident.

The default container is `xihe-stack-8-postgres-1`; pass `-Container` to use a different
pgvector-enabled PostgreSQL 17 container. The probe uses plaintext localhost auth and `SET ROLE`
for RLS. TLS, SCRAM, a separate non-superuser login and the production Flyway schema remain
unverified.
