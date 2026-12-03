package eventconformance

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"strings"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

// Load reads the shared event fixtures and validates the contract linkage before
// any case runs. A fixture typo or a cross-file version drift must fail here
// instead of silently producing a narrower test.
func Load(dir string) (*Bundle, error) {
	manifest, manifestBytes, err := readStrict[Manifest](filepath.Join(dir, "fixtures", "manifest.json"))
	if err != nil {
		return nil, err
	}
	if manifest.Contract != Contract {
		return nil, fmt.Errorf("manifest contract = %q, want %q", manifest.Contract, Contract)
	}
	if manifest.Version != SupportedVersion {
		return nil, fmt.Errorf("unsupported fixture version %d, want %d", manifest.Version, SupportedVersion)
	}
	if manifest.Status != "frozen" {
		return nil, fmt.Errorf("manifest status = %q, want frozen", manifest.Status)
	}
	for name, value := range manifest.Schemas {
		if value == "" || strings.ContainsAny(value, "\\") {
			return nil, fmt.Errorf("manifest.schemas.%s must be a forward-slash path, got %q", name, value)
		}
	}

	asyncAPI, asyncBytes, err := readDocument[AsyncAPI](filepath.Join(dir, "asyncapi.json"))
	if err != nil {
		return nil, err
	}

	bundle := &Bundle{Manifest: manifest, AsyncAPI: asyncAPI}
	bundle.Schemas = make(map[string]map[string]any, len(manifest.Schemas))
	bundle.EventSchemas = make(map[string]map[string]any, len(eventTypes))
	bundle.Fixtures = make(map[string]any, len(manifest.Valid)+len(manifest.Invalid))
	bundle.FixtureSHA256 = map[string]string{
		"asyncapi.json": digest(asyncBytes),
	}

	for name, relative := range manifest.Schemas {
		absolute := filepath.Join(dir, "fixtures", relative)
		document, data, err := readAnyStrict(absolute)
		if err != nil {
			return nil, fmt.Errorf("manifest.schemas.%s: %w", name, err)
		}
		object, ok := document.(map[string]any)
		if !ok {
			return nil, fmt.Errorf("schema %s is not a JSON object", name)
		}
		bundle.Schemas[name] = object
		bundle.FixtureSHA256["schemas/"+filepath.Base(relative)] = digest(data)
	}

	envelopeDocument, envelopeData, err := readAnyStrict(filepath.Join(dir, "schemas", "event-envelope.schema.json"))
	if err != nil {
		return nil, fmt.Errorf("event-envelope schema: %w", err)
	}
	envelopeObject, ok := envelopeDocument.(map[string]any)
	if !ok {
		return nil, errors.New("event-envelope schema is not a JSON object")
	}
	bundle.Schemas["event-envelope"] = envelopeObject
	bundle.FixtureSHA256["schemas/event-envelope.schema.json"] = digest(envelopeData)

	for _, entry := range append(manifest.Valid, manifest.Invalid...) {
		absolute := filepath.Join(dir, "fixtures", entry.File)
		document, data, err := readAnyStrict(absolute)
		if err != nil {
			return nil, fmt.Errorf("fixture %s: %w", entry.File, err)
		}
		if _, collision := bundle.Fixtures[entry.File]; collision {
			return nil, fmt.Errorf("fixture %s is listed more than once", entry.File)
		}
		bundle.Fixtures[entry.File] = document
		bundle.FixtureSHA256[entry.File] = digest(data)
	}
	bundle.FixtureSHA256["fixtures/manifest.json"] = digest(manifestBytes)

	if err := validateBundle(bundle); err != nil {
		return nil, err
	}
	if err := loadEventSchemas(dir, bundle); err != nil {
		return nil, err
	}
	return bundle, nil
}

// loadEventSchemas compiles each event's typed definition once. The union
// schema (event.schema.json) is only a container of $defs; validating against
// the container root accepts every event regardless of its eventType, so the
// runner validates against the per-event definition instead.
func loadEventSchemas(dir string, bundle *Bundle) error {
	union := bundle.Schemas["event"]
	if union == nil {
		return errors.New("event union schema is missing")
	}
	defs := objectAt(union, "$defs")
	if defs == nil {
		return errors.New("event union schema has no $defs")
	}
	for eventType, definitionName := range eventDefinitionNames {
		document := objectAt(defs, definitionName)
		if document == nil {
			return fmt.Errorf("event schema is missing $defs.%s for %s", definitionName, eventType)
		}
		bundle.EventSchemas[eventType] = document
	}
	return nil
}

func readStrict[T any](path string) (T, []byte, error) {
	return readTyped[T](path, true)
}

// readDocument decodes a full standard document (AsyncAPI/OpenAPI) where
// unknown vendor fields are part of the standard surface. Duplicate keys are
// still rejected; this is only a relaxation of struct-field closure.
func readDocument[T any](path string) (T, []byte, error) {
	return readTyped[T](path, false)
}

func readTyped[T any](path string, strict bool) (T, []byte, error) {
	var zero T
	data, err := os.ReadFile(path)
	if err != nil {
		return zero, nil, fmt.Errorf("read %s: %w", path, err)
	}
	if err := rejectDuplicateKeys(data); err != nil {
		return zero, nil, fmt.Errorf("%s: %w", path, err)
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	if strict {
		decoder.DisallowUnknownFields()
	}
	decoder.UseNumber()
	if err := decoder.Decode(&zero); err != nil {
		return zero, nil, fmt.Errorf("decode %s: %w", path, err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return zero, nil, fmt.Errorf("%s: trailing JSON value", path)
		}
		return zero, nil, fmt.Errorf("%s: trailing data: %w", path, err)
	}
	return zero, data, nil
}

func readAnyStrict(path string) (any, []byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, nil, fmt.Errorf("read %s: %w", path, err)
	}
	if err := rejectDuplicateKeys(data); err != nil {
		return nil, nil, fmt.Errorf("%s: %w", path, err)
	}
	document, err := jsonschema.UnmarshalJSON(bytes.NewReader(data))
	if err != nil {
		return nil, nil, fmt.Errorf("decode %s: %w", path, err)
	}
	return document, data, nil
}

// rejectDuplicateKeys walks every JSON object and fails when a key repeats.
func rejectDuplicateKeys(data []byte) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	return walkJSON(decoder, "$")
}

func walkJSON(decoder *json.Decoder, path string) error {
	token, err := decoder.Token()
	if err != nil {
		return err
	}
	delimiter, ok := token.(json.Delim)
	if !ok {
		return nil
	}
	switch delimiter {
	case '{':
		seen := map[string]struct{}{}
		for decoder.More() {
			keyToken, err := decoder.Token()
			if err != nil {
				return err
			}
			key, ok := keyToken.(string)
			if !ok {
				return fmt.Errorf("%s: object key is not a string", path)
			}
			if _, duplicate := seen[key]; duplicate {
				return fmt.Errorf("%s: duplicate object key %q", path, key)
			}
			seen[key] = struct{}{}
			if err := walkJSON(decoder, path+"."+key); err != nil {
				return err
			}
		}
		_, err = decoder.Token()
		return err
	case '[':
		index := 0
		for decoder.More() {
			if err := walkJSON(decoder, fmt.Sprintf("%s[%d]", path, index)); err != nil {
				return err
			}
			index++
		}
		_, err = decoder.Token()
		return err
	default:
		return fmt.Errorf("%s: unexpected delimiter %q", path, delimiter)
	}
}

func digest(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func validateBundle(bundle *Bundle) error {
	if !strings.HasPrefix(bundle.AsyncAPI.AsyncAPI, "3.") {
		return fmt.Errorf("asyncapi version = %q, want 3.x", bundle.AsyncAPI.AsyncAPI)
	}
	if bundle.AsyncAPI.Info.Version == "" {
		return fmt.Errorf("asyncapi info.version is empty")
	}
	if len(bundle.AsyncAPI.Channels) != len(eventTypes) {
		return fmt.Errorf("asyncapi channels = %d, want %d", len(bundle.AsyncAPI.Channels), len(eventTypes))
	}
	if len(bundle.AsyncAPI.Components.Messages) != len(eventTypes) {
		return fmt.Errorf("asyncapi messages = %d, want %d", len(bundle.AsyncAPI.Components.Messages), len(eventTypes))
	}
	if len(bundle.AsyncAPI.Operations) != len(eventTypes) {
		return fmt.Errorf("asyncapi operations = %d, want %d", len(bundle.AsyncAPI.Operations), len(eventTypes))
	}

	bundle.Channels = make(map[string]Channel, len(bundle.AsyncAPI.Channels))
	for name, channel := range bundle.AsyncAPI.Channels {
		if channel.EventType == "" {
			return fmt.Errorf("channel %s has no x-xh-event-type", name)
		}
		if !contains(eventTypes, channel.EventType) {
			return fmt.Errorf("channel %s eventType %q is not in the catalog", name, channel.EventType)
		}
		if _, duplicate := bundle.Channels[channel.EventType]; duplicate {
			return fmt.Errorf("eventType %q is declared by more than one channel", channel.EventType)
		}
		if len(channel.Messages) != 1 {
			return fmt.Errorf("channel %s must declare exactly one message", name)
		}
		if channel.Visibility == "" || !contains(visibilities, channel.Visibility) {
			return fmt.Errorf("channel %s visibility %q is invalid", name, channel.Visibility)
		}
		if len(channel.Actions) == 0 {
			return fmt.Errorf("channel %s has no x-xh-actions", name)
		}
		for _, action := range channel.Actions {
			if !contains(eventActions, action) {
				return fmt.Errorf("channel %s action %q is unknown", name, action)
			}
		}
		if channel.Delivery == "advice" {
			if channel.EventType != "approval.requested" {
				return fmt.Errorf("advice channel %s must be approval.requested", name)
			}
			if len(channel.Actions) != 1 || channel.Actions[0] != "advise" {
				return fmt.Errorf("advice channel %s must only allow advise", name)
			}
		} else if channel.Delivery == "automation" {
			if contains(channel.Actions, "advise") {
				return fmt.Errorf("automation channel %s cannot allow advise", name)
			}
		} else {
			return fmt.Errorf("channel %s delivery %q is invalid", name, channel.Delivery)
		}
		if channel.Status != "active" && channel.Status != "reserved" {
			return fmt.Errorf("channel %s status %q is invalid", name, channel.Status)
		}
		if !strings.Contains(channel.Dedupe, "{") {
			return fmt.Errorf("channel %s dedupe template has no placeholder", name)
		}
		bundle.Channels[channel.EventType] = channel
	}

	if err := validateManifestEntries(bundle.Manifest); err != nil {
		return err
	}
	return validateSchemaCatalog(bundle)
}

func validateManifestEntries(manifest Manifest) error {
	seen := map[string]string{}
	for _, entry := range manifest.Valid {
		if entry.File == "" || entry.Schema == "" {
			return fmt.Errorf("valid fixture entry must define file and schema")
		}
		if _, duplicate := seen[entry.File]; duplicate {
			return fmt.Errorf("fixture %s is listed more than once", entry.File)
		}
		seen[entry.File] = "valid"
		if _, ok := manifest.Schemas[entry.Schema]; !ok {
			return fmt.Errorf("valid fixture %s references unknown schema %q", entry.File, entry.Schema)
		}
	}
	for _, entry := range manifest.Invalid {
		if entry.File == "" || entry.Schema == "" {
			return fmt.Errorf("invalid fixture entry must define file and schema")
		}
		if _, duplicate := seen[entry.File]; duplicate {
			return fmt.Errorf("fixture %s is listed more than once", entry.File)
		}
		seen[entry.File] = "invalid"
		if _, ok := manifest.Schemas[entry.Schema]; !ok {
			return fmt.Errorf("invalid fixture %s references unknown schema %q", entry.File, entry.Schema)
		}
	}
	return nil
}

func validateSchemaCatalog(bundle *Bundle) error {
	envelope, ok := bundle.Schemas["event-envelope"]
	if !ok {
		return errors.New("bundle is missing the event envelope schema")
	}
	if envelope == nil {
		return errors.New("event schema is null")
	}
	props := objectAt(envelope, "properties")
	eventType := objectAt(props, "eventType")
	envelopeTypes := stringsAt(eventType, "enum")
	if joinSorted(envelopeTypes) != joinSorted(eventTypes) {
		return fmt.Errorf("event schema eventType enum = %s, want %s",
			joinSorted(envelopeTypes), joinSorted(eventTypes))
	}
	required := stringsAt(envelope, "required")
	for _, field := range []string{
		"eventId", "eventType", "payloadVersion", "occurredAt", "workspaceId",
		"origin", "actor", "subject", "refs", "revision", "dedupeKey",
		"visibility", "automationDepth", "payload",
	} {
		if !contains(required, field) {
			return fmt.Errorf("event envelope is missing required field %q", field)
		}
	}
	subscription, ok := bundle.Schemas["subscription"]
	if !ok {
		return errors.New("bundle is missing the subscription schema")
	}
	subscriptionTypes := stringsAt(objectAt(objectAt(objectAt(subscription, "properties"), "eventTypes"), "items"), "enum")
	if joinSorted(subscriptionTypes) != joinSorted(eventTypes) {
		return fmt.Errorf("subscription eventTypes enum = %s, want %s",
			joinSorted(subscriptionTypes), joinSorted(eventTypes))
	}

	action, ok := bundle.Schemas["action"]
	if !ok {
		return errors.New("bundle is missing the action schema")
	}
	actionDefs := objectAt(action, "$defs")
	if actionDefs == nil {
		return errors.New("action schema has no $defs")
	}
	if len(actionDefs) != len(actionKinds) {
		return fmt.Errorf("action schema defs = %d, want %d", len(actionDefs), len(actionKinds))
	}

	delivery, ok := bundle.Schemas["delivery"]
	if !ok {
		return errors.New("bundle is missing the delivery schema")
	}
	channel := objectAt(objectAt(delivery, "properties"), "channel")
	if constValue := valueAt(channel, "const"); constValue != "automation" {
		return fmt.Errorf("delivery channel const = %v, want automation", constValue)
	}
	return nil
}

func valueAt(document map[string]any, key string) any {
	if document == nil {
		return nil
	}
	return document[key]
}

func objectAt(document map[string]any, key string) map[string]any {
	if key == "" {
		return document
	}
	value, _ := document[key].(map[string]any)
	return value
}

func stringsAt(document map[string]any, key string) []string {
	if document == nil {
		return nil
	}
	values, ok := document[key].([]any)
	if !ok {
		return nil
	}
	result := make([]string, 0, len(values))
	for _, value := range values {
		if text, ok := value.(string); ok {
			result = append(result, text)
		}
	}
	return result
}

// schemaURL converts a manifest-relative schema path into a file URL for the
// compiler while keeping the fixture directory authoritative.
func schemaURL(dir, relative string) string {
	absolute, _ := filepath.Abs(filepath.Join(dir, "fixtures", relative))
	return (&url.URL{Scheme: "file", Path: filepath.ToSlash(absolute)}).String()
}
