package httpapi

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
)

const (
	testCallerID    = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	testOtherUserID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	testAgentID     = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
	testWorkspaceID = "11111111-1111-4111-8111-111111111111"
)

type fakeSubscriptionAuthority struct {
	selfManage bool
	manage     bool
	agents     map[string]bool
}

func (authority fakeSubscriptionAuthority) RequireWorkspace(_ context.Context, workspaceID string,
	_ triggerruntime.Principal) error {
	if workspaceID != testWorkspaceID {
		return triggerruntime.ErrWorkspaceNotFound
	}
	return nil
}

func (authority fakeSubscriptionAuthority) CanSelfManage(context.Context, string,
	triggerruntime.Principal) bool {
	return authority.selfManage
}

func (authority fakeSubscriptionAuthority) CanManage(context.Context, string,
	triggerruntime.Principal) bool {
	return authority.manage
}

func (authority fakeSubscriptionAuthority) ActiveAgent(_ context.Context, _ string,
	agentID string) bool {
	return authority.agents[agentID]
}

type fakeSubscriptionRepository struct {
	mu       sync.Mutex
	rows     map[string]triggerruntime.Subscription
	canceled map[string]int
}

func newFakeSubscriptionRepository() *fakeSubscriptionRepository {
	return &fakeSubscriptionRepository{
		rows:     make(map[string]triggerruntime.Subscription),
		canceled: make(map[string]int),
	}
}

func (repository *fakeSubscriptionRepository) ListAutomation(_ context.Context, workspaceID string,
	owner *triggerruntime.Principal) ([]triggerruntime.Subscription, error) {
	repository.mu.Lock()
	defer repository.mu.Unlock()
	rows := make([]triggerruntime.Subscription, 0)
	for _, row := range repository.rows {
		if row.WorkspaceID != workspaceID || row.HandlerKind != triggerruntime.HandlerAutomation {
			continue
		}
		if owner != nil && (row.OwnerPrincipalKind != owner.Kind || row.OwnerPrincipalID != owner.ID) {
			continue
		}
		rows = append(rows, row)
	}
	sort.Slice(rows, func(left, right int) bool { return rows[left].ID < rows[right].ID })
	return rows, nil
}

func (repository *fakeSubscriptionRepository) Get(_ context.Context, workspaceID,
	id string) (triggerruntime.Subscription, error) {
	repository.mu.Lock()
	defer repository.mu.Unlock()
	row, ok := repository.rows[id]
	if !ok || row.WorkspaceID != workspaceID {
		return triggerruntime.Subscription{}, triggerruntime.ErrSubscriptionNotFound
	}
	return row, nil
}

func (repository *fakeSubscriptionRepository) Create(_ context.Context,
	subscription triggerruntime.Subscription) (triggerruntime.Subscription, error) {
	repository.mu.Lock()
	defer repository.mu.Unlock()
	repository.rows[subscription.ID] = subscription
	return subscription, nil
}

func (repository *fakeSubscriptionRepository) Update(_ context.Context,
	subscription triggerruntime.Subscription, expectedRevision int) (triggerruntime.Subscription, error) {
	repository.mu.Lock()
	defer repository.mu.Unlock()
	existing, ok := repository.rows[subscription.ID]
	if !ok || existing.WorkspaceID != subscription.WorkspaceID {
		return triggerruntime.Subscription{}, triggerruntime.ErrSubscriptionNotFound
	}
	if existing.Revision != expectedRevision {
		return triggerruntime.Subscription{}, triggerruntime.ErrSubscriptionRevisionConflict
	}
	repository.rows[subscription.ID] = subscription
	if !subscription.Enabled {
		repository.canceled[subscription.ID]++
	}
	return subscription, nil
}

func newSubscriptionServer(t *testing.T, authority triggerruntime.SubscriptionAuthority) (
	*httptest.Server, *fakeSubscriptionRepository,
) {
	t.Helper()
	repository := newFakeSubscriptionRepository()
	service := triggerruntime.NewSubscriptionService(repository, authority,
		triggerruntime.SubscriptionServiceOptions{
			Now: func() time.Time {
				return time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)
			},
		})
	config := testConfig()
	config.ResearchPrincipalID = testCallerID
	config.SubscriptionService = service
	server := httptest.NewServer(mustHandler(t, config))
	t.Cleanup(server.Close)
	return server, repository
}

func TestAutomationSubscriptionCRUD(t *testing.T) {
	t.Parallel()
	server, repository := newSubscriptionServer(t, fakeSubscriptionAuthority{selfManage: true})

	created := createSubscription(t, server, `{
		"eventType":"calendar.event.starting_soon",
		"filter":{"actorKinds":["user"],"excludeActor":true},
		"actionKind":"notify_human",
		"actionSpec":{"selector":"self","title":"Meeting starts soon","body":"Open the agenda."}
	}`, http.StatusCreated)
	if created.OwnerPrincipalID != testCallerID || created.WorkspaceID != testWorkspaceID {
		t.Fatalf("created subscription = %+v", created)
	}
	if created.HandlerKind != "automation" || created.ActionKind != "notify_human" {
		t.Fatalf("created handler/action = %s/%s", created.HandlerKind, created.ActionKind)
	}
	if created.Revision != 0 || !created.Enabled || created.EnabledSince == "" {
		t.Fatalf("created lifecycle = %+v", created)
	}
	if string(created.Filter) != `{"actorKinds":["user"],"excludeActor":true}` {
		t.Fatalf("created filter = %s", created.Filter)
	}

	response := doSubscriptionRequest(t, server, http.MethodGet,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", "", true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		t.Fatalf("list status = %d", response.StatusCode)
	}
	var list automationSubscriptionListResponse
	if err := json.NewDecoder(response.Body).Decode(&list); err != nil {
		t.Fatal(err)
	}
	if len(list.Subscriptions) != 1 || list.Subscriptions[0].ID != created.ID {
		t.Fatalf("list = %+v", list)
	}

	updated := updateSubscription(t, server, created.ID,
		`{"expectedRevision":0,"enabled":false}`, http.StatusOK)
	if updated.Revision != 1 || updated.Enabled {
		t.Fatalf("updated lifecycle = %+v", updated)
	}
	if string(updated.Filter) != string(created.Filter) ||
		string(updated.ActionSpec) != string(created.ActionSpec) {
		t.Fatalf("omitted PATCH fields changed: filter=%s actionSpec=%s",
			updated.Filter, updated.ActionSpec)
	}
	if repository.canceled[created.ID] != 1 {
		t.Fatalf("pending delivery cancellations = %d, want 1", repository.canceled[created.ID])
	}

	response = doSubscriptionRequest(t, server, http.MethodDelete,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions/"+
			created.ID+"?expectedRevision=1", "", true)
	response.Body.Close()
	if response.StatusCode != http.StatusNoContent {
		t.Fatalf("delete status = %d", response.StatusCode)
	}
	row, err := repository.Get(context.Background(), testWorkspaceID, created.ID)
	if err != nil {
		t.Fatal(err)
	}
	if row.Enabled || row.Revision != 2 {
		t.Fatalf("disabled row = %+v", row)
	}
	if repository.canceled[created.ID] != 2 {
		t.Fatalf("pending delivery cancellations after delete = %d, want 2",
			repository.canceled[created.ID])
	}
}

func TestAutomationSubscriptionRevisionConflict(t *testing.T) {
	t.Parallel()
	server, _ := newSubscriptionServer(t, fakeSubscriptionAuthority{selfManage: true})
	created := createSubscription(t, server, `{
		"eventType":"calendar.event.starting_soon",
		"actionKind":"notify_human",
		"actionSpec":{"selector":"self","title":"Meeting starts soon"}
	}`, http.StatusCreated)

	response := doSubscriptionRequest(t, server, http.MethodPatch,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions/"+created.ID,
		`{"expectedRevision":9,"enabled":false}`, true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusConflict {
		t.Fatalf("status = %d, want 409", response.StatusCode)
	}
	problem := decodeProblem(t, response)
	if problem.Code != "TRIGGER_SUBSCRIPTION_REVISION_CONFLICT" {
		t.Fatalf("problem code = %q", problem.Code)
	}
}

func TestAutomationSubscriptionPermissionsAndVisibility(t *testing.T) {
	t.Parallel()
	authority := fakeSubscriptionAuthority{
		selfManage: true,
		agents:     map[string]bool{testAgentID: true},
	}
	server, repository := newSubscriptionServer(t, authority)
	repository.rows["own"] = triggerruntime.Subscription{
		ID: "own", WorkspaceID: testWorkspaceID, OwnerPrincipalKind: "user",
		OwnerPrincipalID: testCallerID, EventType: triggerruntime.EventCalendarStartingSoon,
		HandlerKind: triggerruntime.HandlerAutomation, ActionKind: triggerruntime.ActionNotifyHuman,
		FilterJSON: json.RawMessage(`{}`), ActionSpec: json.RawMessage(`{"selector":"self","title":"Own"}`),
		Enabled: true, EnabledSince: time.Now().UTC(),
	}
	repository.rows["other"] = triggerruntime.Subscription{
		ID: "other", WorkspaceID: testWorkspaceID, OwnerPrincipalKind: "user",
		OwnerPrincipalID: testOtherUserID, EventType: triggerruntime.EventCalendarStartingSoon,
		HandlerKind: triggerruntime.HandlerAutomation, ActionKind: triggerruntime.ActionNotifyHuman,
		FilterJSON: json.RawMessage(`{}`), ActionSpec: json.RawMessage(`{"selector":"self","title":"Other"}`),
		Enabled: true, EnabledSince: time.Now().UTC(),
	}

	response := doSubscriptionRequest(t, server, http.MethodGet,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", "", true)
	var list automationSubscriptionListResponse
	if err := json.NewDecoder(response.Body).Decode(&list); err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if len(list.Subscriptions) != 1 || list.Subscriptions[0].ID != "own" {
		t.Fatalf("self-managed list = %+v", list)
	}

	response = doSubscriptionRequest(t, server, http.MethodPost,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", `{
			"ownerPrincipalKind":"user",
			"ownerPrincipalId":"`+testOtherUserID+`",
			"eventType":"calendar.event.starting_soon",
			"actionKind":"notify_human",
			"actionSpec":{"selector":"self","title":"Other reminder"}
		}`, true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusForbidden {
		t.Fatalf("cross-owner create status = %d, want 403", response.StatusCode)
	}

	managerServer, managerRepository := newSubscriptionServer(t,
		fakeSubscriptionAuthority{selfManage: true, manage: true})
	managerRepository.rows["own"] = repository.rows["own"]
	managerRepository.rows["other"] = repository.rows["other"]
	response = doSubscriptionRequest(t, managerServer, http.MethodGet,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", "", true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		t.Fatalf("manager list status = %d", response.StatusCode)
	}
	list = automationSubscriptionListResponse{}
	if err := json.NewDecoder(response.Body).Decode(&list); err != nil {
		t.Fatal(err)
	}
	if len(list.Subscriptions) != 2 {
		t.Fatalf("manager list size = %d, want 2", len(list.Subscriptions))
	}
}

func TestAutomationSubscriptionManagerCanCreateAgentOwned(t *testing.T) {
	t.Parallel()
	server, _ := newSubscriptionServer(t, fakeSubscriptionAuthority{
		manage: true,
		agents: map[string]bool{testAgentID: true},
	})
	created := createSubscription(t, server, `{
		"ownerPrincipalKind":"agent",
		"ownerPrincipalId":"`+testAgentID+`",
		"eventType":"workspace_task.completed",
		"filter":{"excludeActor":true},
		"actionKind":"wake_agent",
		"actionSpec":{"participantId":"`+testAgentID+`"}
	}`, http.StatusCreated)
	if created.OwnerPrincipalKind != "agent" || created.OwnerPrincipalID != testAgentID {
		t.Fatalf("created owner = %s/%s", created.OwnerPrincipalKind, created.OwnerPrincipalID)
	}
}

func TestAutomationSubscriptionRejectsInvalidFilterAndActionMatrix(t *testing.T) {
	t.Parallel()
	server, _ := newSubscriptionServer(t, fakeSubscriptionAuthority{selfManage: true})
	cases := []struct {
		name string
		body string
	}{
		{
			name: "open filter vocabulary",
			body: `{
				"eventType":"calendar.event.starting_soon",
				"filter":{"jsonPath":"$.payload"},
				"actionKind":"notify_human",
				"actionSpec":{"selector":"self","title":"Reminder"}
			}`,
		},
		{
			name: "null filter",
			body: `{
				"eventType":"calendar.event.starting_soon",
				"filter":null,
				"actionKind":"notify_human",
				"actionSpec":{"selector":"self","title":"Reminder"}
			}`,
		},
		{
			name: "action event mismatch",
			body: `{
				"eventType":"calendar.event.starting_soon",
				"actionKind":"start_workspace_job",
				"actionSpec":{"command":"echo"}
			}`,
		},
		{
			name: "action spec open vocabulary",
			body: `{
				"eventType":"calendar.event.starting_soon",
				"actionKind":"notify_human",
				"actionSpec":{"selector":"self","title":"Reminder","script":"alert(1)"}
			}`,
		},
		{
			name: "advice on automation face",
			body: `{
				"eventType":"approval.requested",
				"actionKind":"advise",
				"actionSpec":{}
			}`,
		},
	}
	for _, testCase := range cases {
		t.Run(testCase.name, func(t *testing.T) {
			response := doSubscriptionRequest(t, server, http.MethodPost,
				"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions",
				testCase.body, true)
			defer response.Body.Close()
			if response.StatusCode != http.StatusBadRequest {
				t.Fatalf("status = %d, want 400", response.StatusCode)
			}
			if problem := decodeProblem(t, response); problem.Code != "INVALID_REQUEST" {
				t.Fatalf("problem = %+v", problem)
			}
		})
	}
}

func TestAutomationSubscriptionRequiresAuthAndExpectedRevision(t *testing.T) {
	t.Parallel()
	server, _ := newSubscriptionServer(t, fakeSubscriptionAuthority{selfManage: true})
	response := doSubscriptionRequest(t, server, http.MethodGet,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", "", false)
	response.Body.Close()
	if response.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unauthenticated status = %d", response.StatusCode)
	}

	response = doSubscriptionRequest(t, server, http.MethodPatch,
		"/api/v1/workspaces/"+testWorkspaceID+
			"/automation/subscriptions/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
		`{"enabled":false}`, true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusBadRequest {
		t.Fatalf("missing expectedRevision status = %d", response.StatusCode)
	}
	if problem := decodeProblem(t, response); problem.Code != "INVALID_REQUEST" {
		t.Fatalf("problem = %+v", problem)
	}
}

func TestAutomationSubscriptionsWithoutRuntimeAreExplicitlyUnsupported(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()
	response := doSubscriptionRequest(t, server, http.MethodGet,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", "", true)
	defer response.Body.Close()
	if response.StatusCode != http.StatusNotImplemented {
		t.Fatalf("status = %d, want 501", response.StatusCode)
	}
	if problem := decodeProblem(t, response); problem.Code != "UNSUPPORTED" {
		t.Fatalf("problem = %+v", problem)
	}
}

func createSubscription(t *testing.T, server *httptest.Server, body string,
	wantStatus int) automationSubscriptionResponse {
	t.Helper()
	response := doSubscriptionRequest(t, server, http.MethodPost,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions", body, true)
	defer response.Body.Close()
	if response.StatusCode != wantStatus {
		payload, _ := io.ReadAll(response.Body)
		t.Fatalf("create status = %d, want %d; body=%s", response.StatusCode, wantStatus, payload)
	}
	var created automationSubscriptionResponse
	if err := json.NewDecoder(response.Body).Decode(&created); err != nil {
		t.Fatal(err)
	}
	return created
}

func updateSubscription(t *testing.T, server *httptest.Server, id, body string,
	wantStatus int) automationSubscriptionResponse {
	t.Helper()
	response := doSubscriptionRequest(t, server, http.MethodPatch,
		"/api/v1/workspaces/"+testWorkspaceID+"/automation/subscriptions/"+id, body, true)
	defer response.Body.Close()
	if response.StatusCode != wantStatus {
		payload, _ := io.ReadAll(response.Body)
		t.Fatalf("update status = %d, want %d; body=%s", response.StatusCode, wantStatus, payload)
	}
	var updated automationSubscriptionResponse
	if err := json.NewDecoder(response.Body).Decode(&updated); err != nil {
		t.Fatal(err)
	}
	return updated
}

func doSubscriptionRequest(t *testing.T, server *httptest.Server, method, path, body string,
	authorized bool) *http.Response {
	t.Helper()
	request, err := http.NewRequest(method, server.URL+path, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Content-Type", "application/json")
	if authorized {
		request.Header.Set("Authorization", "Bearer "+fixtureToken)
	}
	response, err := server.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	return response
}

func decodeProblem(t *testing.T, response *http.Response) struct {
	Code      string `json:"code"`
	RequestID string `json:"requestId"`
} {
	t.Helper()
	var problem struct {
		Code      string `json:"code"`
		RequestID string `json:"requestId"`
	}
	if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
		t.Fatal(err)
	}
	return problem
}
