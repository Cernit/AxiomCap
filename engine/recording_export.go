package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"io"
)

// One exchange at a time, including its optional saved body suffixes. Even
// exporting a GiB-sized capture never materializes the session on the JVM.
func (s exportSource) walk(visit func(*Exchange) error) error {
	if s.history == nil {
		for i := range s.rows {
			// A working-set-only export has no suffix reader. Mark a
			// shorter preview as incomplete without modifying the cache.
			x := s.rows[i].retainedOriginals()
			if err := visit(&x); err != nil {
				return err
			}
		}
		return nil
	}
	for _, pos := range s.offsets {
		var x Exchange
		// Local selections own their in-memory rows. A paired client's
		// negative offsets refer to its pinned recording view instead.
		if pos < 0 && s.sessionWriter != nil {
			x = s.rows[-1-pos]
		} else {
			var err error
			x, err = s.history.exchangeAt(pos)
			if err != nil {
				return err
			}
		}
		// Overlay messages are shared with the active capture.
		for side, ptr := range map[string]**Message{"req": &x.Request, "res": &x.Response} {
			m := *ptr
			if m == nil || m.Size <= bodyLimit || len(m.Body) != bodyLimit {
				continue
			}
			*ptr = new(*m)
			m = *ptr
			// Inspect the length without reading the suffix. Each encoder
			// streams its selected originals directly to the destination.
			n, err := s.history.readBody(x.ID, side, m, 0, 0, io.Discard)
			if err != nil {
				return err
			}
			m.Partial = x.retainedPartial(m, n)
		}
		x.describeRecord()
		if err := visit(&x); err != nil {
			return err
		}
	}
	return nil
}

// Match the ordinary export encoder, especially for HTML response text.
func exportJSONValue(value any) ([]byte, error) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(value); err != nil {
		return nil, err
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte{'\n'}), nil
}

// Write the regular object fields, leaving the closing brace for the
// caller. Shadow only the fields that must be emitted incrementally so
// additions to Exchange or Message automatically remain in the archive.
func writeObjectPrefix(w *bufio.Writer, value any) error {
	raw, err := exportJSONValue(value)
	if err != nil {
		return err
	}
	_, err = w.Write(raw[:len(raw)-1])
	return err
}

func (r *recordingView) encodeBody(w io.Writer, id, side string, m *Message) error {
	enc := base64.NewEncoder(base64.StdEncoding, w)
	if _, err := r.readBody(id, side, m, 0, maxStoredBody, enc); err != nil {
		return err
	}
	return enc.Close()
}
