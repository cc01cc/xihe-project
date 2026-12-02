package main

import (
	"context"
	"flag"
	"fmt"
	"os"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/authconformance"
)

func main() {
	fixtures := flag.String("fixtures", defaultFixtureDir(), "auth-policy fixture directory")
	out := flag.String("out", "", "write the result JSON to this path instead of stdout")
	pretty := flag.Bool("pretty", true, "indent the result JSON")
	flag.Parse()

	result, err := authconformance.Run(context.Background(), *fixtures)
	if err != nil {
		fmt.Fprintf(os.Stderr, "auth conformance failed to load fixtures: %v\n", err)
		os.Exit(2)
	}

	if *out != "" {
		if err := authconformance.WriteResult(*out, result, *pretty); err != nil {
			fmt.Fprintf(os.Stderr, "write result: %v\n", err)
			os.Exit(2)
		}
	} else {
		data, err := authconformance.Marshal(result, *pretty)
		if err != nil {
			fmt.Fprintf(os.Stderr, "marshal result: %v\n", err)
			os.Exit(2)
		}
		fmt.Println(string(data))
	}

	fmt.Fprintf(os.Stderr,
		"auth-policy conformance: fixtureCases=%d probes=%d pass=%d knownGap=%d fail=%d\n",
		result.Summary.FixtureCases, result.Summary.Probes,
		result.Summary.Pass, result.Summary.KnownGap, result.Summary.Fail)
	if result.Summary.Fail > 0 {
		os.Exit(1)
	}
}

func defaultFixtureDir() string {
	if value := os.Getenv("XH_AUTH_FIXTURES"); value != "" {
		return value
	}
	return "../../spec/fixtures/auth-policy"
}
