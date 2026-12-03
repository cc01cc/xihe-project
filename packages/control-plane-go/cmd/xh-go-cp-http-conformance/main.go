package main

import (
	"bytes"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/conformance"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/httpapi"
)

const defaultResearchToken = "fixture-token-1760"

func main() {
	manifestPath := flag.String("manifest", "conformance/fixtures/http-basic.json", "HTTP fixture manifest path")
	out := flag.String("out", "", "write the result JSON to this path instead of stdout")
	baseURL := flag.String("base-url", "", "already-running server base URL; omit to start an in-process research slice")
	token := flag.String("token", "", "research bearer token; defaults to the local fixture token")
	pretty := flag.Bool("pretty", true, "indent the result JSON")
	flag.Parse()

	manifest, err := conformance.Load(*manifestPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "http conformance failed to load fixtures: %v\n", err)
		os.Exit(2)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	client := &http.Client{Timeout: 5 * time.Second}
	url := *baseURL
	if url == "" {
		server := httptest.NewServer(mustResearchHandler())
		defer server.Close()
		url = server.URL
	}
	researchToken := *token
	if researchToken == "" {
		researchToken = defaultResearchToken
	}

	result := conformance.RunResult(ctx, client, url, researchToken, manifest)
	result.Fixture = filepath.ToSlash(*manifestPath)
	data, err := marshal(result, *pretty)
	if err != nil {
		fmt.Fprintf(os.Stderr, "marshal result: %v\n", err)
		os.Exit(2)
	}
	if *out != "" {
		if err := os.MkdirAll(filepath.Dir(*out), 0o755); err != nil {
			fmt.Fprintf(os.Stderr, "create output directory: %v\n", err)
			os.Exit(2)
		}
		if err := os.WriteFile(*out, append(data, '\n'), 0o644); err != nil {
			fmt.Fprintf(os.Stderr, "write result: %v\n", err)
			os.Exit(2)
		}
	} else {
		fmt.Println(string(data))
	}

	fmt.Fprintf(os.Stderr, "http conformance: total=%d pass=%d fail=%d\n",
		result.Summary.Total, result.Summary.Pass, result.Summary.Fail)
	if result.Summary.Fail > 0 {
		os.Exit(1)
	}
}

func mustResearchHandler() http.Handler {
	handler, err := httpapi.NewHandler(httpapi.Config{
		Token:          defaultResearchToken,
		StackID:        "stack-1",
		ReleaseChannel: "dev",
		StartedAt:      time.Date(2026, 12, 2, 8, 0, 0, 0, time.UTC),
		Build:          buildinfo.Info{Version: "http-conformance", Commit: "fixture"},
	})
	if err != nil {
		panic(err)
	}
	return handler
}

func marshal(result conformance.Result, pretty bool) ([]byte, error) {
	var buffer bytes.Buffer
	encoder := json.NewEncoder(&buffer)
	encoder.SetEscapeHTML(false)
	if pretty {
		encoder.SetIndent("", "  ")
	}
	if err := encoder.Encode(result); err != nil {
		return nil, err
	}
	return bytes.TrimSuffix(buffer.Bytes(), []byte("\n")), nil
}
