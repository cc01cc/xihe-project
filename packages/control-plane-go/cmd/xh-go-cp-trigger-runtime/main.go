package main

import (
	"context"
	"flag"
	"fmt"
	"os"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerdb"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
)

func main() {
	dsn := flag.String("dsn", "", "isolated PostgreSQL admin DSN; never a stack or production database")
	out := flag.String("out", "", "write the result JSON to this path instead of stdout")
	database := flag.String("database", "", "optional disposable database name")
	pretty := flag.Bool("pretty", true, "indent the result JSON")
	flag.Parse()

	adminDSN := *dsn
	if adminDSN == "" {
		adminDSN = os.Getenv("XH_GO_CP_TRIGGER_TEST_DSN")
	}
	result, err := triggerruntime.Run(context.Background(), triggerruntime.Options{
		AdminDSN: adminDSN,
		Database: *database,
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "trigger runtime probe failed: %v\n", err)
		os.Exit(2)
	}

	if *out != "" {
		if err := triggerdb.WriteResult(*out, result, *pretty); err != nil {
			fmt.Fprintf(os.Stderr, "write result: %v\n", err)
			os.Exit(2)
		}
	} else {
		data, err := triggerdb.Marshal(result, *pretty)
		if err != nil {
			fmt.Fprintf(os.Stderr, "marshal result: %v\n", err)
			os.Exit(2)
		}
		fmt.Println(string(data))
	}

	fmt.Fprintf(os.Stderr,
		"trigger runtime probe: total=%d pass=%d skip=%d unsupported=%d fail=%d\n",
		result.Summary.Total, result.Summary.Pass, result.Summary.Skip,
		result.Summary.Unsupported, result.Summary.Fail)
	if result.Summary.Fail > 0 {
		os.Exit(1)
	}
}
