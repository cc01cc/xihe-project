package triggerruntime

import (
	"context"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerdb"
)

func TestBackoff(t *testing.T) {
	for attempt, want := range map[int]time.Duration{
		0: 0,
		1: 2 * time.Second,
		2: 4 * time.Second,
		3: 8 * time.Second,
		7: 128 * time.Second,
		8: 256 * time.Second,
		9: 300 * time.Second,
	} {
		if got := Backoff(attempt); got != want {
			t.Fatalf("Backoff(%d) = %s, want %s", attempt, got, want)
		}
	}
}

func TestValidateSubscriptionAppliesCreatorDefaults(t *testing.T) {
	subscription := Subscription{
		ID:                 "subscription-1",
		WorkspaceID:        "workspace-1",
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   "11111111-1111-4111-8111-111111111111",
		EventType:          EventCalendarStartingSoon,
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionNotifyHuman,
		ActionSpec:         json.RawMessage(`{"selector":"self","title":"Reminder"}`),
		Enabled:            true,
	}
	if _, _, err := validateSubscription(&subscription); err != nil {
		t.Fatal(err)
	}
	if subscription.CreatedByPrincipalKind != "system" {
		t.Fatalf("creator kind = %q, want system", subscription.CreatedByPrincipalKind)
	}
	if subscription.CreatedByPrincipalID != subscription.OwnerPrincipalID {
		t.Fatalf("creator id = %q, want owner id", subscription.CreatedByPrincipalID)
	}
}

func TestResolveNotifyHumanSelectors(t *testing.T) {
	owner := "11111111-1111-4111-8111-111111111111"
	participant := "22222222-2222-4222-8222-222222222222"
	cases := []struct {
		name      string
		action    string
		ownerKind string
		owner     string
		payload   string
		want      []string
	}{
		{
			name:      "self",
			action:    `{"selector":"self","title":"Reminder"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{}`,
			want:      []string{owner},
		},
		{
			name:      "participants",
			action:    `{"selector":"participants","title":"Reminder"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{"participantIds":["` + participant + `","` + owner + `","` + participant + `"]}`,
			want:      []string{owner, participant},
		},
		{
			name:      "completedBy",
			action:    `{"selector":"completedBy","title":"Task complete"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{"completedBy":"` + participant + `"}`,
			want:      []string{participant},
		},
		{
			name:      "taskLeader legacy key",
			action:    `{"selector":"taskLeader","title":"Task leader"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{"leaderPrincipalId":"` + participant + `"}`,
			want:      []string{participant},
		},
		{
			name:      "empty participants is target gone",
			action:    `{"selector":"participants","title":"Reminder"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{"participantIds":[]}`,
			want:      []string{},
		},
		{
			name:      "invalid recipients are ignored",
			action:    `{"selector":"participants","title":"Reminder"}`,
			ownerKind: "user",
			owner:     owner,
			payload: `{"participantIds":["","not-a-uuid","user:","user:` +
				participant + `"]}`,
			want: []string{participant},
		},
		{
			name:      "missing task leader is target gone",
			action:    `{"selector":"taskLeader","title":"Task leader"}`,
			ownerKind: "user",
			owner:     owner,
			payload:   `{}`,
			want:      []string{},
		},
		{
			name:      "agent self is target gone",
			action:    `{"selector":"self","title":"Reminder"}`,
			ownerKind: "agent",
			owner:     owner,
			payload:   `{}`,
			want:      []string{},
		},
	}
	for _, testCase := range cases {
		t.Run(testCase.name, func(t *testing.T) {
			_, recipients, err := resolveNotifyHuman(
				json.RawMessage(testCase.action), testCase.ownerKind, testCase.owner,
				json.RawMessage(testCase.payload),
			)
			if err != nil {
				t.Fatal(err)
			}
			if len(recipients) != len(testCase.want) {
				t.Fatalf("recipients = %v, want %v", recipients, testCase.want)
			}
			for index := range recipients {
				if recipients[index] != testCase.want[index] {
					t.Fatalf("recipients = %v, want %v", recipients, testCase.want)
				}
			}
		})
	}
}

func TestRunWithoutDSNIsExplicitSkip(t *testing.T) {
	result, err := Run(context.Background(), Options{})
	if err != nil {
		t.Fatal(err)
	}
	if result.Summary.Total != 1 || result.Summary.Skip != 1 || result.Summary.Pass != 0 || result.Summary.Fail != 0 {
		t.Fatalf("summary = %+v", result.Summary)
	}
	if result.Cases[0].ID != "trigger.runtime.environment" || result.Cases[0].Status != triggerdb.StatusSkip {
		t.Fatalf("cases = %+v", result.Cases)
	}
}

func TestTriggerRuntimeConformance(t *testing.T) {
	dsn := strings.TrimSpace(os.Getenv("XH_GO_CP_TRIGGER_TEST_DSN"))
	if dsn == "" {
		t.Skip("XH_GO_CP_TRIGGER_TEST_DSN not set; trigger runtime probe skipped")
	}

	result, err := Run(context.Background(), Options{AdminDSN: dsn, Timeout: 120 * time.Second})
	if err != nil {
		t.Fatalf("probe returned transport error: %v", err)
	}
	for _, testCase := range result.Cases {
		if testCase.Status == triggerdb.StatusFail {
			t.Errorf("%s: %s", testCase.ID, testCase.Detail)
		}
	}
	if result.Summary.Fail != 0 || result.Summary.Skip != 0 || result.Summary.Unsupported != 2 {
		t.Fatalf("summary = %+v", result.Summary)
	}
	required := []string{
		"trigger.runtime.isolation",
		"trigger.runtime.roles.no-bypass",
		"trigger.runtime.schema",
		"trigger.runtime.producer.same-tx",
		"trigger.runtime.producer.rollback",
		"trigger.runtime.event.dedupe",
		"trigger.runtime.delivery.dedupe",
		"trigger.runtime.worker.notify-human",
		"trigger.runtime.worker.no-double-execute",
		"trigger.runtime.retry.backoff",
		"trigger.runtime.retry.dead-letter",
		"trigger.runtime.lease.exclusive",
		"trigger.runtime.lease.expired-reclaim",
		"trigger.runtime.handler.advice-separate",
		"trigger.runtime.worker.loop",
		"trigger.runtime.worker.concurrent-claims",
		"trigger.runtime.worker.cancel-before-effect",
		"trigger.runtime.worker.disabled-subscription",
		"trigger.runtime.worker.retry-success",
		"trigger.runtime.worker.depth-guard",
		"trigger.runtime.worker.idempotent-replay",
		"trigger.runtime.ingress.webhook",
		"trigger.runtime.ingress.file",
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
	data := mustJSON(result)
	for _, forbidden := range []string{dsn, "Trigger runtime probe", "Trigger retry probe"} {
		if forbidden != "" && strings.Contains(string(data), forbidden) {
			t.Fatalf("result leaked a probe secret or notification body %q", forbidden)
		}
	}
}

func findCase(cases []triggerdb.CaseResult, id string) (triggerdb.CaseResult, bool) {
	for _, testCase := range cases {
		if testCase.ID == id {
			return testCase, true
		}
	}
	return triggerdb.CaseResult{}, false
}
