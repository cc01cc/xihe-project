package buildinfo

import (
	"runtime/debug"
	"strings"
	"testing"
)

func TestNormalizeCommit(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name  string
		input string
		want  string
	}{
		{name: "short revision", input: "DF7C36A", want: "df7c36a"},
		{name: "full revision", input: "df7c36aa3f8b4ae1eb71b0391eec73d9f88a86e0", want: "df7c36aa3f8b4ae1eb71b0391eec73d9f88a86e0"},
		{name: "too short", input: "abc123", want: ""},
		{name: "not hex", input: "not-a-commit", want: ""},
		{name: "trimmed", input: "  abcdef0  ", want: "abcdef0"},
	}

	for _, test := range tests {
		test := test
		t.Run(test.name, func(t *testing.T) {
			t.Parallel()
			if got := normalizeCommit(test.input); got != test.want {
				t.Fatalf("normalizeCommit(%q) = %q, want %q", test.input, got, test.want)
			}
		})
	}
}

func TestReadMapsBuildInfo(t *testing.T) {
	got := Read()
	if got.Version == "" {
		t.Fatal("Version must never be empty")
	}

	buildInfo, ok := debug.ReadBuildInfo()
	if !ok {
		return
	}
	for _, setting := range buildInfo.Settings {
		if setting.Key != "vcs.revision" {
			continue
		}
		want := normalizeCommit(setting.Value)
		if got.Commit != want {
			t.Fatalf("Commit = %q, want VCS revision %q", got.Commit, want)
		}
		if got.Commit != "" && got.Commit != strings.ToLower(got.Commit) {
			t.Fatalf("Commit must be lower-case: %q", got.Commit)
		}
		return
	}
	if got.Commit != "" {
		t.Fatalf("Commit = %q without a vcs.revision setting", got.Commit)
	}
}
