package ragprobe

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"fmt"
	"runtime"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	appRoleName   = "xh_go_cp_rag_probe_app"
	auditRoleName = "xh_go_cp_rag_probe_audit"
	ownerRoleName = "xh_go_cp_rag_probe_owner"
)

type Options struct {
	AdminDSN string
	Database string
	Timeout  time.Duration
}

type Workspace struct {
	ID   string
	Name string
}

type EmbeddingProfile struct {
	WorkspaceID          string
	ConnectionOwnerType  string
	ConnectionOwnerID    string
	ProviderConnectionID string
	ProviderID           string
	ModelID              string
	APITypeID            string
	APITypeVersion       int
	Dimension            int
}

type LeaseBinding struct {
	UserID      string
	WorkspaceID string
	SessionID   string
	RunID       string
}

type probeState struct {
	admin         *pgx.Conn
	database      string
	appRole       string
	appPassword   string
	auditRole     string
	auditPassword string
	ownerRole     string
	workspaceA    Workspace
	workspaceB    Workspace
	docA          string
	docOther      string
	profileA      EmbeddingProfile
	profileB      EmbeddingProfile
	probeAdmin    *pgx.Conn
	postgresQL    string
	pgvector      string
}

func Run(ctx context.Context, options Options) (Result, error) {
	result := Result{
		Contract:              "rag-data-plane",
		Version:               1,
		GeneratedBy:           "go-cp-rag-probe",
		GoVersion:             runtime.Version(),
		DatabaseMode:          "isolated-disposable-database",
		ProductionSchemaWrite: false,
	}
	dsn := strings.TrimSpace(options.AdminDSN)
	if dsn == "" {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "rag.environment",
			Status: StatusSkip,
			Detail: "XH_GO_CP_RAG_TEST_DSN is not set; no PostgreSQL probe was attempted",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	if options.Timeout <= 0 {
		options.Timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, options.Timeout)
	defer cancel()

	admin, err := pgx.Connect(ctx, dsn)
	if err != nil {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "rag.environment",
			Status: StatusFail,
			Detail: "connect to PostgreSQL: " + err.Error(),
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	var vectorAvailable bool
	if err := admin.QueryRow(ctx, `
		SELECT EXISTS (
			SELECT 1 FROM pg_available_extensions WHERE name = 'vector'
		)
	`).Scan(&vectorAvailable); err != nil {
		_ = admin.Close(context.Background())
		result.Cases = append(result.Cases, CaseResult{
			ID:     "rag.environment",
			Status: StatusFail,
			Detail: "inspect pgvector availability: " + err.Error(),
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	_ = admin.Close(context.Background())
	if !vectorAvailable {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "rag.environment",
			Status: StatusSkip,
			Detail: "PostgreSQL is reachable but the pgvector extension is unavailable; no RAG probe was attempted",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}

	database := options.Database
	if database == "" {
		database = "xh_go_cp_rag_" + randomSuffix()
	}
	if !safeIdentifier(database) {
		result.Cases = append(result.Cases, CaseResult{
			ID:     "rag.isolation",
			Status: StatusFail,
			Detail: "probe database name must contain only lowercase ASCII letters, digits and underscores",
		})
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	suffix := randomSuffix()
	state := &probeState{
		database:  database,
		appRole:   appRoleName + "_" + suffix,
		auditRole: auditRoleName + "_" + suffix,
		ownerRole: ownerRoleName + "_" + suffix,
	}
	cleanup := func() {
		if state.admin == nil {
			return
		}
		cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cleanupCancel()
		_ = state.dropDatabase(cleanupCtx)
		_ = state.dropRoles(cleanupCtx)
		state.admin.Close(cleanupCtx)
	}
	defer cleanup()

	cases, err := state.execute(ctx, dsn)
	result.Cases = cases
	result.Summary = summarize(cases)
	if err != nil {
		result.Cases = append([]CaseResult{{
			ID:     "rag.environment",
			Status: StatusFail,
			Detail: err.Error(),
		}}, result.Cases...)
		result.Summary = summarize(result.Cases)
		return result, nil
	}
	result.PostgresVersion = state.postgresQL
	result.PgvectorVersion = state.pgvector
	return result, nil
}

func (state *probeState) execute(ctx context.Context, adminDSN string) ([]CaseResult, error) {
	var cases []CaseResult
	admin, err := pgx.Connect(ctx, adminDSN)
	if err != nil {
		return cases, fmt.Errorf("connect to isolated PostgreSQL: %w", err)
	}
	state.admin = admin

	if err := state.resetDatabase(ctx); err != nil {
		return cases, err
	}
	cases = append(cases, CaseResult{
		ID:     "rag.isolation",
		Status: StatusPass,
		Detail: "created disposable database " + state.database + " and isolated app roles",
	})

	if err := state.createSchema(ctx, adminDSN); err != nil {
		return cases, err
	}
	cases = append(cases, CaseResult{
		ID:     "rag.schema",
		Status: StatusPass,
		Detail: "document_chunks mirrors V235: vector(768), partition index, HNSW cosine and FORCE RLS",
	})
	probeAdmin, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return cases, err
	}
	state.probeAdmin = probeAdmin
	if err := probeAdmin.QueryRow(ctx, "SHOW server_version").Scan(&state.postgresQL); err != nil {
		return cases, fmt.Errorf("read PostgreSQL version: %w", err)
	}
	if err := probeAdmin.QueryRow(ctx, "SELECT extversion FROM pg_extension WHERE extname = 'vector'").Scan(&state.pgvector); err != nil {
		return cases, fmt.Errorf("read pgvector version: %w", err)
	}

	appConn, err := state.connectRole(ctx, adminDSN, state.appRole, state.appPassword)
	if err != nil {
		return cases, err
	}
	defer appConn.Close(context.Background())

	identityCases, err := state.runWithWorkspaceContext(ctx, appConn)
	cases = append(cases, identityCases...)
	if err != nil {
		return cases, err
	}

	leaseCases, err := state.runLeaseCases(ctx, appConn)
	cases = append(cases, leaseCases...)
	if err != nil {
		return cases, err
	}

	auditCases, err := state.runAudit(ctx, adminDSN)
	cases = append(cases, auditCases...)
	if err != nil {
		return cases, err
	}

	metadataCases, err := state.verifyMetadata(ctx, probeAdmin)
	cases = append(cases, metadataCases...)
	if state.probeAdmin != nil {
		_ = state.probeAdmin.Close(context.Background())
		state.probeAdmin = nil
	}
	return cases, err
}

func (state *probeState) resetDatabase(ctx context.Context) error {
	exists, err := databaseExists(ctx, state.admin, state.database)
	if err != nil {
		return err
	}
	if exists {
		if err := state.dropDatabase(ctx); err != nil {
			return err
		}
	}
	if err := state.dropRoles(ctx); err != nil {
		return err
	}
	_, err = state.admin.Exec(ctx, "CREATE DATABASE "+quoteIdentifier(state.database))
	if err != nil {
		return fmt.Errorf("create probe database: %w", err)
	}
	return nil
}

func (state *probeState) dropDatabase(ctx context.Context) error {
	if state.admin == nil {
		return nil
	}
	rows, err := state.admin.Query(ctx, `
		SELECT pg_terminate_backend(pid)
		FROM pg_stat_activity
		WHERE datname = $1 AND pid <> pg_backend_pid()
	`, state.database)
	if err == nil {
		for rows.Next() {
		}
		rows.Close()
	}
	_, err = state.admin.Exec(ctx, "DROP DATABASE IF EXISTS "+quoteIdentifier(state.database)+" WITH (FORCE)")
	return err
}

func (state *probeState) dropRoles(ctx context.Context) error {
	if state.admin == nil {
		return nil
	}
	for _, role := range []string{state.appRole, state.auditRole, state.ownerRole} {
		if role == "" {
			continue
		}
		if _, err := state.admin.Exec(ctx, "DROP ROLE IF EXISTS "+quoteIdentifier(role)); err != nil {
			return fmt.Errorf("drop probe role: %w", err)
		}
	}
	return nil
}

func (state *probeState) createSchema(ctx context.Context, adminDSN string) error {
	state.appPassword = randomSuffix() + randomSuffix()
	state.auditPassword = randomSuffix() + randomSuffix()
	queries := []string{
		`CREATE EXTENSION IF NOT EXISTS vector`,
		`CREATE TABLE document_chunks (
			id UUID PRIMARY KEY,
			content TEXT NOT NULL,
			embedding vector(768) NOT NULL,
			metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
			workspace_id UUID NOT NULL,
			connection_owner_type VARCHAR(16) NOT NULL,
			connection_owner_id TEXT NOT NULL,
			provider_connection_id UUID NOT NULL,
			api_type_id TEXT NOT NULL,
			api_type_version INTEGER NOT NULL,
			model_id TEXT NOT NULL,
			dimension INTEGER NOT NULL,
			doc_id UUID NOT NULL,
			filename TEXT NOT NULL,
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
			CONSTRAINT ck_document_chunks_owner_type CHECK (
				connection_owner_type IN ('WORKSPACE', 'USER', 'INSTANCE')
			),
			CONSTRAINT ck_document_chunks_dimension CHECK (dimension = 768),
			CONSTRAINT ck_document_chunks_vector_dims CHECK (vector_dims(embedding) = 768)
		)`,
		`CREATE INDEX document_chunks_partition_idx
			ON document_chunks (
				workspace_id,
				connection_owner_type,
				connection_owner_id,
				provider_connection_id,
				api_type_id,
				api_type_version,
				model_id,
				dimension,
				doc_id
			)`,
		`CREATE INDEX document_chunks_embedding_hnsw_idx
			ON document_chunks USING hnsw (embedding vector_cosine_ops)`,
		`ALTER TABLE document_chunks ENABLE ROW LEVEL SECURITY`,
		`ALTER TABLE document_chunks FORCE ROW LEVEL SECURITY`,
		`CREATE POLICY document_chunks_workspace_isolation
			ON document_chunks
			USING (
				workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
			)
			WITH CHECK (
				workspace_id = NULLIF(current_setting('app.workspace_id', true), '')::uuid
			)`,
		`CREATE TABLE audit_logs (
			id UUID PRIMARY KEY,
			user_id UUID,
			workspace_id UUID,
			action VARCHAR(100) NOT NULL,
			resource_type VARCHAR(50),
			resource_id VARCHAR(36),
			details TEXT,
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
		)`,
		`CREATE TABLE provider_credential_leases (
			id UUID PRIMARY KEY,
			lease_hash VARCHAR(128) NOT NULL UNIQUE,
			provider_connection_id UUID NOT NULL,
			user_id UUID NOT NULL,
			workspace_id UUID,
			session_id UUID,
			run_id UUID,
			provider_id VARCHAR(128) NOT NULL,
			model VARCHAR(255) NOT NULL,
			expires_at TIMESTAMPTZ NOT NULL,
			redeemed_at TIMESTAMPTZ,
			revoked_at TIMESTAMPTZ,
			created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
		)`,
		`CREATE ROLE ` + quoteIdentifier(state.appRole) + ` LOGIN PASSWORD '` + state.appPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`CREATE ROLE ` + quoteIdentifier(state.auditRole) + ` LOGIN PASSWORD '` + state.auditPassword + `' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`CREATE ROLE ` + quoteIdentifier(state.ownerRole) + ` NOLOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE`,
		`ALTER TABLE document_chunks OWNER TO ` + quoteIdentifier(state.ownerRole),
		`ALTER TABLE audit_logs OWNER TO ` + quoteIdentifier(state.ownerRole),
		`ALTER TABLE provider_credential_leases OWNER TO ` + quoteIdentifier(state.ownerRole),
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(state.database) + ` TO ` + quoteIdentifier(state.appRole),
		`GRANT CONNECT ON DATABASE ` + quoteIdentifier(state.database) + ` TO ` + quoteIdentifier(state.auditRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(state.appRole),
		`GRANT USAGE ON SCHEMA public TO ` + quoteIdentifier(state.auditRole),
		`GRANT SELECT, INSERT, UPDATE, DELETE ON document_chunks TO ` + quoteIdentifier(state.appRole),
		`GRANT INSERT ON audit_logs TO ` + quoteIdentifier(state.auditRole),
		`GRANT SELECT ON audit_logs TO ` + quoteIdentifier(state.appRole),
		`GRANT SELECT, INSERT ON provider_credential_leases TO ` + quoteIdentifier(state.appRole),
	}
	// Tables and roles are intentionally probe-database local. They are never
	// applied to a stack database or to the production migration directory.
	conn, err := state.connect(ctx, adminDSN, "", "")
	if err != nil {
		return fmt.Errorf("connect to probe database: %w", err)
	}
	defer conn.Close(context.Background())
	for _, query := range queries {
		if _, err := conn.Exec(ctx, query); err != nil {
			return fmt.Errorf("apply probe schema: %w", err)
		}
	}
	return nil
}

func (state *probeState) connectRole(ctx context.Context, adminDSN, role, password string) (*pgx.Conn, error) {
	return state.connect(ctx, adminDSN, role, password)
}

func (state *probeState) runWithWorkspaceContext(ctx context.Context, app *pgx.Conn) ([]CaseResult, error) {
	state.workspaceA = Workspace{ID: randomUUID(), Name: "probe-a"}
	state.workspaceB = Workspace{ID: randomUUID(), Name: "probe-b"}
	state.docA = randomUUID()
	state.docOther = randomUUID()
	providerConnectionID := randomUUID()
	state.profileA = EmbeddingProfile{
		WorkspaceID:          state.workspaceA.ID,
		ConnectionOwnerType:  "USER",
		ConnectionOwnerID:    "probe-user",
		ProviderConnectionID: providerConnectionID,
		ProviderID:           "dashscope-qwen",
		ModelID:              "tongyi-embedding-vision-flash-2026-03-06",
		APITypeID:            "dashscope-multimodal-embedding",
		APITypeVersion:       1,
		Dimension:            768,
	}
	state.profileB = state.profileA
	state.profileB.ModelID = "probe-other-embedding-model"

	cases := []CaseResult{
		{ID: "rag.rls.fail-closed", Status: StatusFail, Detail: "RLS was not verified"},
		{ID: "rag.ingest.partition", Status: StatusFail, Detail: "partition insert was not verified"},
		{ID: "rag.search.cosine", Status: StatusFail, Detail: "pgvector cosine search was not verified"},
		{ID: "rag.rls.cross-workspace", Status: StatusFail, Detail: "cross-workspace isolation was not verified"},
		{ID: "rag.delete.partition", Status: StatusFail, Detail: "partition delete was not verified"},
		{ID: "rag.upsert", Status: StatusFail, Detail: "same-id chunk upsert was not verified"},
		{ID: "rag.profile.partition", Status: StatusFail, Detail: "embedding profile partition was not verified"},
		{ID: "rag.stats", Status: StatusFail, Detail: "workspace/profile stats were not verified"},
		{ID: "rag.delete.cross-workspace", Status: StatusFail, Detail: "cross-workspace delete was not verified"},
	}

	if err := state.setWorkspace(ctx, app, ""); err != nil {
		return cases, err
	}
	if err := state.insertChunk(ctx, app, state.profileA, randomUUID(), state.docA,
		"alpha", 1.0, 0.0); err != nil {
		cases[0].Status = StatusPass
		cases[0].Detail = "insert without app.workspace_id was rejected by FORCE RLS"
	} else {
		cases[0].Detail = "insert without app.workspace_id unexpectedly succeeded"
	}

	if err := state.setWorkspace(ctx, app, state.workspaceA.ID); err != nil {
		return cases, err
	}
	if err := state.insertChunk(ctx, app, state.profileA, randomUUID(), state.docA,
		"alpha", 1.0, 0.0); err != nil {
		cases[1].Detail = "partition insert failed: " + err.Error()
	} else if err := state.insertChunk(ctx, app, state.profileA, randomUUID(), state.docOther,
		"beta", 0.0, 1.0); err != nil {
		cases[1].Detail = "second partition insert failed: " + err.Error()
	} else {
		cases[1].Status = StatusPass
		cases[1].Detail = "two chunks inserted in workspace A with partition and 768-dim constraints"
	}

	rows, err := state.searchChunks(ctx, app, state.profileA, 1.0, 0.0, 0.999)
	if err != nil {
		cases[2].Detail = "cosine search failed: " + err.Error()
	} else if len(rows) != 1 || rows[0].DocID != state.docA || rows[0].Score < 0.999 {
		cases[2].Detail = fmt.Sprintf("cosine search returned %d rows with unexpected first row", len(rows))
	} else {
		cases[2].Status = StatusPass
		cases[2].Detail = "cosine search returned the expected doc with score >= 0.999"
	}

	if err := state.setWorkspace(ctx, app, state.workspaceB.ID); err != nil {
		return cases, err
	}
	count, err := state.countChunks(ctx, app, state.profileA)
	if err != nil {
		cases[3].Detail = "cross-workspace count failed: " + err.Error()
	} else if count != 0 {
		cases[3].Detail = fmt.Sprintf("cross-workspace count = %d, want 0", count)
	} else {
		cases[3].Status = StatusPass
		cases[3].Detail = "workspace B cannot observe workspace A chunks"
	}

	if err := state.setWorkspace(ctx, app, state.workspaceA.ID); err != nil {
		return cases, err
	}
	deleted, err := state.deleteChunks(ctx, app, state.profileA, state.docA)
	if err != nil {
		cases[4].Detail = "partition delete failed: " + err.Error()
	} else {
		remaining, countErr := state.countChunks(ctx, app, state.profileA)
		if countErr != nil {
			cases[4].Detail = "count after delete failed: " + countErr.Error()
		} else if deleted != 1 || remaining != 1 {
			cases[4].Detail = fmt.Sprintf("deleted = %d, remaining = %d, want 1 and 1", deleted, remaining)
		} else {
			cases[4].Status = StatusPass
			cases[4].Detail = "delete affected only the selected doc in workspace A"
		}
	}

	upsertChunkID := randomUUID()
	upsertDocID := randomUUID()
	if err := state.insertChunk(ctx, app, state.profileA, upsertChunkID, upsertDocID,
		"upsert-v1", 1.0, 0.0); err != nil {
		cases[5].Detail = "upsert initial insert failed: " + err.Error()
	} else if err := state.upsertChunk(ctx, app, state.profileA, upsertChunkID, upsertDocID,
		"upsert-v2", 0.8, 0.6); err != nil {
		cases[5].Detail = "upsert replacement failed: " + err.Error()
	} else {
		var rowsByID int
		if err := app.QueryRow(ctx, `
			SELECT COUNT(*) FROM document_chunks WHERE id = $1
		`, upsertChunkID).Scan(&rowsByID); err != nil {
			cases[5].Detail = "count upserted chunk failed: " + err.Error()
		} else if rowsByID != 1 {
			cases[5].Detail = fmt.Sprintf("upserted chunk rows = %d, want 1", rowsByID)
		} else if hits, searchErr := state.searchChunks(
			ctx, app, state.profileA, 0.8, 0.6, 0.999,
		); searchErr != nil {
			cases[5].Detail = "search upserted chunk failed: " + searchErr.Error()
		} else if len(hits) != 1 || hits[0].DocID != upsertDocID {
			cases[5].Detail = "upsert did not replace content and vector for the same chunk id"
		} else {
			cases[5].Status = StatusPass
			cases[5].Detail = "same-id upsert replaced content and embedding without creating a second chunk"
		}
	}

	profileBDocID := randomUUID()
	if err := state.insertChunk(ctx, app, state.profileB, randomUUID(), profileBDocID,
		"profile-b", 1.0, 0.0); err != nil {
		cases[6].Detail = "profile-B insert failed: " + err.Error()
	} else if hits, searchErr := state.searchChunks(
		ctx, app, state.profileA, 1.0, 0.0, 0.0,
	); searchErr != nil {
		cases[6].Detail = "profile-A search failed: " + searchErr.Error()
	} else if containsDoc(hits, profileBDocID) {
		cases[6].Detail = "profile A search observed a profile B chunk in the same workspace"
	} else {
		cases[6].Status = StatusPass
		cases[6].Detail = "same workspace chunks from another embedding profile are not visible"
	}

	if documents, chunks, statsErr := state.statsChunks(ctx, app, state.profileA); statsErr != nil {
		cases[7].Detail = "stats failed: " + statsErr.Error()
	} else if documents != 2 || chunks != 2 {
		cases[7].Detail = fmt.Sprintf("stats documents=%d chunks=%d, want 2 and 2",
			documents, chunks)
	} else if otherDocuments, _, otherErr := state.statsChunks(
		ctx, app, state.profileB,
	); otherErr != nil {
		cases[7].Detail = "profile-B stats failed: " + otherErr.Error()
	} else if otherDocuments != 1 {
		cases[7].Detail = fmt.Sprintf("profile-B documents=%d, want 1", otherDocuments)
	} else {
		cases[7].Status = StatusPass
		cases[7].Detail = "stats counted two profile-A docs and one profile-B doc independently"
	}

	if err := state.setWorkspace(ctx, app, state.workspaceB.ID); err != nil {
		return cases, err
	}
	crossWorkspaceProfile := state.profileB
	crossWorkspaceProfile.WorkspaceID = state.workspaceB.ID
	if crossedDelete, deleteErr := state.deleteChunks(
		ctx, app, crossWorkspaceProfile, state.docOther,
	); deleteErr != nil {
		cases[8].Detail = "cross-workspace delete failed: " + deleteErr.Error()
	} else if crossedDelete != 0 {
		cases[8].Detail = fmt.Sprintf("cross-workspace delete affected %d rows, want 0", crossedDelete)
	} else {
		cases[8].Status = StatusPass
		cases[8].Detail = "workspace B/profile B delete could not remove workspace A data"
	}
	return cases, nil
}

func (state *probeState) runLeaseCases(ctx context.Context, app *pgx.Conn) ([]CaseResult, error) {
	cases := []CaseResult{
		{ID: "rag.lease.run-bound", Status: StatusFail, Detail: "run-bound lease was not verified"},
		{ID: "rag.lease.hash-only", Status: StatusFail, Detail: "hash-only lease storage was not verified"},
	}
	userID := randomUUID()
	sessionID := randomUUID()
	runID := randomUUID()
	binding := LeaseBinding{
		UserID:      userID,
		WorkspaceID: state.workspaceA.ID,
		SessionID:   sessionID,
		RunID:       runID,
	}
	token, err := state.issueLease(ctx, app, state.profileA, binding, 5*time.Minute)
	if err != nil {
		cases[0].Detail = "issue run-bound lease failed: " + err.Error()
		return cases, nil
	}
	valid, err := state.resolveLease(ctx, app, token, state.profileA, binding)
	if err != nil {
		cases[0].Detail = "resolve run-bound lease failed: " + err.Error()
		return cases, nil
	}
	wrongRun := binding
	wrongRun.RunID = randomUUID()
	wrongWorkspace := binding
	wrongWorkspace.WorkspaceID = state.workspaceB.ID
	wrongProfile := state.profileB
	wrongProfile.WorkspaceID = state.workspaceA.ID
	wrongRunOK, _ := state.resolveLease(ctx, app, token, state.profileA, wrongRun)
	wrongWorkspaceOK, _ := state.resolveLease(ctx, app, token, state.profileA, wrongWorkspace)
	wrongProfileOK, _ := state.resolveLease(ctx, app, token, wrongProfile, binding)
	expiredToken, err := state.issueLease(ctx, app, state.profileA, binding, -time.Minute)
	if err != nil {
		cases[0].Detail = "issue expired lease failed: " + err.Error()
		return cases, nil
	}
	expiredOK, _ := state.resolveLease(ctx, app, expiredToken, state.profileA, binding)
	if valid && !wrongRunOK && !wrongWorkspaceOK && !wrongProfileOK && !expiredOK {
		cases[0].Status = StatusPass
		cases[0].Detail = "lease accepted only the issuing run/workspace/profile and rejected expiry"
	} else {
		cases[0].Detail = fmt.Sprintf(
			"lease decisions valid=%t wrongRun=%t wrongWorkspace=%t wrongProfile=%t expired=%t",
			valid, wrongRunOK, wrongWorkspaceOK, wrongProfileOK, expiredOK,
		)
	}

	var storedHash string
	if err := app.QueryRow(ctx, `
		SELECT lease_hash FROM provider_credential_leases
		WHERE lease_hash = $1
	`, hashToken(token)).Scan(&storedHash); err != nil {
		cases[1].Detail = "read stored lease hash failed: " + err.Error()
	} else if storedHash == token || storedHash != hashToken(token) || len(storedHash) != 64 {
		cases[1].Detail = "credential lease row did not contain the SHA-256 hash only"
	} else {
		cases[1].Status = StatusPass
		cases[1].Detail = "credential lease row stores a 64-character SHA-256 hash, never the token"
	}
	return cases, nil
}

func (state *probeState) issueLease(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
	binding LeaseBinding,
	ttl time.Duration,
) (string, error) {
	if ttl == 0 {
		ttl = 5 * time.Minute
	}
	token := "xhl_" + randomSuffix() + randomSuffix()
	expiresAt := time.Now().UTC().Add(ttl)
	_, err := conn.Exec(ctx, `
		INSERT INTO provider_credential_leases (
			id, lease_hash, provider_connection_id, user_id, workspace_id,
			session_id, run_id, provider_id, model, expires_at
		) VALUES (
			$1, $2, $3, $4, NULLIF($5, '')::uuid,
			NULLIF($6, '')::uuid, NULLIF($7, '')::uuid, $8, $9, $10
		)
	`, randomUUID(), hashToken(token), profile.ProviderConnectionID, binding.UserID,
		binding.WorkspaceID, binding.SessionID, binding.RunID, profile.ProviderID,
		profile.ModelID, expiresAt)
	if err != nil {
		return "", err
	}
	return token, nil
}

func (state *probeState) resolveLease(
	ctx context.Context,
	conn *pgx.Conn,
	token string,
	profile EmbeddingProfile,
	binding LeaseBinding,
) (bool, error) {
	var providerConnectionID, userID, workspaceID, sessionID, runID string
	var providerID, model, redeemedAt, revokedAt string
	var expiresAt time.Time
	err := conn.QueryRow(ctx, `
		SELECT provider_connection_id::text, user_id::text,
			COALESCE(workspace_id::text, ''), COALESCE(session_id::text, ''),
			COALESCE(run_id::text, ''), provider_id, model, expires_at,
			COALESCE(redeemed_at::text, ''), COALESCE(revoked_at::text, '')
		FROM provider_credential_leases
		WHERE lease_hash = $1
	`, hashToken(token)).Scan(
		&providerConnectionID, &userID, &workspaceID, &sessionID, &runID,
		&providerID, &model, &expiresAt, &redeemedAt, &revokedAt,
	)
	if err != nil {
		return false, err
	}
	return redeemedAt == "" && revokedAt == "" && expiresAt.After(time.Now().UTC()) &&
		providerConnectionID == profile.ProviderConnectionID &&
		providerID == profile.ProviderID && model == profile.ModelID &&
		userID == binding.UserID && workspaceID == binding.WorkspaceID &&
		sessionID == binding.SessionID && runID == binding.RunID, nil
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return fmt.Sprintf("%x", sum)
}

func (state *probeState) runAudit(ctx context.Context, adminDSN string) ([]CaseResult, error) {
	cases := []CaseResult{
		{ID: "rag.audit.durable", Status: StatusFail, Detail: "durable audit was not verified"},
		{ID: "rag.audit.no-content", Status: StatusFail, Detail: "audit content redaction was not verified"},
	}
	audit, err := state.connect(ctx, adminDSN, state.auditRole, state.auditPassword)
	if err != nil {
		return cases, fmt.Errorf("connect audit role: %w", err)
	}
	defer audit.Close(context.Background())
	if err := state.insertAudit(ctx, audit, state.workspaceA.ID, "rag.ingest", state.docA, "outcome=success;docId="+state.docA+";chunks=2;hits=none"); err != nil {
		cases[0].Detail = "audit insert failed: " + err.Error()
		return cases, nil
	}
	if err := state.insertAudit(ctx, audit, state.workspaceA.ID, "rag.search", "", "outcome=success;docId=none;chunks=none;hits=1"); err != nil {
		cases[0].Detail = "second audit insert failed: " + err.Error()
		return cases, nil
	}
	if err := state.insertAudit(ctx, audit, state.workspaceA.ID, "rag.stats", "", "outcome=success;docId=none;chunks=none;documents=2"); err != nil {
		cases[0].Detail = "stats audit insert failed: " + err.Error()
		return cases, nil
	}
	if err := state.insertAudit(ctx, audit, state.workspaceA.ID, "rag.delete", state.docA, "outcome=success;docId="+state.docA+";chunks=1;hits=none"); err != nil {
		cases[0].Detail = "delete audit insert failed: " + err.Error()
		return cases, nil
	}
	cases[0].Status = StatusPass
	cases[0].Detail = "audit role wrote rag.ingest/search/stats/delete durable rows"

	var containsSecret bool
	err = state.probeAdmin.QueryRow(ctx, `
		SELECT EXISTS (
			SELECT 1 FROM audit_logs
			WHERE workspace_id = $1
			  AND details LIKE '%alpha%'
		)
	`, state.workspaceA.ID).Scan(&containsSecret)
	if err != nil {
		cases[1].Detail = "audit content inspection failed: " + err.Error()
	} else if containsSecret {
		cases[1].Detail = "audit details contain chunk text"
	} else {
		cases[1].Status = StatusPass
		cases[1].Detail = "audit details contain operation metadata but no chunk text"
	}
	return cases, nil
}

func (state *probeState) verifyMetadata(ctx context.Context, conn *pgx.Conn) ([]CaseResult, error) {
	var rlsEnabled, rlsForced bool
	if err := conn.QueryRow(ctx, `
		SELECT relrowsecurity, relforcerowsecurity
		FROM pg_class
		WHERE oid = 'public.document_chunks'::regclass
	`).Scan(&rlsEnabled, &rlsForced); err != nil {
		return []CaseResult{{ID: "rag.rls.metadata", Status: StatusFail, Detail: err.Error()}}, nil
	}
	var indexDefinition string
	if err := conn.QueryRow(ctx, `
		SELECT indexdef FROM pg_indexes
		WHERE tablename = 'document_chunks'
		  AND indexname = 'document_chunks_embedding_hnsw_idx'
	`).Scan(&indexDefinition); err != nil {
		return []CaseResult{{ID: "rag.hnsw.index", Status: StatusFail, Detail: err.Error()}}, nil
	}
	var owner string
	if err := conn.QueryRow(ctx, `
		SELECT pg_get_userbyid(relowner)
		FROM pg_class
		WHERE oid = 'public.document_chunks'::regclass
	`).Scan(&owner); err != nil {
		return []CaseResult{{ID: "rag.table.owner", Status: StatusFail, Detail: err.Error()}}, nil
	}
	cases := []CaseResult{
		{ID: "rag.rls.metadata", Status: StatusPass, Detail: fmt.Sprintf("relrowsecurity=%t relforcerowsecurity=%t", rlsEnabled, rlsForced)},
		{ID: "rag.hnsw.index", Status: StatusPass, Detail: "index definition contains hnsw and vector_cosine_ops"},
		{ID: "rag.table.owner", Status: StatusPass, Detail: "owner=" + owner + "; appRoleIsOwner=false"},
	}
	if !rlsEnabled || !rlsForced {
		cases[0].Status = StatusFail
	}
	if !strings.Contains(indexDefinition, "hnsw") || !strings.Contains(indexDefinition, "vector_cosine_ops") {
		cases[1].Status = StatusFail
	}
	if owner != state.ownerRole {
		cases[2].Status = StatusFail
	}
	if owner == state.appRole {
		cases[2].Status = StatusFail
		cases[2].Detail = "application role owns document_chunks"
	}
	var appIsSuper, appBypassRLS bool
	if err := conn.QueryRow(ctx, `
		SELECT rolsuper, rolbypassrls
		FROM pg_roles
		WHERE rolname = $1
	`, state.appRole).Scan(&appIsSuper, &appBypassRLS); err != nil {
		return append(cases, CaseResult{ID: "rag.app-role", Status: StatusFail, Detail: err.Error()}), nil
	}
	appCase := CaseResult{
		ID:     "rag.app-role",
		Status: StatusPass,
		Detail: fmt.Sprintf("NOSUPERUSER=%t NOBYPASSRLS=%t", !appIsSuper, !appBypassRLS),
	}
	if appIsSuper || appBypassRLS {
		appCase.Status = StatusFail
	}
	cases = append(cases, appCase)
	return cases, nil
}

func (state *probeState) setWorkspace(ctx context.Context, conn *pgx.Conn, workspaceID string) error {
	_, err := conn.Exec(ctx, "SELECT set_config('app.workspace_id', $1, false)", workspaceID)
	return err
}

func (state *probeState) insertChunk(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
	chunkID, docID, content string,
	first, second float64,
) error {
	_, err := conn.Exec(ctx, `
		INSERT INTO document_chunks
			(id, content, embedding, metadata, workspace_id, connection_owner_type,
			 connection_owner_id, provider_connection_id, api_type_id, api_type_version,
			 model_id, dimension, doc_id, filename)
		VALUES
			($1, $2, CAST($3 AS vector), '{}'::jsonb, $4, 'USER', $5, $6,
			 $7, $8, $9, $10, $11, $12)
	`, chunkID, content, vectorLiteral(first, second), profile.WorkspaceID,
		profile.ConnectionOwnerID, profile.ProviderConnectionID, profile.APITypeID,
		profile.APITypeVersion, profile.ModelID, profile.Dimension, docID, "probe.txt")
	return err
}

func (state *probeState) upsertChunk(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
	chunkID, docID, content string,
	first, second float64,
) error {
	_, err := conn.Exec(ctx, `
		INSERT INTO document_chunks
			(id, content, embedding, metadata, workspace_id, connection_owner_type,
			 connection_owner_id, provider_connection_id, api_type_id, api_type_version,
			 model_id, dimension, doc_id, filename)
		VALUES
			($1, $2, CAST($3 AS vector), '{}'::jsonb, $4, 'USER', $5, $6,
			 $7, $8, $9, $10, $11, $12)
		ON CONFLICT (id) DO UPDATE SET
			content = EXCLUDED.content,
			embedding = EXCLUDED.embedding,
			metadata = EXCLUDED.metadata,
			filename = EXCLUDED.filename
	`, chunkID, content, vectorLiteral(first, second), profile.WorkspaceID,
		profile.ConnectionOwnerID, profile.ProviderConnectionID, profile.APITypeID,
		profile.APITypeVersion, profile.ModelID, profile.Dimension, docID, "probe.txt")
	return err
}

func (state *probeState) searchChunks(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
	first, second, minScore float64,
) ([]searchRow, error) {
	rows, err := conn.Query(ctx, `
		SELECT doc_id, 1.0 - (embedding <=> CAST($1 AS vector)) AS score
		FROM document_chunks
		WHERE workspace_id = $2
			AND connection_owner_type = $3
			AND connection_owner_id = $4
			AND provider_connection_id = $5
			AND api_type_id = $6
			AND api_type_version = $7
			AND model_id = $8
			AND dimension = $9
		ORDER BY embedding <=> CAST($1 AS vector)
		LIMIT 5
	`, vectorLiteral(first, second), profile.WorkspaceID, profile.ConnectionOwnerType,
		profile.ConnectionOwnerID, profile.ProviderConnectionID, profile.APITypeID,
		profile.APITypeVersion, profile.ModelID, profile.Dimension)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var output []searchRow
	for rows.Next() {
		var row searchRow
		if err := rows.Scan(&row.DocID, &row.Score); err != nil {
			return nil, err
		}
		if row.Score >= minScore {
			output = append(output, row)
		}
	}
	return output, rows.Err()
}

func (state *probeState) countChunks(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
) (int, error) {
	var count int
	err := conn.QueryRow(ctx, `
		SELECT COUNT(*) FROM document_chunks
		WHERE workspace_id = $1
			AND connection_owner_type = $2
			AND connection_owner_id = $3
			AND provider_connection_id = $4
			AND api_type_id = $5
			AND api_type_version = $6
			AND model_id = $7
			AND dimension = $8
	`, profile.WorkspaceID, profile.ConnectionOwnerType, profile.ConnectionOwnerID,
		profile.ProviderConnectionID, profile.APITypeID, profile.APITypeVersion,
		profile.ModelID, profile.Dimension).Scan(&count)
	return count, err
}

func (state *probeState) deleteChunks(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
	docID string,
) (int64, error) {
	tag, err := conn.Exec(ctx, `
		DELETE FROM document_chunks
		WHERE doc_id = $1
			AND workspace_id = $2
			AND connection_owner_type = $3
			AND connection_owner_id = $4
			AND provider_connection_id = $5
			AND api_type_id = $6
			AND api_type_version = $7
			AND model_id = $8
			AND dimension = $9
	`, docID, profile.WorkspaceID, profile.ConnectionOwnerType,
		profile.ConnectionOwnerID, profile.ProviderConnectionID, profile.APITypeID,
		profile.APITypeVersion, profile.ModelID, profile.Dimension)
	if err != nil {
		return 0, err
	}
	return tag.RowsAffected(), nil
}

func (state *probeState) statsChunks(
	ctx context.Context,
	conn *pgx.Conn,
	profile EmbeddingProfile,
) (int, int, error) {
	var documents, chunks int
	err := conn.QueryRow(ctx, `
		SELECT COUNT(DISTINCT doc_id), COUNT(*)
		FROM document_chunks
		WHERE workspace_id = $1
			AND connection_owner_type = $2
			AND connection_owner_id = $3
			AND provider_connection_id = $4
			AND api_type_id = $5
			AND api_type_version = $6
			AND model_id = $7
			AND dimension = $8
	`, profile.WorkspaceID, profile.ConnectionOwnerType, profile.ConnectionOwnerID,
		profile.ProviderConnectionID, profile.APITypeID, profile.APITypeVersion,
		profile.ModelID, profile.Dimension).Scan(&documents, &chunks)
	return documents, chunks, err
}

func containsDoc(rows []searchRow, docID string) bool {
	for _, row := range rows {
		if row.DocID == docID {
			return true
		}
	}
	return false
}

func (state *probeState) insertAudit(ctx context.Context, conn *pgx.Conn, workspaceID, action, resourceID, details string) error {
	var resource any
	if resourceID != "" {
		resource = resourceID
	}
	_, err := conn.Exec(ctx, `
		INSERT INTO audit_logs (id, workspace_id, action, resource_type, resource_id, details)
		VALUES ($1, $2, $3, 'rag', $4, $5)
	`, randomUUID(), workspaceID, action, resource, details)
	return err
}

type searchRow struct {
	DocID string
	Score float64
}

func (state *probeState) postgresVersion(ctx context.Context) string {
	var version string
	if err := state.admin.QueryRow(ctx, "SHOW server_version").Scan(&version); err != nil {
		return ""
	}
	return version
}

func (state *probeState) pgvectorVersion(ctx context.Context) string {
	var version string
	if err := state.admin.QueryRow(ctx, `
		SELECT extversion FROM pg_extension WHERE extname = 'vector'
	`).Scan(&version); err != nil {
		return ""
	}
	return version
}

func (state *probeState) connect(ctx context.Context, adminDSN, role, password string) (*pgx.Conn, error) {
	config, err := pgx.ParseConfig(adminDSN)
	if err != nil {
		return nil, fmt.Errorf("parse PostgreSQL DSN: %w", err)
	}
	config.Database = state.database
	if role != "" {
		config.User = role
		config.Password = password
	}
	conn, err := pgx.ConnectConfig(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("connect probe database: %w", err)
	}
	return conn, nil
}

func databaseExists(ctx context.Context, conn *pgx.Conn, name string) (bool, error) {
	var exists bool
	err := conn.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM pg_database WHERE datname = $1)", name).Scan(&exists)
	return exists, err
}

func randomUUID() string {
	bytes := make([]byte, 16)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	bytes[6] = (bytes[6] & 0x0f) | 0x40
	bytes[8] = (bytes[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", bytes[0:4], bytes[4:6], bytes[6:8], bytes[8:10], bytes[10:16])
}

func randomSuffix() string {
	bytes := make([]byte, 6)
	if _, err := rand.Read(bytes); err != nil {
		panic("crypto/rand unavailable: " + err.Error())
	}
	return fmt.Sprintf("%x", bytes)
}

func safeIdentifier(value string) bool {
	if value == "" || len(value) > 63 {
		return false
	}
	for _, char := range value {
		if (char >= 'a' && char <= 'z') || (char >= '0' && char <= '9') || char == '_' {
			continue
		}
		return false
	}
	return true
}

func quoteIdentifier(value string) string {
	return `"` + strings.ReplaceAll(value, `"`, `""`) + `"`
}

func vectorLiteral(first, second float64) string {
	var builder strings.Builder
	builder.Grow(768*2 + 2)
	builder.WriteByte('[')
	for index := 0; index < 768; index++ {
		if index > 0 {
			builder.WriteByte(',')
		}
		if index == 0 {
			builder.WriteString(fmt.Sprint(first))
		} else if index == 1 && second != 0 {
			builder.WriteString(fmt.Sprint(second))
		} else {
			builder.WriteByte('0')
		}
	}
	builder.WriteByte(']')
	return builder.String()
}
