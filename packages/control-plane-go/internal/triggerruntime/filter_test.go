package triggerruntime

import (
	"encoding/json"
	"testing"
)

func TestSubscriptionFilterMatchesJavaClosedVocabulary(t *testing.T) {
	ownerID := "11111111-1111-4111-8111-111111111111"
	otherID := "22222222-2222-4222-8222-222222222222"
	sessionID := "33333333-3333-4333-8333-333333333333"
	tests := []struct {
		name      string
		filter    string
		actorKind string
		actorID   string
		payload   string
		wantMatch bool
	}{
		{
			name:      "empty filter matches",
			filter:    `{}`,
			actorKind: "agent",
			actorID:   ownerID,
			payload:   `{}`,
			wantMatch: true,
		},
		{
			name:      "excludeActor suppresses self trigger",
			filter:    `{"excludeActor":true}`,
			actorKind: "user",
			actorID:   ownerID,
			payload:   `{}`,
		},
		{
			name:      "excludeActor allows another actor",
			filter:    `{"excludeActor":true}`,
			actorKind: "user",
			actorID:   otherID,
			payload:   `{}`,
			wantMatch: true,
		},
		{
			name:      "session filter matches payload",
			filter:    `{"sessionIds":["` + sessionID + `"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"sessionId":"` + sessionID + `"}`,
			wantMatch: true,
		},
		{
			name:      "session filter rejects another session",
			filter:    `{"sessionIds":["` + sessionID + `"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"sessionId":"` + otherID + `"}`,
		},
		{
			name:      "run status and actor kind are ANDed",
			filter:    `{"runStatuses":["failed"],"actorKinds":["agent"]}`,
			actorKind: "agent",
			actorID:   ownerID,
			payload:   `{"status":"failed"}`,
			wantMatch: true,
		},
		{
			name:      "run status rejects a different value",
			filter:    `{"runStatuses":["failed"]}`,
			actorKind: "agent",
			actorID:   ownerID,
			payload:   `{"status":"succeeded"}`,
		},
		{
			name:      "job status matches the same status field",
			filter:    `{"jobStatuses":["failed"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"status":"failed"}`,
			wantMatch: true,
		},
		{
			name:      "change type matches",
			filter:    `{"changeTypes":["modified"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"changeType":"modified"}`,
			wantMatch: true,
		},
		{
			name:      "path prefix matches",
			filter:    `{"pathPrefixes":["src/"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"path":"src/main.go"}`,
			wantMatch: true,
		},
		{
			name:      "empty path never matches a prefix",
			filter:    `{"pathPrefixes":["src/"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"path":""}`,
		},
		{
			name:      "refs match any payload ref",
			filter:    `{"refs":["task:42"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"refs":["task:41","task:42"]}`,
			wantMatch: true,
		},
		{
			name:      "refs reject missing payload ref",
			filter:    `{"refs":["task:42"]}`,
			actorKind: "system",
			actorID:   "system",
			payload:   `{"refs":["task:41"]}`,
		},
	}
	for _, testCase := range tests {
		t.Run(testCase.name, func(t *testing.T) {
			filter, err := compileSubscriptionFilter(json.RawMessage(testCase.filter))
			if err != nil {
				t.Fatal(err)
			}
			got := filter.matches(Subscription{
				OwnerPrincipalKind: "user",
				OwnerPrincipalID:   ownerID,
			}, Event{
				ActorKind: testCase.actorKind,
				ActorID:   testCase.actorID,
				Payload:   json.RawMessage(testCase.payload),
			})
			if got != testCase.wantMatch {
				t.Fatalf("match = %t, want %t", got, testCase.wantMatch)
			}
		})
	}
}

func TestCompileSubscriptionFilterRejectsInvalidContract(t *testing.T) {
	tests := []struct {
		name   string
		filter string
	}{
		{name: "unknown key", filter: `{"expression":"true"}`},
		{name: "non-array value", filter: `{"sessionIds":"not-an-array"}`},
		{name: "invalid session uuid", filter: `{"sessionIds":["not-a-uuid"]}`},
		{name: "duplicate value", filter: `{"actorKinds":["user","user"]}`},
		{name: "unknown actor kind", filter: `{"actorKinds":["robot"]}`},
		{name: "non-boolean exclusion", filter: `{"excludeActor":"yes"}`},
		{name: "null exclusion", filter: `{"excludeActor":null}`},
		{name: "blank value", filter: `{"refs":[""]}`},
	}
	for _, testCase := range tests {
		t.Run(testCase.name, func(t *testing.T) {
			if _, err := compileSubscriptionFilter(json.RawMessage(testCase.filter)); err == nil {
				t.Fatal("invalid filter was accepted")
			}
		})
	}
}

func TestValidateSubscriptionAcceptsFilter(t *testing.T) {
	subscription := Subscription{
		ID:                 "55555555-5555-4555-8555-555555555555",
		WorkspaceID:        "66666666-6666-4666-8666-666666666666",
		OwnerPrincipalKind: "user",
		OwnerPrincipalID:   "77777777-7777-4777-8777-777777777777",
		EventType:          EventWorkspaceTaskCompleted,
		FilterJSON:         json.RawMessage(`{"actorKinds":["agent"],"excludeActor":true}`),
		HandlerKind:        HandlerAutomation,
		ActionKind:         ActionNotifyHuman,
		ActionSpec:         json.RawMessage(`{"selector":"self","title":"Task complete"}`),
		Enabled:            true,
	}
	if _, _, err := validateSubscription(&subscription); err != nil {
		t.Fatal(err)
	}
}
