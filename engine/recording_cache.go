package main

import (
	"context"
	"os"
	"slices"
	"sync"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// Retain the frame index for one recording. Independent query results can
// outlive an index rebuild because their keys also bind the file version.
// Neither the capture lock nor this cache lock is held during disk reads.
type recordIndexCache struct {
	mu       sync.Mutex
	file     os.FileInfo
	building chan struct{}
	frameIndex
	scans       []*historyScan
	legacyPages sync.Mutex
}

func sameRecording(a, b os.FileInfo) bool {
	return a != nil && b != nil && os.SameFile(a, b) && a.Size() == b.Size() && a.ModTime().Equal(b.ModTime())
}

func (cache *recordIndexCache) snapshot(f *os.File) (frameIndex, error) {
	stat, err := f.Stat()
	if err != nil {
		return frameIndex{}, err
	}
	return cache.snapshotAt(context.Background(), f, stat)
}

func (cache *recordIndexCache) snapshotAt(ctx context.Context, f *os.File, stat os.FileInfo) (frameIndex, error) {
	// Concurrent cold readers should not each allocate a 150,000-ID map.
	// Waiters can still cancel, and hits on the current file need not wait.
	for {
		if err := ctx.Err(); err != nil {
			return frameIndex{}, err
		}
		cache.mu.Lock()
		if sameRecording(cache.file, stat) {
			index := cache.frameIndex
			cache.mu.Unlock()
			return index, nil
		}
		wait := cache.building
		if wait == nil {
			cache.building = make(chan struct{})
			cache.mu.Unlock()
			break
		}
		cache.mu.Unlock()
		select {
		case <-wait:
		case <-ctx.Done():
			return frameIndex{}, ctx.Err()
		}
	}
	index, err := scanFrames(ctx, f, stat)
	cache.mu.Lock()
	if err == nil {
		cache.file, cache.frameIndex = stat, index
	}
	close(cache.building)
	cache.building = nil
	cache.mu.Unlock()
	return index, err
}

// Reserve four bytes per position and, for global sorts, two int64 keys
// per candidate. Three maximum-sized ordered scans can coexist. Completion
// drops the keys immediately, without needing another cache lock.
const (
	historyScanLimit  = 6
	historyCacheBytes = 3 * maxFrames * (4 + 16)
)

type historyScan struct {
	key, id  string
	reserved int
	expires  time.Time

	mu sync.Mutex
	scanProgress
}

// Positions in the immutable frame index, without payloads or query text.
type scanProgress struct {
	hits                                          []uint32
	scanned, unreadable, unknownFailures, partial int
	keys                                          []query.Key
}

// A new scan of the same query gets a different id. A cursor referring
// to an evicted scan cannot silently start over, even at offset zero.
func (s *recordIndexCache) historyScan(key string, count int, resume, ordered bool) *historyScan {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	s.scans = slices.DeleteFunc(s.scans, func(p *historyScan) bool { return !now.Before(p.expires) })
	var scan *historyScan
	for i, p := range s.scans {
		if p.key == key {
			scan = p
			s.scans = slices.Delete(s.scans, i, i+1)
			break
		}
	}
	if scan == nil {
		if resume {
			return nil
		}
		reserved := count * 4
		if ordered {
			reserved += count * 16
		}
		total := reserved
		for _, p := range s.scans {
			total += p.reserved
		}
		for len(s.scans) >= historyScanLimit || total > historyCacheBytes {
			total -= s.scans[0].reserved
			s.scans = slices.Delete(s.scans, 0, 1)
		}
		scan = &historyScan{key: key, id: uid(), reserved: reserved}
		scan.hits = make([]uint32, 0, count)
	}
	scan.expires = now.Add(cursorTTL)
	s.scans = append(s.scans, scan)
	return scan
}
