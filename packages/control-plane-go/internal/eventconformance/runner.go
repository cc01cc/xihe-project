package eventconformance

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strings"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

var secretKeyPattern = regexp.MustCompile(`^(secret|token|password|passwd|api[_-]?key|authorization|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key|credential[_-]?value)$`)

// Run executes the event-catalog conformance suite.
func Run(ctx context.Context, dir string) (Result, error) {
	if err := ctx.Err(); err != nil {
		return Result{}, err
	}
	bundle, err := Load(dir)
	if err != nil {
		return Result{}, err
	}

	compiler, err := compileSchemas(dir, bundle)
	if err != nil {
		return Result{}, err
	}

	result := Result{
		Contract:      bundle.Manifest.Contract,
		Version:       bundle.Manifest.Version,
		GeneratedBy:   "go-cp-event-conformance",
		GoVersion:     runtime.Version(),
		FixtureDir:    fixtureLabel(dir),
		FixtureSHA256: bundle.FixtureSHA256,
	}
	result.Catalog = runCatalog(ctx, bundle)
	result.Schema = runSchema(ctx, bundle, compiler)
	result.Semantics = runSemantics(ctx, bundle)
	result.Dedupe = runDedupe(ctx, bundle.Manifest.DedupeCase)
	result.Summary = summarize(result.Catalog, result.Schema, result.Semantics, result.Dedupe)
	if err := ctx.Err(); err != nil {
		return Result{}, err
	}
	return result, nil
}

type compiledSchemas struct {
	event        *jsonschema.Schema
	events       map[string]*jsonschema.Schema
	channels     map[string]Channel
	subscription *jsonschema.Schema
	delivery     *jsonschema.Schema
	action       *jsonschema.Schema
}

func compileSchemas(dir string, bundle *Bundle) (*compiledSchemas, error) {
	compiler := jsonschema.NewCompiler()
	compiler.DefaultDraft(jsonschema.Draft2020)
	compiler.AssertFormat()
	compiler.UseLoader(jsonschema.SchemeURLLoader{"file": jsonschema.FileLoader{}})
	compiler.UseRegexpEngine(func(pattern string) (jsonschema.Regexp, error) {
		return compileSchemaRegexp(pattern)
	})
	for name, relative := range bundle.Manifest.Schemas {
		document, ok := bundle.Schemas[name]
		if !ok || document == nil {
			return nil, fmt.Errorf("schema %s is missing", name)
		}
		if err := addSchemaResource(compiler, dir, name, relative, document); err != nil {
			return nil, fmt.Errorf("add schema %s: %w", name, err)
		}
	}
	// Per-event definitions are compiled from full event fixtures, not as
	// standalone resources; see compileSchemas below.
	// event-envelope.schema.json is the shared base schema referenced by every
	// event definition, but it is not part of manifest.schemas (that map lists
	// the fixture-facing schemas). It must still be registered under its $id so
	// cross-file $refs resolve without network or a fake https loader.
	envelope, ok := bundle.Schemas["event-envelope"]
	if !ok || envelope == nil {
		return nil, fmt.Errorf("event envelope schema is missing")
	}
	if err := addSchemaResource(compiler, dir, "event-envelope", "../schemas/event-envelope.schema.json", envelope); err != nil {
		return nil, fmt.Errorf("add schema event-envelope: %w", err)
	}
	compiled := &compiledSchemas{}
	compiled.channels = bundle.Channels
	var err error
	if compiled.event, err = compiler.Compile(schemaURL(dir, bundle.Manifest.Schemas["event"])); err != nil {
		return nil, fmt.Errorf("compile event schema: %w", err)
	}
	if compiled.subscription, err = compiler.Compile(schemaURL(dir, bundle.Manifest.Schemas["subscription"])); err != nil {
		return nil, fmt.Errorf("compile subscription schema: %w", err)
	}
	if compiled.delivery, err = compiler.Compile(schemaURL(dir, bundle.Manifest.Schemas["delivery"])); err != nil {
		return nil, fmt.Errorf("compile delivery schema: %w", err)
	}
	if compiled.action, err = compiler.Compile(schemaURL(dir, bundle.Manifest.Schemas["action"])); err != nil {
		return nil, fmt.Errorf("compile action schema: %w", err)
	}
	compiled.events = make(map[string]*jsonschema.Schema, len(bundle.EventSchemas))
	for eventType := range bundle.EventSchemas {
		uri := eventDefinitionURL(dir, bundle, eventType)
		if compiled.events[eventType], err = compiler.Compile(uri); err != nil {
			return nil, fmt.Errorf("compile event schema %s: %w", eventType, err)
		}
	}
	return compiled, nil
}

// eventDefinitionURL points at the per-event $defs entry in the canonical
// event.schema.json. The fragment form keeps the base URI at the real schema
// file, so relative $refs (event-envelope.schema.json) still resolve locally.
func eventDefinitionURL(dir string, bundle *Bundle, eventType string) string {
	return schemaURL(dir, bundle.Manifest.Schemas["event"]) + "#/$defs/" + eventDefinitionNames[eventType]
}

// addSchemaResource registers a schema under its file URL and under every $id
// it declares. Relative $ref resolution picks the base URI, so the root $id
// (with the trailing filename) must also be registered.
func addSchemaResource(compiler *jsonschema.Compiler, dir, name, relative string, document map[string]any) error {
	if err := compiler.AddResource(schemaURL(dir, relative), document); err != nil {
		return err
	}
	if id, ok := document["$id"].(string); ok && id != "" {
		if err := compiler.AddResource(id, document); err != nil {
			return fmt.Errorf("$id %s: %w", id, err)
		}
	}
	return nil
}

func runCatalog(ctx context.Context, bundle *Bundle) GroupResult {
	group := GroupResult{}
	if ctx.Err() != nil {
		return group
	}

	channelTypes := make([]string, 0, len(bundle.Channels))
	for eventType := range bundle.Channels {
		channelTypes = append(channelTypes, eventType)
	}
	sort.Strings(channelTypes)
	actual := joinSorted(channelTypes)
	expected := joinSorted(eventTypes)
	group.Cases = append(group.Cases, makeResult(
		"event.catalog.coverage", "catalog", "all event types", passFail(actual == expected, actual, expected)))

	for _, eventType := range channelTypes {
		if ctx.Err() != nil {
			break
		}
		channel := bundle.Channels[eventType]
		contractError := channelCatalogError(eventType, channel)
		var valid bool
		switch {
		case channel.Delivery == "advice":
			valid = eventType == "approval.requested" && len(channel.Actions) == 1 && channel.Actions[0] == "advise"
		case channel.Delivery == "automation":
			valid = !contains(channel.Actions, "advise")
		default:
			valid = false
		}
		if contractError == nil {
			contractError = adviceOnlyMismatch(channel)
		}
		if contractError != nil {
			valid = false
		}
		detail := fmt.Sprintf("delivery=%s actions=%s visibility=%s origin=%s",
			channel.Delivery, joinSorted(channel.Actions), channel.Visibility,
			joinSorted(channel.Origin))
		if contractError != nil {
			detail = contractError.Error() + "; " + detail
		}
		group.Cases = append(group.Cases, makeResult(
			"event.channel."+slug(eventType), "channel-matrix",
			"valid handler/action pair", passFail(valid, detail, detail)))
	}
	finalizeGroup(&group)
	return group
}

func adviceOnlyMismatch(channel Channel) error {
	if channel.AdviceOnly != (channel.Delivery == "advice") {
		return fmt.Errorf("x-xh-advice-only must match delivery")
	}
	return nil
}

type catalogExpectation struct {
	origin     string
	visibility string
}

var catalogExpectations = map[string]catalogExpectation{
	"approval.requested": {
		origin: "control_plane", visibility: "session",
	},
	"chat.run.terminal": {
		origin: "control_plane", visibility: "session",
	},
	"job.terminal": {
		origin: "control_plane", visibility: "workspace",
	},
	"workspace.file.changed": {
		origin: "runtime", visibility: "workspace",
	},
	"schedule.due": {
		origin: "scheduler", visibility: "owner",
	},
	"calendar.event.starting_soon": {
		origin: "calendar", visibility: "participants",
	},
	"workspace_task.completed": {
		origin: "control_plane", visibility: "workspace",
	},
	"webhook.received": {
		origin: "webhook", visibility: "workspace",
	},
}

func channelCatalogError(eventType string, channel Channel) error {
	expected, ok := catalogExpectations[eventType]
	if !ok {
		return fmt.Errorf("event type %q has no catalog expectation", eventType)
	}
	if channel.Visibility != expected.visibility {
		return fmt.Errorf("visibility=%s, want %s", channel.Visibility, expected.visibility)
	}
	if len(channel.Origin) != 1 || channel.Origin[0] != expected.origin {
		return fmt.Errorf("origin=%s, want [%s]", joinSorted(channel.Origin), expected.origin)
	}
	if eventType == "workspace.file.changed" && !channel.RequiresSourceEventID {
		return fmt.Errorf("workspace.file.changed requires sourceEventId")
	}
	if eventType == "workspace.file.changed" &&
		channel.DirectObjectCreation != nil && *channel.DirectObjectCreation {
		return fmt.Errorf("workspace.file.changed must not create objects directly")
	}
	if (eventType == "schedule.due" || eventType == "calendar.event.starting_soon") &&
		!channel.RequiresOccurrenceKey {
		return fmt.Errorf("%s requires occurrenceKey", eventType)
	}
	if eventType == "workspace_task.completed" {
		if channel.CAS != "in_progress->done" {
			return fmt.Errorf("CAS transition=%q, want in_progress->done", channel.CAS)
		}
		if !channel.BlockedIsDerived {
			return fmt.Errorf("blocked must be marked as derived")
		}
	}
	return nil
}

func runSchema(ctx context.Context, bundle *Bundle, compiled *compiledSchemas) GroupResult {
	group := GroupResult{}
	for _, entry := range bundle.Manifest.Valid {
		if ctx.Err() != nil {
			break
		}
		document := bundle.Fixtures[entry.File]
		err := validateEntry(compiled, entry, document)
		group.Cases = append(group.Cases, makeResult(
			"event.schema.valid."+slug(entry.File), entry.Schema,
			"accept",
			schemaVerdict(err, "accept")))
	}
	for _, entry := range bundle.Manifest.Invalid {
		if ctx.Err() != nil {
			break
		}
		document := bundle.Fixtures[entry.File]
		err := validateEntry(compiled, entry, document)
		if err == nil {
			group.Cases = append(group.Cases, makeResult(
				"event.schema.invalid."+slug(entry.File), entry.Schema,
				"reject", failEvaluation("accept", "invalid fixture unexpectedly passed: "+entry.Reason)))
			continue
		}
		group.Cases = append(group.Cases, makeResult(
			"event.schema.invalid."+slug(entry.File), entry.Schema,
			"reject", okEvaluation("reject", firstLine(err.Error()))))
	}
	finalizeGroup(&group)
	return group
}

func validateEntry(compiled *compiledSchemas, entry FixtureEntry, document any) error {
	switch entry.Schema {
	case "event":
		event, ok := document.(map[string]any)
		if !ok {
			return fmt.Errorf("event fixture is not a JSON object")
		}
		eventType, _ := event["eventType"].(string)
		schema, ok := compiled.events[eventType]
		if !ok {
			return fmt.Errorf("no compiled event schema for %q", eventType)
		}
		if err := schema.Validate(document); err != nil {
			return err
		}
		return eventSemanticError(event, compiled.channels)
	case "subscription":
		if err := compiled.subscription.Validate(document); err != nil {
			return err
		}
		return subscriptionSemanticError(document)
	case "delivery":
		return compiled.delivery.Validate(document)
	case "action":
		return compiled.action.Validate(document)
	default:
		return fmt.Errorf("unknown schema %q", entry.Schema)
	}
}

func runSemantics(ctx context.Context, bundle *Bundle) GroupResult {
	group := GroupResult{}
	for _, entry := range bundle.Manifest.Valid {
		if entry.Schema != "event" {
			continue
		}
		if ctx.Err() != nil {
			break
		}
		document := bundle.Fixtures[entry.File]
		event, ok := document.(map[string]any)
		if !ok {
			group.Cases = append(group.Cases, makeResult(
				"event.semantics."+slug(entry.File), "semantics", "object", failEvaluation("not-object", "event fixture is not an object")))
			continue
		}
		err := eventSemanticError(event, bundle.Channels)
		group.Cases = append(group.Cases, makeResult(
			"event.semantics."+slug(entry.File), "semantics", "consistent",
			passFail(err == nil, joinDetail(err), "")))
	}
	finalizeGroup(&group)
	return group
}

func runDedupe(ctx context.Context, cases []DedupeCase) GroupResult {
	group := GroupResult{}
	for _, dedupeCase := range cases {
		if ctx.Err() != nil {
			break
		}
		seen := map[string]struct{}{}
		detail := ""
		for _, delivery := range dedupeCase.Deliveries {
			if delivery.SubscriptionID == "" || delivery.DedupeKey == "" {
				detail = "delivery identity is incomplete"
				break
			}
			seen[delivery.SubscriptionID+"\x00"+delivery.DedupeKey] = struct{}{}
		}
		if detail == "" && len(seen) != dedupeCase.ExpectedSideEffects {
			detail = fmt.Sprintf("side effects = %d, want %d", len(seen), dedupeCase.ExpectedSideEffects)
		}
		group.Cases = append(group.Cases, makeResult(
			"event.dedupe."+slug(dedupeCase.ID), "dedupe", "dedupe side effect count",
			passFail(detail == "", orDefault(detail, fmt.Sprintf("side effects = %d", len(seen))), "")))
	}
	finalizeGroup(&group)
	return group
}

func eventSemanticError(event map[string]any, channels map[string]Channel) error {
	eventType, _ := event["eventType"].(string)
	channel, ok := channels[eventType]
	if !ok {
		return fmt.Errorf("unknown eventType %q", eventType)
	}
	subject, _ := event["subject"].(map[string]any)
	if revision, present := event["revision"]; present {
		if subjectRevision, present := subject["revision"]; present {
			if number(subjectRevision) != number(revision) {
				return fmt.Errorf("$.subject.revision = %v, want envelope revision %v", subjectRevision, revision)
			}
		}
	}
	if channel.RequiresOccurrenceKey {
		if text, ok := event["occurrenceKey"].(string); !ok || strings.TrimSpace(text) == "" {
			return fmt.Errorf("$.occurrenceKey is required for %s", eventType)
		}
	}
	if channel.RequiresSourceEventID {
		payload, _ := event["payload"].(map[string]any)
		if text, ok := payload["sourceEventId"].(string); !ok || strings.TrimSpace(text) == "" {
			return fmt.Errorf("$.payload.sourceEventId is required for %s", eventType)
		}
	}
	if eventType == "workspace_task.completed" {
		payload, _ := event["payload"].(map[string]any)
		if payloadTaskID, _ := payload["taskId"].(string); payloadTaskID != "" {
			if subjectID, _ := subject["id"].(string); payloadTaskID != subjectID {
				return fmt.Errorf("$.payload.taskId %q does not match subject id %q", payloadTaskID, subjectID)
			}
		}
	}
	expected, err := renderDedupeKey(channel.Dedupe, event)
	if err != nil {
		return err
	}
	if actual, _ := event["dedupeKey"].(string); actual != expected {
		return fmt.Errorf("$.dedupeKey = %q, want %q", actual, expected)
	}
	return scanSecrets(event, "$")
}

func subscriptionSemanticError(document any) error {
	subscription, ok := document.(map[string]any)
	if !ok {
		return fmt.Errorf("subscription fixture is not an object")
	}
	handler, _ := subscription["handler"].(map[string]any)
	action, _ := subscription["action"].(map[string]any)
	handlerKind, _ := handler["kind"].(string)
	actionKind, _ := action["kind"].(string)
	eventTypes, _ := subscription["eventTypes"].([]any)
	if handlerKind == "advice" {
		if len(eventTypes) != 1 {
			return fmt.Errorf("$.eventTypes: advice subscriptions require exactly approval.requested")
		}
		if eventType, _ := eventTypes[0].(string); eventType != "approval.requested" {
			return fmt.Errorf("$.eventTypes: advice subscriptions must be approval.requested")
		}
		if actionKind != "advise" {
			return fmt.Errorf("$.action.kind: advice subscriptions require advise")
		}
	}
	return nil
}

func renderDedupeKey(template string, event map[string]any) (string, error) {
	context := map[string]any{}
	for key, value := range event {
		context[key] = value
	}
	if payload, ok := event["payload"].(map[string]any); ok {
		for key, value := range payload {
			context[key] = value
		}
	}
	var missing string
	rendered := template
	for strings.Contains(rendered, "{") {
		start := strings.Index(rendered, "{")
		end := strings.Index(rendered[start:], "}")
		if end < 0 {
			return "", fmt.Errorf("dedupe template has an unterminated placeholder")
		}
		key := rendered[start+1 : start+end]
		value, ok := context[key]
		if !ok || value == nil {
			missing = key
			break
		}
		rendered = rendered[:start] + fmt.Sprint(value) + rendered[start+end+1:]
	}
	if missing != "" {
		return "", fmt.Errorf("$.dedupeKey template references missing field %q", missing)
	}
	return rendered, nil
}

func scanSecrets(value any, path string) error {
	switch node := value.(type) {
	case map[string]any:
		for key, child := range node {
			if secretKeyPattern.MatchString(key) {
				return fmt.Errorf("%s.%s: secret-bearing field is forbidden", path, key)
			}
			if err := scanSecrets(child, path+"."+key); err != nil {
				return err
			}
		}
	case []any:
		for index, child := range node {
			if err := scanSecrets(child, fmt.Sprintf("%s[%d]", path, index)); err != nil {
				return err
			}
		}
	}
	return nil
}

func passFail(ok bool, actual, expected string) evaluation {
	if ok {
		return okEvaluation(orDefault(actual, "ok"), "")
	}
	if expected == "" {
		return failEvaluation(actual, actual)
	}
	return failEvaluation(actual, fmt.Sprintf("got %s, want %s", actual, expected))
}

func schemaVerdict(err error, expected string) evaluation {
	if err == nil {
		return okEvaluation(expected, "")
	}
	return failEvaluation("reject", firstLine(err.Error()))
}

func joinDetail(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}

func firstLine(text string) string {
	if index := strings.IndexByte(text, '\n'); index >= 0 {
		return text[:index]
	}
	return text
}

func number(value any) float64 {
	switch typed := value.(type) {
	case json.Number:
		result, _ := typed.Float64()
		return result
	case float64:
		return typed
	case int:
		return float64(typed)
	case int64:
		return float64(typed)
	default:
		return 0
	}
}

func orDefault(value, fallback string) string {
	if value == "" {
		return fallback
	}
	return value
}

func slug(value string) string {
	replacer := strings.NewReplacer("/", "-", "\\", "-", ".", "-", "_", "-", " ", "-")
	return strings.Trim(replacer.Replace(value), "-")
}

func fixtureLabel(dir string) string {
	clean := filepath.ToSlash(filepath.Clean(dir))
	const marker = "spec/events"
	if index := strings.Index(clean, marker); index >= 0 {
		return clean[index:]
	}
	return clean
}

// Marshal renders the result deterministically and without HTML escaping.
func Marshal(result Result, pretty bool) ([]byte, error) {
	var buffer bytes.Buffer
	encoder := json.NewEncoder(&buffer)
	encoder.SetEscapeHTML(false)
	if pretty {
		encoder.SetIndent("", "  ")
	}
	if err := encoder.Encode(result); err != nil {
		return nil, err
	}
	return bytes.TrimSuffix(buffer.Bytes(), []byte("\n")), nil
}

func WriteResult(path string, result Result, pretty bool) error {
	data, err := Marshal(result, pretty)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, append(data, '\n'), 0o644)
}
