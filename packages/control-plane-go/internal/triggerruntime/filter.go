package triggerruntime

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf16"
)

const (
	maxSessionFilterValues = 100
	maxStatusFilterValues  = 20
	maxPathFilterValues    = 32
	maxRefFilterValues     = 32
	maxActorFilterValues   = 3
)

var filterKeys = map[string]struct{}{
	"sessionIds":   {},
	"runStatuses":  {},
	"jobStatuses":  {},
	"pathPrefixes": {},
	"changeTypes":  {},
	"actorKinds":   {},
	"excludeActor": {},
	"refs":         {},
}

type subscriptionFilter struct {
	sessionIDs   []string
	runStatuses  []string
	jobStatuses  []string
	pathPrefixes []string
	changeTypes  []string
	actorKinds   []string
	refs         []string
	excludeActor bool
	hasSessions  bool
	hasRunStates bool
	hasJobStates bool
	hasPaths     bool
	hasChanges   bool
	hasActors    bool
	hasRefs      bool
}

func compileSubscriptionFilter(raw json.RawMessage) (subscriptionFilter, error) {
	var filter subscriptionFilter
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		trimmed = []byte("{}")
	}
	var object map[string]json.RawMessage
	if err := json.Unmarshal(trimmed, &object); err != nil {
		return filter, fmt.Errorf("subscription filter must be a JSON object: %w", err)
	}
	if object == nil {
		return filter, errors.New("subscription filter must be a JSON object")
	}
	for key := range object {
		if _, ok := filterKeys[key]; !ok {
			return filter, fmt.Errorf("subscription filter key %q is not in the closed set", key)
		}
	}

	var err error
	if value, ok := object["sessionIds"]; ok {
		filter.sessionIDs, err = parseFilterStringArray(value, "sessionIds", maxSessionFilterValues, 36, true)
		filter.hasSessions = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["runStatuses"]; ok {
		filter.runStatuses, err = parseFilterStringArray(value, "runStatuses", maxStatusFilterValues, 32, false)
		filter.hasRunStates = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["jobStatuses"]; ok {
		filter.jobStatuses, err = parseFilterStringArray(value, "jobStatuses", maxStatusFilterValues, 32, false)
		filter.hasJobStates = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["pathPrefixes"]; ok {
		filter.pathPrefixes, err = parseFilterStringArray(value, "pathPrefixes", maxPathFilterValues, 512, false)
		filter.hasPaths = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["changeTypes"]; ok {
		filter.changeTypes, err = parseFilterStringArray(value, "changeTypes", maxStatusFilterValues, 32, false)
		filter.hasChanges = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["actorKinds"]; ok {
		filter.actorKinds, err = parseFilterStringArray(value, "actorKinds", maxActorFilterValues, 16, false)
		filter.hasActors = true
		if err != nil {
			return filter, err
		}
		for _, actorKind := range filter.actorKinds {
			if !validActorKind(actorKind) {
				return filter, fmt.Errorf("subscription filter.actorKinds contains unsupported value %q", actorKind)
			}
		}
	}
	if value, ok := object["refs"]; ok {
		filter.refs, err = parseFilterStringArray(value, "refs", maxRefFilterValues, 200, false)
		filter.hasRefs = true
		if err != nil {
			return filter, err
		}
	}
	if value, ok := object["excludeActor"]; ok {
		var decoded any
		if err := json.Unmarshal(value, &decoded); err != nil {
			return filter, errors.New("subscription filter.excludeActor must be boolean")
		}
		boolean, ok := decoded.(bool)
		if !ok {
			return filter, errors.New("subscription filter.excludeActor must be boolean")
		}
		filter.excludeActor = boolean
	}
	return filter, nil
}

func parseFilterStringArray(raw json.RawMessage, key string, maxItems, maxLength int, requireUUID bool) ([]string, error) {
	var value any
	if err := json.Unmarshal(raw, &value); err != nil {
		return nil, fmt.Errorf("subscription filter.%s must be an array: %w", key, err)
	}
	items, ok := value.([]any)
	if !ok {
		return nil, fmt.Errorf("subscription filter.%s must be an array", key)
	}
	if len(items) > maxItems {
		return nil, fmt.Errorf("subscription filter.%s has too many items", key)
	}
	result := make([]string, 0, len(items))
	seen := make(map[string]struct{}, len(items))
	for _, item := range items {
		text, ok := item.(string)
		if !ok {
			return nil, fmt.Errorf("subscription filter.%s items must be strings", key)
		}
		if strings.TrimSpace(text) == "" {
			return nil, fmt.Errorf("subscription filter.%s contains an invalid value", key)
		}
		if utf16Length(text) > maxLength {
			return nil, fmt.Errorf("subscription filter.%s contains an invalid value", key)
		}
		if requireUUID && !isUUID(text) {
			return nil, fmt.Errorf("subscription filter.%s contains an invalid UUID", key)
		}
		if _, duplicate := seen[text]; duplicate {
			return nil, fmt.Errorf("subscription filter.%s contains a duplicate", key)
		}
		seen[text] = struct{}{}
		result = append(result, text)
	}
	return result, nil
}

func (filter subscriptionFilter) matches(subscription Subscription, event Event) bool {
	if filter.excludeActor &&
		subscription.OwnerPrincipalKind == event.ActorKind &&
		subscription.OwnerPrincipalID == event.ActorID {
		return false
	}

	payload := map[string]json.RawMessage{}
	if len(bytes.TrimSpace(event.Payload)) != 0 {
		if err := json.Unmarshal(event.Payload, &payload); err != nil {
			return false
		}
	}
	if filter.hasSessions {
		sessionID, ok := payloadString(payload, "sessionId")
		if !ok || !containsString(filter.sessionIDs, sessionID) {
			return false
		}
	}
	if filter.hasRunStates {
		status, ok := payloadString(payload, "status")
		if !ok || !containsString(filter.runStatuses, status) {
			return false
		}
	}
	if filter.hasJobStates {
		status, ok := payloadString(payload, "status")
		if !ok || !containsString(filter.jobStatuses, status) {
			return false
		}
	}
	if filter.hasChanges {
		changeType, ok := payloadString(payload, "changeType")
		if !ok || !containsString(filter.changeTypes, changeType) {
			return false
		}
	}
	if filter.hasActors && !containsString(filter.actorKinds, event.ActorKind) {
		return false
	}
	if filter.hasPaths {
		path, _ := payloadString(payload, "path")
		if path == "" {
			return false
		}
		matched := false
		for _, prefix := range filter.pathPrefixes {
			if strings.HasPrefix(path, prefix) {
				matched = true
				break
			}
		}
		if !matched {
			return false
		}
	}
	if filter.hasRefs {
		eventRefs, ok := payloadStrings(payload, "refs")
		if !ok {
			return false
		}
		matched := false
		for _, ref := range eventRefs {
			if containsString(filter.refs, ref) {
				matched = true
				break
			}
		}
		if !matched {
			return false
		}
	}
	return true
}

func payloadString(payload map[string]json.RawMessage, key string) (string, bool) {
	raw, ok := payload[key]
	if !ok {
		return "", false
	}
	var value string
	if err := json.Unmarshal(raw, &value); err != nil {
		return "", false
	}
	return value, true
}

func payloadStrings(payload map[string]json.RawMessage, key string) ([]string, bool) {
	raw, ok := payload[key]
	if !ok {
		return nil, false
	}
	var values []json.RawMessage
	if err := json.Unmarshal(raw, &values); err != nil {
		return nil, false
	}
	result := make([]string, 0, len(values))
	for _, value := range values {
		var text string
		if err := json.Unmarshal(value, &text); err != nil {
			continue
		}
		result = append(result, text)
	}
	return result, true
}

func containsString(values []string, candidate string) bool {
	for _, value := range values {
		if value == candidate {
			return true
		}
	}
	return false
}

func validActorKind(value string) bool {
	switch value {
	case "user", "agent", "system":
		return true
	default:
		return false
	}
}

func isUUID(value string) bool {
	if len(value) != 36 {
		return false
	}
	for index, char := range value {
		switch index {
		case 8, 13, 18, 23:
			if char != '-' {
				return false
			}
		default:
			if !((char >= '0' && char <= '9') ||
				(char >= 'a' && char <= 'f') ||
				(char >= 'A' && char <= 'F')) {
				return false
			}
		}
	}
	return true
}

func utf16Length(value string) int {
	return len(utf16.Encode([]rune(value)))
}
