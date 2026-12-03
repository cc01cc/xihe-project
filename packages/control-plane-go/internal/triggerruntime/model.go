package triggerruntime

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	MaxAttempts = 8
	baseDelay   = 2 * time.Second
	maxDelay    = 300 * time.Second
)

type EventType string

const (
	EventApprovalRequested      EventType = "approval.requested"
	EventChatRunTerminal        EventType = "chat.run.terminal"
	EventJobTerminal            EventType = "job.terminal"
	EventWorkspaceFileChanged   EventType = "workspace.file.changed"
	EventScheduleDue            EventType = "schedule.due"
	EventCalendarStartingSoon   EventType = "calendar.event.starting_soon"
	EventWorkspaceTaskCompleted EventType = "workspace_task.completed"
	EventWebhookReceived        EventType = "webhook.received"
)

type HandlerKind string

const (
	HandlerAdvice     HandlerKind = "advice"
	HandlerAutomation HandlerKind = "automation"
)

type ActionKind string

const (
	ActionAdvise            ActionKind = "advise"
	ActionNotifyHuman       ActionKind = "notify_human"
	ActionWakeAgent         ActionKind = "wake_agent"
	ActionStartAgentRun     ActionKind = "start_agent_run"
	ActionStartWorkspaceJob ActionKind = "start_workspace_job"
)

type Event struct {
	ID               string
	EventKey         string
	Type             EventType
	WorkspaceID      string
	SourceKind       string
	SourceID         string
	ActorKind        string
	ActorID          string
	SubjectType      string
	SubjectID        string
	SubjectRevision  *int64
	Visibility       string
	OccurredAt       time.Time
	Payload          json.RawMessage
	CorrelationID    string
	CausationEventID string
	RootEventID      string
	AutomationDepth  int
}

type Subscription struct {
	ID                     string
	WorkspaceID            string
	OwnerPrincipalKind     string
	OwnerPrincipalID       string
	EventType              EventType
	FilterJSON             json.RawMessage
	HandlerKind            HandlerKind
	ActionKind             ActionKind
	ActionSpec             json.RawMessage
	Enabled                bool
	EnabledSince           time.Time
	Revision               int
	CreatedByPrincipalKind string
	CreatedByPrincipalID   string
}

type PublishResult struct {
	EventID     string
	Duplicate   bool
	DeliveryIDs []string
}

type ClaimedDelivery struct {
	ID             string
	EventID        string
	SubscriptionID string
	ActionKind     ActionKind
	Attempts       int
	LeaseOwner     string
}

type WorkerOutcome struct {
	Status     string
	DeliveryID string
	Attempts   int
	Recipients int
	ResultRef  string
	LastError  string
}

var eventTypes = map[EventType]struct{}{
	EventApprovalRequested:      {},
	EventChatRunTerminal:        {},
	EventJobTerminal:            {},
	EventWorkspaceFileChanged:   {},
	EventScheduleDue:            {},
	EventCalendarStartingSoon:   {},
	EventWorkspaceTaskCompleted: {},
	EventWebhookReceived:        {},
}

var sourceKinds = map[string]struct{}{
	"approval": {}, "chat_run": {}, "workspace_job": {}, "file": {},
	"schedule": {}, "calendar": {}, "workspace_task": {}, "webhook": {},
}

var actorKinds = map[string]struct{}{
	"user": {}, "agent": {}, "system": {},
}

var visibilities = map[string]struct{}{
	"session": {}, "workspace": {}, "owner": {}, "participants": {},
}

var actionKinds = map[ActionKind]struct{}{
	ActionAdvise: {}, ActionNotifyHuman: {}, ActionWakeAgent: {},
	ActionStartAgentRun: {}, ActionStartWorkspaceJob: {},
}

func validateEvent(event Event) ([]byte, error) {
	if strings.TrimSpace(event.ID) == "" {
		return nil, errors.New("event id is required")
	}
	if strings.TrimSpace(event.EventKey) == "" || len(event.EventKey) > 200 {
		return nil, errors.New("event_key must be present and at most 200 characters")
	}
	if _, ok := eventTypes[event.Type]; !ok {
		return nil, fmt.Errorf("unsupported event type %q", event.Type)
	}
	for label, value := range map[string]string{
		"workspace id": event.WorkspaceID,
		"source id":    event.SourceID,
		"actor id":     event.ActorID,
		"subject type": event.SubjectType,
		"subject id":   event.SubjectID,
	} {
		if strings.TrimSpace(value) == "" {
			return nil, fmt.Errorf("%s is required", label)
		}
	}
	if _, ok := sourceKinds[event.SourceKind]; !ok {
		return nil, fmt.Errorf("unsupported source_kind %q", event.SourceKind)
	}
	if _, ok := actorKinds[event.ActorKind]; !ok {
		return nil, fmt.Errorf("unsupported actor_kind %q", event.ActorKind)
	}
	if _, ok := visibilities[event.Visibility]; !ok {
		return nil, fmt.Errorf("unsupported visibility %q", event.Visibility)
	}
	if event.AutomationDepth < 0 || event.AutomationDepth > 4 {
		return nil, errors.New("automation depth must be between 0 and 4")
	}
	return normalizeJSONObject(event.Payload, "event payload")
}

func validateSubscription(subscription *Subscription) ([]byte, []byte, error) {
	if strings.TrimSpace(subscription.ID) == "" || strings.TrimSpace(subscription.WorkspaceID) == "" {
		return nil, nil, errors.New("subscription id and workspace id are required")
	}
	if subscription.OwnerPrincipalKind != "user" && subscription.OwnerPrincipalKind != "agent" {
		return nil, nil, errors.New("subscription owner must be user or agent")
	}
	if strings.TrimSpace(subscription.OwnerPrincipalID) == "" {
		return nil, nil, errors.New("subscription owner principal id is required")
	}
	if _, ok := eventTypes[subscription.EventType]; !ok {
		return nil, nil, fmt.Errorf("unsupported subscription event type %q", subscription.EventType)
	}
	if subscription.HandlerKind != HandlerAdvice && subscription.HandlerKind != HandlerAutomation {
		return nil, nil, fmt.Errorf("unsupported handler kind %q", subscription.HandlerKind)
	}
	if _, ok := actionKinds[subscription.ActionKind]; !ok {
		return nil, nil, fmt.Errorf("unsupported action kind %q", subscription.ActionKind)
	}
	if subscription.HandlerKind != requiredHandler(subscription.ActionKind) {
		return nil, nil, errors.New("handler kind does not match action kind")
	}
	if !actionAllowed(subscription.ActionKind, subscription.EventType) {
		return nil, nil, fmt.Errorf("action %q is not allowed for event type %q",
			subscription.ActionKind, subscription.EventType)
	}
	filter, err := normalizeJSONObject(subscription.FilterJSON, "subscription filter")
	if err != nil {
		return nil, nil, err
	}
	if _, err := compileSubscriptionFilter(filter); err != nil {
		return nil, nil, err
	}
	action, err := normalizeJSONObject(subscription.ActionSpec, "subscription action spec")
	if err != nil {
		return nil, nil, err
	}
	if err := validateActionSpec(subscription.ActionKind, action); err != nil {
		return nil, nil, err
	}
	if subscription.CreatedByPrincipalKind == "" {
		subscription.CreatedByPrincipalKind = "system"
	}
	if subscription.CreatedByPrincipalKind != "user" &&
		subscription.CreatedByPrincipalKind != "agent" &&
		subscription.CreatedByPrincipalKind != "system" {
		return nil, nil, fmt.Errorf("unsupported creator kind %q", subscription.CreatedByPrincipalKind)
	}
	if subscription.CreatedByPrincipalID == "" {
		subscription.CreatedByPrincipalID = subscription.OwnerPrincipalID
	}
	return filter, action, nil
}

func normalizeJSONObject(raw json.RawMessage, label string) ([]byte, error) {
	if len(raw) == 0 {
		return []byte("{}"), nil
	}
	var object map[string]json.RawMessage
	if err := json.Unmarshal(raw, &object); err != nil {
		return nil, fmt.Errorf("%s must be a JSON object: %w", label, err)
	}
	if object == nil {
		return nil, fmt.Errorf("%s must be a JSON object", label)
	}
	return json.Marshal(object)
}

func Backoff(attempt int) time.Duration {
	if attempt <= 0 {
		return 0
	}
	delay := baseDelay
	for index := 1; index < attempt; index++ {
		delay *= 2
		if delay >= maxDelay {
			return maxDelay
		}
	}
	return delay
}

type notifyHumanSpec struct {
	Kind     ActionKind `json:"kind"`
	Selector string     `json:"selector"`
	Title    string     `json:"title"`
	Body     string     `json:"body"`
}

func resolveNotifyHuman(action json.RawMessage, ownerKind, ownerID string, payload json.RawMessage) (notifyHumanSpec, []string, error) {
	var spec notifyHumanSpec
	if err := json.Unmarshal(action, &spec); err != nil {
		return spec, nil, fmt.Errorf("decode notify_human action spec: %w", err)
	}
	if spec.Kind != "" && spec.Kind != ActionNotifyHuman {
		return spec, nil, fmt.Errorf("action spec kind = %q, want notify_human", spec.Kind)
	}
	if strings.TrimSpace(spec.Title) == "" {
		return spec, nil, errors.New("notify_human title is required")
	}
	if utf8.RuneCountInString(spec.Title) > 200 {
		return spec, nil, errors.New("notify_human title exceeds 200 characters")
	}
	if utf8.RuneCountInString(spec.Body) > 2000 {
		return spec, nil, errors.New("notify_human body exceeds 2000 characters")
	}

	var values map[string]json.RawMessage
	if err := json.Unmarshal(payload, &values); err != nil {
		return spec, nil, fmt.Errorf("decode event payload: %w", err)
	}
	switch spec.Selector {
	case "self":
		if ownerKind != "user" {
			return spec, nil, nil
		}
		return spec, []string{ownerID}, nil
	case "participants":
		recipients, err := recipientsFromPayload(values, "participantIds")
		return spec, recipients, err
	case "completedBy":
		recipients, err := recipientsFromPayload(values, "completedBy")
		return spec, recipients, err
	case "taskOwner":
		recipients, err := recipientsFromPayload(values, "ownerPrincipalId")
		return spec, recipients, err
	case "taskLeader":
		leader, err := recipientsFromPayload(values, "leaderPrincipalId")
		if err != nil {
			return spec, nil, err
		}
		taskLeader, err := recipientsFromPayload(values, "taskLeaderPrincipalId")
		if err != nil {
			return spec, nil, err
		}
		recipients, err := uniqueRecipients(append(leader, taskLeader...))
		return spec, recipients, err
	default:
		return spec, nil, fmt.Errorf("unsupported notify_human selector %q", spec.Selector)
	}
}

func recipientsFromPayload(values map[string]json.RawMessage, key string) ([]string, error) {
	raw, ok := values[key]
	if !ok || bytes.Equal(bytes.TrimSpace(raw), []byte("null")) {
		return []string{}, nil
	}
	var list []string
	if err := json.Unmarshal(raw, &list); err == nil {
		return uniqueRecipients(list)
	}
	var single string
	if err := json.Unmarshal(raw, &single); err != nil {
		return nil, fmt.Errorf("event payload %s must be a string or string array", key)
	}
	return uniqueRecipients([]string{single})
}

func uniqueRecipients(values []string) ([]string, error) {
	seen := make(map[string]struct{}, len(values))
	recipients := make([]string, 0, len(values))
	for _, value := range values {
		value = strings.TrimSpace(value)
		if value == "" {
			continue
		}
		value = strings.TrimPrefix(value, "user:")
		if !isUUID(value) {
			continue
		}
		if _, duplicate := seen[value]; duplicate {
			continue
		}
		seen[value] = struct{}{}
		recipients = append(recipients, value)
	}
	sort.Strings(recipients)
	return recipients, nil
}

func truncateError(err error) string {
	if err == nil {
		return ""
	}
	value := err.Error()
	if utf8.RuneCountInString(value) <= 1000 {
		return value
	}
	runes := []rune(value)
	return string(runes[:1000])
}
