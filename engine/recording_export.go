package main

import (
	"bytes"
	"io"
)

// One exchange at a time, including its optional saved body suffixes. Even
// exporting a GiB-sized capture never materializes the session on the JVM.
func (s exportSource) walk(bodies bool, visit func(*Exchange) error) error {
	if s.history == nil {
		for i := range s.rows {
			if err := visit(&s.rows[i]); err != nil {
				return err
			}
		}
		return nil
	}
	for _, pos := range s.offsets {
		var x Exchange
		if pos < 0 {
			x = s.rows[-1-pos]
		} else {
			var err error
			x, err = s.history.exchange(s.history.f, pos)
			if err != nil {
				return err
			}
		}
		for side, m := range map[string]*Message{"req": x.Request, "res": x.Response} {
			if m == nil || m.Size <= bodyLimit || len(m.Body) != bodyLimit {
				continue
			}
			if pos < 0 {
				// A hot row shares immutable messages with the capture.
				copy := *m
				m = &copy
				if side == "req" {
					x.Request = m
				} else {
					x.Response = m
				}
			}
			var body bytes.Buffer
			// Without bodies only inspect the suffix length.
			var dest io.Writer = io.Discard
			limit := 0
			if bodies {
				dest, limit = &body, maxStoredBody
			}
			n, err := s.history.readBody(x.ID, side, m, 0, limit, dest)
			if err != nil {
				return err
			}
			if limit > 0 {
				m.Body = body.Bytes()
			}
			m.Partial = int64(n) < m.Size || m.Partial && x.State != "已完成" && x.State != "已修改"
		}
		x.describeRecord()
		if err := visit(&x); err != nil {
			return err
		}
	}
	return nil
}
