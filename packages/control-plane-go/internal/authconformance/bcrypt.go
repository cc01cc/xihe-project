package authconformance

import (
	"errors"
	"fmt"
	"strings"

	"golang.org/x/crypto/bcrypt"
)

func evaluateBcryptVector(vector BcryptVector, fixtures BcryptFixtures) evaluation {
	switch vector.Operation {
	case "matches":
		return evaluateBcryptMatch(vector, fixtures)
	case "encode":
		return evaluateBcryptEncode(vector, fixtures)
	default:
		return evaluation{Actual: "error", Detail: "unknown bcrypt operation " + vector.Operation}
	}
}

func evaluateBcryptMatch(vector BcryptVector, fixtures BcryptFixtures) evaluation {
	password := ""
	if vector.Password != nil {
		password = *vector.Password
	}
	matchErr := bcrypt.CompareHashAndPassword([]byte(vector.Hash), []byte(password))
	ok := (matchErr == nil) == (vector.Expect == "match")
	detail := ""
	diagnostic := ""
	if matchErr != nil {
		switch {
		case errors.Is(matchErr, bcrypt.ErrMismatchedHashAndPassword):
			// Normal wrong-password path: no diagnostic beyond the mismatch.
		case errors.Is(matchErr, bcrypt.ErrHashTooShort):
			diagnostic = "INVALID_BCRYPT_HASH"
		case errors.Is(matchErr, bcrypt.ErrPasswordTooLong):
			diagnostic = "PASSWORD_TOO_LONG"
		default:
			diagnostic = "INVALID_BCRYPT_HASH"
		}
	}

	cost, costErr := bcrypt.Cost([]byte(vector.Hash))
	if costErr != nil {
		if vector.Expect == "match" {
			ok = false
			detail = "bcrypt cost is unreadable"
		}
	} else {
		if vector.Cost != nil && cost != *vector.Cost {
			ok = false
			detail = fmt.Sprintf("hash cost = %d, fixture cost = %d", cost, *vector.Cost)
		}
		upgrade := cost < fixtures.DefaultStrength
		if vector.UpgradeEncoding != nil && upgrade != *vector.UpgradeEncoding {
			ok = false
			detail = fmt.Sprintf("upgradeEncoding = %t, fixture = %t", upgrade, *vector.UpgradeEncoding)
		}
	}

	actual := "mismatch"
	if matchErr == nil {
		actual = "match"
	}
	if diagnostic != "" {
		if detail != "" {
			detail += "; "
		}
		detail += "diagnostic=" + diagnostic
	}
	return evaluation{Actual: actual, Detail: detail, OK: ok}
}

func evaluateBcryptEncode(vector BcryptVector, fixtures BcryptFixtures) evaluation {
	if vector.Password == nil {
		return evaluation{Actual: "error", Detail: "encode vector has no password"}
	}
	password := []byte(*vector.Password)
	if len(password) > fixtures.MaxInputBytes {
		ok := vector.Expect == "error"
		return evaluation{
			Actual: "error",
			Detail: fmt.Sprintf("password is %d bytes, maxInputBytes = %d; diagnostic=PASSWORD_TOO_LONG",
				len(password), fixtures.MaxInputBytes),
			OK: ok,
		}
	}

	encoded, err := bcrypt.GenerateFromPassword(password, bcrypt.DefaultCost)
	if err != nil {
		return evaluation{
			Actual: "error",
			Detail: "bcrypt encode failed: " + err.Error(),
			OK:     vector.Expect == "error",
		}
	}
	ok := vector.Expect == "accept"
	detail := ""
	if vector.EncodedLength != nil && len(encoded) != *vector.EncodedLength {
		ok = false
		detail = fmt.Sprintf("encoded length = %d, fixture = %d", len(encoded), *vector.EncodedLength)
	}
	if vector.EncodedPrefix != "" && !strings.HasPrefix(string(encoded), vector.EncodedPrefix) {
		ok = false
		if detail != "" {
			detail += "; "
		}
		detail += "encoded prefix does not match " + vector.EncodedPrefix
	}
	return evaluation{Actual: "accept", Detail: detail, OK: ok}
}

// probeBcryptLongPasswordGap records the asymmetry documented in manifest.knownGaps.
// It derives its inputs from the shared 72/73-byte encode vectors instead of
// introducing a second set of credential constants.
func probeBcryptLongPasswordGap(fixtures BcryptFixtures) CaseResult {
	var password72, password73 string
	for _, vector := range fixtures.Vectors {
		switch vector.ID {
		case "bcrypt.encode-72-bytes":
			if vector.Password != nil {
				password72 = *vector.Password
			}
		case "bcrypt.encode-73-bytes":
			if vector.Password != nil {
				password73 = *vector.Password
			}
		}
	}
	if password72 == "" || password73 == "" {
		return CaseResult{
			ID:       "bcrypt.long-password-match",
			Category: "known-gap.probe",
			Expected: "Java matches by truncating at 72 bytes",
			Actual:   "probe unavailable",
			Status:   "FAIL",
			Detail:   "encode-72-bytes or encode-73-bytes vector is missing",
		}
	}

	hash, err := bcrypt.GenerateFromPassword([]byte(password72), bcrypt.DefaultCost)
	if err != nil {
		return CaseResult{
			ID:       "bcrypt.long-password-match",
			Category: "known-gap.probe",
			Expected: "Java matches by truncating at 72 bytes",
			Actual:   "probe error",
			Status:   "FAIL",
			Detail:   "could not generate the 72-byte probe hash: " + err.Error(),
		}
	}
	compareErr := bcrypt.CompareHashAndPassword(hash, []byte(password73))
	actual := "reject"
	detail := "Go bcrypt rejected the 73-byte password at match time"
	if compareErr == nil {
		actual = "match"
		detail = "Go bcrypt matched the 73-byte password against a 72-byte hash"
	} else if errors.Is(compareErr, bcrypt.ErrPasswordTooLong) {
		detail = "Go bcrypt rejects >72-byte passwords at match time (ErrPasswordTooLong); Java matches by truncating"
	}
	return CaseResult{
		ID:         "bcrypt.long-password-match",
		Category:   "known-gap.probe",
		Expected:   "Java matches by truncating at 72 bytes",
		Actual:     actual,
		Status:     "KNOWN_GAP",
		KnownGapID: "bcrypt.long-password-asymmetry",
		Parity:     actual == "match",
		Detail:     detail,
	}
}
