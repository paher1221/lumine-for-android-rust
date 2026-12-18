// Package log provides a lightweight, fast logging library.
package log

import (
	"io"
	"os"
	"time"

	F "github.com/lzpls/enimul/internal/fmt"
)

type Logger interface {
	Trace(args ...any)
	Debug(args ...any)
	Info(args ...any)
	Warn(args ...any)
	Error(args ...any)
	//io.Closer
}

type levelEnabler interface {
	Enabled(Level) bool
}

// Enabled reports whether logger will emit records at lvl. Loggers that do
// not implement Enabled are assumed to be enabled, so wrappers stay compatible.
func Enabled(logger Logger, lvl Level) bool {
	if logger == nil {
		return false
	}
	if e, ok := logger.(levelEnabler); ok {
		return e.Enabled(lvl)
	}
	return true
}

func New(out io.Writer, prefix string, lvl Level) Logger {
	if lvl == Disabled {
		out = io.Discard
	}
	return &consoleLogger{out: out, prefix: prefix, lvl: lvl}
}

func Err(args ...any) {
	bufp := getBuffer()
	defer putBuffer(bufp)
	*bufp = time.Now().AppendFormat(*bufp, defaultTimeFormat)
	*bufp = append(*bufp, ' ')
	*bufp = F.Append(*bufp, args...)
	os.Stderr.Write(*bufp)
}
