package eventconformance

import "strings"

const (
	// Contract is the language-neutral event-catalog fixture contract name.
	Contract = "event-catalog"
	// SupportedVersion is the fixture contract version this runner understands.
	SupportedVersion = 1
)

// Result statuses are a closed set. A known gap or a skipped check is never a
// pass; the caller decides whether any status other than PASS is acceptable.
const (
	StatusPass     = "PASS"
	StatusKnownGap = "KNOWN_GAP"
	StatusFail     = "FAIL"
	StatusSkip     = "SKIP"
)

// Package-level closed vocabularies from the event contract. They are duplicated
// here on purpose: the runner must detect drift between AsyncAPI, JSON Schema
// and the fixture manifest instead of trusting one of them as the sole source.
var (
	eventTypes = []string{
		"approval.requested",
		"chat.run.terminal",
		"job.terminal",
		"workspace.file.changed",
		"schedule.due",
		"calendar.event.starting_soon",
		"workspace_task.completed",
		"webhook.received",
	}
	origins        = []string{"control_plane", "runtime", "agent", "scheduler", "calendar", "webhook"}
	visibilities   = []string{"session", "workspace", "owner", "participants"}
	eventActions   = []string{"advise", "notify_human", "wake_agent", "start_agent_run", "start_workspace_job"}
	automationActs = []string{"notify_human", "wake_agent", "start_agent_run", "start_workspace_job"}
	actionKinds    = []string{"advise", "notify_human", "wake_agent", "start_agent_run", "start_workspace_job"}
	handlerKinds   = []string{"advice", "automation"}
)

// eventDefinitionNames maps the wire event type to the JSON Schema definition
// in schemas/event.schema.json. Keeping this table explicit makes an event
// catalog change fail here instead of silently validating against nothing.
var eventDefinitionNames = map[string]string{
	"approval.requested":           "approvalRequested",
	"chat.run.terminal":            "chatRunTerminal",
	"job.terminal":                 "jobTerminal",
	"workspace.file.changed":       "workspaceFileChanged",
	"schedule.due":                 "scheduleDue",
	"calendar.event.starting_soon": "calendarStartingSoon",
	"workspace_task.completed":     "workspaceTaskCompleted",
	"webhook.received":             "webhookReceived",
}

// Manifest mirrors spec/events/fixtures/manifest.json.
type Manifest struct {
	Contract   string            `json:"contract"`
	Version    int               `json:"version"`
	Status     string            `json:"status"`
	Schemas    map[string]string `json:"schemas"`
	Valid      []FixtureEntry    `json:"valid"`
	Invalid    []FixtureEntry    `json:"invalid"`
	DedupeCase []DedupeCase      `json:"dedupeCases"`
}

type FixtureEntry struct {
	File   string `json:"file"`
	Schema string `json:"schema"`
	Reason string `json:"reason"`
}

type DedupeCase struct {
	ID                  string           `json:"id"`
	Deliveries          []DedupeDelivery `json:"deliveries"`
	ExpectedSideEffects int              `json:"expectedSideEffects"`
}

type DedupeDelivery struct {
	SubscriptionID string `json:"subscriptionId"`
	DedupeKey      string `json:"dedupeKey"`
}

// AsyncAPI is the subset of the AsyncAPI 3.0 document needed to check the
// catalog, channel matrix and payload schema refs.
type AsyncAPI struct {
	AsyncAPI   string               `json:"asyncapi"`
	Info       AsyncInfo            `json:"info"`
	Channels   map[string]Channel   `json:"channels"`
	Operations map[string]Operation `json:"operations"`
	Components AsyncComponents      `json:"components"`
}

type AsyncInfo struct {
	Title   string `json:"title"`
	Version string `json:"version"`
}

type Channel struct {
	Address               string                `json:"address"`
	Title                 string                `json:"title"`
	Messages              map[string]MessageRef `json:"messages"`
	EventType             string                `json:"x-xh-event-type"`
	Origin                []string              `json:"x-xh-origin"`
	Visibility            string                `json:"x-xh-visibility"`
	Actions               []string              `json:"x-xh-actions"`
	Delivery              string                `json:"x-xh-delivery"`
	Dedupe                string                `json:"x-xh-dedupe-template"`
	Status                string                `json:"x-xh-status"`
	AdviceOnly            bool                  `json:"x-xh-advice-only"`
	RequiresSourceEventID bool                  `json:"x-xh-requires-source-event-id"`
	RequiresOccurrenceKey bool                  `json:"x-xh-requires-occurrence-key"`
	DefaultNotifyOnly     bool                  `json:"x-xh-default-notify-only"`
	DirectObjectCreation  *bool                 `json:"x-xh-direct-object-creation"`
	TimeSourceOnly        bool                  `json:"x-xh-time-source-only"`
	CAS                   string                `json:"x-xh-cas-transition"`
	BlockedIsDerived      bool                  `json:"x-xh-blocked-is-derived"`
	BodyMaxBytes          int                   `json:"x-xh-body-max-bytes"`
}

type MessageRef struct {
	Ref string `json:"$ref"`
}

type Operation struct {
	Action   string `json:"action"`
	Channel  Ref    `json:"channel"`
	Messages []Ref  `json:"messages"`
	Handler  string `json:"x-xh-handler"`
}

type Ref struct {
	Ref string `json:"$ref"`
}

type AsyncComponents struct {
	Messages map[string]AsyncMessage `json:"messages"`
}

type AsyncMessage struct {
	Name        string `json:"name"`
	ContentType string `json:"contentType"`
	Payload     Ref    `json:"payload"`
}

// Bundle holds the parsed fixtures needed by the executor.
type Bundle struct {
	Manifest      Manifest
	AsyncAPI      AsyncAPI
	Channels      map[string]Channel
	Schemas       map[string]map[string]any
	EventSchemas  map[string]map[string]any
	Fixtures      map[string]any
	FixtureSHA256 map[string]string
}

// CaseResult is one observable conformance verdict.
type CaseResult struct {
	ID         string `json:"id"`
	Category   string `json:"category"`
	Expected   string `json:"expected"`
	Actual     string `json:"actual"`
	Status     string `json:"status"`
	KnownGapID string `json:"knownGapId,omitempty"`
	Detail     string `json:"detail,omitempty"`
}

type GroupResult struct {
	Total    int          `json:"total"`
	Pass     int          `json:"pass"`
	KnownGap int          `json:"knownGap"`
	Skip     int          `json:"skip"`
	Fail     int          `json:"fail"`
	Cases    []CaseResult `json:"cases"`
}

type Summary struct {
	Total    int `json:"total"`
	Pass     int `json:"pass"`
	KnownGap int `json:"knownGap"`
	Skip     int `json:"skip"`
	Fail     int `json:"fail"`
}

// Result is the deterministic JSON written by the CLI.
type Result struct {
	Contract      string            `json:"contract"`
	Version       int               `json:"version"`
	GeneratedBy   string            `json:"generatedBy"`
	GoVersion     string            `json:"goVersion"`
	FixtureDir    string            `json:"fixtureDir"`
	FixtureSHA256 map[string]string `json:"fixtureSha256"`
	Catalog       GroupResult       `json:"catalog"`
	Schema        GroupResult       `json:"schema"`
	Semantics     GroupResult       `json:"semantics"`
	Dedupe        GroupResult       `json:"dedupe"`
	Summary       Summary           `json:"summary"`
}

func makeResult(id, category, expected string, actual evaluation) CaseResult {
	return CaseResult{
		ID:       id,
		Category: category,
		Expected: expected,
		Actual:   actual.Actual,
		Status:   actual.Status,
		Detail:   actual.Detail,
	}
}

// evaluation is the internal verdict used before mapping to a public status.
type evaluation struct {
	Actual string
	Status string
	Detail string
}

func okEvaluation(actual, detail string) evaluation {
	return evaluation{Actual: actual, Status: StatusPass, Detail: detail}
}

func failEvaluation(actual, detail string) evaluation {
	return evaluation{Actual: actual, Status: StatusFail, Detail: detail}
}

func skipEvaluation(detail string) evaluation {
	return evaluation{Actual: "skip", Status: StatusSkip, Detail: detail}
}

func knownGapEvaluation(actual, detail string) evaluation {
	return evaluation{Actual: actual, Status: StatusKnownGap, Detail: detail}
}

func finalizeGroup(group *GroupResult) {
	group.Total = len(group.Cases)
	for _, testCase := range group.Cases {
		switch testCase.Status {
		case StatusPass:
			group.Pass++
		case StatusKnownGap:
			group.KnownGap++
		case StatusSkip:
			group.Skip++
		case StatusFail:
			group.Fail++
		}
	}
}

func summarize(groups ...GroupResult) Summary {
	summary := Summary{}
	for _, group := range groups {
		summary.Total += group.Total
		summary.Pass += group.Pass
		summary.KnownGap += group.KnownGap
		summary.Skip += group.Skip
		summary.Fail += group.Fail
	}
	return summary
}

func contains(set []string, value string) bool {
	for _, candidate := range set {
		if candidate == value {
			return true
		}
	}
	return false
}

func sortedSet(set []string) []string {
	unique := make(map[string]struct{}, len(set))
	for _, value := range set {
		unique[value] = struct{}{}
	}
	values := make([]string, 0, len(unique))
	for value := range unique {
		values = append(values, value)
	}
	sortStrings(values)
	return values
}

func sortStrings(values []string) {
	for i := 1; i < len(values); i++ {
		for j := i; j > 0 && values[j] < values[j-1]; j-- {
			values[j], values[j-1] = values[j-1], values[j]
		}
	}
}

func joinSorted(values []string) string {
	sortStrings(values)
	return strings.Join(values, ",")
}
