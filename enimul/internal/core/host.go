package core

import (
	"net"
	"strings"
)

// normalizeHost canonicalizes a domain name for matching, caching and
// dialing. IP literals are left untouched.
func normalizeHost(host string) string {
	trimmed := strings.TrimSpace(host)
	if trimmed == "" || net.ParseIP(trimmed) != nil {
		return trimmed
	}
	return strings.TrimRight(strings.ToLower(trimmed), ".")
}

// normalizeHostPattern canonicalizes a rule key (which may contain wildcards).
func normalizeHostPattern(pattern string) string {
	pattern = strings.TrimSpace(pattern)
	if pattern == "" || pattern == "*" {
		return pattern
	}
	return strings.TrimRight(strings.ToLower(pattern), ".")
}

// normalizeHostRuleTarget canonicalizes a hosts/domain_policies target while
// preserving control prefixes (`^`, `?`, `$pool`) and sentinel values.
func normalizeHostRuleTarget(value string) string {
	if value == "" || value == unsetString {
		return value
	}
	value = strings.TrimSpace(value)
	if value == "" {
		return ""
	}
	prefix := ""
	if strings.HasPrefix(value, noRedirectPrefix) {
		prefix = noRedirectPrefix
		value = value[len(noRedirectPrefix):]
	}
	if value == "" {
		return prefix
	}
	if strings.HasPrefix(value, ipPoolTagPrefix) {
		// Pool names are case-sensitive identifiers.
		return prefix + value
	}
	if strings.HasPrefix(value, resolvePrefix) {
		return prefix + resolvePrefix + normalizeHost(value[len(resolvePrefix):])
	}
	return prefix + normalizeHost(value)
}
