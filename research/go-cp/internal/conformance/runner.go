package conformance

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"
)

type Manifest struct {
	Version int    `json:"version"`
	Cases   []Case `json:"cases"`
}

type Case struct {
	Name    string            `json:"name"`
	Method  string            `json:"method"`
	Path    string            `json:"path"`
	Headers map[string]string `json:"headers,omitempty"`
	Body    string            `json:"body,omitempty"`
	Expect  Expectation       `json:"expect"`
}

type Expectation struct {
	Status        int            `json:"status"`
	ContentType   string         `json:"contentType,omitempty"`
	HeaderPresent []string       `json:"headerPresent,omitempty"`
	NonEmpty      []string       `json:"nonEmpty,omitempty"`
	JSONFields    map[string]any `json:"jsonFields,omitempty"`
}

func Load(path string) (Manifest, error) {
	file, err := os.Open(path)
	if err != nil {
		return Manifest{}, fmt.Errorf("open fixture manifest: %w", err)
	}
	defer file.Close()

	decoder := json.NewDecoder(file)
	decoder.DisallowUnknownFields()
	decoder.UseNumber()
	var manifest Manifest
	if err := decoder.Decode(&manifest); err != nil {
		return Manifest{}, fmt.Errorf("decode fixture manifest: %w", err)
	}
	if manifest.Version != 1 {
		return Manifest{}, fmt.Errorf("unsupported fixture manifest version %d", manifest.Version)
	}
	if len(manifest.Cases) == 0 {
		return Manifest{}, fmt.Errorf("fixture manifest has no cases")
	}
	for index, testCase := range manifest.Cases {
		if testCase.Name == "" || testCase.Path == "" || testCase.Expect.Status == 0 {
			return Manifest{}, fmt.Errorf("fixture case %d must define name, path and expected status", index)
		}
	}
	return manifest, nil
}

func Run(ctx context.Context, client *http.Client, baseURL, token string, manifest Manifest) error {
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second}
	}
	baseURL = strings.TrimRight(baseURL, "/")

	for _, testCase := range manifest.Cases {
		if err := runCase(ctx, client, baseURL, token, testCase); err != nil {
			return fmt.Errorf("%s: %w", testCase.Name, err)
		}
	}
	return nil
}

func runCase(ctx context.Context, client *http.Client, baseURL, token string, testCase Case) error {
	method := testCase.Method
	if method == "" {
		method = http.MethodGet
	}
	request, err := http.NewRequestWithContext(ctx, method, baseURL+testCase.Path, strings.NewReader(testCase.Body))
	if err != nil {
		return fmt.Errorf("build request: %w", err)
	}
	for name, value := range testCase.Headers {
		request.Header.Set(name, strings.ReplaceAll(value, "${TOKEN}", token))
	}

	response, err := client.Do(request)
	if err != nil {
		return fmt.Errorf("send request: %w", err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return fmt.Errorf("read response: %w", err)
	}
	if response.StatusCode != testCase.Expect.Status {
		return fmt.Errorf("status = %d, want %d; body=%s", response.StatusCode, testCase.Expect.Status, truncate(body, 2048))
	}
	if contentType := testCase.Expect.ContentType; contentType != "" {
		if actual := response.Header.Get("Content-Type"); !strings.HasPrefix(actual, contentType) {
			return fmt.Errorf("content-type = %q, want prefix %q", actual, contentType)
		}
	}
	for _, header := range testCase.Expect.HeaderPresent {
		if response.Header.Get(header) == "" {
			return fmt.Errorf("missing response header %s", header)
		}
	}

	var document any
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.UseNumber()
	if err := decoder.Decode(&document); err != nil {
		return fmt.Errorf("decode JSON response: %w; body=%s", err, truncate(body, 2048))
	}
	for path, expected := range testCase.Expect.JSONFields {
		actual, err := lookup(document, path)
		if err != nil {
			return err
		}
		if !equal(actual, expected) {
			return fmt.Errorf("JSON field %s = %v, want %v", path, actual, expected)
		}
	}
	for _, path := range testCase.Expect.NonEmpty {
		actual, err := lookup(document, path)
		if err != nil {
			return err
		}
		if actual == nil || actual == "" {
			return fmt.Errorf("JSON field %s must be non-empty", path)
		}
	}
	return nil
}

func lookup(document any, path string) (any, error) {
	current := document
	for _, segment := range strings.Split(path, ".") {
		switch node := current.(type) {
		case map[string]any:
			value, ok := node[segment]
			if !ok {
				return nil, fmt.Errorf("JSON field %s is absent", path)
			}
			current = value
		case []any:
			index, err := strconv.Atoi(segment)
			if err != nil || index < 0 || index >= len(node) {
				return nil, fmt.Errorf("JSON field %s has invalid array index %q", path, segment)
			}
			current = node[index]
		default:
			return nil, fmt.Errorf("JSON field %s traverses a scalar at %q", path, segment)
		}
	}
	return current, nil
}

func equal(actual, expected any) bool {
	switch expectedValue := expected.(type) {
	case json.Number:
		actualValue, ok := actual.(json.Number)
		return ok && actualValue.String() == expectedValue.String()
	case string:
		actualValue, ok := actual.(string)
		return ok && actualValue == expectedValue
	case bool:
		actualValue, ok := actual.(bool)
		return ok && actualValue == expectedValue
	case nil:
		return actual == nil
	default:
		return false
	}
}

func truncate(body []byte, limit int) string {
	if len(body) <= limit {
		return string(body)
	}
	return string(body[:limit]) + "..."
}
