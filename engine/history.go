package main

import (
	"net/url"
	"strings"
)

// Use the original HTTP authority, not the socket destination (which can be
// shared by many sites). Recompute these fields for older archives as well.
func (x *Exchange) describeHistory() {
	x.Origin, x.ResponseType = "", ""
	x.HasParameters = false
	if x.Request != nil && x.Method != "" {
		if u, err := url.Parse(x.Request.URL); err == nil && u.Hostname() != "" &&
			(u.Scheme == "http" || u.Scheme == "https") {
			authority := strings.ToLower(u.Host)
			if u.Scheme == "https" && u.Port() == "443" || u.Scheme == "http" && u.Port() == "80" {
				authority = strings.TrimSuffix(authority, ":"+u.Port())
			}
			x.Origin = u.Scheme + "://" + authority
			x.HasParameters = u.RawQuery != "" || (len(x.Request.Body) > 0 &&
				mediaTypeOf(x.Request.Headers) == "application/x-www-form-urlencoded")
		}
	}
	response := x.Delivered
	if response == nil {
		response = x.Response
	}
	if response != nil {
		x.ResponseType = mediaTypeOf(response.Headers)
	}
}
