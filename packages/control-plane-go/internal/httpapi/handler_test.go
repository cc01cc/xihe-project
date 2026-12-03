package httpapi

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/conformance"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
)

const fixtureToken = "fixture-token-1760"

func testConfig() Config {
	return Config{
		Token:          fixtureToken,
		StackID:        "stack-1",
		ReleaseChannel: "dev",
		StartedAt:      time.Date(2026, 12, 2, 8, 0, 0, 0, time.UTC),
		Build:          buildinfo.Info{Version: "test-version", Commit: "df7c36a"},
	}
}

func TestNewHandlerRequiresToken(t *testing.T) {
	t.Parallel()
	if _, err := NewHandler(Config{}); err == nil {
		t.Fatal("expected an empty token to be rejected")
	}
}

func TestVersionUsesProvidedBuildIdentity(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	request, err := http.NewRequest(http.MethodGet, server.URL+"/api/v1/version", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+fixtureToken)
	response, err := server.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()

	if response.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(response.Body)
		t.Fatalf("status = %d, want 200; body=%s", response.StatusCode, body)
	}
	var body versionResponse
	if err := json.NewDecoder(response.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body.StackID != "stack-1" {
		t.Fatalf("stackId = %q", body.StackID)
	}
	if body.Commit == nil || *body.Commit != "df7c36a" {
		t.Fatalf("commit = %v", body.Commit)
	}
	if body.Modules.CP.Version == nil || *body.Modules.CP.Version != "test-version" {
		t.Fatalf("modules.cp.version = %v", body.Modules.CP.Version)
	}
	if body.Modules.Agent.Version != nil || body.Modules.Runtime.Version != nil {
		t.Fatal("agent/runtime must remain null in the research slice")
	}
}

func TestServiceStatusReportsOptionalTriggerDatabase(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	request, err := http.NewRequest(http.MethodGet, server.URL+"/api/v1/status", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+fixtureToken)
	response, err := server.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	var body statusResponse
	if err := json.NewDecoder(response.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	postgres := findService(body.Services, "postgres")
	if postgres == nil || postgres.Status != "not_configured" ||
		!strings.Contains(postgres.Detail, "RAG data plane is not wired") {
		t.Fatalf("postgres status = %+v", postgres)
	}

	configured := testConfig()
	configured.SubscriptionService = &triggerruntime.SubscriptionService{}
	configuredHandler, err := NewHandler(configured)
	if err != nil {
		t.Fatal(err)
	}
	recorder := httptest.NewRecorder()
	request = httptest.NewRequest(http.MethodGet, "/api/v1/status", nil)
	request.Header.Set("Authorization", "Bearer "+fixtureToken)
	configuredHandler.ServeHTTP(recorder, request)
	if err := json.NewDecoder(recorder.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	postgres = findService(body.Services, "postgres")
	if postgres == nil || postgres.Status != "configured" {
		t.Fatalf("configured postgres status = %+v", postgres)
	}
}

func findService(services []serviceHealth, key string) *serviceHealth {
	for index := range services {
		if services[index].Key == key {
			return &services[index]
		}
	}
	return nil
}

func TestRequestIDAndProblemEnvelope(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	request, err := http.NewRequest(http.MethodGet, server.URL+"/api/v1/version", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("X-Request-ID", "request-1760")
	response, err := server.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()

	if response.StatusCode != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401", response.StatusCode)
	}
	if response.Header.Get("X-Request-ID") != "request-1760" {
		t.Fatalf("X-Request-ID = %q", response.Header.Get("X-Request-ID"))
	}
	var problem struct {
		Code      string `json:"code"`
		RequestID string `json:"requestId"`
		Status    int    `json:"status"`
	}
	if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
		t.Fatal(err)
	}
	if problem.Code != "AUTHORIZATION_REQUIRED" || problem.Status != 401 || problem.RequestID != "request-1760" {
		t.Fatalf("unexpected problem: %+v", problem)
	}
}

func TestConformanceFixture(t *testing.T) {
	t.Parallel()
	manifestPath := filepath.Join("..", "..", "conformance", "fixtures", "http-basic.json")
	manifest, err := conformance.Load(manifestPath)
	if err != nil {
		t.Fatal(err)
	}
	if len(manifest.Cases) < 10 {
		t.Fatalf("fixture coverage is too small: %d cases", len(manifest.Cases))
	}
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := conformance.Run(ctx, server.Client(), server.URL, fixtureToken, manifest); err != nil {
		t.Fatal(err)
	}
}

func TestServeListenerShutsDown(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	errCh := make(chan error, 1)
	go func() {
		errCh <- ServeListener(ctx, listener, testConfig(), slog.New(slog.NewTextHandler(io.Discard, nil)))
	}()

	client := &http.Client{Timeout: 200 * time.Millisecond}
	healthURL := "http://" + listener.Addr().String() + "/api/v1/health"
	deadline := time.Now().Add(3 * time.Second)
	for {
		response, requestErr := client.Get(healthURL)
		if requestErr == nil {
			_ = response.Body.Close()
			break
		}
		if time.Now().After(deadline) {
			cancel()
			t.Fatalf("server did not become ready: %v", requestErr)
		}
		time.Sleep(10 * time.Millisecond)
	}

	cancel()
	select {
	case err := <-errCh:
		if err != nil {
			t.Fatalf("ServeListener returned %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("graceful shutdown did not finish")
	}
}

func mustHandler(t *testing.T, config Config) http.Handler {
	t.Helper()
	handler, err := NewHandler(config)
	if err != nil {
		t.Fatal(err)
	}
	return handler
}

func TestUnsupportedSystemIngress(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	request, err := http.NewRequest(http.MethodPost, server.URL+"/api/v1/logs", strings.NewReader("{}"))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+fixtureToken)
	response, err := server.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusNotImplemented {
		t.Fatalf("status = %d, want 501", response.StatusCode)
	}
	var problem struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
		t.Fatal(err)
	}
	if problem.Code != "UNSUPPORTED" {
		t.Fatalf("code = %q", problem.Code)
	}
}

func TestGeneratedUnimplementedRouteUsesProblemEnvelope(t *testing.T) {
	t.Parallel()
	server := httptest.NewServer(mustHandler(t, testConfig()))
	defer server.Close()

	response, err := server.Client().Get(server.URL + "/api/v1/auth/me")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusNotImplemented {
		t.Fatalf("status = %d, want 501", response.StatusCode)
	}
	var problem struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
		t.Fatal(err)
	}
	if problem.Code != "UNSUPPORTED" {
		t.Fatalf("code = %q", problem.Code)
	}
}
