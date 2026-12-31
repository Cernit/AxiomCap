package main

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"dev.axiomcap/remote"
	"github.com/gofrs/flock"
)

type device struct {
	ID      string `json:"id"`
	Address string `json:"address"`
}

type devices struct {
	Active string   `json:"active,omitempty"`
	Phones []device `json:"phones"`
}

func (s *devices) find(id string) (device, error) {
	if id == "" {
		id = s.Active
	}
	if id == "" && len(s.Phones) == 1 {
		return s.Phones[0], nil
	}
	if id == "" && len(s.Phones) > 1 {
		return device{}, errors.New("请用 devices 查看手机，再指定设备 ID")
	}
	var selected device
	for _, dev := range s.Phones {
		if len(id) >= 8 && strings.HasPrefix(dev.ID, id) {
			if selected.ID != "" {
				return device{}, errors.New("设备 ID 不唯一")
			}
			selected = dev
		}
	}
	if selected.ID == "" {
		return device{}, errPair
	}
	return selected, nil
}

// The desktop profile keeps the signing key separate from devices.json.
type desktop struct {
	dir      string
	mu       sync.Mutex
	cert     tls.Certificate
	current  device
	cached   *endpoint
	discover func(context.Context, func(string) bool)
}

func openDesktop() (*desktop, error) {
	// An isolated integration run can use its own profile without changing HOME.
	env := "AXIOMCAP_MCP_HOME"
	if _, set := os.LookupEnv(env); !set {
		env = "AXIOM_MCP_HOME" // Retain profiles configured before the executable was renamed.
	}
	dir := os.Getenv(env)
	if dir == "" {
		config, err := os.UserConfigDir()
		if err != nil {
			return nil, err
		}
		dir = filepath.Join(config, "AxiomCap")
	} else if !filepath.IsAbs(dir) {
		return nil, errors.New(env + " 需要使用绝对路径")
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	return &desktop{dir: dir, discover: browse}, nil
}

func (d *desktop) load() (devices, error) {
	var s devices
	raw, err := os.ReadFile(filepath.Join(d.dir, "devices.json"))
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil || json.Unmarshal(raw, &s) != nil {
		return devices{}, errors.New("无法读取设备列表")
	}
	for _, dev := range s.Phones {
		addr, err := endpointAddress(dev.Address)
		if err != nil || addr != dev.Address || !remote.ValidID(dev.ID) {
			return devices{}, errIdentity
		}
	}
	return s, nil
}

func (d *desktop) locked(run func() error) error {
	lock := flock.New(filepath.Join(d.dir, ".lock"))
	if err := lock.Lock(); err != nil {
		return err
	}
	defer lock.Close()
	return run()
}

func (d *desktop) update(fn func(*devices) error) error {
	return d.locked(func() error {
		s, err := d.load()
		if err != nil {
			return err
		}
		if err = fn(&s); err != nil {
			return err
		}
		data, err := json.MarshalIndent(s, "", "  ")
		if err != nil {
			return err
		}
		return remote.Save(filepath.Join(d.dir, "devices.json"), data)
	})
}

func (d *desktop) selected(bound string) (device, error) {
	state, err := d.load()
	if err != nil {
		return device{}, err
	}
	if state.Active == "" {
		return device{}, errPair
	}
	if bound != "" && bound != state.Active {
		return device{}, errIdentity
	}
	return state.find(state.Active)
}

func (d *desktop) identity(allowCreate bool) (tls.Certificate, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.cert.Leaf != nil && time.Until(d.cert.Leaf.NotAfter) > time.Hour {
		return d.cert, nil
	}
	err := d.locked(func() error {
		path := filepath.Join(d.dir, "identity")
		label, err := os.ReadFile(path)
		newLabel := errors.Is(err, os.ErrNotExist)
		if newLabel {
			if !allowCreate {
				return errPair
			}
			label = []byte(rand.Text())
		} else if err != nil || len(label) < 26 || len(label) > 64 || strings.Trim(string(label), "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567") != "" {
			return errors.New("电脑密钥标识无效")
		}
		key, err := fileKey(d.dir, string(label), allowCreate)
		if err != nil {
			return err
		}
		cert, err := remote.Certificate(key, x509.ExtKeyUsageClientAuth)
		if err != nil {
			return err
		}
		if newLabel {
			if err = remote.Save(path, label); err != nil {
				return err
			}
		}
		if d.cached != nil {
			d.cached.client.CloseIdleConnections()
			d.cached = nil
		}
		d.cert = cert
		return nil
	})
	return d.cert, err
}

func (d *desktop) endpoint(dev device) (*endpoint, error) {
	cert, err := d.identity(false)
	if err != nil {
		return nil, err
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.cached == nil || dev != d.current {
		if d.cached != nil {
			d.cached.client.CloseIdleConnections()
		}
		d.current, d.cached = dev, target(dev.Address, dev.ID, cert)
	}
	return d.cached, nil
}

func (d *desktop) rediscover(ctx context.Context, dev device) (device, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	found := device{}
	d.discover(ctx, func(address string) bool {
		if ctx.Err() != nil {
			return true
		}
		// Android can reopen the listener on the same IP and port after
		// a link change. Verify that announcement just like a new address.
		candidate := device{ID: dev.ID, Address: address}
		e, err := d.endpoint(candidate)
		if err != nil {
			return false
		}
		probe, cancel := context.WithTimeout(ctx, 1200*time.Millisecond)
		defer cancel()
		if err = checkPhone(probe, e); err != nil {
			return false
		}
		found = candidate
		return true
	})
	if found.ID == "" {
		return device{}, unavailable
	}
	if found == dev {
		return found, nil
	}
	err := d.update(func(s *devices) error {
		for i, p := range s.Phones {
			if p == dev {
				s.Phones[i] = found
				return nil
			}
			if p.ID == dev.ID {
				found = p
				return nil
			}
		}
		return errPair
	})
	return found, err
}

func checkPhone(ctx context.Context, e *endpoint) error {
	p := phone{request: e.request}
	return p.post(ctx, "capabilities", struct{}{}, &struct{}{})
}

// Probe only the displayed addresses. Discovery can update the device store.
func (d *desktop) deviceStatuses(ctx context.Context, phones []device) []string {
	// Load the shared file key only after a phone passes its pin check.
	// Missing keys must never trigger key creation or a pairing request here.
	identity := sync.OnceValues(func() (*tls.Certificate, error) {
		cert, err := d.identity(false)
		if err == errPair {
			return nil, errPair
		}
		if err != nil {
			return nil, errLocalKey
		}
		return &cert, nil
	})

	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	status := make([]string, len(phones))
	var wg sync.WaitGroup
	for i, dev := range phones {
		wg.Go(func() {
			e := newEndpoint(dev.Address, dev.ID, &tls.Config{
				GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
					return identity()
				},
			})
			defer e.client.CloseIdleConnections()
			status[i] = deviceStatus(ctx, e)
		})
	}
	wg.Wait()
	return status
}

func deviceStatus(ctx context.Context, e *endpoint) string {
	err := checkPhone(ctx, e)
	if errors.Is(err, unavailable) {
		failure, ok := errors.AsType[*transportFailure](err)
		if ctx.Err() == context.DeadlineExceeded || ok && failure.timeout {
			return "检测超时"
		}
		return "无法连接此地址"
	}
	switch err {
	case nil:
		return "可连接"
	case errUnauthorized:
		return "未授权，请重新配对"
	case errVersion:
		return "手机 API 版本不兼容，请更新手机和电脑程序"
	case errNeedsDevice:
		return "等待手机确认配对"
	case errIdentity:
		return "手机身份不匹配"
	case errPair:
		return "在线（请运行 axiomcap-mcp connect 手机IP 重新配对）"
	case errLocalKey:
		return "未检测（本机密钥不可用）"
	default:
		return "检测失败"
	}
}

// Resolve a known phone before an explicit connect or forget. Never switch
// the active device, start a new pairing or retry an unpair in discovery.
func (d *desktop) resolve(ctx context.Context, dev device) (device, error) {
	e, err := d.endpoint(dev)
	if err != nil {
		return device{}, err
	}
	if err = checkPhone(ctx, e); err == nil {
		return dev, nil
	}
	if (errors.Is(err, unavailable) || err == errIdentity) && ctx.Err() == nil && !strings.HasPrefix(dev.Address, "127.") {
		if moved, findErr := d.rediscover(ctx, dev); findErr == nil {
			return moved, nil
		}
	}
	return device{}, err
}

func (d *desktop) connect(ctx context.Context, address string, progress io.Writer) (device, error) {
	s, err := d.load()
	if err != nil {
		return device{}, err
	}
	var dev device
	if address == "" || !strings.Contains(address, ".") {
		dev, err = s.find(address)
		if err != nil {
			return device{}, err
		}
		dev, err = d.resolve(ctx, dev)
		if err != nil {
			return device{}, err
		}
	} else {
		addr, err := endpointAddress(address)
		if err != nil {
			return device{}, err
		}
		dev, err = d.pair(ctx, addr, s, progress)
		if err != nil {
			return device{}, err
		}
	}
	err = d.update(func(s *devices) error {
		s.Active = dev.ID
		for i, p := range s.Phones {
			if p.ID == dev.ID {
				s.Phones[i] = dev
				return nil
			}
		}
		s.Phones = append(s.Phones, dev)
		return nil
	})
	return dev, err
}

func (d *desktop) pair(ctx context.Context, addr string, known devices, progress io.Writer) (device, error) {
	cert, err := d.identity(true)
	if err != nil {
		return device{}, err
	}
	pc := remote.ID(cert.Leaf)
	name, _ := os.Hostname()
	if len(name) > 96 || strings.TrimSpace(name) == "" {
		name = "AxiomCap PC"
	}
	// Only the first pairing message can go to an unrecognized key.
	// Never use this transport for an operation or any web content.
	first := target(addr, "", cert)
	defer first.client.CloseIdleConnections()
	nonce := remote.Nonce()
	begin, _ := json.Marshal(remote.PairRequest{Name: name, Commitment: remote.Commit(pc, nonce)})
	resp, err := first.request(ctx, http.MethodPost, "/v1/pair", begin)
	if err != nil {
		return device{}, err
	}
	var offer remote.PairResponse
	if err = decode(resp, "pair", &offer); err != nil {
		return device{}, err
	}
	dev := device{ID: remote.ID(resp.TLS.PeerCertificates[0]), Address: addr}
	e, err := d.endpoint(dev)
	if err != nil {
		return device{}, err
	}
	if offer.Paired {
		if _, err := known.find(dev.ID); err != nil {
			return device{}, errors.New("本机未保存该手机身份，请先在手机解除旧配对")
		}
		return dev, checkPhone(ctx, e)
	}
	if len(offer.Nonce) != 32 || len(offer.Request) != 24 {
		return device{}, unavailable
	}
	binding, err := remote.Binding(resp.TLS)
	if err != nil {
		return device{}, errIdentity
	}
	code := remote.Code(binding, pc, dev.ID, nonce, offer.Nonce)
	finish, _ := json.Marshal(remote.PairRequest{Request: offer.Request, Nonce: nonce})
	resp, err = e.request(ctx, http.MethodPost, "/v1/pair", finish)
	if err != nil {
		return device{}, err
	}
	var pending remote.PairResponse
	if err = decode(resp, "pair", &pending); err != nil {
		return device{}, err
	}
	if pending.Request != offer.Request || pending.ExpiresMs == 0 || pending.Paired {
		return device{}, unavailable
	}
	fmt.Fprintf(progress, "配对码  %s %s\n请在手机倒计时结束前核对数字，确认一致后点「确认配对」。\n", code[:3], code[3:])
	wait, cancel := context.WithTimeout(ctx, remote.PairLifetime)
	defer cancel()
	for {
		select {
		case <-wait.Done():
			if ctx.Err() != nil {
				return device{}, ctx.Err()
			}
			return device{}, errors.New("pairing_expired")
		case <-time.After(700 * time.Millisecond):
		}
		err = checkPhone(wait, e)
		if err == nil {
			return dev, nil
		}
		if err == errUnauthorized {
			return device{}, errors.New("手机已拒绝配对或请求已过期")
		}
		if err != errNeedsDevice {
			return device{}, err
		}
	}
}

func (d *desktop) forget(ctx context.Context, id string, localOnly bool) error {
	s, err := d.load()
	if err != nil {
		return err
	}
	dev, err := s.find(id)
	if err != nil {
		return err
	}
	if localOnly {
		return d.removeDevice(dev.ID)
	}
	current, err := d.resolve(ctx, dev)
	if err == nil {
		e, keyErr := d.endpoint(current)
		if keyErr != nil {
			return keyErr
		}
		var resp *http.Response
		resp, err = e.request(ctx, http.MethodPost, "/v1/unpair", []byte("{}"))
		if err == nil {
			err = decode(resp, "unpair", &struct{}{})
		}
	}
	if errors.Is(err, unavailable) || err == errIdentity {
		return fmt.Errorf("未能连接到原手机，请核对地址或在手机上解除配对。仅清理本机记录可用 axiomcap-mcp forget --local %s", dev.ID[:12])
	}
	// An authenticated 401 means the phone already removed this PC.
	if err != nil && err != errUnauthorized {
		return err
	}
	return d.removeDevice(dev.ID)
}

func (d *desktop) removeDevice(id string) error {
	return d.update(func(s *devices) error {
		if s.Active == id {
			s.Active = ""
		}
		s.Phones = slices.DeleteFunc(s.Phones, func(item device) bool { return item.ID == id })
		return nil
	})
}
