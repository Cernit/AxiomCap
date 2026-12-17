package main

import (
	"fmt"
	"strings"
)

// SNI is available before decryption. Paths, HTTP Host, cached DNS answers and
// shared destination IPs must never be used to broaden this decision.
type httpsPolicy struct {
	Bypass        bool
	Only, Exclude []string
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

func (c Config) httpsReason(f flow) string {
	host := domain(f.Host)
	switch {
	case c.Mode != "debug" || c.Backend == "ecapture":
		return "readonly"
	case c.TLS.Bypass:
		return "bypass"
	case !validServerName(host):
		return "sni"
	case hostInList(host, c.TLS.Exclude):
		return "excluded"
	case len(c.TLS.Only) > 0 && !hostInList(host, c.TLS.Only):
		return "scope"
	case !c.HTTPS:
		return "ca"
	case f.App == "":
		return "owner"
	case c.Target != "" && f.App != c.Target:
		return "target"
	}
	return ""
}

func (c Config) debugHTTPS(f flow) bool { return c.httpsReason(f) == "" }

func (c Config) tlsDecision(f flow, ca *debugCA, supported bool) string {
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
