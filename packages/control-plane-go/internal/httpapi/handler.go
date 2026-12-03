package httpapi

import (
	"crypto/sha256"
	"crypto/subtle"
	"net/http"
	"strings"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/openapi"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
	"github.com/go-chi/chi/v5"
)

type api struct {
	openapi.Unimplemented
	config        Config
	tokenHash     [sha256.Size]byte
	subscriptions *triggerruntime.SubscriptionService
	caller        triggerruntime.Principal
}

// NewHandler builds the generated chi router. Only the system handlers are
// implemented; every other generated operation intentionally remains a 501.
func NewHandler(config Config) (http.Handler, error) {
	normalized, err := config.normalized()
	if err != nil {
		return nil, err
	}
	handler := &api{
		config:        normalized,
		tokenHash:     sha256.Sum256([]byte(normalized.Token)),
		subscriptions: normalized.SubscriptionService,
		caller: triggerruntime.Principal{
			Kind: "user",
			ID:   normalized.ResearchPrincipalID,
		},
	}

	router := chi.NewRouter()
	router.Use(requestIDMiddleware)
	router.Use(recoveryMiddleware)
	router.Use(unsupportedFallbackMiddleware)
	router.NotFound(func(w http.ResponseWriter, r *http.Request) {
		writeProblem(w, r, http.StatusNotFound, "NOT_FOUND", "Not Found", "route is not part of this research slice")
	})
	router.MethodNotAllowed(func(w http.ResponseWriter, r *http.Request) {
		writeProblem(w, r, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "Method Not Allowed", "method does not match the OpenAPI route")
	})

	return openapi.HandlerWithOptions(handler, openapi.ChiServerOptions{
		BaseRouter: router,
		ErrorHandlerFunc: func(w http.ResponseWriter, r *http.Request, _ error) {
			writeProblem(w, r, http.StatusBadRequest, "INVALID_REQUEST", "Bad Request", "request does not match the OpenAPI contract")
		},
	}), nil
}

func (handler *api) authorize(w http.ResponseWriter, r *http.Request) bool {
	parts := strings.SplitN(r.Header.Get("Authorization"), " ", 2)
	if len(parts) == 2 && strings.EqualFold(parts[0], "Bearer") {
		actualHash := sha256.Sum256([]byte(strings.TrimSpace(parts[1])))
		if subtle.ConstantTimeCompare(actualHash[:], handler.tokenHash[:]) == 1 {
			return true
		}
	}
	w.Header().Set("WWW-Authenticate", "Bearer")
	writeProblem(w, r, http.StatusUnauthorized, "AUTHORIZATION_REQUIRED", "Unauthorized", "a valid research bearer token is required")
	return false
}

func (handler *api) Health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, healthResponse{
		Status:    "ok",
		Service:   "xh-go-cp-research",
		Timestamp: nowMillis(),
	})
}

func (handler *api) ServiceStatus(w http.ResponseWriter, r *http.Request) {
	if !handler.authorize(w, r) {
		return
	}
	postgresStatus := "not_configured"
	postgresDetail := "trigger subscription database is optional; RAG data plane is not wired"
	if handler.subscriptions != nil {
		postgresStatus = "configured"
		postgresDetail = "trigger subscription database connected; RAG data plane is not wired"
	}
	writeJSON(w, http.StatusOK, statusResponse{
		Status:    "degraded",
		Timestamp: nowMillis(),
		Research:  true,
		Services: []serviceHealth{
			{
				Name:       "Go CP research slice",
				Key:        "cp",
				Status:     "up",
				ResponseMs: int64Ptr(0),
				Detail:     "system HTTP surface only; no business services loaded",
			},
			{Name: "PostgreSQL", Key: "postgres", Status: postgresStatus, Detail: postgresDetail},
			{Name: "Agent", Key: "agent", Status: "not_configured"},
			{Name: "Runtime", Key: "runtime", Status: "not_configured"},
		},
	})
}

func (handler *api) DeploymentVersion(w http.ResponseWriter, r *http.Request) {
	if !handler.authorize(w, r) {
		return
	}
	writeJSON(w, http.StatusOK, newVersionResponse(handler.config))
}

func (handler *api) IngestLogs(w http.ResponseWriter, r *http.Request) {
	if !handler.authorize(w, r) {
		return
	}
	writeProblem(w, r, http.StatusNotImplemented, "UNSUPPORTED", "Not Implemented", "log ingestion is not implemented in the research slice")
}

func (handler *api) IngestTelemetry(w http.ResponseWriter, r *http.Request) {
	if !handler.authorize(w, r) {
		return
	}
	writeProblem(w, r, http.StatusNotImplemented, "UNSUPPORTED", "Not Implemented", "telemetry ingestion is not implemented in the research slice")
}
