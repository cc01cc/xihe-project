package httpapi

import (
	"fmt"
	"regexp"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
)

var stackIDPattern = regexp.MustCompile(`^stack-[1-8]$`)

// Config describes the research slice. Token is a static local test gate, not
// a replacement for CP JWT validation.
type Config struct {
	Token          string
	StackID        string
	ReleaseChannel string
	StartedAt      time.Time
	Build          buildinfo.Info
}

func (config Config) normalized() (Config, error) {
	if config.Token == "" {
		return Config{}, fmt.Errorf("XH_GO_CP_RESEARCH_TOKEN is required")
	}
	if config.StackID == "" {
		config.StackID = "stack-1"
	}
	if !stackIDPattern.MatchString(config.StackID) {
		return Config{}, fmt.Errorf("stack id must match %s", stackIDPattern.String())
	}
	if config.ReleaseChannel == "" {
		config.ReleaseChannel = "dev"
	}
	switch config.ReleaseChannel {
	case "stable", "beta", "dev":
	default:
		return Config{}, fmt.Errorf("release channel must be stable, beta or dev")
	}
	if config.StartedAt.IsZero() {
		config.StartedAt = time.Now().UTC()
	} else {
		config.StartedAt = config.StartedAt.UTC()
	}
	if config.Build.Version == "" {
		config.Build.Version = "devel"
	}
	return config, nil
}
