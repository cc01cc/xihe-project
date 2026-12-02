package authconformance

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func fixtureDir(t *testing.T) string {
	t.Helper()
	_, file, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("cannot locate the test file")
	}
	candidate := filepath.Join(filepath.Dir(file), "..", "..", "..", "..", "spec", "fixtures", "auth-policy")
	absolute, err := filepath.Abs(candidate)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(absolute, "manifest.json")); err != nil {
		t.Fatalf("shared auth-policy fixtures are missing at %s: %v", absolute, err)
	}
	return absolute
}

func TestAuthPolicyConformanceSuite(t *testing.T) {
	result, err := Run(context.Background(), fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}
	if result.Summary.Fail != 0 {
		for _, group := range []struct {
			name  string
			cases []CaseResult
		}{
			{"jwt", result.JWT.Cases},
			{"bcrypt", result.Bcrypt.Cases},
			{"atoms", result.Atoms.Cases},
			{"probes", result.KnownGapProbes},
		} {
			for _, testCase := range group.cases {
				if testCase.Status == StatusFail {
					t.Errorf("%s/%s: %s", group.name, testCase.ID, testCase.Detail)
				}
			}
		}
	}
	if result.Summary.FixtureCases != 60 || result.Summary.Probes != 1 || result.Summary.Total != 61 {
		t.Fatalf("unexpected summary: %+v", result.Summary)
	}
	if result.Summary.Pass != 58 || result.Summary.KnownGap != 3 || result.Summary.Fail != 0 {
		t.Fatalf("unexpected result counts: %+v", result.Summary)
	}
	if result.JWT.Total != 26 || result.JWT.Pass != 24 || result.JWT.KnownGap != 2 || result.JWT.Fail != 0 {
		t.Fatalf("unexpected JWT counts: %+v", result.JWT)
	}
	if result.Bcrypt.Total != 12 || result.Bcrypt.Pass != 12 || result.Bcrypt.Fail != 0 {
		t.Fatalf("unexpected BCrypt counts: %+v", result.Bcrypt)
	}
	if result.Atoms.Total != 22 || result.Atoms.Pass != 22 || result.Atoms.Fail != 0 {
		t.Fatalf("unexpected atom counts: %+v", result.Atoms)
	}
	if len(result.FixtureSHA256) != 4 {
		t.Fatalf("fixture digests = %v", result.FixtureSHA256)
	}
	if !result.CanonicalSHA256Verified || result.CanonicalSHA256 != "8b81dcd632d3f7e137d039662e4b5bfe092f7ec4f99029bbfb776f321a3b924e" {
		t.Fatalf("canonical SHA verification = %t / %s", result.CanonicalSHA256Verified, result.CanonicalSHA256)
	}

	checks := []struct {
		group  GroupResult
		id     string
		status string
	}{
		{result.JWT, "jwt.access.exp-boundary-equal", StatusPass},
		{result.JWT, "jwt.access.nbf-boundary-equal", StatusPass},
		{result.JWT, "jwt.access.alg-none", StatusPass},
		{result.JWT, "jwt.access.token-version-mismatch", StatusPass},
		{result.JWT, "jwt.access.disabled-account", StatusPass},
		{result.JWT, "jwt.access.issuer-audience-observed", StatusKnownGap},
		{result.JWT, "jwt.access.missing-exp-observed", StatusKnownGap},
		{result.Bcrypt, "bcrypt.2b-prefix", StatusPass},
		{result.Bcrypt, "bcrypt.encode-72-bytes", StatusPass},
		{result.Bcrypt, "bcrypt.encode-73-bytes", StatusPass},
		{result.Atoms, "atom.deny.scope-instance-only-in-workspace", StatusPass},
		{result.Atoms, "atom.canonical.stable", StatusPass},
	}
	for _, check := range checks {
		testCase, ok := findCase(check.group.Cases, check.id)
		if !ok {
			t.Fatalf("missing case %s", check.id)
		}
		if testCase.Status != check.status {
			t.Errorf("%s status = %s, want %s (%s)", check.id, testCase.Status, check.status, testCase.Detail)
		}
	}

	probe, ok := findCase(result.KnownGapProbes, "bcrypt.long-password-match")
	if !ok {
		t.Fatal("missing BCrypt long-password probe")
	}
	if probe.Status != StatusKnownGap || probe.KnownGapID != "bcrypt.long-password-asymmetry" {
		t.Fatalf("unexpected BCrypt probe: %+v", probe)
	}
	if probe.Parity != (probe.Actual == "match") {
		t.Fatalf("BCrypt probe parity does not match its actual value: %+v", probe)
	}
}

func TestResultIsDeterministicAndHasNoFixtureSecrets(t *testing.T) {
	dir := fixtureDir(t)
	first, err := Run(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	second, err := Run(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	firstJSON, err := Marshal(first, false)
	if err != nil {
		t.Fatal(err)
	}
	secondJSON, err := Marshal(second, false)
	if err != nil {
		t.Fatal(err)
	}
	if string(firstJSON) != string(secondJSON) {
		t.Fatal("the conformance result is not deterministic")
	}

	for _, forbidden := range []string{
		"fixture-password-42!",
		"0123456789abcdef0123456789abcdef",
		"fedcba9876543210fedcba9876543210",
		"eyJhbGciOiJub25l",
		"$2a$10$66aMLq",
	} {
		if strings.Contains(string(firstJSON), forbidden) {
			t.Fatalf("result JSON leaked fixture secret material %q", forbidden)
		}
	}
}

func TestJWTTimeBoundariesMatchJJWT(t *testing.T) {
	now := time.Unix(1796169600, 0).UTC()
	base := map[string]any{"sub": "11111111-1111-4111-8111-111111111111"}

	claims := copyClaims(base)
	claims["exp"] = float64(now.Unix())
	if err := validateJWTTimeClaims(claims, now); err != nil {
		t.Fatalf("exp == now must be accepted: %v", err)
	}

	claims = copyClaims(base)
	claims["exp"] = float64(now.Unix() - 1)
	if err := validateJWTTimeClaims(claims, now); err == nil {
		t.Fatal("exp == now-1s must be rejected")
	}

	claims = copyClaims(base)
	claims["nbf"] = float64(now.Unix())
	if err := validateJWTTimeClaims(claims, now); err != nil {
		t.Fatalf("nbf == now must be accepted: %v", err)
	}

	claims = copyClaims(base)
	claims["nbf"] = float64(now.Unix() + 1)
	if err := validateJWTTimeClaims(claims, now); err == nil {
		t.Fatal("nbf == now+1s must be rejected")
	}

	claims = copyClaims(base)
	if err := validateJWTTimeClaims(claims, now); err != nil {
		t.Fatalf("missing exp is the frozen known gap and must be accepted: %v", err)
	}
}

func TestDuplicateJSONKeysAreRejected(t *testing.T) {
	for _, input := range []string{
		`{"a":1,"a":2}`,
		`{"outer":{"a":1,"a":2}}`,
		`{"items":[{"a":1,"a":2}]}`,
	} {
		if err := rejectDuplicateKeys([]byte(input)); err == nil {
			t.Fatalf("duplicate keys were accepted: %s", input)
		}
	}
	if err := rejectDuplicateKeys([]byte(`{"a":{"b":[1,2,3]}}`)); err != nil {
		t.Fatalf("valid JSON was rejected: %v", err)
	}
}

func TestStrictLoaderRejectsUnknownAndTrailingFields(t *testing.T) {
	type sample struct {
		Name string `json:"name"`
	}
	dir := t.TempDir()

	unknown := filepath.Join(dir, "unknown.json")
	if err := os.WriteFile(unknown, []byte(`{"name":"ok","extra":1}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := readStrict[sample](unknown); err == nil {
		t.Fatal("unknown field was accepted")
	}

	trailing := filepath.Join(dir, "trailing.json")
	if err := os.WriteFile(trailing, []byte(`{"name":"ok"} {"name":"second"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := readStrict[sample](trailing); err == nil {
		t.Fatal("trailing JSON value was accepted")
	}

	valid := filepath.Join(dir, "valid.json")
	if err := os.WriteFile(valid, []byte(`{"name":"ok"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	value, _, err := readStrict[sample](valid)
	if err != nil {
		t.Fatal(err)
	}
	if value.Name != "ok" {
		t.Fatalf("decoded value = %+v", value)
	}
}

func copyClaims(source map[string]any) map[string]any {
	result := make(map[string]any, len(source)+2)
	for key, value := range source {
		result[key] = value
	}
	return result
}

func findCase(cases []CaseResult, id string) (CaseResult, bool) {
	for _, testCase := range cases {
		if testCase.ID == id {
			return testCase, true
		}
	}
	return CaseResult{}, false
}
