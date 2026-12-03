package triggerdb

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"
)

func TestTriggerOutboxProbe(t *testing.T) {
	dsn := strings.TrimSpace(os.Getenv("XH_GO_CP_TRIGGER_TEST_DSN"))
	if dsn == "" {
		t.Skip("XH_GO_CP_TRIGGER_TEST_DSN not set; trigger outbox probe skipped")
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
	required := []string{
		"trigger.isolation",
		"trigger.schema",
		"trigger.outbox.same-tx-commit",
		"trigger.outbox.same-tx-rollback",
		"trigger.event.dedupe",
		"trigger.event.immutable",
		"trigger.delivery.dedupe",
		"trigger.delivery.eight-attempts",
		"trigger.delivery.cancelled-not-claimable",
		"trigger.delivery.attempts-cap",
		"trigger.lease.exclusive-claim",
		"trigger.lease.expired-reclaim",
		"trigger.lease.stale-owner-rejected",
		"trigger.notify.human-durable",
		"trigger.roles.worker-read",
		"trigger.schema.owner",
		"trigger.roles.no-bypass",
	}
	for _, id := range required {
		if _, ok := findCase(result.Cases, id); !ok {
			t.Errorf("missing probe case %s", id)
		}
	}
	if result.PostgresVersion == "" {
		t.Fatal("PostgreSQL version was not observed")
	}
	if result.ProductionSchemaWrite {
		t.Fatal("probe reported a production schema write")
	}

	data, err := Marshal(result, false)
	if err != nil {
		t.Fatal(err)
	}
	for _, forbidden := range []string{dsn, "Meeting soon", "Calendar reminder"} {
		if forbidden != "" && strings.Contains(string(data), forbidden) {
			t.Fatalf("result leaked probe secret or notification body %q", forbidden)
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
	testCase, ok := findCase(result.Cases, "trigger.environment")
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
