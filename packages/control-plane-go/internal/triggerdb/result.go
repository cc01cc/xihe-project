package triggerdb

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
)

const (
	StatusPass        = "PASS"
	StatusSkip        = "SKIP"
	StatusFail        = "FAIL"
	StatusUnsupported = "UNSUPPORTED"
)

type CaseResult struct {
	ID     string `json:"id"`
	Status string `json:"status"`
	Detail string `json:"detail,omitempty"`
}

type Summary struct {
	Total       int `json:"total"`
	Pass        int `json:"pass"`
	Skip        int `json:"skip"`
	Fail        int `json:"fail"`
	Unsupported int `json:"unsupported,omitempty"`
}

type Result struct {
	Contract              string       `json:"contract"`
	Version               int          `json:"version"`
	GeneratedBy           string       `json:"generatedBy"`
	GoVersion             string       `json:"goVersion"`
	PostgresVersion       string       `json:"postgresVersion,omitempty"`
	DatabaseMode          string       `json:"databaseMode"`
	ProductionSchemaWrite bool         `json:"productionSchemaWritten"`
	Cases                 []CaseResult `json:"cases"`
	Summary               Summary      `json:"summary"`
}

func summarize(cases []CaseResult) Summary {
	summary := Summary{Total: len(cases)}
	for _, testCase := range cases {
		switch testCase.Status {
		case StatusPass:
			summary.Pass++
		case StatusSkip:
			summary.Skip++
		case StatusFail:
			summary.Fail++
		case StatusUnsupported:
			summary.Unsupported++
		}
	}
	return summary
}

func Marshal(result Result, pretty bool) ([]byte, error) {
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

func WriteResult(path string, result Result, pretty bool) error {
	data, err := Marshal(result, pretty)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return fmt.Errorf("create result directory: %w", err)
	}
	return os.WriteFile(path, append(data, '\n'), 0o644)
}
