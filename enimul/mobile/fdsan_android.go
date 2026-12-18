//go:build android && cgo

package mobile

/*
#cgo LDFLAGS: -ldl
#include <android/fdsan.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdint.h>
#include <sys/syscall.h>
#include <unistd.h>

static void lumine_fdsan_set_level(int level) {
	void (*fn)(int) = (void (*)(int))dlsym(RTLD_DEFAULT, "android_fdsan_set_error_level");
	if (fn != 0) {
		fn(level);
	}
}

typedef uint64_t (*lumine_fdsan_get_owner_tag_fn)(int);
typedef void (*lumine_fdsan_exchange_owner_tag_fn)(int, uint64_t, uint64_t);

// Clears an fdsan owner tag left on a descriptor number by an earlier owner
// that released it without fdsan bookkeeping. The caller must only use this
// on a descriptor it exclusively owns (for example, the fresh result of
// dup(2)), so a non-zero tag cannot belong to a live owner.
//
// Returns the tag that was cleared, or 0 when there was nothing to clear or
// fdsan is unavailable (API < 29).
static uint64_t lumine_fdsan_clear_tag(int fd) {
	lumine_fdsan_get_owner_tag_fn get_tag =
		(lumine_fdsan_get_owner_tag_fn)dlsym(RTLD_DEFAULT, "android_fdsan_get_owner_tag");
	if (get_tag == 0) {
		return 0;
	}
	uint64_t tag = get_tag(fd);
	if (tag == 0) {
		return 0;
	}
	lumine_fdsan_exchange_owner_tag_fn exchange_tag =
		(lumine_fdsan_exchange_owner_tag_fn)dlsym(RTLD_DEFAULT, "android_fdsan_exchange_owner_tag");
	if (exchange_tag == 0) {
		return 0;
	}
	exchange_tag(fd, tag, 0);
	return tag;
}

// Claims the lowest free descriptor numbers and keeps alive any descriptor
// that still carries an fdsan owner tag from a previous owner. A descriptor
// returned by open(2) is exclusively ours, so a non-zero tag on it cannot
// belong to the new descriptor; it is a stale tag left when the old owner
// closed the descriptor without fdsan bookkeeping.
//
// We deliberately keep these guard descriptors open rather than clearing
// their tags. If the old owner is still alive and later runs
// android_fdsan_close_with_tag(fd, expected_tag), the CAS succeeds against
// the stale tag and it closes our harmless /dev/null guard instead of
// aborting or closing a newly-allocated descriptor that reused the number.
// If the old owner is already gone, the guard simply stays open until the
// process exits.
//
// Returns the number of guard descriptors created. The old tag of the first
// one is stored in *first_tag when it is non-null.
static int lumine_fdsan_quarantine_low_free(int want, uint64_t *first_tag) {
	if (want > 128) {
		want = 128;
	}
	lumine_fdsan_get_owner_tag_fn get_tag =
		(lumine_fdsan_get_owner_tag_fn)dlsym(RTLD_DEFAULT, "android_fdsan_get_owner_tag");
	if (get_tag == 0 || want <= 0) {
		return 0;
	}

	int clean[128];
	int clean_count = 0;
	int quarantined = 0;
	for (int i = 0; i < want; i++) {
		int fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
		if (fd < 0) {
			break;
		}
		uint64_t tag = get_tag(fd);
		if (tag != 0) {
			if (quarantined == 0 && first_tag != 0) {
				*first_tag = tag;
			}
			quarantined++;
			continue;
		}
		clean[clean_count++] = fd;
	}

	// These descriptors have no owner tag, so a raw close is sufficient.
	for (int i = 0; i < clean_count; i++) {
		syscall(SYS_close, clean[i]);
	}
	return quarantined;
}
*/
import "C"

//export SetFdsanWarnOnly
func SetFdsanWarnOnly(warnOnly bool) {
	level := C.ANDROID_FDSAN_ERROR_LEVEL_FATAL
	if warnOnly {
		level = C.ANDROID_FDSAN_ERROR_LEVEL_WARN_ALWAYS
	}
	C.lumine_fdsan_set_level(C.int(level))
}

// SetFdsanWarnOnce downgrades fdsan errors to a single warning. It is a
// release safety net for vendor graphics stacks that close a descriptor
// without matching its fdsan ownership tag.
//
//export SetFdsanWarnOnce
func SetFdsanWarnOnce() {
	C.lumine_fdsan_set_level(C.ANDROID_FDSAN_ERROR_LEVEL_WARN_ONCE)
}

func clearInheritedFdsanTag(fd int) uint64 {
	return uint64(C.lumine_fdsan_clear_tag(C.int(fd)))
}

func quarantineStaleFdsanFreeTags() (int, uint64) {
	var firstTag C.uint64_t
	count := int(C.lumine_fdsan_quarantine_low_free(C.int(128), &firstTag))
	if count == 0 {
		return 0, 0
	}
	return count, uint64(firstTag)
}
