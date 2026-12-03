package main

import (
	"context"
	"flag"
	"fmt"
	"os"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/eventconformance"
)

func main() {
	fixtures := flag.String("fixtures", defaultFixtureDir(), "spec/events directory")
	out := flag.String("out", "", "write the result JSON to this path instead of stdout")
	pretty := flag.Bool("pretty", true, "indent the result JSON")
	flag.Parse()

	result, err := eventconformance.Run(context.Background(), *fixtures)
	if err != nil {
		fmt.Fprintf(os.Stderr, "event conformance failed to load fixtures: %v\n", err)
		os.Exit(2)
	}
	if *out != "" {
		if err := eventconformance.WriteResult(*out, result, *pretty); err != nil {
			fmt.Fprintf(os.Stderr, "write result: %v\n", err)
			os.Exit(2)
		}
	} else {
		data, err := eventconformance.Marshal(result, *pretty)
		if err != nil {
			fmt.Fprintf(os.Stderr, "marshal result: %v\n", err)
			os.Exit(2)
		}
		fmt.Println(string(data))
	}

	fmt.Fprintf(os.Stderr,
		"event conformance: total=%d pass=%d knownGap=%d skip=%d fail=%d\n",
		result.Summary.Total, result.Summary.Pass,
		result.Summary.KnownGap, result.Summary.Skip, result.Summary.Fail)
	if result.Summary.Fail > 0 {
		os.Exit(1)
	}
}

func defaultFixtureDir() string {
	if value := os.Getenv("XH_EVENT_FIXTURES"); value != "" {
		return value
	}
	return "../../spec/events"
}
