//go:build !android || !cgo

package mobile

func clearInheritedFdsanTag(int) uint64 {
	return 0
}

func quarantineStaleFdsanFreeTags() (int, uint64) {
	return 0, 0
}
