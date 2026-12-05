package eventconformance

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func fixtureDir(t *testing.T) string {
	t.Helper()
	_, file, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("cannot locate the test file")
	}
	candidate := filepath.Join(filepath.Dir(file), "..", "..", "..", "..", "spec", "events")
	absolute, err := filepath.Abs(candidate)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(absolute, "fixtures", "manifest.json")); err != nil {
		t.Fatalf("shared event fixtures are missing at %s: %v", absolute, err)
	}
	return absolute
}

func TestEventCatalogConformanceSuite(t *testing.T) {
	result, err := Run(context.Background(), fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}
	if result.Summary.Fail != 0 {
		for _, group := range []struct {
			name  string
			cases []CaseResult
		}{
			{".catalog", result.Catalog.Cases},
			{"schema", result.Schema.Cases},
			{"semantics", result.Semantics.Cases},
			{"dedupe", result.Dedupe.Cases},
		} {
			for _, testCase := range group.cases {
				if testCase.Status == StatusFail {
					t.Errorf("%s/%s: %s", group.name, testCase.ID, testCase.Detail)
				}
			}
		}
	}
	if result.Catalog.Total != 9 {
		t.Fatalf("catalog total = %d, want 9", result.Catalog.Total)
	}
	if result.Schema.Total != 10 || result.Schema.Pass != 10 {
		t.Fatalf("schema group = %+v", result.Schema)
	}
	if result.Semantics.Total != 3 || result.Semantics.Pass != 3 {
		t.Fatalf("semantics group = %+v", result.Semantics)
	}
	if result.Dedupe.Total != 3 || result.Dedupe.Pass != 3 {
		t.Fatalf("dedupe group = %+v", result.Dedupe)
	}
	if result.Summary.Total != 25 || result.Summary.Pass != 25 || result.Summary.Fail != 0 {
		t.Fatalf("unexpected summary: %+v", result.Summary)
	}
	if len(result.FixtureSHA256) == 0 {
		t.Fatal("fixture digests are missing")
	}
}

func TestEventCatalogRejectsInvalidFixtures(t *testing.T) {
	result, err := Run(context.Background(), fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}
	for _, expected := range []string{
		"event.schema.invalid.invalid-calendar-missing-occurrence-key-json",
		"event.schema.invalid.invalid-approval-with-secret-json",
		"event.schema.invalid.invalid-subscription-advice-in-automation-json",
		"event.schema.invalid.invalid-workspace-task-revision-mismatch-json",
	} {
		found := false
		for _, testCase := range result.Schema.Cases {
			if testCase.ID == expected && testCase.Status == StatusPass && testCase.Actual == "reject" {
				found = true
				break
			}
		}
		if !found {
			t.Errorf("invalid fixture %s was not rejected with PASS", expected)
		}
	}
}

func TestResultIsDeterministicAndCarriesNoSecret(t *testing.T) {
	dir := fixtureDir(t)
	first, err := Run(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	second, err := Run(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	firstJSON, err := Marshal(first, false)
	if err != nil {
		t.Fatal(err)
	}
	secondJSON, err := Marshal(second, false)
	if err != nil {
		t.Fatal(err)
	}
	if string(firstJSON) != string(secondJSON) {
		t.Fatal("event conformance result is not deterministic")
	}
	for _, forbidden := range []string{
		"not-allowed",
		"Bearer ",
		"authorization:",
	} {
		if strings.Contains(string(firstJSON), forbidden) {
			t.Fatalf("result JSON leaked fixture material %q", forbidden)
		}
	}
}

func TestBindingsAndDedupeTemplates(t *testing.T) {
	result, err := Run(context.Background(), fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}
	byID := make(map[string]CaseResult)
	for _, group := range []GroupResult{result.Catalog, result.Schema, result.Semantics, result.Dedupe} {
		for _, testCase := range group.Cases {
			byID[testCase.ID] = testCase
		}
	}
	for _, id := range []string{
		"event.catalog.coverage",
		"event.channel.approval-requested",
		"event.channel.webhook-received",
		"event.dedupe.different-calendar-offset",
		"event.semantics.valid-calendar-starting-soon-json",
	} {
		testCase, ok := byID[id]
		if !ok {
			t.Fatalf("missing case %s", id)
		}
		if testCase.Status != StatusPass {
			t.Fatalf("%s status = %s (%s)", id, testCase.Status, testCase.Detail)
		}
	}
}

func TestCatalogContractFlagsFailClosed(t *testing.T) {
	bundle, err := Load(fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}

	calendar := bundle.Channels["calendar.event.starting_soon"]
	calendar.RequiresOccurrenceKey = false
	if channelCatalogError("calendar.event.starting_soon", calendar) == nil {
		t.Fatal("calendar occurrenceKey drift was accepted")
	}

	fileChanged := bundle.Channels["workspace.file.changed"]
	allow := true
	fileChanged.DirectObjectCreation = &allow
	if channelCatalogError("workspace.file.changed", fileChanged) == nil {
		t.Fatal("file direct-object-creation drift was accepted")
	}

	task := bundle.Channels["workspace_task.completed"]
	task.CAS = ""
	if channelCatalogError("workspace_task.completed", task) == nil {
		t.Fatal("task CAS drift was accepted")
	}

	calendar = bundle.Channels["calendar.event.starting_soon"]
	calendar.AdviceOnly = true
	if adviceOnlyMismatch(calendar) == nil {
		t.Fatal("advice-only drift was accepted")
	}
}
