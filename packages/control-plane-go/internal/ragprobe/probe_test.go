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

func findCase(cases []CaseResult, id string) (CaseResult, bool) {
	for _, testCase := range cases {
		if testCase.ID == id {
			return testCase, true
		}
	}
	return CaseResult{}, false
}
