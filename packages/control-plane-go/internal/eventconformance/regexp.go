package eventconformance

import (
	"fmt"
	"regexp"

	"github.com/dlclark/regexp2"
)

// schemaRegexp adapts a JSON Schema (ECMA-262) pattern to the library's
// interface. Go's regexp/RE2 rejects lookarounds that appear in the frozen
// event contract (for example "not absolute" and "no .."), so use a mature
// ECMAScript-compatible engine and fall back to RE2 only if it fails to compile.
type schemaRegexp struct {
	pattern string
	re2     *regexp.Regexp
	ecma    *regexp2.Regexp
}

func compileSchemaRegexp(pattern string) (schemaRegexp, error) {
	ecma, err := regexp2.Compile(pattern, 0)
	if err != nil {
		// ECMAScript mode is the correct JSON Schema semantics. A malformed
		// pattern still falls back to RE2 so the error names the real issue.
		re2, re2Err := regexp.Compile(pattern)
		if re2Err != nil {
			return schemaRegexp{}, fmt.Errorf("compile JSON Schema pattern %q: %w", pattern, err)
		}
		return schemaRegexp{pattern: pattern, re2: re2}, nil
	}
	return schemaRegexp{pattern: pattern, ecma: ecma}, nil
}

func (r schemaRegexp) String() string {
	return r.pattern
}

func (r schemaRegexp) MatchString(value string) bool {
	if r.ecma != nil {
		matched, err := r.ecma.MatchString(value)
		return err == nil && matched
	}
	return r.re2 != nil && r.re2.MatchString(value)
}
