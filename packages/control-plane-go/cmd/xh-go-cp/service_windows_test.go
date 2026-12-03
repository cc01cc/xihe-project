//go:build windows

package main

import (
	"context"
	"io"
	"log/slog"
	"testing"
	"time"

	"golang.org/x/sys/windows/svc"
)

func TestServiceHandlerStopLifecycle(t *testing.T) {
	started := make(chan struct{})
	handler := &serviceHandler{
		logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
		run: func(ctx context.Context, _ *slog.Logger) error {
			close(started)
			<-ctx.Done()
			return nil
		},
	}
	requests := make(chan svc.ChangeRequest, 1)
	statuses := make(chan svc.Status, 8)
	result := make(chan struct {
		specific bool
		code     uint32
	}, 1)
	go func() {
		specific, code := handler.Execute(nil, requests, statuses)
		result <- struct {
			specific bool
			code     uint32
		}{specific, code}
	}()

	for _, want := range []svc.State{svc.StartPending, svc.Running} {
		select {
		case got := <-statuses:
			if got.State != want {
				t.Fatalf("initial state = %v, want %v", got.State, want)
			}
		case <-time.After(time.Second):
			t.Fatalf("timed out waiting for %v", want)
		}
	}
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("server run function did not start")
	}

	requests <- svc.ChangeRequest{Cmd: svc.Stop}
	for _, want := range []svc.State{svc.StopPending, svc.Stopped} {
		select {
		case got := <-statuses:
			if got.State != want {
				t.Fatalf("shutdown state = %v, want %v", got.State, want)
			}
		case <-time.After(time.Second):
			t.Fatalf("timed out waiting for %v", want)
		}
	}
	select {
	case got := <-result:
		if got.specific || got.code != 0 {
			t.Fatalf("handler result = (%t,%d), want (false,0)", got.specific, got.code)
		}
	case <-time.After(time.Second):
		t.Fatal("handler did not return after shutdown")
	}
}

func TestServiceHandlerRejectsImmediateFailure(t *testing.T) {
	handler := &serviceHandler{
		logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
		run: func(context.Context, *slog.Logger) error {
			return context.Canceled
		},
	}
	requests := make(chan svc.ChangeRequest)
	statuses := make(chan svc.Status, 8)
	specific, code := handler.Execute(nil, requests, statuses)
	if !specific || code != 1 {
		t.Fatalf("handler result = (%t,%d), want (true,1)", specific, code)
	}
}
