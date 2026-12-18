package log

import (
	"io"
	"testing"
)

type opaqueLogger struct{}

func (opaqueLogger) Trace(args ...any) {}
func (opaqueLogger) Debug(args ...any) {}
func (opaqueLogger) Info(args ...any)  {}
func (opaqueLogger) Warn(args ...any)  {}
func (opaqueLogger) Error(args ...any) {}

func TestEnabledLevels(t *testing.T) {
	logger := New(io.Discard, "", LevelInfo)
	if Enabled(logger, LevelDebug) {
		t.Fatal("debug should be disabled at info level")
	}
	if !Enabled(logger, LevelInfo) || !Enabled(logger, LevelError) {
		t.Fatal("info and above should be enabled")
	}

	disabled := New(io.Discard, "", Disabled)
	if Enabled(disabled, LevelError) {
		t.Fatal("Disabled logger must disable every level")
	}
	if Enabled(disabled, Disabled) {
		t.Fatal("Disabled logger must disable even the Disabled sentinel level")
	}

	if !Enabled(opaqueLogger{}, LevelTrace) {
		t.Fatal("unknown logger implementation should default to enabled")
	}
	if Enabled(nil, LevelInfo) {
		t.Fatal("nil logger should be treated as disabled")
	}
}
