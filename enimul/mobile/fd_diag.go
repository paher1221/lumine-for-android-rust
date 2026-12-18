package mobile

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

type fdDiagEntry struct {
	name   string
	number int
}

func sanitizeFdDiagReason(reason string) string {
	if reason == "" {
		return "unknown"
	}
	var b strings.Builder
	for _, r := range reason {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_':
			b.WriteRune(r)
		default:
			b.WriteByte('_')
		}
	}
	return b.String()
}

func readFdDiagEntries() ([]fdDiagEntry, error) {
	dirEntries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		return nil, err
	}
	entries := make([]fdDiagEntry, 0, len(dirEntries))
	for _, entry := range dirEntries {
		number, convErr := strconv.Atoi(entry.Name())
		if convErr != nil {
			number = -1
		}
		entries = append(entries, fdDiagEntry{name: entry.Name(), number: number})
	}
	sort.Slice(entries, func(i, j int) bool {
		ni, nj := entries[i].number, entries[j].number
		if ni >= 0 && nj >= 0 && ni != nj {
			return ni < nj
		}
		if (ni >= 0) != (nj >= 0) {
			return ni >= 0
		}
		return entries[i].name < entries[j].name
	})
	return entries, nil
}

// writeFdSnapshot writes a /proc/self/fd listing without going through
// Java's listFiles or bionic opendir. Those paths exchange fdsan ownership
// on the directory fd and abort if the reused fd number still carries a
// stale owner tag from an incomplete close. Go's os package uses raw
// syscalls and does not participate in fdsan ownership tracking.
func writeFdSnapshot(outDir, reason, note, phase, stamp string, active bool, now time.Time) (string, error) {
	if stamp == "" {
		stamp = now.Format("20060102-150405-000")
	}
	if err := os.MkdirAll(outDir, 0700); err != nil {
		return "", err
	}
	entries, err := readFdDiagEntries()
	if err != nil {
		return "", err
	}

	var b strings.Builder
	fmt.Fprintf(&b, "reason=%s note=%s time=%s open_fds=%d\n", reason, note, stamp, len(entries))
	fmt.Fprintf(&b, "phase=%s active=%t\n", phase, active)
	for _, entry := range entries {
		target, readErr := os.Readlink(filepath.Join("/proc/self/fd", entry.name))
		if readErr != nil {
			target = "?"
		}
		fmt.Fprintf(&b, "%s -> %s\n", entry.name, target)
	}

	path := filepath.Join(outDir, "fds_"+sanitizeFdDiagReason(reason)+"_"+stamp+".txt")
	if err := os.WriteFile(path, []byte(b.String()), 0600); err != nil {
		return "", err
	}
	return path, nil
}

// DumpFds is exported to Android through gomobile as Mobile.dumpFds.
// outDir is the final logs directory (already including the "logs" segment).
// It returns the written snapshot path, or an empty string on failure.
func DumpFds(outDir, reason, note, phase, stamp string, active bool) string {
	// Also claim any stale-tagged free descriptors before the snapshot opens
	// files. This matters when DumpFds runs at startup or after stop without
	// a preceding engine lifecycle call. The guards are visible as /dev/null
	// in the snapshot, and the summary is added to its note line.
	if summary := QuarantineStaleFdsanTags(); summary != "" {
		if note != "" {
			note += "; "
		}
		note += "fdsan=" + summary
	}
	path, err := writeFdSnapshot(outDir, reason, note, phase, stamp, active, time.Now())
	if err != nil {
		return ""
	}
	return path
}
