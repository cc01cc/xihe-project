package triggerruntime

import (
	"context"
	"fmt"

	"github.com/jackc/pgx/v5"
)

// ActionStatus is the closed result vocabulary for one automation action.
type ActionStatus string

const (
	ActionSucceeded  ActionStatus = "succeeded"
	ActionRetryable  ActionStatus = "retryable"
	ActionDeadLetter ActionStatus = "dead_letter"
	ActionTargetGone ActionStatus = "target_gone"
)

// ActionContext is the immutable fact set passed to a fixed action executor.
// The executor receives the action transaction so its side effect and the
// delivery settlement can commit together.
type ActionContext struct {
	Event        Event
	Subscription Subscription
	Delivery     ClaimedDelivery
	Payload      []byte
}

// ActionOutcome maps a domain result onto the durable delivery state machine.
type ActionOutcome struct {
	Status     ActionStatus
	ResultRef  string
	Recipients int
	Code       string
	Detail     string
}

// ActionExecutor is the fixed action seam. There is no class, script, URL or
// plugin lookup; implementations must dispatch on ActionKind.
type ActionExecutor interface {
	Execute(context.Context, pgx.Tx, ActionContext) (ActionOutcome, error)
}

// ActionRegistry implements the only action that this research slice can
// perform without a Consumer-owned Agent/Job domain. Advice is intentionally
// outside the automation worker. The remaining actions fail closed as
// UNSUPPORTED instead of fabricating a Run or Job.
type ActionRegistry struct{}

func NewActionRegistry() *ActionRegistry {
	return &ActionRegistry{}
}

func (registry *ActionRegistry) Execute(
	ctx context.Context,
	tx pgx.Tx,
	action ActionContext,
) (ActionOutcome, error) {
	switch action.Subscription.ActionKind {
	case ActionNotifyHuman:
		return executeNotifyHuman(ctx, tx, action)
	case ActionAdvise:
		return ActionOutcome{
			Status: ActionDeadLetter,
			Code:   "advice_channel_not_in_automation",
			Detail: "advice is evaluated on the approval path, not by the automation worker",
		}, nil
	case ActionWakeAgent, ActionStartAgentRun, ActionStartWorkspaceJob:
		return ActionOutcome{
			Status: ActionDeadLetter,
			Code:   "action_not_implemented",
			Detail: fmt.Sprintf(
				"UNSUPPORTED: %s requires a Consumer-owned Agent/Job domain action port",
				action.Subscription.ActionKind,
			),
		}, nil
	default:
		return ActionOutcome{}, fmt.Errorf(
			"unsupported automation action %q",
			action.Subscription.ActionKind,
		)
	}
}

func executeNotifyHuman(
	ctx context.Context,
	tx pgx.Tx,
	action ActionContext,
) (ActionOutcome, error) {
	spec, recipients, err := resolveNotifyHuman(
		action.Subscription.ActionSpec,
		action.Subscription.OwnerPrincipalKind,
		action.Subscription.OwnerPrincipalID,
		action.Payload,
	)
	if err != nil {
		return ActionOutcome{
			Status: ActionDeadLetter,
			Code:   "invalid_action_spec",
			Detail: truncateError(err),
		}, nil
	}
	if len(recipients) == 0 {
		return ActionOutcome{
			Status: ActionTargetGone,
			Code:   "target_gone",
			Detail: "notify_human resolved no readable human",
		}, nil
	}
	for _, recipient := range recipients {
		if _, err := tx.Exec(ctx, `
			INSERT INTO human_notifications (
				id, workspace_id, recipient_user_id, source_event_id,
				delivery_id, title, body
			) VALUES ($1, $2, $3, $4, $5, $6, NULLIF($7, ''))
			ON CONFLICT (delivery_id, recipient_user_id) DO NOTHING
		`, newUUID(), action.Event.WorkspaceID, recipient, action.Event.ID,
			action.Delivery.ID, spec.Title, spec.Body); err != nil {
			return ActionOutcome{}, fmt.Errorf("write durable human notification: %w", err)
		}
	}
	return ActionOutcome{
		Status:     ActionSucceeded,
		ResultRef:  "notification:" + action.Delivery.ID,
		Recipients: len(recipients),
	}, nil
}

func createsAutomation(action ActionKind) bool {
	switch action {
	case ActionWakeAgent, ActionStartAgentRun, ActionStartWorkspaceJob:
		return true
	default:
		return false
	}
}

func requireActionOutcome(outcome ActionOutcome) error {
	switch outcome.Status {
	case ActionSucceeded, ActionRetryable, ActionDeadLetter, ActionTargetGone:
		return nil
	default:
		return fmt.Errorf("unsupported action outcome %q", outcome.Status)
	}
}
