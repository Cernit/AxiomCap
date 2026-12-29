package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"io"
	"strings"
	"unicode/utf8"
)

// HAR requires text for postData and permits Base64 for binary responses.
// Classify the selected originals first so an invalid byte in the last
// block cannot leave a partially written JSON string.
type harStreams struct {
	*recordingView
	id                            string
	request, response             *Message
	binaryRequest, binaryResponse bool
}

func (s exportSource) harStreams(x *Exchange, o exportRequest) (harStreams, error) {
	h := harStreams{recordingView: s.history, id: x.ID}
	if !o.Bodies || s.history == nil || !x.hasLargeBody() {
		return h, nil
	}
	for name, m := range map[string]*Message{"req": x.Request, "res": x.Response} {
		if m == nil || m.Size <= bodyLimit || len(m.Body) != bodyLimit ||
			o.Actual && (name == "req" && x.Sent != nil || name == "res" && x.Delivered != nil) {
			continue
		}
		if enc := m.Headers.Get("Content-Encoding"); !m.Decoded && enc != "" && !strings.EqualFold(enc, "identity") {
			continue
		}
		var scan harStringWriter
		if _, err := h.readBody(x.ID, name, m, 0, maxStoredBody, &scan); err != nil {
			return h, err
		}
		binary := scan.binary || len(scan.pending) > 0
		if name == "req" {
			h.request, h.binaryRequest = m, binary
		} else {
			h.response, h.binaryResponse = m, binary
		}
	}
	return h, nil
}

// A multibyte rune can straddle two saved pages. Hold only its unfinished
// prefix until the next Write. With no destination this is a validation pass.
type harStringWriter struct {
	out     io.Writer
	pending []byte
	binary  bool
}

func (s *harStringWriter) Write(p []byte) (int, error) {
	n := len(p)
	if s.binary {
		return n, nil
	}
	if len(s.pending) > 0 {
		p = append(s.pending, p...)
		s.pending = nil
	}
	for i := len(p) - 1; i >= 0 && i >= len(p)-utf8.UTFMax; i-- {
		if utf8.RuneStart(p[i]) {
			if !utf8.FullRune(p[i:]) {
				s.pending = bytes.Clone(p[i:])
				p = p[:i]
			}
			break
		}
	}
	if !utf8.Valid(p) || bytes.IndexByte(p, 0) >= 0 {
		s.binary = true
		if s.out != nil {
			return 0, errReadRevision
		}
		return n, nil
	}
	if s.out != nil {
		raw, err := exportJSONValue(string(p))
		if err != nil {
			return 0, err
		}
		if _, err := s.out.Write(raw[1 : len(raw)-1]); err != nil {
			return 0, err
		}
	}
	return n, nil
}

func (h harStreams) text(w *bufio.Writer, side string, m *Message) error {
	if _, err := w.WriteString(`,"text":"`); err != nil {
		return err
	}
	if side == "res" && h.binaryResponse {
		if err := h.encodeBody(w, h.id, side, m); err != nil {
			return err
		}
	} else {
		text := &harStringWriter{out: w}
		if _, err := h.readBody(h.id, side, m, 0, maxStoredBody, text); err != nil {
			return err
		}
		if len(text.pending) > 0 {
			return errReadRevision
		}
	}
	_, err := w.WriteString(`"}}`)
	return err
}

func (h harStreams) write(w *bufio.Writer, entry *harEntry) error {
	if err := writeObjectPrefix(w, struct {
		*harEntry
		Request  *harRequest  `json:"request,omitempty"`
		Response *harResponse `json:"response,omitempty"`
	}{harEntry: entry}); err != nil {
		return err
	}
	if _, err := w.WriteString(`,"request":`); err != nil {
		return err
	}
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	if h.request == nil || h.binaryRequest {
		if err := enc.Encode(entry.Request); err != nil {
			return err
		}
	} else {
		if err := writeObjectPrefix(w, entry.Request); err != nil {
			return err
		}
		if _, err := w.WriteString(`,"postData":`); err != nil {
			return err
		}
		if err := writeObjectPrefix(w, harPostData{MimeType: harMIME(h.request)}); err != nil {
			return err
		}
		if err := h.text(w, "req", h.request); err != nil {
			return err
		}
	}
	if _, err := w.WriteString(`,"response":`); err != nil {
		return err
	}
	if h.response == nil {
		if err := enc.Encode(entry.Response); err != nil {
			return err
		}
	} else {
		if err := writeObjectPrefix(w, struct {
			*harResponse
			Content *harContent `json:"content,omitempty"`
		}{harResponse: &entry.Response}); err != nil {
			return err
		}
		if _, err := w.WriteString(`,"content":`); err != nil {
			return err
		}
		if err := writeObjectPrefix(w, entry.Response.Content); err != nil {
			return err
		}
		if err := h.text(w, "res", h.response); err != nil {
			return err
		}
	}
	return w.WriteByte('}')
}
