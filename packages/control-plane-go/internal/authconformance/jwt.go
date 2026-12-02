package authconformance

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"regexp"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

var uuidText = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

type evaluation struct {
	Actual         string
	Detail         string
	OK             bool
	ProblemCode    string
	DiagnosticCode string
}

func evaluateJWTCase(testCase JWTCase, fixtures JWTFixtures) evaluation {
	now := time.Now()
	if testCase.TimeMode == "fixed" {
		now = time.Unix(fixtures.EvaluationClock.EpochSecond, 0).UTC()
	}

	token, err := buildJWT(testCase, fixtures, now)
	if err != nil {
		return jwtResult("reject", "token construction failed: "+err.Error(), testCase.Expect)
	}

	key, err := jwtKeyForCase(testCase, fixtures)
	if err != nil {
		return jwtResult("reject", err.Error(), testCase.Expect)
	}
	claims, err := parseJWT(token, key)
	if err != nil {
		return jwtResult("reject", "signature or time validation failed: "+err.Error(), testCase.Expect)
	}
	if err := validateJWTTimeClaims(claims, now); err != nil {
		return jwtResult("reject", "time claim validation failed: "+err.Error(), testCase.Expect)
	}
	if err := validateJWTSubject(testCase, claims); err != nil {
		return jwtResult("reject", err.Error(), testCase.Expect)
	}

	actual := "accept"
	return jwtResult(actual, "", testCase.Expect)
}

func jwtResult(actual, detail, expected string) evaluation {
	return evaluation{Actual: actual, Detail: detail, OK: actual == expected}
}

func buildJWT(testCase JWTCase, fixtures JWTFixtures, now time.Time) (string, error) {
	if testCase.TokenLiteral != "" {
		return testCase.TokenLiteral, nil
	}

	claims := jwt.MapClaims{}
	setStringClaim(claims, "sub", testCase.Claims.Sub)
	setStringClaim(claims, "email", testCase.Claims.Email)
	setStringClaim(claims, "role", testCase.Claims.Role)
	setStringClaim(claims, "type", testCase.Claims.Type)
	setStringClaim(claims, "iss", testCase.Claims.Iss)
	setStringClaim(claims, "workspace_id", testCase.Claims.WorkspaceID)
	if testCase.Claims.TV != nil {
		claims["tv"] = *testCase.Claims.TV
	}
	if testCase.Claims.SV != nil {
		claims["sv"] = *testCase.Claims.SV
	}
	if len(testCase.Claims.Aud) > 0 {
		var audience any
		if err := json.Unmarshal(testCase.Claims.Aud, &audience); err != nil {
			return "", fmt.Errorf("aud claim: %w", err)
		}
		claims["aud"] = audience
	}
	nowSeconds := now.Unix()
	setOffsetClaim(claims, "iat", nowSeconds, testCase.Claims.IATOffsetSeconds)
	setOffsetClaim(claims, "nbf", nowSeconds, testCase.Claims.NBFOffsetSeconds)
	setOffsetClaim(claims, "exp", nowSeconds, testCase.Claims.ExpOffsetSeconds)

	method := jwt.SigningMethodHS256
	switch testCase.Algorithm {
	case "", "HS256":
		method = jwt.SigningMethodHS256
	case "HS512":
		method = jwt.SigningMethodHS512
	default:
		return "", fmt.Errorf("unsupported fixture signing algorithm %q", testCase.Algorithm)
	}

	key, err := jwtSigningKey(testCase, fixtures)
	if err != nil {
		return "", err
	}
	return jwt.NewWithClaims(method, claims).SignedString(key)
}

func setStringClaim(claims jwt.MapClaims, name string, value *string) {
	if value != nil {
		claims[name] = *value
	}
}

func setOffsetClaim(claims jwt.MapClaims, name string, base int64, offset *int64) {
	if offset != nil {
		claims[name] = base + *offset
	}
}

func jwtSigningKey(testCase JWTCase, fixtures JWTFixtures) ([]byte, error) {
	name := testCase.SigningKey
	if name == "" {
		if testCase.Kind == "refresh" {
			name = "refresh_hmac_sha256"
		} else {
			name = "access_hmac_sha256"
		}
	}
	switch name {
	case "access_hmac_sha256":
		return []byte(fixtures.TestKeys.AccessHMACSHA256), nil
	case "wrong_access_hmac_sha256":
		return []byte(fixtures.TestKeys.WrongAccessHMACSHA256), nil
	case "wrong_alg_hmac_sha512":
		return []byte(fixtures.TestKeys.WrongAlgHMACSHA512), nil
	case "refresh_hmac_sha256":
		return []byte(fixtures.TestKeys.AccessHMACSHA256 + "-refresh"), nil
	default:
		return nil, fmt.Errorf("unknown fixture signing key %q", name)
	}
}

func jwtKeyForCase(testCase JWTCase, fixtures JWTFixtures) ([]byte, error) {
	if testCase.Kind == "refresh" {
		return []byte(fixtures.TestKeys.AccessHMACSHA256 + "-refresh"), nil
	}
	return []byte(fixtures.TestKeys.AccessHMACSHA256), nil
}

func parseJWT(token string, key []byte) (jwt.MapClaims, error) {
	// Claims are validated below with JJWT's boundary semantics. The library still
	// owns parsing, algorithm pinning and HMAC verification.
	parser := jwt.NewParser(
		jwt.WithValidMethods([]string{jwt.SigningMethodHS256.Alg()}),
		jwt.WithoutClaimsValidation(),
	)
	parsed, err := parser.Parse(token, func(token *jwt.Token) (any, error) {
		return key, nil
	})
	if err != nil {
		return nil, err
	}
	if !parsed.Valid {
		return nil, errors.New("token is not valid")
	}
	claims, ok := parsed.Claims.(jwt.MapClaims)
	if !ok {
		return nil, errors.New("token claims are not a map")
	}
	return claims, nil
}

func validateJWTTimeClaims(claims jwt.MapClaims, now time.Time) error {
	if raw, present := claims["exp"]; present {
		seconds, ok := numericDateSeconds(raw)
		if !ok {
			return errors.New("exp is not a numeric date")
		}
		expiry := time.Unix(0, int64(seconds*float64(time.Second)))
		// JJWT rejects only when now is strictly after exp; exp == now is accepted.
		if now.After(expiry) {
			return errors.New("expired")
		}
	}
	if raw, present := claims["nbf"]; present {
		seconds, ok := numericDateSeconds(raw)
		if !ok {
			return errors.New("nbf is not a numeric date")
		}
		notBefore := time.Unix(0, int64(seconds*float64(time.Second)))
		if now.Before(notBefore) {
			return errors.New("not yet valid")
		}
	}
	return nil
}

func validateJWTSubject(testCase JWTCase, claims jwt.MapClaims) error {
	if testCase.Kind == "refresh" {
		tokenType, ok := claims["type"].(string)
		if !ok || tokenType != "refresh" {
			return errors.New("token type is not refresh")
		}
	}

	subject, ok := claims["sub"].(string)
	if !ok || !uuidText.MatchString(subject) {
		return errors.New("subject is not a UUID")
	}
	if !testCase.User.Exists {
		return errors.New("unknown subject")
	}
	if testCase.User.Status != "ACTIVE" || testCase.User.Deleted {
		return errors.New("account is not active")
	}

	if testCase.Kind == "refresh" {
		version, ok := claimInt64(claims["sv"])
		if !ok || version != testCase.User.SessionVersion {
			return errors.New("session version mismatch")
		}
		return nil
	}

	version, ok := claimInt64(claims["tv"])
	if !ok || version != testCase.User.TokenVersion {
		return errors.New("token version mismatch")
	}
	return nil
}

func numericDateSeconds(value any) (float64, bool) {
	switch number := value.(type) {
	case float64:
		if math.IsNaN(number) || math.IsInf(number, 0) {
			return 0, false
		}
		return number, true
	case json.Number:
		parsed, err := number.Float64()
		if err != nil || math.IsNaN(parsed) || math.IsInf(parsed, 0) {
			return 0, false
		}
		return parsed, true
	case int64:
		return float64(number), true
	case int:
		return float64(number), true
	default:
		return 0, false
	}
}

func claimInt64(value any) (int64, bool) {
	switch number := value.(type) {
	case float64:
		if math.IsNaN(number) || math.IsInf(number, 0) || number != math.Trunc(number) {
			return 0, false
		}
		return int64(number), true
	case json.Number:
		parsed, err := number.Int64()
		return parsed, err == nil
	case int64:
		return number, true
	case int:
		return int64(number), true
	default:
		return 0, false
	}
}
