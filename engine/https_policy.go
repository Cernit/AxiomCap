package main

import (
	"fmt"
	"net"
	"strings"
)

// SNI is available before decryption for domain flows. When no domain SNI is
// present (empty or IP literal) and a concrete destination IP is known, allow
// IP-based decryption rather than guessing a domain from DNS caches.
type httpsPolicy struct {
	Bypass        bool
	AutoBypass    *bool `json:"AutoBypass,omitempty"`
	Only, Exclude []string
}

func (p httpsPolicy) autoBypassEnabled() bool {
	return p.AutoBypass == nil || *p.AutoBypass
}

func (p httpsPolicy) normalized() httpsPolicy {
	return httpsPolicy{
		Bypass:     p.Bypass,
		AutoBypass: new(p.autoBypassEnabled()),
		Only:       p.Only,
		Exclude:    p.Exclude,
	}
}

func (p httpsPolicy) validate() error {
	if len(p.Only)+len(p.Exclude) > 128 {
		return fmt.Errorf("HTTPS 范围最多 128 项")
	}
	for _, group := range [][]string{p.Only, p.Exclude} {
		for _, v := range group {
			if !validServerName(strings.TrimPrefix(domain(v), "*.")) {
				return fmt.Errorf("请填写域名或 *.example.test 形式的子域名，不含协议、端口或路径")
			}
		}
	}
	return nil
}

func hostInList(name string, entries []string) bool {
	for _, v := range entries {
		value := domain(v)
		if strings.HasPrefix(value, "*.") {
			if strings.HasSuffix(name, value[1:]) {
				return true
			}
		} else if value == name {
			return true
		}
	}
	return false
}

func canonicalIP(s string) net.IP {
	s = strings.Trim(strings.TrimSpace(s), "[]")
	ip := net.ParseIP(s)
	if ip == nil {
		return nil
	}
	if v4 := ip.To4(); v4 != nil {
		return v4
	}
	return ip
}

func (c Config) httpsReason(f flow) string {
	host := domain(f.Host)
	hasDomain := validServerName(host)
	noDomainIP := !hasDomain && (host == "" || canonicalIP(host) != nil) && canonicalIP(f.IP) != nil
	switch {
	case c.Mode != "debug" || c.Backend == "ecapture":
		return "readonly"
	case c.TLS.Bypass:
		return "bypass"
	case !hasDomain && !noDomainIP:
		return "sni"
	case hasDomain && hostInList(host, c.TLS.Exclude):
		return "excluded"
	case hasDomain && len(c.TLS.Only) > 0 && !hostInList(host, c.TLS.Only):
		return "scope"
	case !c.HTTPS:
		return "ca"
	case f.App == "":
		return "owner"
	case !c.Apps.allows(c.Target, f.App):
		return "target"
	}
	return ""
}

func (c Config) tlsDecision(f flow, ca *axiomCapCA, supported bool) string {
	if reason := c.httpsReason(f); reason != "" {
		return reason
	}
	if ca == nil {
		return "ca"
	}
	if !supported {
		return "alpn"
	}
	return ""
}
