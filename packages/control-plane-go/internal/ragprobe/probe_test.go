package ragprobe

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"
)

func TestRagDataPlaneProbe(t *testing.T) {
	dsn := strings.TrimSpace(os.Getenv("XH_GO_CP_RAG_TEST_DSN"))
	if dsn == "" {
		t.Skip("XH_GO_CP_RAG_TEST_DSN not set; RAG pgvector probe skipped")
	}

	result, err := Run(context.Background(), Options{
		AdminDSN: dsn,
		Timeout:  60 * time.Second,
	})
	if err != nil {
		t.Fatalf("probe returned transport error: %v", err)
	}
	for _, testCase := range result.Cases {
		if testCase.Status == StatusFail {
			t.Errorf("%s: %s", testCase.ID, testCase.Detail)
		}
	}
	if result.Summary.Fail != 0 {
		t.Fatalf("summary = %+v", result.Summary)
	}
	if result.Summary.Skip != 0 {
		environment, ok := findCase(result.Cases, "rag.environment")
		if ok && environment.Status == StatusSkip &&
			strings.Contains(environment.Detail, "pgvector extension is unavailable") {
			return
		}
		t.Fatalf("DSN was provided but probe skipped: %+v", result.Summary)
	}
	for _, required := range []string{
		"rag.isolation",
		"rag.schema",
		"rag.rls.fail-closed",
		"rag.ingest.partition",
		"rag.search.cosine",
		"rag.rls.cross-workspace",
		"rag.delete.partition",
		"rag.upsert",
		"rag.profile.partition",
		"rag.stats",
		"rag.delete.cross-workspace",
		"rag.lease.run-bound",
		"rag.lease.hash-only",
		"rag.audit.durable",
		"rag.audit.no-content",
		"rag.rls.metadata",
		"rag.hnsw.index",
		"rag.table.owner",
		"rag.app-role",
	} {
		if _, ok := findCase(result.Cases, required); !ok {
			t.Errorf("missing probe case %s", required)
		}
	}
	if result.PostgresVersion == "" || result.PgvectorVersion == "" {
		t.Fatalf("database versions were not observed: %+v", result)
	}
	if result.ProductionSchemaWrite {
		t.Fatal("probe reported a production schema write")
	}

	data, err := Marshal(result, false)
	if err != nil {
		t.Fatal(err)
	}
	for _, forbidden := range []string{
		dsn,
		"alpha",
		"beta",
		"probe-user",
	} {
		if forbidden != "" && strings.Contains(string(data), forbidden) {
			t.Fatalf("result leaked probe secret or content %q", forbidden)
		}
	}
}

func TestRunWithoutDSNIsExplicitSkip(t *testing.T) {
	result, err := Run(context.Background(), Options{})
	if err != nil {
		t.Fatal(err)
	}
	if result.Summary.Skip != 1 || result.Summary.Pass != 0 || result.Summary.Fail != 0 {
		t.Fatalf("expected one explicit skip, got %+v", result.Summary)
	}
	testCase, ok := findCase(result.Cases, "rag.environment")
	if !ok || testCase.Status != StatusSkip {
		t.Fatalf("missing explicit environment skip: %+v", result.Cases)
	}
}

func TestLeaseHashNeverContainsToken(t *testing.T) {
	token := "xhl_probe_token"
	hash := hashToken(token)
	if hash == token || len(hash) != 64 {
		t.Fatalf("hash = %q, want a 64-character non-token value", hash)
	}
	if hash != hashToken(token) {
		t.Fatal("lease hash is not deterministic")
	}
}

func TestVectorLiteralHasPinnedDimension(t *testing.T) {
	literal := vectorLiteral(1, 0)
	if strings.Count(literal, ",") != 767 {
		t.Fatalf("vector comma count = %d, want 767", strings.Count(literal, ","))
	}
}

func findCase(cases []CaseResult, id string) (CaseResult, bool) {
	for _, testCase := range cases {
		if testCase.ID == id {
			return testCase, true
		}
	}
	return CaseResult{}, false
}
