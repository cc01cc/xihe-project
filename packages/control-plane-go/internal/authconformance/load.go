package authconformance

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// Load reads the shared auth/policy fixtures and validates the cross-file contract.
//
// The loader deliberately rejects duplicate JSON keys and unknown fields. A fixture
// typo must fail here instead of silently becoming a different test.
func Load(dir string) (*Bundle, error) {
	manifest, manifestBytes, err := readStrict[Manifest](filepath.Join(dir, "manifest.json"))
	if err != nil {
		return nil, err
	}
	if manifest.Contract != Contract {
		return nil, fmt.Errorf("manifest contract = %q, want %q", manifest.Contract, Contract)
	}
	if manifest.Version != SupportedVersion {
		return nil, fmt.Errorf("unsupported fixture version %d, want %d", manifest.Version, SupportedVersion)
	}
	if manifest.Status != "frozen" {
		return nil, fmt.Errorf("manifest status = %q, want frozen", manifest.Status)
	}
	for name, value := range map[string]string{
		"jwt": manifest.Files.JWT, "bcrypt": manifest.Files.Bcrypt, "atoms": manifest.Files.Atoms,
	} {
		if value == "" || filepath.Base(value) != value || value == "." || value == ".." {
			return nil, fmt.Errorf("manifest.files.%s must be a plain filename, got %q", name, value)
		}
	}

	jwt, jwtBytes, err := readStrict[JWTFixtures](filepath.Join(dir, manifest.Files.JWT))
	if err != nil {
		return nil, err
	}
	bcrypt, bcryptBytes, err := readStrict[BcryptFixtures](filepath.Join(dir, manifest.Files.Bcrypt))
	if err != nil {
		return nil, err
	}
	atoms, atomBytes, err := readStrict[AtomFixtures](filepath.Join(dir, manifest.Files.Atoms))
	if err != nil {
		return nil, err
	}

	for name, pair := range map[string]struct {
		contract string
		version  int
	}{
		"jwt":    {jwt.Contract, jwt.Version},
		"bcrypt": {bcrypt.Contract, bcrypt.Version},
		"atoms":  {atoms.Contract, atoms.Version},
	} {
		wantContract := Contract + "/" + name
		if name == "atoms" {
			wantContract = Contract + "/atom-decisions"
		}
		if pair.contract != wantContract {
			return nil, fmt.Errorf("%s contract = %q, want %q", name, pair.contract, wantContract)
		}
		if pair.version != manifest.Version {
			return nil, fmt.Errorf("%s version = %d, want manifest version %d", name, pair.version, manifest.Version)
		}
	}

	bundle := &Bundle{
		Manifest: manifest,
		JWT:      jwt,
		Bcrypt:   bcrypt,
		Atoms:    atoms,
	}
	bundle.Digests = map[string]string{
		"manifest.json":       digest(manifestBytes),
		manifest.Files.JWT:    digest(jwtBytes),
		manifest.Files.Bcrypt: digest(bcryptBytes),
		manifest.Files.Atoms:  digest(atomBytes),
	}

	if err := validateBundle(bundle); err != nil {
		return nil, err
	}
	return bundle, nil
}

func readStrict[T any](path string) (T, []byte, error) {
	var zero T
	data, err := os.ReadFile(path)
	if err != nil {
		return zero, nil, fmt.Errorf("read %s: %w", path, err)
	}
	if err := rejectDuplicateKeys(data); err != nil {
		return zero, nil, fmt.Errorf("%s: %w", path, err)
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	decoder.UseNumber()
	var value T
	if err := decoder.Decode(&value); err != nil {
		return zero, nil, fmt.Errorf("decode %s: %w", path, err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return zero, nil, fmt.Errorf("%s: trailing JSON value", path)
		}
		return zero, nil, fmt.Errorf("%s: trailing data: %w", path, err)
	}
	return value, data, nil
}

// rejectDuplicateKeys walks every JSON object and fails when a key repeats.
// encoding/json keeps the last duplicate by default, which would let a fixture
// change bypass the frozen contract without any implementation noticing.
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

func digest(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func validateBundle(bundle *Bundle) error {
	ids := map[string]string{}
	knownGaps := map[string]struct{}{}
	for _, gap := range bundle.Manifest.KnownGaps {
		if strings.TrimSpace(gap.ID) == "" {
			return fmt.Errorf("manifest.knownGaps contains an empty id")
		}
		if _, duplicate := knownGaps[gap.ID]; duplicate {
			return fmt.Errorf("manifest.knownGaps contains duplicate id %q", gap.ID)
		}
		knownGaps[gap.ID] = struct{}{}
	}

	for _, testCase := range bundle.JWT.Cases {
		if err := registerCaseID(ids, "jwt", testCase.ID); err != nil {
			return err
		}
		if testCase.Kind != "access" && testCase.Kind != "refresh" {
			return fmt.Errorf("%s: kind = %q, want access or refresh", testCase.ID, testCase.Kind)
		}
		if testCase.Expect != "accept" && testCase.Expect != "reject" {
			return fmt.Errorf("%s: expect = %q, want accept or reject", testCase.ID, testCase.Expect)
		}
		if testCase.TimeMode != "relative" && testCase.TimeMode != "fixed" {
			return fmt.Errorf("%s: timeMode = %q, want relative or fixed", testCase.ID, testCase.TimeMode)
		}
		if testCase.GapID != "" {
			if _, ok := knownGaps[testCase.GapID]; !ok {
				return fmt.Errorf("%s: gapId %q is not declared in manifest.knownGaps", testCase.ID, testCase.GapID)
			}
		}
	}

	for _, vector := range bundle.Bcrypt.Vectors {
		if err := registerCaseID(ids, "bcrypt", vector.ID); err != nil {
			return err
		}
		switch vector.Operation {
		case "matches":
			switch vector.Expect {
			case "match", "mismatch":
			default:
				return fmt.Errorf("%s: matches expect = %q", vector.ID, vector.Expect)
			}
		case "encode":
			if vector.Password == nil {
				return fmt.Errorf("%s: encode vector requires a password", vector.ID)
			}
			if vector.PasswordBytes != nil {
				if actual := len([]byte(*vector.Password)); actual != *vector.PasswordBytes {
					return fmt.Errorf("%s: passwordBytes = %d, actual UTF-8 bytes = %d",
						vector.ID, *vector.PasswordBytes, actual)
				}
			}
			if vector.Expect != "accept" && vector.Expect != "error" {
				return fmt.Errorf("%s: encode expect = %q", vector.ID, vector.Expect)
			}
		default:
			return fmt.Errorf("%s: operation = %q", vector.ID, vector.Operation)
		}
	}

	for _, testCase := range bundle.Atoms.Cases {
		if err := registerCaseID(ids, "atoms", testCase.ID); err != nil {
			return err
		}
		switch testCase.Gate {
		case "evaluate", "scope", "capability", "parse", "grant-write", "canonical":
		default:
			return fmt.Errorf("%s: unknown gate %q", testCase.ID, testCase.Gate)
		}
	}

	jwtCategories := make([]string, 0, len(bundle.JWT.Cases))
	for _, testCase := range bundle.JWT.Cases {
		jwtCategories = append(jwtCategories, testCase.Category)
	}
	bcryptCategories := make([]string, 0, len(bundle.Bcrypt.Vectors))
	for _, vector := range bundle.Bcrypt.Vectors {
		bcryptCategories = append(bcryptCategories, vector.Category)
	}
	atomCategories := make([]string, 0, len(bundle.Atoms.Cases))
	for _, testCase := range bundle.Atoms.Cases {
		atomCategories = append(atomCategories, testCase.Category)
	}

	if err := validateCoverage("jwt", bundle.Manifest.RequiredCoverage.JWT, jwtCategories); err != nil {
		return err
	}
	if err := validateCoverage("bcrypt", bundle.Manifest.RequiredCoverage.Bcrypt, bcryptCategories); err != nil {
		return err
	}
	if err := validateCoverage("atoms", bundle.Manifest.RequiredCoverage.Atoms, atomCategories); err != nil {
		return err
	}
	return nil
}

func registerCaseID(ids map[string]string, group, id string) error {
	if strings.TrimSpace(id) == "" {
		return fmt.Errorf("%s contains an empty case id", group)
	}
	if previous, duplicate := ids[id]; duplicate {
		return fmt.Errorf("duplicate case id %q in %s and %s", id, previous, group)
	}
	ids[id] = group
	return nil
}

func validateCoverage(name string, required, categories []string) error {
	actual := map[string]struct{}{}
	for _, category := range categories {
		actual[category] = struct{}{}
	}
	for _, category := range required {
		if _, ok := actual[category]; !ok {
			return fmt.Errorf("%s is missing required category %q", name, category)
		}
	}
	return nil
}
