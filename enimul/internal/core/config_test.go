package core

import (
	"reflect"
	"testing"
)

func TestSplitByPipe(t *testing.T) {
	cases := []struct {
		in   string
		want []string
	}{
		{"", []string{""}},
		{"a", []string{"a"}},
		{"a|b|c", []string{"a", "b", "c"}},
		{"a||b|", []string{"a", "", "b", ""}},
		{"中文.测试|例子.测试", []string{"中文.测试", "例子.测试"}},
	}
	for _, tc := range cases {
		if got := splitByPipe(tc.in); !reflect.DeepEqual(got, tc.want) {
			t.Errorf("splitByPipe(%q) = %#v, want %#v", tc.in, got, tc.want)
		}
	}
}

func TestExpandPatternNestedAndEmpty(t *testing.T) {
	got := expandPattern("a.(b|c).(d|e)")
	want := []string{"a.b.d", "a.b.e", "a.c.d", "a.c.e"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("expandPattern = %#v, want %#v", got, want)
	}
	if got := expandPattern(""); !reflect.DeepEqual(got, []string{""}) {
		t.Fatalf("expandPattern(empty) = %#v, want one empty item", got)
	}
}

func TestNormalizeHost(t *testing.T) {
	cases := map[string]string{
		"  Example.COM. ": "example.com",
		"中文.测试.":          "中文.测试",
		"example.com":     "example.com",
		"":                "",
		"2001:DB8::1":     "2001:DB8::1",
		" 203.0.113.5 ":   "203.0.113.5",
	}
	for in, want := range cases {
		if got := normalizeHost(in); got != want {
			t.Errorf("normalizeHost(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestNormalizeHostRuleTargetPreservesControlPrefixes(t *testing.T) {
	cases := map[string]string{
		" Example.COM. ":    "example.com",
		"^Target.Example.":  "^target.example",
		"?Resolve.Example.": "?resolve.example",
		"$MyPool":           "$MyPool",
		"^$MyPool":          "^$MyPool",
		unsetString:         unsetString,
	}
	for in, want := range cases {
		if got := normalizeHostRuleTarget(in); got != want {
			t.Errorf("normalizeHostRuleTarget(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestBuildHostsMatcherNormalizesRules(t *testing.T) {
	matcher := buildHostsMatcher(map[string]string{
		" Example.COM. ; sub.Example.com|中文.测试 ": "  Target.Example.COM. ",
		" empty|; ": "ignored.example",
	})
	for _, domain := range []string{"example.com", "EXAMPLE.COM.", "sub.example.com", "中文.测试."} {
		got, ok := matcher.Find(normalizeHost(domain))
		if !ok || got != "target.example.com" {
			t.Errorf("hosts lookup %q = %q ok=%v, want target.example.com", domain, got, ok)
		}
	}
}

func TestBuildDomainMatcherNormalizesRulesAndNestedPatterns(t *testing.T) {
	matcher := buildDomainMatcher(map[string]Policy{
		"*.Case.Example.; api.(Example.COM|中文.测试)|": {
			Mode: ModeTLSRF,
			Host: " ^Target.Example. ",
		},
	})
	for _, domain := range []string{"www.case.example", "a.b.case.example", "api.example.com", "api.中文.测试."} {
		policy, ok := matcher.Find(normalizeHost(domain))
		if !ok {
			t.Fatalf("expected domain %q to match", domain)
		}
		if policy.Mode != ModeTLSRF || policy.Host != "^target.example" {
			t.Fatalf("unexpected policy for %q: %+v", domain, policy)
		}
	}
	if _, ok := matcher.Find(normalizeHost("case.example")); ok {
		t.Fatal("wildcard *.case.example must not match the bare parent domain")
	}
}
