package triggerruntime

import (
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestActionEventMatrixMatchesSharedAsyncAPI(t *testing.T) {
	_, file, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("cannot locate the test file")
	}
	path, err := filepath.Abs(filepath.Join(
		filepath.Dir(file), "..", "..", "..", "..", "spec", "events", "asyncapi.json",
	))
	if err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read shared AsyncAPI fixture: %v", err)
	}
	var fixture struct {
		Channels map[string]struct {
			EventType string   `json:"x-xh-event-type"`
			Actions   []string `json:"x-xh-actions"`
		} `json:"channels"`
	}
	if err := json.Unmarshal(data, &fixture); err != nil {
		t.Fatalf("decode shared AsyncAPI fixture: %v", err)
	}

	expected := make(map[EventType]map[ActionKind]bool, len(fixture.Channels))
	for _, channel := range fixture.Channels {
		event := EventType(channel.EventType)
		if _, duplicate := expected[event]; duplicate {
			t.Fatalf("AsyncAPI fixture declares %s more than once", event)
		}
		expected[event] = make(map[ActionKind]bool, len(channel.Actions))
		for _, action := range channel.Actions {
			expected[event][ActionKind(action)] = true
		}
	}

	allActions := []ActionKind{
		ActionAdvise, ActionNotifyHuman, ActionWakeAgent,
		ActionStartAgentRun, ActionStartWorkspaceJob,
	}
	for event := range eventTypes {
		if _, ok := expected[event]; !ok {
			t.Fatalf("AsyncAPI fixture is missing event %s", event)
		}
	}
	for event, allowed := range expected {
		if _, ok := eventTypes[event]; !ok {
			t.Fatalf("AsyncAPI fixture declares unknown event %s", event)
		}
		for _, action := range allActions {
			want := allowed[action]
			if got := actionAllowed(action, event); got != want {
				t.Errorf("%s -> %s = %t, want %t", event, action, got, want)
			}
		}
	}
}

func TestActionHandlerKindsAreClosed(t *testing.T) {
	if got := requiredHandler(ActionAdvise); got != HandlerAdvice {
		t.Fatalf("advise handler = %s, want advice", got)
	}
	for _, action := range []ActionKind{
		ActionNotifyHuman, ActionWakeAgent, ActionStartAgentRun, ActionStartWorkspaceJob,
	} {
		if got := requiredHandler(action); got != HandlerAutomation {
			t.Fatalf("%s handler = %s, want automation", action, got)
		}
	}
}
