-- Research-only PostgreSQL 17 + pgvector fixture for MoonBit/Go/Java parity.
-- The MoonBit probe mirrors these statements in
-- probes/pg-probe/cmd/main/main.mbt.

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE probe_tx (
  id int PRIMARY KEY,
  note text NOT NULL
);

CREATE TABLE probe_workspace (
  id int PRIMARY KEY,
  workspace_id text NOT NULL,
  body text NOT NULL
);

ALTER TABLE probe_workspace ENABLE ROW LEVEL SECURITY;
ALTER TABLE probe_workspace FORCE ROW LEVEL SECURITY;

CREATE POLICY cp_workspace_isolation ON probe_workspace
  USING (workspace_id = current_setting('app.workspace_id', true))
  WITH CHECK (workspace_id = current_setting('app.workspace_id', true));

CREATE ROLE cp_probe_app NOLOGIN;
GRANT SELECT, INSERT, UPDATE, DELETE ON probe_workspace TO cp_probe_app;

CREATE TABLE probe_embedding (
  id text PRIMARY KEY,
  embedding vector(768) NOT NULL
);

CREATE INDEX probe_embedding_l2
  ON probe_embedding USING hnsw (embedding vector_l2_ops);
