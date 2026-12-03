package triggerruntime

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

var (
	ErrSubscriptionNotFound         = errors.New("trigger subscription not found")
	ErrSubscriptionRevisionConflict = errors.New("trigger subscription revision conflict")
	ErrForbidden                    = errors.New("forbidden")
	ErrWorkspaceNotFound            = errors.New("workspace not found")
	ErrAgentPrincipalNotFound       = errors.New("agent principal not found")
)

type ValidationError struct {
	Message string
}

func (err *ValidationError) Error() string {
	return err.Message
}

type Principal struct {
	Kind string
	ID   string
}

type SubscriptionAuthority interface {
	RequireWorkspace(ctx context.Context, workspaceID string, caller Principal) error
	CanSelfManage(ctx context.Context, workspaceID string, caller Principal) bool
	CanManage(ctx context.Context, workspaceID string, caller Principal) bool
	ActiveAgent(ctx context.Context, workspaceID, agentID string) bool
}

// SelfManageAuthority is the research-slice authority. It permits a caller to
// manage only its own rows; production JWT/workspace atom evaluation must
// replace it rather than widening it here.
type SelfManageAuthority struct{}

func (SelfManageAuthority) RequireWorkspace(context.Context, string, Principal) error {
	return nil
}

func (SelfManageAuthority) CanSelfManage(context.Context, string, Principal) bool {
	return true
}

func (SelfManageAuthority) CanManage(context.Context, string, Principal) bool {
	return false
}

func (SelfManageAuthority) ActiveAgent(context.Context, string, string) bool {
	return false
}

type SubscriptionRepository interface {
	ListAutomation(ctx context.Context, workspaceID string, owner *Principal) ([]Subscription, error)
	Get(ctx context.Context, workspaceID, id string) (Subscription, error)
	Create(ctx context.Context, subscription Subscription) (Subscription, error)
	Update(ctx context.Context, subscription Subscription, expectedRevision int) (Subscription, error)
}

type SubscriptionServiceOptions struct {
	Now func() time.Time
}

type SubscriptionService struct {
	repository SubscriptionRepository
	authority  SubscriptionAuthority
	now        func() time.Time
}

type CreateSubscriptionInput struct {
	OwnerPrincipalKind string
	OwnerPrincipalID   string
	EventType          EventType
	FilterJSON         json.RawMessage
	ActionKind         ActionKind
	ActionSpec         json.RawMessage
}

type UpdateSubscriptionInput struct {
	OwnerPrincipalKind *string
	OwnerPrincipalID   *string
	EventType          *EventType
	FilterJSON         json.RawMessage
	ActionKind         *ActionKind
	ActionSpec         json.RawMessage
	Enabled            *bool
	ExpectedRevision   int
}

func NewSubscriptionService(repository SubscriptionRepository, authority SubscriptionAuthority,
	options SubscriptionServiceOptions) *SubscriptionService {
	if options.Now == nil {
		options.Now = func() time.Time { return time.Now().UTC() }
	}
	return &SubscriptionService{
		repository: repository,
		authority:  authority,
		now:        options.Now,
	}
}

func (service *SubscriptionService) List(ctx context.Context, workspaceID string,
	caller Principal) ([]Subscription, error) {
	if service == nil || service.repository == nil || service.authority == nil {
		return nil, errors.New("subscription service is not configured")
	}
	if err := service.authority.RequireWorkspace(ctx, workspaceID, caller); err != nil {
		return nil, err
	}
	manage := service.authority.CanManage(ctx, workspaceID, caller)
	if !manage && !service.authority.CanSelfManage(ctx, workspaceID, caller) {
		return nil, fmt.Errorf("%w: AUTOMATION_SELF_MANAGE or AUTOMATION_MANAGE is required", ErrForbidden)
	}
	var owner *Principal
	if !manage {
		owner = &Principal{Kind: "user", ID: caller.ID}
	}
	return service.repository.ListAutomation(ctx, workspaceID, owner)
}

func (service *SubscriptionService) Create(ctx context.Context, workspaceID string,
	caller Principal, input CreateSubscriptionInput) (Subscription, error) {
	if service == nil || service.repository == nil || service.authority == nil {
		return Subscription{}, errors.New("subscription service is not configured")
	}
	ownerKind := strings.TrimSpace(input.OwnerPrincipalKind)
	if ownerKind == "" {
		ownerKind = "user"
	}
	ownerID := strings.TrimSpace(input.OwnerPrincipalID)
	if ownerID == "" {
		ownerID = caller.ID
	}
	if err := service.requireOwner(ctx, workspaceID, caller, ownerKind, ownerID); err != nil {
		return Subscription{}, err
	}
	if input.ActionKind == ActionAdvise {
		return Subscription{}, invalid("advice subscriptions are managed by the approval face, not automation")
	}

	now := service.now().UTC()
	subscription := Subscription{
		ID:                     newUUID(),
		WorkspaceID:            workspaceID,
		OwnerPrincipalKind:     ownerKind,
		OwnerPrincipalID:       ownerID,
		EventType:              input.EventType,
		FilterJSON:             input.FilterJSON,
		HandlerKind:            requiredHandler(input.ActionKind),
		ActionKind:             input.ActionKind,
		ActionSpec:             input.ActionSpec,
		Enabled:                true,
		EnabledSince:           now,
		Revision:               0,
		CreatedByPrincipalKind: caller.Kind,
		CreatedByPrincipalID:   caller.ID,
	}
	filter, action, err := validateSubscription(&subscription)
	if err != nil {
		return Subscription{}, invalid(err.Error())
	}
	subscription.FilterJSON = filter
	subscription.ActionSpec = action
	return service.repository.Create(ctx, subscription)
}

func (service *SubscriptionService) Update(ctx context.Context, workspaceID, id string,
	caller Principal, input UpdateSubscriptionInput) (Subscription, error) {
	if service == nil || service.repository == nil || service.authority == nil {
		return Subscription{}, errors.New("subscription service is not configured")
	}
	if input.ExpectedRevision < 0 {
		return Subscription{}, invalid("expectedRevision must be at least 0")
	}
	existing, err := service.repository.Get(ctx, workspaceID, id)
	if err != nil {
		return Subscription{}, err
	}
	if existing.HandlerKind != HandlerAutomation {
		return Subscription{}, ErrSubscriptionNotFound
	}

	ownerKind := existing.OwnerPrincipalKind
	if input.OwnerPrincipalKind != nil {
		ownerKind = strings.TrimSpace(*input.OwnerPrincipalKind)
	}
	ownerID := existing.OwnerPrincipalID
	if input.OwnerPrincipalID != nil {
		ownerID = strings.TrimSpace(*input.OwnerPrincipalID)
	}
	eventType := existing.EventType
	if input.EventType != nil {
		eventType = *input.EventType
	}
	actionKind := existing.ActionKind
	if input.ActionKind != nil {
		actionKind = *input.ActionKind
	}
	filter := existing.FilterJSON
	if len(input.FilterJSON) != 0 {
		filter = input.FilterJSON
	}
	actionSpec := existing.ActionSpec
	if len(input.ActionSpec) != 0 {
		actionSpec = input.ActionSpec
	}
	enabled := existing.Enabled
	if input.Enabled != nil {
		enabled = *input.Enabled
	}
	if actionKind == ActionAdvise {
		return Subscription{}, invalid("advice subscriptions are managed by the approval face, not automation")
	}

	if err := service.requireOwner(ctx, workspaceID, caller, ownerKind, ownerID); err != nil {
		return Subscription{}, err
	}
	if ownerKind != existing.OwnerPrincipalKind || ownerID != existing.OwnerPrincipalID {
		if !service.authority.CanManage(ctx, workspaceID, caller) {
			return Subscription{}, fmt.Errorf("%w: AUTOMATION_MANAGE is required to change the owner", ErrForbidden)
		}
	}

	now := service.now().UTC()
	subscription := Subscription{
		ID:                     existing.ID,
		WorkspaceID:            existing.WorkspaceID,
		OwnerPrincipalKind:     ownerKind,
		OwnerPrincipalID:       ownerID,
		EventType:              eventType,
		FilterJSON:             filter,
		HandlerKind:            requiredHandler(actionKind),
		ActionKind:             actionKind,
		ActionSpec:             actionSpec,
		Enabled:                enabled,
		EnabledSince:           existing.EnabledSince,
		Revision:               existing.Revision + 1,
		CreatedByPrincipalKind: existing.CreatedByPrincipalKind,
		CreatedByPrincipalID:   existing.CreatedByPrincipalID,
	}
	if enabled && !existing.Enabled {
		subscription.EnabledSince = now
	}
	validatedFilter, validatedAction, err := validateSubscription(&subscription)
	if err != nil {
		return Subscription{}, invalid(err.Error())
	}
	subscription.FilterJSON = validatedFilter
	subscription.ActionSpec = validatedAction
	return service.repository.Update(ctx, subscription, input.ExpectedRevision)
}

func (service *SubscriptionService) Disable(ctx context.Context, workspaceID, id string,
	caller Principal, expectedRevision int) error {
	if service == nil || service.repository == nil || service.authority == nil {
		return errors.New("subscription service is not configured")
	}
	if expectedRevision < 0 {
		return invalid("expectedRevision must be at least 0")
	}
	existing, err := service.repository.Get(ctx, workspaceID, id)
	if err != nil {
		return err
	}
	if existing.HandlerKind != HandlerAutomation {
		return ErrSubscriptionNotFound
	}
	if err := service.requireOwner(ctx, workspaceID, caller, existing.OwnerPrincipalKind,
		existing.OwnerPrincipalID); err != nil {
		return err
	}
	disabled := existing
	disabled.Enabled = false
	disabled.Revision = existing.Revision + 1
	_, err = service.repository.Update(ctx, disabled, expectedRevision)
	return err
}

func (service *SubscriptionService) requireOwner(ctx context.Context, workspaceID string,
	caller Principal, ownerKind, ownerID string) error {
	if err := service.authority.RequireWorkspace(ctx, workspaceID, caller); err != nil {
		return err
	}
	if ownerKind != "user" && ownerKind != "agent" {
		return invalid("ownerPrincipalKind must be user or agent")
	}
	if !isUUID(ownerID) {
		return invalid("ownerPrincipalId must be a UUID")
	}
	self := ownerKind == "user" && caller.Kind == "user" && ownerID == caller.ID
	allowed := self && service.authority.CanSelfManage(ctx, workspaceID, caller)
	if !self {
		allowed = service.authority.CanManage(ctx, workspaceID, caller)
	}
	if !allowed {
		if self {
			return fmt.Errorf("%w: AUTOMATION_SELF_MANAGE is required", ErrForbidden)
		}
		return fmt.Errorf("%w: AUTOMATION_MANAGE is required", ErrForbidden)
	}
	if ownerKind == "agent" && !service.authority.ActiveAgent(ctx, workspaceID, ownerID) {
		return ErrAgentPrincipalNotFound
	}
	return nil
}

func invalid(message string) error {
	return &ValidationError{Message: message}
}
