// Package query evaluates record queries on immutable summaries. It has no
// engine, storage, network or Android state.
package query

import (
	"errors"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"golang.org/x/net/idna"
)

// Address is the original HTTP authority and escaped path. A missing scheme
// also leaves the port unconstrained unless a port was supplied explicitly.
type Address struct {
	Scheme, Host, Path string
	Port               int
	Numeric            bool
}

type Rule struct {
	Address    string `json:"address"`
	Excluded   bool   `json:"excluded,omitempty"`
	Subdomains bool   `json:"subdomains,omitempty"`
	Exact      bool   `json:"exact,omitempty"`
	Enabled    *bool  `json:"enabled,omitempty"`
}

type ruleKey struct {
	target                      Address
	excluded, subdomains, exact bool
}

var (
	errAddress = errors.New("请填写有效的 HTTP 主机或网址，去掉账号、查询串和片段")
	errPort    = errors.New("端口须为 1 到 65535")
	hostNames  = idna.New(idna.MapForLookup(), idna.Transitional(true), idna.StrictDomainName(true),
		idna.VerifyDNSLength(true), idna.CheckHyphens(false))
)

// Android IDN.toASCII with STD3 permits an internal "--" in positions
// three and four (e.g. ab--gateway). Check the mapped label boundaries
// separately, including Unicode labels whose ACE form hides a leading "-".
func validHyphens(host string) bool {
	if strings.Contains(host, "xn--") {
		var err error
		if host, err = hostNames.ToUnicode(host); err != nil {
			return false
		}
	}
	for label := range strings.SplitSeq(host, ".") {
		if strings.HasPrefix(label, "-") || strings.HasSuffix(label, "-") {
			return false
		}
	}
	return true
}

func ParseAddress(value string) (Address, error) {
	if value == "" || tooLong(value, 2048) || strings.ContainsAny(value, "?#\\<>\"{}|^`") ||
		strings.IndexFunc(value, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) }) >= 0 {
		return Address{}, errAddress
	}
	var a Address
	if i := strings.Index(value, "://"); i >= 0 && strings.IndexByte(value, '/') == i+1 {
		a.Scheme, value = strings.ToLower(value[:i]), value[i+3:]
		switch a.Scheme {
		case "http":
			a.Port = 80
		case "https":
			a.Port = 443
		default:
			return Address{}, errAddress
		}
	}
	authority, path, _ := strings.Cut(value, "/")
	if authority == "" || strings.ContainsAny(authority, "@%") || strings.ContainsAny(path, "[]") {
		return Address{}, errAddress
	}
	var suffix string
	if strings.HasPrefix(authority, "[") {
		host, rest, ok := strings.Cut(authority[1:], "]")
		ip, err := netip.ParseAddr(host)
		if !ok || err != nil || !ip.Is6() {
			return Address{}, errAddress
		}
		a.Host, a.Numeric, suffix = ip.Unmap().String(), true, rest
	} else {
		host, port, hasPort := strings.Cut(authority, ":")
		ascii, err := hostNames.ToASCII(host)
		a.Host = strings.TrimSuffix(strings.ToLower(ascii), ".")
		if err != nil || a.Host == "" || !validHyphens(a.Host) {
			return Address{}, errAddress
		}
		_, err = netip.ParseAddr(a.Host)
		a.Numeric = err == nil
		if hasPort {
			suffix = ":" + port
		}
	}
	if suffix != "" {
		n, err := strconv.ParseUint(suffix[1:], 10, 16)
		if suffix[0] != ':' || err != nil || n == 0 {
			return Address{}, errPort
		}
		a.Port = int(n)
	}
	a.Path = "/" + path
	if _, err := url.PathUnescape(a.Path); err != nil {
		return Address{}, errAddress
	}
	// Encode non-ASCII bytes only. Never decode, clean, case-fold or merge
	// existing escapes, repeated slashes, dot segments or a trailing slash.
	if strings.IndexFunc(path, func(r rune) bool { return r >= utf8.RuneSelf }) >= 0 {
		const hex = "0123456789ABCDEF"
		var b strings.Builder
		for i := 0; i < len(a.Path); i++ {
			c := a.Path[i]
			if c < utf8.RuneSelf {
				b.WriteByte(c)
			} else {
				b.WriteByte('%')
				b.WriteByte(hex[c>>4])
				b.WriteByte(hex[c&15])
			}
		}
		a.Path = b.String()
	}
	return a, nil
}

func (r Rule) key() (ruleKey, error) {
	target, err := ParseAddress(r.Address)
	if err != nil {
		return ruleKey{}, err
	}
	if target.Numeric && r.Subdomains {
		return ruleKey{}, errors.New("IP 地址没有子域名")
	}
	return ruleKey{target, r.Excluded, r.Subdomains, r.Exact}, nil
}

type scope struct {
	active      []ruleKey
	excludeOnly bool
	origins     map[string]Address
}

func compileScope(rules []Rule) (*scope, error) {
	if len(rules) > 64 {
		return nil, errors.New("最多保存 64 条范围规则")
	}
	s := &scope{excludeOnly: true, origins: make(map[string]Address)}
	seen := make(map[ruleKey]bool, len(rules))
	for _, r := range rules {
		k, err := r.key()
		if err != nil {
			return nil, err
		}
		if seen[k] {
			return nil, errors.New("已有相同规则，请在目标范围中编辑")
		}
		seen[k] = true
		if r.Enabled == nil || *r.Enabled {
			s.active = append(s.active, k)
			s.excludeOnly = s.excludeOnly && r.Excluded
		}
	}
	return s, nil
}

func (r ruleKey) matches(a Address, path string) bool {
	t := r.target
	if t.Scheme != "" && t.Scheme != a.Scheme || t.Port != 0 && t.Port != a.Port {
		return false
	}
	if t.Host != a.Host && !(r.subdomains && !a.Numeric && strings.HasSuffix(a.Host, "."+t.Host)) {
		return false
	}
	suffix, ok := strings.CutPrefix(path, t.Path)
	return ok && (suffix == "" || !r.exact && (strings.HasSuffix(t.Path, "/") || strings.HasPrefix(suffix, "/")))
}

func (s *scope) contains(origin, path string) bool {
	if origin == "" || len(s.active) == 0 {
		return false
	}
	a, ok := s.origins[origin]
	if !ok {
		a, _ = ParseAddress(origin)
		// A single scan can visit a large archive with many distinct hosts.
		if len(s.origins) < 128 {
			s.origins[origin] = a
		}
	}
	if a.Host == "" {
		return false
	}
	if path == "" {
		path = "/"
	}
	included := s.excludeOnly
	for _, r := range s.active {
		if r.matches(a, path) {
			if r.excluded {
				return false
			}
			included = true
		}
	}
	return included
}
