package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"

	"golang.org/x/net/http/httpguts"
)

const (
	harSource = "离线 HAR"
	harLimit  = 16 << 20
)

// Sharing is opt-in per field group. An empty selection differs from a missing
// selection, so clearing a filter result can never export the whole session.
type harOptions struct {
	IDs                                                            []string
	IncludeSensitive, IncludeQuery, IncludeBodies, IncludeComments bool
	Actual                                                         bool
	Digest                                                         string
	Evictions                                                      int
}

type harReport struct {
	Session, Digest                                             string
	Hosts, Failures                                             int
	Count, Partial, Skipped, Evictions, Comments, OmittedBodies int
	Echoed                                                      int
	Bytes                                                       int
	Preview                                                     []string
}

func harDigest(data []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

type harField struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}

type harFields []harField

// Bound allocations before decoding untrusted lists of very small header objects.
func (fields *harFields) UnmarshalJSON(data []byte) error {
	if bytes.Equal(data, []byte("null")) {
		return nil
	}
	r := json.NewDecoder(bytes.NewReader(data))
	if token, err := r.Token(); err != nil || token != json.Delim('[') {
		return errors.New("HAR 字段列表无效")
	}
	var list harFields
	for r.More() {
		if len(list) >= 1024 {
			return errors.New("HAR 字段数量超过 1024")
		}
		var field harField
		if err := r.Decode(&field); err != nil {
			return err
		}
		list = append(list, field)
	}
	*fields = list
	return nil
}

func (fields harFields) headers() (http.Header, error) {
	out := make(http.Header)
	size := 0
	for _, field := range fields {
		if strings.HasPrefix(field.Name, ":") {
			continue
		} // HTTP/2 pseudo-fields duplicate the request line.
		size += len(field.Name) + len(field.Value) + 4
		if size > 64<<10 || !httpguts.ValidHeaderFieldName(field.Name) || !httpguts.ValidHeaderFieldValue(field.Value) {
			return nil, errors.New("HAR 头部过大或格式无效")
		}
		out.Add(field.Name, field.Value)
	}
	return out, nil
}

type harContent struct {
	Size     int64   `json:"size"`
	MimeType string  `json:"mimeType"`
	Text     *string `json:"text,omitempty"`
	Encoding string  `json:"encoding,omitempty"`
}

type harPostData struct {
	MimeType string    `json:"mimeType"`
	Text     *string   `json:"text,omitempty"`
	Encoding string    `json:"encoding,omitempty"`
	Params   harFields `json:"params,omitempty"`
}

type harRequest struct {
	Method      string       `json:"method"`
	URL         string       `json:"url"`
	HTTPVersion string       `json:"httpVersion"`
	Cookies     []struct{}   `json:"cookies"`
	Headers     harFields    `json:"headers"`
	QueryString harFields    `json:"queryString"`
	PostData    *harPostData `json:"postData,omitempty"`
	HeadersSize int64        `json:"headersSize"`
	BodySize    int64        `json:"bodySize"`
	Partial     bool         `json:"_partial,omitempty"`
}

type harResponse struct {
	Status      int        `json:"status"`
	StatusText  string     `json:"statusText"`
	HTTPVersion string     `json:"httpVersion"`
	Cookies     []struct{} `json:"cookies"`
	Headers     harFields  `json:"headers"`
	Content     harContent `json:"content"`
	RedirectURL string     `json:"redirectURL"`
	HeadersSize int64      `json:"headersSize"`
	BodySize    int64      `json:"bodySize"`
	Partial     bool       `json:"_partial,omitempty"`
}

type harTimings struct {
	Send    float64 `json:"send"`
	Wait    float64 `json:"wait"`
	Receive float64 `json:"receive"`
}

type harEntry struct {
	StartedDateTime string      `json:"startedDateTime"`
	Time            *float64    `json:"time"`
	Request         harRequest  `json:"request"`
	Response        harResponse `json:"response"`
	Cache           struct{}    `json:"cache"`
	Timings         harTimings  `json:"timings"`
	ServerIP        string      `json:"serverIPAddress,omitempty"`
	Comment         string      `json:"comment,omitempty"`
	NoTiming        bool        `json:"_timingMissing,omitempty"`
	WaitMs          int64       `json:"_axiomWaitMs,omitempty"`
}
