package mobile

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestFdsanOwnerTypeName(t *testing.T) {
	cases := []struct {
		tag  uint64
		want string
	}{
		{uint64(1) << 56, "file"},
		{uint64(3) << 56, "unique_fd"},
		{uint64(8) << 56, "ParcelFileDescriptor"},
		{uint64(255) << 56, "generic_java"},
		{uint64(99) << 56, "unknown_99"},
	}
	for _, tc := range cases {
		if got := fdsanOwnerTypeName(tc.tag); got != tc.want {
			t.Errorf("fdsanOwnerTypeName(%#x) = %q, want %q", tc.tag, got, tc.want)
		}
	}
}

func TestFdsanQuarantineSummary(t *testing.T) {
	if got := fdsanQuarantineSummary(0, 3<<56); got != "" {
		t.Fatalf("summary for zero count = %q, want empty", got)
	}
	want := "quarantined 2 stale free-fd fdsan tag(s) (first=unique_fd)"
	if got := fdsanQuarantineSummary(2, 3<<56); got != want {
		t.Fatalf("summary = %q, want %q", got, want)
	}
}

func TestWriteFdSnapshot(t *testing.T) {
	outDir := filepath.Join(t.TempDir(), "logs")
	stamp := "20261218-220000-123"
	path, err := writeFdSnapshot(outDir, "start", "unit test", "running", stamp, true, time.Unix(0, 0))
	if err != nil {
		t.Fatalf("writeFdSnapshot: %v", err)
	}
	if got, want := filepath.Base(path), "fds_start_"+stamp+".txt"; got != want {
		t.Fatalf("file name = %q, want %q", got, want)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	lines := strings.Split(strings.TrimSuffix(string(data), "\n"), "\n")
	if len(lines) < 2 {
		t.Fatalf("snapshot too short: %q", string(data))
	}
	if wantPrefix := "reason=start note=unit test time=" + stamp + " open_fds="; !strings.HasPrefix(lines[0], wantPrefix) {
		t.Errorf("header line = %q, want prefix %q", lines[0], wantPrefix)
	}
	if want := "phase=running active=true"; lines[1] != want {
		t.Errorf("phase line = %q, want %q", lines[1], want)
	}
	last := -1
	for _, line := range lines[2:] {
		name, _, ok := strings.Cut(line, " -> ")
		if !ok {
			t.Errorf("malformed fd line %q", line)
			continue
		}
		number, err := strconv.Atoi(name)
		if err != nil {
			t.Errorf("non-numeric fd name %q", name)
			continue
		}
		if number < last {
			t.Errorf("fd %d appears after %d", number, last)
		}
		last = number
	}
	if last < 0 {
		t.Errorf("expected at least one fd entry")
	}
}

func TestDumpFdsFailsWhenOutDirIsAFile(t *testing.T) {
	outDir := filepath.Join(t.TempDir(), "not-a-dir")
	if err := os.WriteFile(outDir, []byte("x"), 0600); err != nil {
		t.Fatal(err)
	}
	if path := DumpFds(outDir, "start", "", "running", "stamp", true); path != "" {
		t.Fatalf("DumpFds returned %q for non-directory output", path)
	}
}
