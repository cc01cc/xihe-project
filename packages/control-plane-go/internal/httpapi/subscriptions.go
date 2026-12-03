package httpapi

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/openapi"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
	openapi_types "github.com/oapi-codegen/runtime/types"
)

const maxSubscriptionRequestBody = 1 << 20

type automationSubscriptionResponse struct {
	ID                     string          `json:"id"`
	WorkspaceID            string          `json:"workspaceId"`
	OwnerPrincipalKind     string          `json:"ownerPrincipalKind"`
	OwnerPrincipalID       string          `json:"ownerPrincipalId"`
	EventType              string          `json:"eventType"`
	Filter                 json.RawMessage `json:"filter"`
	HandlerKind            string          `json:"handlerKind"`
	ActionKind             string          `json:"actionKind"`
	ActionSpec             json.RawMessage `json:"actionSpec"`
	Enabled                bool            `json:"enabled"`
	EnabledSince           string          `json:"enabledSince"`
	Revision               int             `json:"revision"`
	CreatedByPrincipalKind string          `json:"createdByPrincipalKind"`
	CreatedByPrincipalID   string          `json:"createdByPrincipalId"`
}

type automationSubscriptionListResponse struct {
	Subscriptions []automationSubscriptionResponse `json:"subscriptions"`
}

func (handler *api) ListAutomationSubscriptions(w http.ResponseWriter, r *http.Request,
	workspaceID openapi_types.UUID) {
	if !handler.authorize(w, r) {
		return
	}
	if handler.subscriptions == nil {
		writeSubscriptionUnsupported(w, r)
		return
	}
	rows, err := handler.subscriptions.List(r.Context(), workspaceID.String(), handler.caller)
	if err != nil {
		writeSubscriptionError(w, r, err)
		return
	}
	response := automationSubscriptionListResponse{
		Subscriptions: make([]automationSubscriptionResponse, 0, len(rows)),
	}
	for _, row := range rows {
		response.Subscriptions = append(response.Subscriptions, newSubscriptionResponse(row))
	}
	writeJSON(w, http.StatusOK, response)
}

func (handler *api) CreateAutomationSubscription(w http.ResponseWriter, r *http.Request,
	workspaceID openapi_types.UUID) {
	if !handler.authorize(w, r) {
		return
	}
	if handler.subscriptions == nil {
		writeSubscriptionUnsupported(w, r)
		return
	}
	var request openapi.AutomationSubscriptionCreateRequest
	raw, ok := decodeSubscriptionJSON(w, r, &request)
	if !ok {
		return
	}
	for _, key := range []string{"eventType", "actionKind", "actionSpec"} {
		if _, present := raw[key]; !present {
			writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
				key+" is required")
			return
		}
	}
	filter := json.RawMessage(`{}`)
	if value, present := raw["filter"]; present {
		filter = value
	}
	actionSpec, err := json.Marshal(request.ActionSpec)
	if err != nil {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"actionSpec is invalid")
		return
	}
	ownerKind := ""
	if request.OwnerPrincipalKind != nil {
		ownerKind = string(*request.OwnerPrincipalKind)
	}
	ownerID := ""
	if request.OwnerPrincipalId != nil {
		ownerID = request.OwnerPrincipalId.String()
	}
	created, err := handler.subscriptions.Create(r.Context(), workspaceID.String(), handler.caller,
		triggerruntime.CreateSubscriptionInput{
			OwnerPrincipalKind: ownerKind,
			OwnerPrincipalID:   ownerID,
			EventType:          triggerruntime.EventType(request.EventType),
			FilterJSON:         filter,
			ActionKind:         triggerruntime.ActionKind(request.ActionKind),
			ActionSpec:         actionSpec,
		})
	if err != nil {
		writeSubscriptionError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, newSubscriptionResponse(created))
}

func (handler *api) UpdateAutomationSubscription(w http.ResponseWriter, r *http.Request,
	workspaceID, id openapi_types.UUID) {
	if !handler.authorize(w, r) {
		return
	}
	if handler.subscriptions == nil {
		writeSubscriptionUnsupported(w, r)
		return
	}
	var request openapi.AutomationSubscriptionUpdateRequest
	raw, ok := decodeSubscriptionJSON(w, r, &request)
	if !ok {
		return
	}
	if _, present := raw["expectedRevision"]; !present {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"expectedRevision is required")
		return
	}
	var filter, actionSpec json.RawMessage
	if value, present := raw["filter"]; present && string(value) != "null" {
		filter = value
	}
	var err error
	if request.ActionSpec != nil {
		actionSpec, err = json.Marshal(request.ActionSpec)
		if err != nil {
			writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
				"actionSpec is invalid")
			return
		}
	}
	var ownerKind *string
	if request.OwnerPrincipalKind != nil {
		value := string(*request.OwnerPrincipalKind)
		ownerKind = &value
	}
	var ownerID *string
	if request.OwnerPrincipalId != nil {
		value := request.OwnerPrincipalId.String()
		ownerID = &value
	}
	var eventType *triggerruntime.EventType
	if request.EventType != nil {
		value := triggerruntime.EventType(*request.EventType)
		eventType = &value
	}
	var actionKind *triggerruntime.ActionKind
	if request.ActionKind != nil {
		value := triggerruntime.ActionKind(*request.ActionKind)
		actionKind = &value
	}
	updated, err := handler.subscriptions.Update(r.Context(), workspaceID.String(), id.String(),
		handler.caller, triggerruntime.UpdateSubscriptionInput{
			OwnerPrincipalKind: ownerKind,
			OwnerPrincipalID:   ownerID,
			EventType:          eventType,
			FilterJSON:         filter,
			ActionKind:         actionKind,
			ActionSpec:         actionSpec,
			Enabled:            request.Enabled,
			ExpectedRevision:   request.ExpectedRevision,
		})
	if err != nil {
		writeSubscriptionError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, newSubscriptionResponse(updated))
}

func (handler *api) DisableAutomationSubscription(w http.ResponseWriter, r *http.Request,
	workspaceID, id openapi_types.UUID, params openapi.DisableAutomationSubscriptionParams) {
	if !handler.authorize(w, r) {
		return
	}
	if handler.subscriptions == nil {
		writeSubscriptionUnsupported(w, r)
		return
	}
	if err := handler.subscriptions.Disable(r.Context(), workspaceID.String(), id.String(),
		handler.caller, params.ExpectedRevision); err != nil {
		writeSubscriptionError(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func newSubscriptionResponse(row triggerruntime.Subscription) automationSubscriptionResponse {
	return automationSubscriptionResponse{
		ID:                     row.ID,
		WorkspaceID:            row.WorkspaceID,
		OwnerPrincipalKind:     row.OwnerPrincipalKind,
		OwnerPrincipalID:       row.OwnerPrincipalID,
		EventType:              string(row.EventType),
		Filter:                 normalizedRawObject(row.FilterJSON),
		HandlerKind:            string(row.HandlerKind),
		ActionKind:             string(row.ActionKind),
		ActionSpec:             normalizedRawObject(row.ActionSpec),
		Enabled:                row.Enabled,
		EnabledSince:           row.EnabledSince.UTC().Format(time.RFC3339Nano),
		Revision:               row.Revision,
		CreatedByPrincipalKind: row.CreatedByPrincipalKind,
		CreatedByPrincipalID:   row.CreatedByPrincipalID,
	}
}

func normalizedRawObject(value json.RawMessage) json.RawMessage {
	if len(bytes.TrimSpace(value)) == 0 {
		return json.RawMessage(`{}`)
	}
	return value
}

func decodeSubscriptionJSON(w http.ResponseWriter, r *http.Request, value any) (
	map[string]json.RawMessage, bool,
) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxSubscriptionRequestBody))
	if err != nil {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"request body is too large or unreadable")
		return nil, false
	}
	var raw map[string]json.RawMessage
	if len(bytes.TrimSpace(body)) == 0 || json.Unmarshal(body, &raw) != nil || raw == nil {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"request body must be a JSON object")
		return nil, false
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(value); err != nil {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"request does not match the OpenAPI contract")
		return nil, false
	}
	var trailing any
	if err := decoder.Decode(&trailing); err != io.EOF {
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request",
			"request body must contain one JSON value")
		return nil, false
	}
	return raw, true
}

func writeSubscriptionUnsupported(w http.ResponseWriter, r *http.Request) {
	writeProblem(w, r, http.StatusNotImplemented, "UNSUPPORTED", "Not Implemented",
		"automation subscriptions require the research trigger runtime")
}

func writeSubscriptionError(w http.ResponseWriter, r *http.Request, err error) {
	var invalid *triggerruntime.ValidationError
	switch {
	case errors.As(err, &invalid):
		writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request", invalid.Message)
	case errors.Is(err, triggerruntime.ErrWorkspaceNotFound):
		writeProblem(w, r, http.StatusNotFound, "WORKSPACE_NOT_FOUND", "Not Found",
			"workspace was not found or is not visible to the caller")
	case errors.Is(err, triggerruntime.ErrAgentPrincipalNotFound):
		writeProblem(w, r, http.StatusNotFound, "AGENT_PRINCIPAL_NOT_FOUND", "Not Found",
			"agent principal is not active in this workspace")
	case errors.Is(err, triggerruntime.ErrSubscriptionNotFound):
		writeProblem(w, r, http.StatusNotFound, "TRIGGER_SUBSCRIPTION_NOT_FOUND", "Not Found",
			"trigger subscription not found")
	case errors.Is(err, triggerruntime.ErrForbidden):
		writeProblem(w, r, http.StatusForbidden, "FORBIDDEN", "Forbidden", err.Error())
	case errors.Is(err, triggerruntime.ErrSubscriptionRevisionConflict):
		writeProblem(w, r, http.StatusConflict, "TRIGGER_SUBSCRIPTION_REVISION_CONFLICT",
			"Conflict", "trigger subscription revision is stale")
	default:
		writeProblem(w, r, http.StatusInternalServerError, "INTERNAL_ERROR",
			"Internal Server Error", "")
	}
}
