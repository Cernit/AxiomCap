package main

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"

	"golang.org/x/sys/unix"
)

const (
	transferHeadroom = 64 << 20
	spaceCheckStep   = 4 << 20
)

var errStorageLow = errors.New("storage_low")

// Other applications can still fill the volume between Statfs and Write.
func storageFailure(err error) error {
	if errors.Is(err, errStorageLow) || errors.Is(err, unix.ENOSPC) || errors.Is(err, unix.EDQUOT) {
		return errStorageLow
	}
	return errStorage
}

// Count only bytes that have not reached disk. Statfs already includes
// written bytes, including unlinked upload/download files still in use.
// Separate from the capture and pairing locks, shared by all computers.
type transferSpace struct {
	mu        sync.Mutex
	promised  int64
	available func(string) (int64, error)
}

func freeStorage(root string) (int64, error) {
	var stat unix.Statfs_t
	if err := unix.Statfs(root, &stat); err != nil {
		return 0, err
	}
	return int64(stat.Bavail) * int64(stat.Bsize), nil
}

func (s *transferSpace) checkLocked(root string, extra int64) error {
	read := s.available
	if read == nil {
		read = freeStorage
	}
	available, err := read(root)
	if err != nil {
		return errStorage
	}
	if available < transferHeadroom+s.promised+extra {
		return errStorageLow
	}
	return nil
}

// A claim has a single writer. Uploads serialize writes and expiry under
// transferPool.mu, and an import/export owns its claim until completion.
type diskClaim struct {
	space     *transferSpace
	root      string
	remaining int64
	unchecked int64
}

func (s *transferSpace) reserve(root string, size int64) (*diskClaim, error) {
	if !filepath.IsAbs(root) || size < 0 {
		return nil, errStorage
	}
	if err := os.MkdirAll(root, 0700); err != nil {
		return nil, storageFailure(err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.checkLocked(root, size); err != nil {
		return nil, err
	}
	s.promised += size
	return &diskClaim{space: s, root: root, remaining: size}, nil
}

func (c *diskClaim) release() {
	if c == nil || c.remaining == 0 {
		return
	}
	c.space.mu.Lock()
	c.space.promised -= c.remaining
	c.remaining = 0
	c.space.mu.Unlock()
}

// Recheck throughout a long transfer in case other apps use this volume.
// Temporary HAR text and sorted indexes can grow beyond the initial estimate.
func (c *diskClaim) take(n int) error {
	if c == nil || n == 0 {
		return nil
	}
	size := int64(n)
	s := c.space
	s.mu.Lock()
	defer s.mu.Unlock()
	if c.unchecked+size >= spaceCheckStep || size >= c.remaining {
		if err := s.checkLocked(c.root, max(0, size-c.remaining)); err != nil {
			return err
		}
		c.unchecked = 0
	} else {
		c.unchecked += size
	}
	used := min(size, c.remaining)
	s.promised -= used
	c.remaining -= used
	return nil
}

type transferWriter struct {
	io.Writer
	claim *diskClaim
}

func (w transferWriter) Write(data []byte) (int, error) {
	if err := w.claim.take(len(data)); err != nil {
		return 0, err
	}
	n, err := w.Writer.Write(data)
	if err != nil {
		return n, storageFailure(err)
	}
	return n, nil
}
