package conformance

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/httpapi"
)

func writeManifest(t *testing.T, content string) string {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "manifest.json")
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestLoadRejectsDuplicateKeys(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"version": 1,
		"cases": [{"name":"x","path":"/health","expect":{"status":200}}]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("duplicate JSON keys were accepted")
	}
}

func TestLoadRejectsTrailingJSON(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","path":"/health","expect":{"status":200}}]
	} {"version":1}`)
	if _, err := Load(path); err == nil {
		t.Fatal("trailing JSON value was accepted")
	}
}

func TestLoadRejectsUnknownFields(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","path":"/health","expect":{"status":200,"unexpected":true}}]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("unknown expectation field was accepted")
	}
}

func TestLoadRejectsDuplicateCaseNames(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [
			{"name":"duplicate","path":"/health","expect":{"status":200}},
			{"name":"duplicate","path":"/version","expect":{"status":200}}
		]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("duplicate case names were accepted")
	}
}

func TestLoadRejectsNonSlashPath(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","path":"health","expect":{"status":200}}]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("relative path without a leading slash was accepted")
	}
}

func TestLoadRejectsUnknownMethod(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","method":"CONNECT","path":"/health","expect":{"status":200}}]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("unknown HTTP method was accepted")
	}
}

func TestLoadRejectsInvalidStatus(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","path":"/health","expect":{"status":999}}]
	}`)
	if _, err := Load(path); err == nil {
		t.Fatal("out-of-range status was accepted")
	}
}

func TestLoadAcceptsValidManifest(t *testing.T) {
	t.Parallel()
	path := writeManifest(t, `{
		"version": 1,
		"cases": [{"name":"x","path":"/health","expect":{"status":200,"headerPresent":["X-Request-ID"]}}]
	}`)
	manifest, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if len(manifest.Cases) != 1 {
		t.Fatalf("cases = %d", len(manifest.Cases))
	}
	if !strings.HasPrefix(manifest.Cases[0].Path, "/") {
		t.Fatalf("path = %q", manifest.Cases[0].Path)
	}
}

func TestRunResultReportsEveryCase(t *testing.T) {
	t.Parallel()
	handler, err := httpapi.NewHandler(httpapi.Config{
		Token:          "fixture-token",
		StackID:        "stack-1",
		ReleaseChannel: "dev",
		Build:          buildinfo.Info{Version: "test"},
	})
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(handler)
	defer server.Close()

	manifest := Manifest{Version: 1, Cases: []Case{
		{Name: "health", Path: "/api/v1/health", Expect: Expectation{Status: 200}},
		{Name: "missing token", Path: "/api/v1/version", Expect: Expectation{Status: 401}},
	}}
	result := RunResult(context.Background(), server.Client(), server.URL, "fixture-token", manifest)
	if result.Summary.Total != 2 || result.Summary.Pass != 2 || result.Summary.Fail != 0 {
		t.Fatalf("summary = %+v", result.Summary)
	}
	first, err := json.Marshal(result)
	if err != nil {
		t.Fatal(err)
	}
	second, err := json.Marshal(RunResult(context.Background(), server.Client(), server.URL, "fixture-token", manifest))
	if err != nil {
		t.Fatal(err)
	}
	if string(first) != string(second) {
		t.Fatal("RunResult is not deterministic")
	}
}

func TestRunResultContinuesAfterFailure(t *testing.T) {
	t.Parallel()
	handler, err := httpapi.NewHandler(httpapi.Config{
		Token:          "fixture-token",
		StackID:        "stack-1",
		ReleaseChannel: "dev",
		Build:          buildinfo.Info{Version: "test"},
	})
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(handler)
	defer server.Close()

	manifest := Manifest{Version: 1, Cases: []Case{
		{Name: "wrong expectation", Path: "/api/v1/health", Expect: Expectation{Status: 418}},
		{Name: "correct expectation", Path: "/api/v1/version", Expect: Expectation{Status: 401}},
	}}
	result := RunResult(context.Background(), server.Client(), server.URL, "fixture-token", manifest)
	if result.Summary.Total != 2 || result.Summary.Pass != 1 || result.Summary.Fail != 1 {
		t.Fatalf("summary = %+v", result.Summary)
	}
	if result.Cases[0].Status != StatusFail || result.Cases[1].Status != StatusPass {
		t.Fatalf("cases = %+v", result.Cases)
	}
}
