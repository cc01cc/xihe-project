package authconformance

import "encoding/json"

const (
	// Contract is the language-neutral auth/policy fixture contract name.
	Contract = "auth-policy"
	// SupportedVersion is the fixture contract version this runner understands.
	SupportedVersion = 1
)

// Bundle is the complete set of fixture documents consumed by the runner.
type Bundle struct {
	Manifest Manifest
	JWT      JWTFixtures
	Bcrypt   BcryptFixtures
	Atoms    AtomFixtures
	Digests  map[string]string
}

// Manifest mirrors spec/fixtures/auth-policy/manifest.json.
type Manifest struct {
	Contract         string          `json:"contract"`
	Version          int             `json:"version"`
	Status           string          `json:"status"`
	Purpose          string          `json:"purpose"`
	SourceOfTruth    json.RawMessage `json:"sourceOfTruth"`
	Files            FileRefs        `json:"files"`
	ReadContract     json.RawMessage `json:"readContract"`
	RequiredCoverage Coverage        `json:"requiredCoverage"`
	KnownGaps        []KnownGap      `json:"knownGaps"`
}

type FileRefs struct {
	JWT    string `json:"jwt"`
	Bcrypt string `json:"bcrypt"`
	Atoms  string `json:"atoms"`
}

type Coverage struct {
	JWT    []string `json:"jwt"`
	Bcrypt []string `json:"bcrypt"`
	Atoms  []string `json:"atoms"`
}

type KnownGap struct {
	ID       string `json:"id"`
	Status   string `json:"status"`
	Observed string `json:"observed"`
	Why      string `json:"why"`
	Impact   string `json:"impact"`
	FollowUp string `json:"followUp"`
}

type JWTFixtures struct {
	Contract        string          `json:"contract"`
	Version         int             `json:"version"`
	EvaluationClock EvaluationClock `json:"evaluationClock"`
	TestKeys        JWTTestKeys     `json:"testKeys"`
	RefreshKeyRule  string          `json:"refreshKeyRule"`
	Cases           []JWTCase       `json:"cases"`
}

type EvaluationClock struct {
	EpochSecond int64  `json:"epochSecond"`
	ISO         string `json:"iso"`
	Note        string `json:"note"`
}

type JWTTestKeys struct {
	AccessHMACSHA256      string `json:"access_hmac_sha256"`
	WrongAccessHMACSHA256 string `json:"wrong_access_hmac_sha256"`
	WrongAlgHMACSHA512    string `json:"wrong_alg_hmac_sha512"`
}

type JWTCase struct {
	ID           string    `json:"id"`
	Category     string    `json:"category"`
	Kind         string    `json:"kind"`
	Expect       string    `json:"expect"`
	Reason       string    `json:"reason"`
	Note         string    `json:"note"`
	User         JWTUser   `json:"user"`
	Claims       JWTClaims `json:"claims"`
	SigningKey   string    `json:"signingKey"`
	Algorithm    string    `json:"algorithm"`
	TimeMode     string    `json:"timeMode"`
	TokenLiteral string    `json:"tokenLiteral"`
	GapID        string    `json:"gapId"`
	ProblemCode  string    `json:"problemCode"`
}

type JWTUser struct {
	Exists         bool   `json:"exists"`
	Status         string `json:"status"`
	Deleted        bool   `json:"deleted"`
	TokenVersion   int64  `json:"tokenVersion"`
	SessionVersion int64  `json:"sessionVersion"`
}

type JWTClaims struct {
	Sub              *string         `json:"sub"`
	Email            *string         `json:"email"`
	Role             *string         `json:"role"`
	TV               *int64          `json:"tv"`
	SV               *int64          `json:"sv"`
	Type             *string         `json:"type"`
	Iss              *string         `json:"iss"`
	Aud              json.RawMessage `json:"aud"`
	WorkspaceID      *string         `json:"workspace_id"`
	IATOffsetSeconds *int64          `json:"iatOffsetSeconds"`
	NBFOffsetSeconds *int64          `json:"nbfOffsetSeconds"`
	ExpOffsetSeconds *int64          `json:"expOffsetSeconds"`
}

type BcryptFixtures struct {
	Contract        string         `json:"contract"`
	Version         int            `json:"version"`
	Algorithm       string         `json:"algorithm"`
	Implementation  string         `json:"implementation"`
	DefaultStrength int            `json:"defaultStrength"`
	MaxInputBytes   int            `json:"maxInputBytes"`
	Notes           []string       `json:"notes"`
	Vectors         []BcryptVector `json:"vectors"`
}

type BcryptVector struct {
	ID              string  `json:"id"`
	Category        string  `json:"category"`
	Operation       string  `json:"operation"`
	Password        *string `json:"password"`
	Hash            string  `json:"hash"`
	Cost            *int    `json:"cost"`
	Expect          string  `json:"expect"`
	UpgradeEncoding *bool   `json:"upgradeEncoding"`
	Note            string  `json:"note"`
	DiagnosticCode  string  `json:"diagnosticCode"`
	Exception       string  `json:"exception"`
	EncodedLength   *int    `json:"encodedLength"`
	EncodedPrefix   string  `json:"encodedPrefix"`
	PasswordBytes   *int    `json:"passwordBytes"`
}

type AtomFixtures struct {
	Contract                string               `json:"contract"`
	Version                 int                  `json:"version"`
	ActionAtoms             []string             `json:"actionAtoms"`
	CapabilityAtoms         []string             `json:"capabilityAtoms"`
	InstanceOnlyActionAtoms []string             `json:"instanceOnlyActionAtoms"`
	LevelNames              []string             `json:"levelNames"`
	Semantics               json.RawMessage      `json:"semantics"`
	Scopes                  map[string]AtomScope `json:"scopes"`
	Cases                   []AtomCase           `json:"cases"`
}

type AtomScope struct {
	Kind string `json:"kind"`
	Path string `json:"path"`
}

type AtomCase struct {
	ID             string          `json:"id"`
	Category       string          `json:"category"`
	Gate           string          `json:"gate"`
	Expect         string          `json:"expect"`
	Note           string          `json:"note"`
	Levels         []AtomLevel     `json:"levels"`
	Request        *AtomRequest    `json:"request"`
	DiagnosticCode string          `json:"diagnosticCode"`
	ProblemCode    string          `json:"problemCode"`
	Atom           string          `json:"atom"`
	ScopeType      string          `json:"scopeType"`
	Resource       string          `json:"resource"`
	Atoms          []Atom          `json:"atoms"`
	Check          string          `json:"check"`
	Input          *CanonicalInput `json:"input"`
	CanonicalJSON  string          `json:"canonicalJson"`
	SHA256         string          `json:"sha256"`
}

type AtomLevel struct {
	Name  string `json:"name"`
	Atoms []Atom `json:"atoms"`
}

type Atom struct {
	ActionClass string  `json:"actionClass"`
	Resource    *string `json:"resource"`
}

type AtomRequest struct {
	Tool          string   `json:"tool"`
	ActionClasses []string `json:"actionClasses"`
	Resources     []string `json:"resources"`
	Shape         string   `json:"shape"`
}

type CanonicalInput struct {
	Levels  []AtomLevel `json:"levels"`
	Request AtomRequest `json:"request"`
}
