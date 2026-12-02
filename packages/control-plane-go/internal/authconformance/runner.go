package authconformance

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

const (
	StatusPass     = "PASS"
	StatusKnownGap = "KNOWN_GAP"
	StatusFail     = "FAIL"
)

type CaseResult struct {
	ID         string `json:"id"`
	Category   string `json:"category"`
	Expected   string `json:"expected"`
	Actual     string `json:"actual"`
	Status     string `json:"status"`
	KnownGapID string `json:"knownGapId,omitempty"`
	Parity     bool   `json:"parity"`
	Detail     string `json:"detail,omitempty"`
}

type GroupResult struct {
	Total    int          `json:"total"`
	Pass     int          `json:"pass"`
	KnownGap int          `json:"knownGap"`
	Fail     int          `json:"fail"`
	Cases    []CaseResult `json:"cases"`
}

type Summary struct {
	FixtureCases int `json:"fixtureCases"`
	Probes       int `json:"probes"`
	Total        int `json:"total"`
	Pass         int `json:"pass"`
	KnownGap     int `json:"knownGap"`
	Fail         int `json:"fail"`
}

type Result struct {
	Contract                string            `json:"contract"`
	Version                 int               `json:"version"`
	GeneratedBy             string            `json:"generatedBy"`
	GoVersion               string            `json:"goVersion"`
	FixtureDir              string            `json:"fixtureDir"`
	FixtureSHA256           map[string]string `json:"fixtureSha256"`
	CanonicalSHA256         string            `json:"canonicalSha256,omitempty"`
	CanonicalSHA256Verified bool              `json:"canonicalSha256Verified"`
	JWT                     GroupResult       `json:"jwt"`
	Bcrypt                  GroupResult       `json:"bcrypt"`
	Atoms                   GroupResult       `json:"atoms"`
	KnownGapProbes          []CaseResult      `json:"knownGapProbes,omitempty"`
	Summary                 Summary           `json:"summary"`
}

func Run(ctx context.Context, fixtureDir string) (Result, error) {
	if err := ctx.Err(); err != nil {
		return Result{}, err
	}
	bundle, err := Load(fixtureDir)
	if err != nil {
		return Result{}, err
	}

	result := Result{
		Contract:      bundle.Manifest.Contract,
		Version:       bundle.Manifest.Version,
		GeneratedBy:   "go-cp-auth-conformance",
		GoVersion:     runtime.Version(),
		FixtureDir:    fixtureLabel(fixtureDir),
		FixtureSHA256: bundle.Digests,
	}
	result.JWT = runJWT(ctx, bundle)
	result.Bcrypt = runBcrypt(ctx, bundle)
	result.Atoms = runAtoms(ctx, bundle)

	for _, testCase := range bundle.Atoms.Cases {
		if testCase.ID == "atom.canonical.stable" {
			result.CanonicalSHA256 = testCase.SHA256
			for _, caseResult := range result.Atoms.Cases {
				if caseResult.ID == testCase.ID && caseResult.Status == StatusPass {
					result.CanonicalSHA256Verified = true
				}
			}
		}
	}

	result.KnownGapProbes = []CaseResult{probeBcryptLongPasswordGap(bundle.Bcrypt)}
	result.Summary = summarize(result.JWT, result.Bcrypt, result.Atoms, result.KnownGapProbes)
	if err := ctx.Err(); err != nil {
		return Result{}, err
	}
	return result, nil
}

func runJWT(ctx context.Context, bundle *Bundle) GroupResult {
	group := GroupResult{Cases: make([]CaseResult, 0, len(bundle.JWT.Cases))}
	for _, testCase := range bundle.JWT.Cases {
		if ctx.Err() != nil {
			break
		}
		evaluated := evaluateJWTCase(testCase, bundle.JWT)
		group.Cases = append(group.Cases, makeCaseResult(
			testCase.ID, testCase.Category, testCase.Expect, evaluated, testCase.GapID))
	}
	finalizeGroup(&group)
	return group
}

func runBcrypt(ctx context.Context, bundle *Bundle) GroupResult {
	group := GroupResult{Cases: make([]CaseResult, 0, len(bundle.Bcrypt.Vectors))}
	for _, vector := range bundle.Bcrypt.Vectors {
		if ctx.Err() != nil {
			break
		}
		evaluated := evaluateBcryptVector(vector, bundle.Bcrypt)
		group.Cases = append(group.Cases, makeCaseResult(
			vector.ID, vector.Category, vector.Expect, evaluated, ""))
	}
	finalizeGroup(&group)
	return group
}

func runAtoms(ctx context.Context, bundle *Bundle) GroupResult {
	group := GroupResult{Cases: make([]CaseResult, 0, len(bundle.Atoms.Cases))}
	for _, testCase := range bundle.Atoms.Cases {
		if ctx.Err() != nil {
			break
		}
		evaluated := evaluateAtomCase(testCase, bundle.Atoms)
		applyExpectedDiagnostics(&evaluated, testCase)
		group.Cases = append(group.Cases, makeCaseResult(
			testCase.ID, testCase.Category, testCase.Expect, evaluated, ""))
	}
	finalizeGroup(&group)
	return group
}

func applyExpectedDiagnostics(evaluated *evaluation, testCase AtomCase) {
	if testCase.ProblemCode != "" && evaluated.ProblemCode != testCase.ProblemCode {
		evaluated.OK = false
		evaluated.Detail = appendDetail(evaluated.Detail,
			fmt.Sprintf("problemCode = %q, fixture = %q", evaluated.ProblemCode, testCase.ProblemCode))
	}
	if testCase.DiagnosticCode != "" && evaluated.DiagnosticCode != testCase.DiagnosticCode {
		evaluated.OK = false
		evaluated.Detail = appendDetail(evaluated.Detail,
			fmt.Sprintf("diagnosticCode = %q, fixture = %q", evaluated.DiagnosticCode, testCase.DiagnosticCode))
	}
}

func makeCaseResult(id, category, expected string, evaluated evaluation, gapID string) CaseResult {
	result := CaseResult{
		ID:         id,
		Category:   category,
		Expected:   expected,
		Actual:     evaluated.Actual,
		KnownGapID: gapID,
		Parity:     evaluated.OK,
		Detail:     evaluated.Detail,
	}
	switch {
	case gapID != "":
		result.Status = StatusKnownGap
		if evaluated.OK {
			result.Detail = appendDetail(result.Detail,
				"manifest knownGap="+gapID+"; Go matches the frozen Java-observed behavior")
		} else {
			result.Detail = appendDetail(result.Detail,
				"manifest knownGap="+gapID+"; Go diverges from the frozen Java-observed behavior (known gap, not a parity pass)")
		}
	case evaluated.OK:
		result.Status = StatusPass
	default:
		result.Status = StatusFail
		if result.Detail == "" {
			result.Detail = fmt.Sprintf("expected %s, got %s", expected, evaluated.Actual)
		}
	}
	return result
}

func finalizeGroup(group *GroupResult) {
	group.Total = len(group.Cases)
	for _, testCase := range group.Cases {
		switch testCase.Status {
		case StatusPass:
			group.Pass++
		case StatusKnownGap:
			group.KnownGap++
		case StatusFail:
			group.Fail++
		}
	}
}

func summarizeGroups(groups ...GroupResult) Summary {
	summary := Summary{}
	for _, group := range groups {
		summary.FixtureCases += group.Total
		summary.Pass += group.Pass
		summary.KnownGap += group.KnownGap
		summary.Fail += group.Fail
	}
	return summary
}

func summarize(jwt, bcrypt, atoms GroupResult, probes []CaseResult) Summary {
	summary := summarizeGroups(jwt, bcrypt, atoms)
	summary.Probes = len(probes)
	for _, probe := range probes {
		switch probe.Status {
		case StatusPass:
			summary.Pass++
		case StatusKnownGap:
			summary.KnownGap++
		case StatusFail:
			summary.Fail++
		}
	}
	summary.Total = summary.FixtureCases + summary.Probes
	return summary
}

func appendDetail(current, addition string) string {
	if addition == "" {
		return current
	}
	if current == "" {
		return addition
	}
	return current + "; " + addition
}

func fixtureLabel(dir string) string {
	clean := filepath.ToSlash(filepath.Clean(dir))
	const marker = "spec/fixtures/auth-policy"
	if index := strings.Index(clean, marker); index >= 0 {
		return clean[index:]
	}
	return clean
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
		return err
	}
	return os.WriteFile(path, append(data, '\n'), 0o644)
}
