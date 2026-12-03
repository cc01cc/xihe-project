package conformance

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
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
	Status         int               `json:"status"`
	ContentType    string            `json:"contentType,omitempty"`
	HeaderPresent  []string          `json:"headerPresent,omitempty"`
	HeaderNotEqual map[string]string `json:"headerNotEqual,omitempty"`
	NonEmpty       []string          `json:"nonEmpty,omitempty"`
	JSONFields     map[string]any    `json:"jsonFields,omitempty"`
}

const (
	StatusPass = "PASS"
	StatusFail = "FAIL"
)

type CaseResult struct {
	Name           string `json:"name"`
	Method         string `json:"method"`
	Path           string `json:"path"`
	ExpectedStatus int    `json:"expectedStatus"`
	ActualStatus   int    `json:"actualStatus,omitempty"`
	Status         string `json:"status"`
	Detail         string `json:"detail,omitempty"`
}

type Summary struct {
	Total int `json:"total"`
	Pass  int `json:"pass"`
	Fail  int `json:"fail"`
}

type Result struct {
	Contract    string       `json:"contract"`
	Version     int          `json:"version"`
	GeneratedBy string       `json:"generatedBy"`
	GoVersion   string       `json:"goVersion"`
	Fixture     string       `json:"fixture"`
	Cases       []CaseResult `json:"cases"`
	Summary     Summary      `json:"summary"`
}

func Load(path string) (Manifest, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return Manifest{}, fmt.Errorf("read fixture manifest: %w", err)
	}
	if err := rejectDuplicateKeys(data); err != nil {
		return Manifest{}, fmt.Errorf("%s: %w", filepath.Base(path), err)
	}

	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	decoder.UseNumber()
	var manifest Manifest
	if err := decoder.Decode(&manifest); err != nil {
		return Manifest{}, fmt.Errorf("decode fixture manifest: %w", err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return Manifest{}, fmt.Errorf("fixture manifest contains a trailing JSON value")
		}
		return Manifest{}, fmt.Errorf("decode fixture manifest trailing data: %w", err)
	}
	if manifest.Version != 1 {
		return Manifest{}, fmt.Errorf("unsupported fixture manifest version %d", manifest.Version)
	}
	if len(manifest.Cases) == 0 {
		return Manifest{}, fmt.Errorf("fixture manifest has no cases")
	}
	seen := make(map[string]struct{}, len(manifest.Cases))
	for index, testCase := range manifest.Cases {
		if testCase.Name == "" || testCase.Path == "" || testCase.Expect.Status == 0 {
			return Manifest{}, fmt.Errorf("fixture case %d must define name, path and expected status", index)
		}
		if _, duplicate := seen[testCase.Name]; duplicate {
			return Manifest{}, fmt.Errorf("fixture case %q is listed more than once", testCase.Name)
		}
		seen[testCase.Name] = struct{}{}
		if !strings.HasPrefix(testCase.Path, "/") {
			return Manifest{}, fmt.Errorf("fixture case %q path must start with /", testCase.Name)
		}
		if testCase.Expect.Status < 100 || testCase.Expect.Status > 599 {
			return Manifest{}, fmt.Errorf("fixture case %q status %d is outside 100..599", testCase.Name, testCase.Expect.Status)
		}
		method := testCase.Method
		if method == "" {
			method = http.MethodGet
		}
		if _, ok := allowedMethods[method]; !ok {
			return Manifest{}, fmt.Errorf("fixture case %q method %q is not allowed", testCase.Name, method)
		}
	}
	return manifest, nil
}

var allowedMethods = map[string]struct{}{
	http.MethodGet:     {},
	http.MethodHead:    {},
	http.MethodPost:    {},
	http.MethodPut:     {},
	http.MethodPatch:   {},
	http.MethodDelete:  {},
	http.MethodOptions: {},
	http.MethodTrace:   {},
}

func rejectDuplicateKeys(data []byte) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	return walkJSON(decoder, "$")
}

func walkJSON(decoder *json.Decoder, path string) error {
	token, err := decoder.Token()
	if err != nil {
		return err
	}
	delimiter, ok := token.(json.Delim)
	if !ok {
		return nil
	}
	switch delimiter {
	case '{':
		seen := map[string]struct{}{}
		for decoder.More() {
			keyToken, err := decoder.Token()
			if err != nil {
				return err
			}
			key, ok := keyToken.(string)
			if !ok {
				return fmt.Errorf("%s: object key is not a string", path)
			}
			if _, duplicate := seen[key]; duplicate {
				return fmt.Errorf("%s: duplicate object key %q", path, key)
			}
			seen[key] = struct{}{}
			if err := walkJSON(decoder, path+"."+key); err != nil {
				return err
			}
		}
		_, err = decoder.Token()
		return err
	case '[':
		index := 0
		for decoder.More() {
			if err := walkJSON(decoder, fmt.Sprintf("%s[%d]", path, index)); err != nil {
				return err
			}
			index++
		}
		_, err = decoder.Token()
		return err
	default:
		return fmt.Errorf("%s: unexpected delimiter %q", path, delimiter)
	}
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

// RunResult executes every case and reports each outcome instead of stopping at
// the first failure. It is the machine-readable form used by the research CLI.
func RunResult(ctx context.Context, client *http.Client, baseURL, token string, manifest Manifest) Result {
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second}
	}
	baseURL = strings.TrimRight(baseURL, "/")
	result := Result{
		Contract:    "http",
		Version:     manifest.Version,
		GeneratedBy: "go-cp-http-conformance",
		GoVersion:   runtime.Version(),
		Cases:       make([]CaseResult, 0, len(manifest.Cases)),
	}
	for _, testCase := range manifest.Cases {
		method := testCase.Method
		if method == "" {
			method = http.MethodGet
		}
		actualStatus, err := executeCase(ctx, client, baseURL, token, testCase)
		testResult := CaseResult{
			Name:           testCase.Name,
			Method:         method,
			Path:           testCase.Path,
			ExpectedStatus: testCase.Expect.Status,
			ActualStatus:   actualStatus,
		}
		if err == nil {
			testResult.Status = StatusPass
		} else {
			testResult.Status = StatusFail
			testResult.Detail = err.Error()
		}
		result.Cases = append(result.Cases, testResult)
	}
	result.Summary = summarizeCases(result.Cases)
	return result
}

func summarizeCases(cases []CaseResult) Summary {
	summary := Summary{Total: len(cases)}
	for _, testCase := range cases {
		if testCase.Status == StatusPass {
			summary.Pass++
		} else {
			summary.Fail++
		}
	}
	return summary
}

func runCase(ctx context.Context, client *http.Client, baseURL, token string, testCase Case) error {
	_, err := executeCase(ctx, client, baseURL, token, testCase)
	return err
}

func executeCase(ctx context.Context, client *http.Client, baseURL, token string, testCase Case) (int, error) {
	method := testCase.Method
	if method == "" {
		method = http.MethodGet
	}
	request, err := http.NewRequestWithContext(ctx, method, baseURL+testCase.Path, strings.NewReader(testCase.Body))
	if err != nil {
		return 0, fmt.Errorf("build request: %w", err)
	}
	for name, value := range testCase.Headers {
		request.Header.Set(name, strings.ReplaceAll(value, "${TOKEN}", token))
	}

	response, err := client.Do(request)
	if err != nil {
		return 0, fmt.Errorf("send request: %w", err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return response.StatusCode, fmt.Errorf("read response: %w", err)
	}
	if response.StatusCode != testCase.Expect.Status {
		return response.StatusCode, fmt.Errorf("status = %d, want %d; body=%s", response.StatusCode, testCase.Expect.Status, truncate(body, 2048))
	}
	if contentType := testCase.Expect.ContentType; contentType != "" {
		if actual := response.Header.Get("Content-Type"); !strings.HasPrefix(actual, contentType) {
			return response.StatusCode, fmt.Errorf("content-type = %q, want prefix %q", actual, contentType)
		}
	}
	for _, header := range testCase.Expect.HeaderPresent {
		if response.Header.Get(header) == "" {
			return response.StatusCode, fmt.Errorf("missing response header %s", header)
		}
	}
	for header, forbidden := range testCase.Expect.HeaderNotEqual {
		if actual := response.Header.Get(header); actual == forbidden {
			return response.StatusCode, fmt.Errorf("response header %s = %q, want a different value", header, actual)
		}
	}

	var document any
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.UseNumber()
	if err := decoder.Decode(&document); err != nil {
		return response.StatusCode, fmt.Errorf("decode JSON response: %w; body=%s", err, truncate(body, 2048))
	}
	for path, expected := range testCase.Expect.JSONFields {
		actual, err := lookup(document, path)
		if err != nil {
			return response.StatusCode, err
		}
		if !equal(actual, expected) {
			return response.StatusCode, fmt.Errorf("JSON field %s = %v, want %v", path, actual, expected)
		}
	}
	for _, path := range testCase.Expect.NonEmpty {
		actual, err := lookup(document, path)
		if err != nil {
			return response.StatusCode, err
		}
		if actual == nil || actual == "" {
			return response.StatusCode, fmt.Errorf("JSON field %s must be non-empty", path)
		}
	}
	return response.StatusCode, nil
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
