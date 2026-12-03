package triggerruntime

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"
)

func requiredHandler(action ActionKind) HandlerKind {
	if action == ActionAdvise {
		return HandlerAdvice
	}
	return HandlerAutomation
}

func actionAllowed(action ActionKind, event EventType) bool {
	switch action {
	case ActionAdvise:
		return event == EventApprovalRequested
	case ActionNotifyHuman, ActionStartAgentRun:
		return event != EventApprovalRequested
	case ActionWakeAgent:
		return event == EventChatRunTerminal ||
			event == EventScheduleDue ||
			event == EventCalendarStartingSoon ||
			event == EventWorkspaceTaskCompleted
	case ActionStartWorkspaceJob:
		return event == EventJobTerminal ||
			event == EventWorkspaceFileChanged ||
			event == EventScheduleDue ||
			event == EventWorkspaceTaskCompleted ||
			event == EventWebhookReceived
	default:
		return false
	}
}

func validateActionSpec(action ActionKind, raw json.RawMessage) error {
	var object map[string]json.RawMessage
	if err := json.Unmarshal(raw, &object); err != nil {
		return fmt.Errorf("decode action spec: %w", err)
	}
	switch action {
	case ActionAdvise:
		if err := requireOnlyKeys(object, nil, []string{"advisorKind"}); err != nil {
			return err
		}
		if value, ok := object["advisorKind"]; ok {
			if _, err := actionString(value, "advisorKind", 64, true); err != nil {
				return err
			}
		}
	case ActionNotifyHuman:
		if err := requireOnlyKeys(object, []string{"selector", "title"}, []string{"body"}); err != nil {
			return err
		}
		selector, err := actionString(object["selector"], "selector", 32, true)
		if err != nil {
			return err
		}
		switch selector {
		case "self", "taskOwner", "taskLeader", "participants", "completedBy":
		default:
			return fmt.Errorf("actionSpec.selector is unsupported: %q", selector)
		}
		if _, err := actionString(object["title"], "title", 200, true); err != nil {
			return err
		}
		if value, ok := object["body"]; ok {
			if _, err := actionString(value, "body", 2000, false); err != nil {
				return err
			}
		}
	case ActionWakeAgent:
		if err := requireOnlyKeys(object, []string{"participantId"}, nil); err != nil {
			return err
		}
		if err := actionUUID(object["participantId"], "participantId"); err != nil {
			return err
		}
	case ActionStartAgentRun:
		if err := requireOnlyKeys(object, []string{"sessionId", "prompt"}, nil); err != nil {
			return err
		}
		if err := actionUUID(object["sessionId"], "sessionId"); err != nil {
			return err
		}
		if _, err := actionString(object["prompt"], "prompt", 20000, true); err != nil {
			return err
		}
	case ActionStartWorkspaceJob:
		if err := requireOnlyKeys(object, []string{"command"},
			[]string{"args", "cwd", "timeoutSecs", "scope"}); err != nil {
			return err
		}
		if _, err := actionString(object["command"], "command", 4096, true); err != nil {
			return err
		}
		if value, ok := object["args"]; ok {
			var args []string
			if err := json.Unmarshal(value, &args); err != nil {
				return errors.New("actionSpec.args must be an array of strings")
			}
			if len(args) > 128 {
				return errors.New("actionSpec.args has too many items")
			}
			for _, arg := range args {
				if utf8.RuneCountInString(arg) > 4096 {
					return errors.New("actionSpec.args contains an item over 4096 characters")
				}
			}
		}
		if value, ok := object["cwd"]; ok {
			if _, err := actionString(value, "cwd", 1024, false); err != nil {
				return err
			}
		}
		if value, ok := object["timeoutSecs"]; ok {
			var seconds int64
			if err := json.Unmarshal(value, &seconds); err != nil || seconds < 1 || seconds > 86400 {
				return errors.New("actionSpec.timeoutSecs must be an integer between 1 and 86400")
			}
		}
		if value, ok := object["scope"]; ok {
			scope, err := actionString(value, "scope", 32, true)
			if err != nil {
				return err
			}
			switch scope {
			case "run", "session", "workspace":
			default:
				return errors.New("actionSpec.scope must be run, session or workspace")
			}
		}
	default:
		return fmt.Errorf("unsupported action %q", action)
	}
	return nil
}

func requireOnlyKeys(object map[string]json.RawMessage, required, optional []string) error {
	allowed := make(map[string]struct{}, len(required)+len(optional))
	for _, key := range required {
		allowed[key] = struct{}{}
		if _, ok := object[key]; !ok {
			return fmt.Errorf("actionSpec is missing %s", key)
		}
	}
	for _, key := range optional {
		allowed[key] = struct{}{}
	}
	for key := range object {
		if _, ok := allowed[key]; !ok {
			return fmt.Errorf("actionSpec contains unsupported key %q", key)
		}
	}
	return nil
}

func actionString(raw json.RawMessage, key string, maxLength int, required bool) (string, error) {
	if len(raw) == 0 {
		if required {
			return "", fmt.Errorf("actionSpec.%s is required", key)
		}
		return "", nil
	}
	var value string
	if err := json.Unmarshal(raw, &value); err != nil {
		return "", fmt.Errorf("actionSpec.%s must be a string", key)
	}
	if required && strings.TrimSpace(value) == "" {
		return "", fmt.Errorf("actionSpec.%s must not be blank", key)
	}
	if utf8.RuneCountInString(value) > maxLength {
		return "", fmt.Errorf("actionSpec.%s exceeds %d characters", key, maxLength)
	}
	return value, nil
}

func actionUUID(raw json.RawMessage, key string) error {
	value, err := actionString(raw, key, 36, true)
	if err != nil {
		return err
	}
	if !isUUID(value) {
		return fmt.Errorf("actionSpec.%s must be a UUID", key)
	}
	return nil
}
