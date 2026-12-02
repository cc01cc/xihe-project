package authconformance

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"regexp"
	"sort"
	"strings"
)

var credentialText = regexp.MustCompile(`^credential:([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|\*)$`)

func evaluateAtomCase(testCase AtomCase, fixtures AtomFixtures) evaluation {
	switch testCase.Gate {
	case "evaluate":
		return evaluateAtomsCase(testCase, fixtures)
	case "scope":
		return evaluateScopeCase(testCase, fixtures)
	case "capability":
		return evaluateCapabilityCase(testCase, fixtures)
	case "parse":
		return evaluateParseCase(testCase, fixtures)
	case "grant-write":
		return evaluateGrantWriteCase(testCase)
	case "canonical":
		return evaluateCanonicalCase(testCase)
	default:
		return atomResult("error", "unknown gate "+testCase.Gate, testCase.Expect)
	}
}

func evaluateAtomsCase(testCase AtomCase, fixtures AtomFixtures) evaluation {
	if testCase.Request == nil || len(testCase.Levels) == 0 {
		return atomResult("deny", "request or levels are empty", testCase.Expect)
	}
	actionAtoms := stringSet(fixtures.ActionAtoms)
	shape := testCase.Request.Shape
	if shape == "" {
		shape = "STRUCTURED"
	}
	actions := make([]string, 0, len(testCase.Request.ActionClasses))
	for _, action := range testCase.Request.ActionClasses {
		canonical, ok := canonicalActionName(action, actionAtoms)
		if !ok {
			return evaluation{
				Actual:         "deny",
				Detail:         "unknown action class " + action,
				OK:             testCase.Expect == "deny",
				DiagnosticCode: "unknown-action-class",
			}
		}
		actions = append(actions, canonical)
	}
	if len(actions) == 0 || len(testCase.Request.Resources) == 0 {
		return atomResult("deny", "empty request", testCase.Expect)
	}

	for _, action := range actions {
		for _, resource := range testCase.Request.Resources {
			for _, level := range testCase.Levels {
				hit := false
				for _, atom := range level.Atoms {
					canonical, ok := canonicalActionName(atom.ActionClass, actionAtoms)
					if !ok || canonical != action {
						continue
					}
					if resourceMatches(atomResource(atom), resource, shape) {
						hit = true
						break
					}
				}
				if !hit {
					return atomResult("deny", "missing atom at level "+level.Name, testCase.Expect)
				}
			}
		}
	}
	return atomResult("allow", "", testCase.Expect)
}

func evaluateScopeCase(testCase AtomCase, fixtures AtomFixtures) evaluation {
	name, capability, instanceOnly, ok := resolveAtom(testCase.Atom, fixtures)
	if !ok {
		return evaluation{
			Actual:      "deny",
			Detail:      "unknown atom " + testCase.Atom,
			OK:          testCase.Expect == "deny",
			ProblemCode: "UNKNOWN_ACTION_CLASS",
		}
	}
	if capability {
		if testCase.ScopeType == "instance" {
			return atomResult("allow", name+" is an instance capability", testCase.Expect)
		}
		return evaluation{
			Actual:      "deny",
			Detail:      name + " is bindable only in instance scope",
			OK:          testCase.Expect == "deny",
			ProblemCode: "ROLE_SCOPE_MISMATCH",
		}
	}
	if instanceOnly && testCase.ScopeType != "instance" {
		return evaluation{
			Actual:      "deny",
			Detail:      name + " is instance-only",
			OK:          testCase.Expect == "deny",
			ProblemCode: "ROLE_SCOPE_MISMATCH",
		}
	}
	return atomResult("allow", name+" is bindable in "+testCase.ScopeType+" scope", testCase.Expect)
}

func evaluateCapabilityCase(testCase AtomCase, fixtures AtomFixtures) evaluation {
	if isCapabilityAtom(testCase.Atom, fixtures) {
		return evaluation{
			Actual:         "deny",
			Detail:         "capability atoms are not action atoms",
			OK:             testCase.Expect == "deny",
			DiagnosticCode: "NON_ACTION_ATOM",
		}
	}
	if _, ok := canonicalActionName(testCase.Atom, stringSet(fixtures.ActionAtoms)); !ok {
		return atomResult("deny", "unknown action atom "+testCase.Atom, testCase.Expect)
	}
	return atomResult("allow", "", testCase.Expect)
}

func evaluateParseCase(testCase AtomCase, fixtures AtomFixtures) evaluation {
	actionAtoms := stringSet(fixtures.ActionAtoms)
	for _, atom := range testCase.Atoms {
		canonical, ok := canonicalActionName(atom.ActionClass, actionAtoms)
		if !ok {
			return atomResult("deny", "unknown action class "+atom.ActionClass, testCase.Expect)
		}
		if strings.HasPrefix(canonical, "action:credential_") {
			resource := atomResource(atom)
			if !credentialText.MatchString(resource) {
				return evaluation{
					Actual:         "deny",
					Detail:         "credential resource must be credential:* or credential:<lowercase-uuid>",
					OK:             testCase.Expect == "deny",
					DiagnosticCode: "INVALID_CREDENTIAL_RESOURCE",
				}
			}
		}
	}
	return atomResult("allow", "", testCase.Expect)
}

func evaluateGrantWriteCase(testCase AtomCase) evaluation {
	grantability := grantabilityOf(testCase.Resource)
	allow := false
	switch testCase.Check {
	case "unknownNamespace":
		allow = grantability != "UNKNOWN"
	case "grantability":
		allow = grantability == "GRANTABLE"
	default:
		return atomResult("deny", "unknown grant-write check "+testCase.Check, testCase.Expect)
	}
	if allow {
		return atomResult("allow", "", testCase.Expect)
	}
	return evaluation{
		Actual:      "deny",
		Detail:      "resource grantability = " + grantability,
		OK:          testCase.Expect == "deny",
		ProblemCode: "INVALID_GRANT_RESOURCE",
	}
}

func evaluateCanonicalCase(testCase AtomCase) evaluation {
	if testCase.Input == nil {
		return atomResult("mismatch", "canonical case has no input", testCase.Expect)
	}
	canonical, err := canonicalJSON(testCase.Input)
	if err != nil {
		return atomResult("mismatch", "canonical JSON failed: "+err.Error(), testCase.Expect)
	}
	sum := sha256.Sum256([]byte(canonical))
	sha := hex.EncodeToString(sum[:])
	ok := canonical == testCase.CanonicalJSON && sha == testCase.SHA256
	return evaluation{
		Actual: "match",
		Detail: fmt.Sprintf("canonicalJson match=%t sha256 match=%t", canonical == testCase.CanonicalJSON, sha == testCase.SHA256),
		OK:     ok,
	}
}

func atomResult(actual, detail, expected string) evaluation {
	return evaluation{Actual: actual, Detail: detail, OK: actual == expected}
}

func atomResource(atom Atom) string {
	if atom.Resource == nil || strings.TrimSpace(*atom.Resource) == "" {
		return "*"
	}
	return strings.TrimSpace(*atom.Resource)
}

func stringSet(values []string) map[string]struct{} {
	set := make(map[string]struct{}, len(values))
	for _, value := range values {
		set[value] = struct{}{}
	}
	return set
}

func canonicalActionName(value string, actionAtoms map[string]struct{}) (string, bool) {
	if strings.HasPrefix(value, "action:") {
		bare := strings.TrimPrefix(value, "action:")
		if _, ok := actionAtoms[bare]; ok {
			return value, true
		}
		return "", false
	}
	if strings.HasPrefix(value, "cap:") {
		return "", false
	}
	if _, ok := actionAtoms[value]; ok {
		return "action:" + value, true
	}
	return "", false
}

func resolveAtom(value string, fixtures AtomFixtures) (name string, capability bool, instanceOnly bool, ok bool) {
	if value == "" {
		return "", false, false, false
	}
	for _, capabilityName := range fixtures.CapabilityAtoms {
		if value == capabilityName || value == "cap:"+capabilityName {
			return "cap:" + capabilityName, true, false, true
		}
	}
	if canonical, found := canonicalActionName(value, stringSet(fixtures.ActionAtoms)); found {
		bare := strings.TrimPrefix(canonical, "action:")
		for _, atom := range fixtures.InstanceOnlyActionAtoms {
			if atom == bare {
				return canonical, false, true, true
			}
		}
		return canonical, false, false, true
	}
	return "", false, false, false
}

func isCapabilityAtom(value string, fixtures AtomFixtures) bool {
	for _, capabilityName := range fixtures.CapabilityAtoms {
		if value == capabilityName || value == "cap:"+capabilityName {
			return true
		}
	}
	return strings.HasPrefix(value, "cap:")
}

func resourceMatches(patternValue, resourceValue, shape string) bool {
	pattern := canonicalResource(patternValue)
	resource := canonicalResource(resourceValue)
	if strings.HasPrefix(resource, "mcp:") && !strings.HasPrefix(pattern, "mcp:") {
		return false
	}
	if strings.HasPrefix(pattern, "fs:") && strings.HasPrefix(resource, "fs:") && !strings.Contains(pattern, "*") {
		patternRoot, patternPath, patternOK := fsParts(pattern)
		resourceRoot, resourcePath, resourceOK := fsParts(resource)
		if patternOK && resourceOK && patternRoot == resourceRoot {
			if patternPath == "" {
				return true
			}
			return resourcePath == patternPath || strings.HasPrefix(resourcePath, patternPath+"/")
		}
	}
	if strings.HasPrefix(pattern, "credential:") && strings.HasPrefix(resource, "credential:") {
		if pattern == "credential:*" {
			return true
		}
		return pattern == resource
	}
	if pattern == "*" {
		return true
	}
	if pattern == resource {
		return true
	}
	if strings.Contains(pattern, "*") {
		return globMatch(pattern, resource, shape)
	}
	return false
}

func fsParts(value string) (root, path string, ok bool) {
	rest := strings.TrimPrefix(value, "fs:")
	if rest == value {
		return "", "", false
	}
	separator := strings.Index(rest, "/")
	if separator < 0 {
		return rest, "", true
	}
	return rest[:separator], rest[separator+1:], true
}

func globMatch(pattern, value, shape string) bool {
	pathSemantics := shape == "" || shape == "STRUCTURED"
	var expression strings.Builder
	expression.WriteString("^")
	for index := 0; index < len(pattern); index++ {
		char := pattern[index]
		if char == '*' {
			doubleStar := index+1 < len(pattern) && pattern[index+1] == '*'
			if doubleStar {
				expression.WriteString(".*")
				index++
			} else if pathSemantics {
				expression.WriteString("[^/]*")
			} else {
				expression.WriteString(".*")
			}
			continue
		}
		expression.WriteString(regexp.QuoteMeta(string(char)))
	}
	expression.WriteString("$")
	matched, err := regexp.MatchString(expression.String(), value)
	return err == nil && matched
}

func grantabilityOf(resource string) string {
	value := strings.TrimSpace(resource)
	if value == "" {
		return "UNKNOWN"
	}
	if value == "*" {
		return "GRANTABLE"
	}
	separator := strings.Index(value, ":")
	if separator < 0 {
		return "GRANTABLE"
	}
	namespace := value[:separator]
	switch namespace {
	case "fs", "credential", "skill", "mcp":
		return "GRANTABLE"
	case "phys", "agent-unit":
		return "EVALUATION_ONLY"
	case "workspace", "session":
		return "CONTEXT_RESERVED"
	default:
		return "UNKNOWN"
	}
}

type canonicalAtom struct {
	ActionClass string `json:"actionClass"`
	Resource    string `json:"resource"`
}

type canonicalLevel struct {
	Atoms []canonicalAtom `json:"atoms"`
	Name  string          `json:"name"`
}

type canonicalRequest struct {
	ActionClasses []string `json:"actionClasses"`
	Resources     []string `json:"resources"`
	Shape         string   `json:"shape"`
}

type canonicalDocument struct {
	Levels  []canonicalLevel `json:"levels"`
	Request canonicalRequest `json:"request"`
}

func canonicalJSON(input *CanonicalInput) (string, error) {
	levels := append([]AtomLevel(nil), input.Levels...)
	sort.Slice(levels, func(i, j int) bool { return levels[i].Name < levels[j].Name })

	document := canonicalDocument{
		Levels: make([]canonicalLevel, 0, len(levels)),
		Request: canonicalRequest{
			ActionClasses: canonicalActions(input.Request.ActionClasses),
			Resources:     canonicalResources(input.Request.Resources),
			Shape:         input.Request.Shape,
		},
	}
	for _, level := range levels {
		unique := map[string]canonicalAtom{}
		for _, atom := range level.Atoms {
			value := canonicalAtom{
				ActionClass: canonicalAction(atom.ActionClass),
				Resource:    canonicalResource(atomResource(atom)),
			}
			unique[value.ActionClass+"\x00"+value.Resource] = value
		}
		atoms := make([]canonicalAtom, 0, len(unique))
		for _, atom := range unique {
			atoms = append(atoms, atom)
		}
		sort.Slice(atoms, func(i, j int) bool {
			if atoms[i].ActionClass != atoms[j].ActionClass {
				return atoms[i].ActionClass < atoms[j].ActionClass
			}
			return atoms[i].Resource < atoms[j].Resource
		})
		document.Levels = append(document.Levels, canonicalLevel{Atoms: atoms, Name: level.Name})
	}

	var buffer bytes.Buffer
	encoder := json.NewEncoder(&buffer)
	encoder.SetEscapeHTML(false)
	if err := encoder.Encode(document); err != nil {
		return "", err
	}
	return strings.TrimSuffix(buffer.String(), "\n"), nil
}

func canonicalAction(value string) string {
	if strings.HasPrefix(value, "action:") || strings.HasPrefix(value, "cap:") {
		return value
	}
	return "action:" + value
}

func canonicalActions(values []string) []string {
	unique := map[string]struct{}{}
	for _, value := range values {
		unique[canonicalAction(value)] = struct{}{}
	}
	result := make([]string, 0, len(unique))
	for value := range unique {
		result = append(result, value)
	}
	sort.Strings(result)
	return result
}

func canonicalResource(value string) string {
	trimmed := strings.TrimSpace(value)
	if trimmed == "" {
		return "*"
	}
	return trimmed
}

func canonicalResources(values []string) []string {
	unique := map[string]struct{}{}
	for _, value := range values {
		unique[strings.TrimSpace(value)] = struct{}{}
	}
	result := make([]string, 0, len(unique))
	for value := range unique {
		result = append(result, value)
	}
	sort.Strings(result)
	return result
}
