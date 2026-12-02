package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/httpapi"
)

const defaultAddress = "127.0.0.1:18080"

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	token := os.Getenv("XH_GO_CP_RESEARCH_TOKEN")
	if token == "" {
		logger.Error("XH_GO_CP_RESEARCH_TOKEN is required")
		os.Exit(2)
	}
	address := os.Getenv("XH_GO_CP_ADDR")
	if address == "" {
		address = defaultAddress
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	config := httpapi.Config{
		Token:          token,
		StackID:        os.Getenv("XH_GO_CP_STACK_ID"),
		ReleaseChannel: os.Getenv("XH_GO_CP_RELEASE_CHANNEL"),
		StartedAt:      time.Now().UTC(),
		Build:          buildinfo.Read(),
	}
	if err := httpapi.Serve(ctx, address, config, logger); err != nil {
		logger.Error("research server stopped", "error", err)
		os.Exit(1)
	}
}
