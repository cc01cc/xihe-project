package main

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/buildinfo"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/httpapi"
	"github.com/cc01cc/xihe-agent-private/packages/control-plane-go/internal/triggerruntime"
	"github.com/jackc/pgx/v5"
)

const defaultAddress = "127.0.0.1:18080"

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "xh-go-cp:", err)
		os.Exit(1)
	}
}

func run() error {
	logger, closeLog, err := newLogger()
	if err != nil {
		return err
	}
	defer closeLog()

	isService, err := platformServiceMode()
	if err != nil {
		return fmt.Errorf("detect Windows service mode: %w", err)
	}
	if isService {
		return runPlatformService(logger)
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	return runServer(ctx, logger)
}

func newLogger() (*slog.Logger, func(), error) {
	writer := io.Writer(os.Stderr)
	closeLog := func() {}
	if path := strings.TrimSpace(os.Getenv("XH_GO_CP_LOG_PATH")); path != "" {
		file, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
		if err != nil {
			return nil, func() {}, fmt.Errorf("open XH_GO_CP_LOG_PATH: %w", err)
		}
		writer = io.MultiWriter(os.Stderr, file)
		closeLog = func() { _ = file.Close() }
	}
	return slog.New(slog.NewJSONHandler(writer, nil)), closeLog, nil
}

func runServer(ctx context.Context, logger *slog.Logger) error {
	token := os.Getenv("XH_GO_CP_RESEARCH_TOKEN")
	if token == "" {
		logger.Error("XH_GO_CP_RESEARCH_TOKEN is required")
		return fmt.Errorf("XH_GO_CP_RESEARCH_TOKEN is required")
	}
	address := os.Getenv("XH_GO_CP_ADDR")
	if address == "" {
		address = defaultAddress
	}

	config := httpapi.Config{
		Token:               token,
		StackID:             os.Getenv("XH_GO_CP_STACK_ID"),
		ReleaseChannel:      os.Getenv("XH_GO_CP_RELEASE_CHANNEL"),
		StartedAt:           time.Now().UTC(),
		Build:               buildinfo.Read(),
		ResearchPrincipalID: os.Getenv("XH_GO_CP_RESEARCH_PRINCIPAL_ID"),
	}
	if dsn := strings.TrimSpace(os.Getenv("XH_GO_CP_TRIGGER_DSN")); dsn != "" {
		conn, err := pgx.Connect(ctx, dsn)
		if err != nil {
			logger.Error("connect trigger subscription database", "error", err)
			return fmt.Errorf("connect trigger subscription database: %w", err)
		}
		defer func() {
			_ = conn.Close(context.Background())
		}()
		config.SubscriptionService = triggerruntime.NewSubscriptionService(
			triggerruntime.NewPostgresSubscriptionRepository(conn),
			triggerruntime.SelfManageAuthority{},
			triggerruntime.SubscriptionServiceOptions{},
		)
	}
	if err := httpapi.Serve(ctx, address, config, logger); err != nil {
		logger.Error("research server stopped", "error", err)
		return err
	}
	return nil
}
