package buildinfo

import (
	"regexp"
	"runtime/debug"
	"strconv"
	"strings"
)

var buildVersion string

var commitPattern = regexp.MustCompile(`^[0-9a-fA-F]{7,40}$`)

// Info is the identity embedded in this research binary. Commit is empty when
// the build did not retain VCS metadata; callers must render that as null rather
// than inventing a CP commit.
type Info struct {
	Version     string
	Commit      string
	VCSModified bool
}

func Read() Info {
	info := Info{Version: "devel"}
	if version := strings.TrimSpace(buildVersion); version != "" {
		info.Version = version
	}

	buildInfo, ok := debug.ReadBuildInfo()
	if !ok {
		return info
	}
	if info.Version == "devel" && buildInfo.Main.Version != "" && buildInfo.Main.Version != "(devel)" {
		info.Version = buildInfo.Main.Version
	}
	for _, setting := range buildInfo.Settings {
		switch setting.Key {
		case "vcs.revision":
			info.Commit = normalizeCommit(setting.Value)
		case "vcs.modified":
			modified, err := strconv.ParseBool(setting.Value)
			if err == nil {
				info.VCSModified = modified
			}
		}
	}
	return info
}

func normalizeCommit(value string) string {
	value = strings.TrimSpace(value)
	if !commitPattern.MatchString(value) {
		return ""
	}
	return strings.ToLower(value)
}
