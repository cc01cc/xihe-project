package httpapi

import (
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/openapi"
)

type healthResponse struct {
	Status    string `json:"status"`
	Service   string `json:"service"`
	Timestamp int64  `json:"timestamp"`
}

type serviceHealth struct {
	Name       string `json:"name"`
	Key        string `json:"key"`
	Status     string `json:"status"`
	ResponseMs *int64 `json:"responseMs,omitempty"`
	Detail     string `json:"detail,omitempty"`
}

type statusResponse struct {
	Status    string          `json:"status"`
	Timestamp int64           `json:"timestamp"`
	Research  bool            `json:"research"`
	Services  []serviceHealth `json:"services"`
}

type moduleVersion struct {
	Version *string `json:"version"`
	Commit  *string `json:"commit"`
}

type agentModuleVersion struct {
	Version   *string `json:"version"`
	Commit    *string `json:"commit"`
	Framework *string `json:"framework"`
}

type moduleVersions struct {
	CP      moduleVersion      `json:"cp"`
	Agent   agentModuleVersion `json:"agent"`
	Runtime moduleVersion      `json:"runtime"`
}

type versionResponse struct {
	StackID        string                                                     `json:"stackId"`
	ReleaseChannel openapi.DeploymentVersion200JSONResponseBodyReleaseChannel `json:"releaseChannel"`
	StartedAt      time.Time                                                  `json:"startedAt"`
	Commit         *string                                                    `json:"commit"`
	Modules        moduleVersions                                             `json:"modules"`
}

func newVersionResponse(config Config) versionResponse {
	version := config.Build.Version
	commit := nullableString(config.Build.Commit)
	return versionResponse{
		StackID:        config.StackID,
		ReleaseChannel: openapi.DeploymentVersion200JSONResponseBodyReleaseChannel(config.ReleaseChannel),
		StartedAt:      config.StartedAt,
		Commit:         commit,
		Modules: moduleVersions{
			CP: moduleVersion{
				Version: &version,
				Commit:  commit,
			},
			Agent: agentModuleVersion{
				Version:   nil,
				Commit:    nil,
				Framework: nil,
			},
			Runtime: moduleVersion{
				Version: nil,
				Commit:  nil,
			},
		},
	}
}

func nullableString(value string) *string {
	if value == "" {
		return nil
	}
	copy := value
	return &copy
}

func int64Ptr(value int64) *int64 {
	return &value
}

func nowMillis() int64 {
	return time.Now().UTC().UnixMilli()
}
