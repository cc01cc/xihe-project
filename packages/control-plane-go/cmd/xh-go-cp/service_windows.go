//go:build windows

package main

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"golang.org/x/sys/windows/svc"
)

const (
	serviceName    = "xh-go-cp-research"
	stopTimeout    = 10 * time.Second
	serviceAccepts = svc.AcceptStop | svc.AcceptShutdown
)

type serviceHandler struct {
	logger *slog.Logger
	run    func(context.Context, *slog.Logger) error
}

func platformServiceMode() (bool, error) {
	return svc.IsWindowsService()
}

func runPlatformService(logger *slog.Logger) error {
	return svc.Run(serviceName, &serviceHandler{logger: logger, run: runServer})
}

func (handler *serviceHandler) Execute(
	_ []string,
	requests <-chan svc.ChangeRequest,
	status chan<- svc.Status,
) (bool, uint32) {
	status <- svc.Status{State: svc.StartPending}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	done := make(chan error, 1)
	go func() {
		done <- handler.run(ctx, handler.logger)
	}()
	status <- svc.Status{State: svc.Running, Accepts: serviceAccepts}
	handler.logger.Info("Windows service running", "service", serviceName)

	for {
		select {
		case err := <-done:
			if err != nil {
				handler.logger.Error("server stopped with error", "error", err)
				return true, 1
			}
			status <- svc.Status{State: svc.Stopped}
			return false, 0
		case request := <-requests:
			switch request.Cmd {
			case svc.Interrogate:
				status <- svc.Status{State: svc.Running, Accepts: serviceAccepts}
			case svc.Stop, svc.Shutdown:
				return handler.stop(cancel, done, status)
			}
		}
	}
}

func (handler *serviceHandler) stop(
	cancel context.CancelFunc,
	done <-chan error,
	status chan<- svc.Status,
) (bool, uint32) {
	status <- svc.Status{State: svc.StopPending, WaitHint: uint32(stopTimeout / time.Millisecond)}
	cancel()
	select {
	case err := <-done:
		if err != nil && !errors.Is(err, context.Canceled) {
			handler.logger.Error("server shutdown failed", "error", err)
			return true, 1
		}
	case <-time.After(stopTimeout):
		handler.logger.Error("server shutdown timed out", "timeout", stopTimeout)
		return true, 1
	}
	status <- svc.Status{State: svc.Stopped}
	handler.logger.Info("Windows service stopped", "service", serviceName)
	return false, 0
}
