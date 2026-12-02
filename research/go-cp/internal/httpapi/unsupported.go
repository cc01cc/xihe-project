package httpapi

import (
	"net/http"
)

// unsupportedFallbackMiddleware upgrades the generated Unimplemented methods
// from a bare 501 to the same ProblemDetails envelope used by implemented
// handlers. Generated stubs call WriteHeader(501) and return without a body.
func unsupportedFallbackMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		wrapped := &unsupportedResponseWriter{ResponseWriter: w}
		next.ServeHTTP(wrapped, r)
		wrapped.finish(w, r)
	})
}

type unsupportedResponseWriter struct {
	http.ResponseWriter
	pending     bool
	wroteHeader bool
}

func (writer *unsupportedResponseWriter) WriteHeader(status int) {
	if status == http.StatusNotImplemented && !writer.wroteHeader {
		writer.pending = true
		return
	}
	writer.wroteHeader = true
	writer.ResponseWriter.WriteHeader(status)
}

func (writer *unsupportedResponseWriter) Write(body []byte) (int, error) {
	if !writer.wroteHeader {
		status := http.StatusOK
		if writer.pending {
			status = http.StatusNotImplemented
			writer.pending = false
		}
		writer.wroteHeader = true
		writer.ResponseWriter.WriteHeader(status)
	}
	return writer.ResponseWriter.Write(body)
}

func (writer *unsupportedResponseWriter) finish(w http.ResponseWriter, r *http.Request) {
	if writer.pending && !writer.wroteHeader {
		writer.pending = false
		writeProblem(w, r, http.StatusNotImplemented, "UNSUPPORTED", "Not Implemented", "operation is not implemented in the research slice")
	}
}
