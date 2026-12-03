//go:build !windows

package main

import (
	"errors"
	"log/slog"
)

func platformServiceMode() (bool, error) {
	return false, nil
}

func runPlatformService(*slog.Logger) error {
	return errors.New("Windows service mode is only available on Windows")
}
