package mobile

import "fmt"

// fdsanQuarantineSummary builds the log line used for quarantined fdsan
// owner tags. Kept separate so the wording can be tested on the host.
func fdsanQuarantineSummary(count int, firstTag uint64) string {
	if count <= 0 {
		return ""
	}
	return fmt.Sprintf("quarantined %d stale free-fd fdsan tag(s) (first=%s)", count, fdsanOwnerTypeName(firstTag))
}

// QuarantineStaleFdsanTags claims low-numbered free descriptors that still
// carry a previous owner's fdsan tag and holds them as /dev/null guards. It
// must run before opening files so new descriptors cannot reuse a tagged
// number and trip fdsan's ownership checks. The returned summary is empty
// when no stale tags were found.
//
// Exported to Android through gomobile as Mobile.quarantineStaleFdsanTags.
func QuarantineStaleFdsanTags() string {
	count, firstTag := quarantineStaleFdsanFreeTags()
	return fdsanQuarantineSummary(count, firstTag)
}
