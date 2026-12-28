package main

import (
	"encoding/binary"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/packets"
)

func TestPacketScope(t *testing.T) {
	o := diskTestOptions(t)
	o.Packets = true
	for _, c := range []Config{
		{Mode: "debug", Backend: "vpn"},
		{Mode: "debug", Backend: "vpn", Apps: &captureApps{Mode: "include", Packages: []string{"dev.netlab"}}},
		{Mode: "debug", Backend: "ecapture", Target: "dev.netlab"},
		{Mode: "debug", Backend: "tproxy"},
		{Mode: "debug", Backend: "tproxy", Apps: &captureApps{Mode: "exclude", Packages: []string{"dev.netlab"}}},
		{Mode: "guard", Backend: "vpn", Target: "dev.netlab"},
	} {
		c.Recording = o
		if err := c.validateCapture(); err == nil {
			t.Fatal(c)
		}
	}
	e := newEngine()
	c := Config{Mode: "debug", Backend: "tproxy", Target: "dev.netlab", Recording: o}
	if err := c.validateCapture(); err != nil {
		t.Fatal(err)
	}
	guard := e.switchMode(Config{Mode: "guard", Backend: "tproxy"})
	if _, err := e.execute(command{Op: "switch", Config: c}, nil); err == nil || guard.Err() != nil || e.lastRecorder != nil {
		t.Fatal("missing Root TUN must fail before switching", err)
	}
	o.Packets = false
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: "dev.netlab", Recording: o})
	if e.lastRecorder.tap != nil || stopDisk(t, e).Packets != nil {
		t.Fatal("must default to off")
	}
}

func TestPacketSession(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	o.Packets = true
	c := Config{Mode: "debug", Backend: "vpn", Target: "dev.netlab", Recording: o}
	if err := c.validateCapture(); err != nil {
		t.Fatal(err)
	}
	e.switchMode(c)
	tap := e.lastRecorder.tap
	active, err := e.localReader(o.Dir).listSessions(t.Context(), pageRequest{})
	if err != nil || len(active.Items) != 1 || !active.Items[0].Packets || active.Items[0].PacketTotals != nil {
		t.Fatal(active, err)
	}
	b := make([]byte, 32)
	b[0], b[9], b[12], b[16] = 0x45, 17, 10, 1
	binary.BigEndian.PutUint16(b[2:], 32)
	binary.BigEndian.PutUint16(b[24:], 12)
	tap.Record(b, true)
	setPause(t, e, true)
	tap.Record(b, true)
	setPause(t, e, false)
	tap.Record(b, true)
	m := stopDisk(t, e)
	tap.Record(b, true)
	if m.Count != 0 || m.Packets == nil || m.Packets.Count != 2 || m.Packets.Flows != 1 || len(e.rows) != 0 {
		t.Fatal(m)
	}
	e = newEngine()
	sealed, err := e.localReader(o.Dir).listSessions(t.Context(), pageRequest{})
	if err != nil || len(sealed.Items) != 1 || !sealed.Items[0].Packets || sealed.Items[0].PacketTotals == nil ||
		*sealed.Items[0].PacketTotals != (PacketTotals{PacketCount: 2, PacketFlows: 1}) || sealed.Items[0].HistoryStatus != "closed" {
		t.Fatal(sealed, err)
	}
	cmd := command{Op: "packetFlows", Session: m.ID, Path: o.Dir}
	list, err := e.execute(cmd, nil)
	if err != nil || list.(packets.Overview).Packets != 2 {
		t.Fatal(list, err)
	}
	cmd.ID, cmd.Op = "1", "packetPage"
	page, err := e.execute(cmd, nil)
	if err != nil || !page.(packets.Timeline).Items[0].Gap {
		t.Fatal(page, err)
	}
	cmd.Rev, cmd.Op = page.(packets.Timeline).Items[0].Position, "packetDetail"
	one, err := e.execute(cmd, nil)
	if err != nil || len(one.(packets.Timeline).Items[0].Raw) != 32 {
		t.Fatal(one, err)
	}
	for _, session := range []string{m.ID, "../invalid"} {
		f, err := os.CreateTemp(t.TempDir(), "export")
		if err != nil {
			t.Fatal(err)
		}
		fd, err := syscall.Dup(int(f.Fd()))
		if err != nil {
			t.Fatal(err)
		}
		cmd.Op, cmd.Session, cmd.FD = "packetExport", session, fd
		_, err = e.execute(cmd, nil)
		if (session == m.ID) != (err == nil) {
			t.Fatal(session, err)
		}
		if syscall.Close(fd) != syscall.EBADF {
			t.Fatal("detached descriptor not closed")
		}
		f.Close()
	}
	deleteRecording(t, e, o.Dir, m.ID)
	if _, err := os.Stat(filepath.Join(o.Dir, m.ID)); !os.IsNotExist(err) {
		t.Fatal(err)
	}
}

func TestPacketServerFirst(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	o.Packets = true
	c := Config{Mode: "debug", Backend: "vpn", Target: "dev.netlab", Recording: o}
	for _, port := range []int{-1, 53, 65536} {
		o.ServerFirstPort = port
		if c.validateCapture() == nil {
			t.Fatal("invalid port", port)
		}
	}
	o.ServerFirstPort = 17000
	if c.validateCapture() != nil {
		t.Fatal("valid port")
	}
	e.switchMode(c)
	defer stopDisk(t, e)
	cfg, _, _ := e.config()
	if !cfg.serverFirst(17000) || cfg.serverFirst(17001) || cfg.serverFirst(53) {
		t.Fatal("port hint not scoped")
	}
	c.Rules = []Rule{{Action: "block", Enabled: true, Host: "local.test"}}
	e.updateRules(c)
	updated, _, _ := e.config()
	if updated.serverFirst(17000) {
		t.Fatal("live controls must take precedence")
	}
	updated.Rules = nil
	updated.HTTPS = true
	if updated.serverFirst(17000) {
		t.Fatal("HTTPS must take precedence")
	}
	updated.HTTPS = false
	updated.Scripts = []Script{{Rule: Rule{Enabled: true}}}
	if updated.serverFirst(17000) {
		t.Fatal("script must take precedence")
	}
	updated.Scripts = nil
	updated.plugins = &pluginHost{network: &networkGrant{}}
	if updated.serverFirst(17000) {
		t.Fatal("simulation must take precedence")
	}
	updated.plugins = &pluginHost{list: []*installedPlugin{{saved: pluginSaved{Enabled: true}, pkg: &pluginPackage{Manifest: pluginManifest{
		Contributes: map[string][]contribution{"responders": {{}}},
	}}}}}
	if updated.serverFirst(17000) {
		t.Fatal("plugin must take precedence")
	}
}

func TestPacketQuotaReservesSummary(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	o.Packets = true
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: "dev.netlab", Recording: o})
	ip := make([]byte, 4096)
	ip[0], ip[9], ip[12], ip[16] = 0x45, 17, 10, 1
	binary.BigEndian.PutUint16(ip[2:], uint16(len(ip)))
	binary.BigEndian.PutUint16(ip[24:], uint16(len(ip)-20))
	tap := e.lastRecorder.tap
	const count = 4000
	for i := range count {
		tap.Record(ip, true)
		if i%100 == 99 {
			tap.Flush(false)
			deadline := time.Now().Add(2 * time.Second)
			for tap.Pending() {
				if time.Now().After(deadline) {
					t.Fatal("packet worker stalled")
				}
				time.Sleep(time.Millisecond)
			}
		}
	}
	x := e.record(flow{App: "dev.netlab", Protocol: "UDP"}, e.session)
	x.State = "数据报"
	e.put(x)
	m := stopDisk(t, e)
	if m.Count != 1 || m.Packets.StorageDrops == 0 || m.Packets.StorageDrops+m.Packets.Count != count ||
		m.Packets.QueueDrops != 0 || m.Bytes > m.Limit || m.Bytes < m.Limit-maxFrame-8192 {
		t.Fatal(m, *m.Packets)
	}
	total := int64(0)
	for _, name := range []string{"traffic", packets.DataName, packets.IndexName} {
		fi, err := os.Stat(filepath.Join(o.Dir, m.ID, name))
		if err != nil {
			t.Fatal(err)
		}
		total += fi.Size()
	}
	if m.Bytes != total {
		t.Fatal(m.Bytes, total)
	}
}
