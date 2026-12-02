package httpapi

import (
	"encoding/json"
	"net/http"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/openapi"
)

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeProblem(w http.ResponseWriter, r *http.Request, status int, code, title, detail string) {
	problem := openapi.ProblemDetails{
		Type:      "about:blank",
		Title:     title,
		Status:    status,
		Code:      code,
		RequestId: requestIDFrom(r),
	}
	if detail != "" {
		problem.Detail = &detail
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(problem)
}

func recoveryMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if recovered := recover(); recovered != nil {
				writeProblem(w, r, http.StatusInternalServerError, "INTERNAL_ERROR", "Internal Server Error", "")
			}
		}()
		next.ServeHTTP(w, r)
	})
}
