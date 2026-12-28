package rootrelay

import (
	"bytes"
	"errors"
	"io"
	"net"
	"os"
	"testing"
	"time"
)

func TestDatagramFrames(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	limit := time.Now().Add(3 * time.Second)
	_ = a.SetDeadline(limit)
	_ = b.SetDeadline(limit)
	tx, rx := NewDatagrams(a, 53), NewDatagrams(b, 53)
	if _, err := tx.Write(make([]byte, 65536)); !errors.Is(err, io.ErrShortBuffer) {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		for i, size := range []int{0, 1, 65535, 32} {
			if _, err := tx.WriteFrom(bytes.Repeat([]byte{0x9d}, size), uint16(53+i)); err != nil {
				done <- err
				return
			}
		}
		done <- nil
	}()
	buf := make([]byte, 65535)
	for i, size := range []int{0, 1, 65535, 32} {
		n, port, err := rx.ReadFrame(buf)
		if err != nil || port != uint16(53+i) || !bytes.Equal(buf[:n], bytes.Repeat([]byte{0x9d}, size)) {
			t.Fatal(n, port, err)
		}
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestDatagramResumePartialFrame(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	rx := NewDatagrams(b, 53)
	go func() { _, _ = a.Write([]byte{0, 3, 0, 53, 'a'}); _ = b.SetReadDeadline(time.Now().Add(-time.Second)) }()
	buf := make([]byte, 3)
	if _, err := rx.Read(buf); !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatal(err)
	}
	_ = b.SetReadDeadline(time.Now().Add(time.Second))
	go func() { _, _ = a.Write([]byte("bc")) }()
	if n, err := rx.Read(buf); err != nil || n != 3 || string(buf) != "abc" {
		t.Fatal(n, err, buf)
	}
}
