package main

import (
	"archive/tar"
	"compress/gzip"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Pin both the official release asset and the one member that may be run.
// Never trust an executable, checksum or URL supplied by a subscription.
type observerPackage struct {
	Version, Arch, Digest string
	archiveDigest         string
}

func androidObserver(arch string) (observerPackage, error) {
	p := observerPackage{Version: "v2.12.0", Arch: arch}
	switch arch {
	case "arm64":
		p.archiveDigest = "eaac43dfead39423085946b4c29ee04937b577113eaaf034d0fd040a3fe0cf01"
		p.Digest = "664f46eb85ab08a13a03c851b7790874447847d61fcb2f13d23f33b74ce3d421"
	case "amd64":
		p.archiveDigest = "410c120ced7defcaa7d95a9967482b9c38178107420ede6cd56f5cafe78696cc"
		p.Digest = "00e2d816320e501f57100416886da0ea24ebebb0a808924e8c4fd2b2bc62c9ea"
	default:
		return observerPackage{}, errors.New("eCapture 仅支持 Android ARM64 和 x86_64")
	}
	return p, nil
}

func (p observerPackage) name() string {
	return "ecapture-" + p.Version + "-android-" + p.Arch
}

func (p observerPackage) install(dir, proxy string) error {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	if proxy != "" {
		transport.Proxy = http.ProxyURL(&url.URL{Scheme: "http", Host: proxy})
	}
	defer transport.CloseIdleConnections()
	client := http.Client{
		Transport: transport,
		Timeout:   2 * time.Minute,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			host := req.URL.Hostname()
			if len(via) > 5 || req.URL.Scheme != "https" ||
				(host != "github.com" && !strings.HasSuffix(host, ".githubusercontent.com")) {
				return errors.New("unexpected release redirect")
			}
			return nil
		},
	}
	assetURL := "https://github.com/gojue/ecapture/releases/download/" + p.Version + "/" + p.name() + ".tar.gz"
	resp, err := client.Get(assetURL)
	if err != nil {
		var dns *net.DNSError
		if errors.As(err, &dns) {
			return errors.New("无法解析下载地址，请检查网络或导入官方压缩包")
		}
		return errors.New("无法下载 eCapture，请检查网络和 GitHub 连接")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("eCapture 下载失败（HTTP %d）", resp.StatusCode)
	}
	return p.unpack(dir, resp.Body)
}

func (p observerPackage) unpack(dir string, src io.Reader) error {
	archive, err := os.CreateTemp(dir, ".download-*")
	if err != nil {
		return err
	}
	defer archive.Close()
	// The archive only needs an open descriptor, including on process death.
	if err = os.Remove(archive.Name()); err != nil {
		return err
	}
	h := sha256.New()
	const limit = 16 << 20
	n, err := io.Copy(io.MultiWriter(archive, h), io.LimitReader(src, limit+1))
	if err != nil || n > limit || fmt.Sprintf("%x", h.Sum(nil)) != p.archiveDigest {
		return errors.New("eCapture 下载不完整或压缩包校验失败，请重试")
	}
	if _, err = archive.Seek(0, io.SeekStart); err != nil {
		return err
	}
	gz, err := gzip.NewReader(archive)
	if err != nil {
		return err
	}
	defer gz.Close()
	tr := tar.NewReader(io.LimitReader(gz, 40<<20))
	for {
		header, err := tr.Next()
		if err != nil {
			return errors.New("eCapture 压缩包格式不符")
		}
		if header.Name == p.name()+"/ecapture" && header.Typeflag == tar.TypeReg {
			break
		}
	}
	// No archive-controlled paths, permissions or links. Replace only after
	// the complete executable has been verified and closed successfully.
	tmp, err := os.CreateTemp(dir, ".ecapture-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	h.Reset()
	_, err = io.Copy(io.MultiWriter(tmp, h), tr)
	closeErr := tmp.Close()
	if err != nil || closeErr != nil || fmt.Sprintf("%x", h.Sum(nil)) != p.Digest {
		return errors.New("eCapture 安装失败，请检查存储空间或重试")
	}
	return os.Rename(tmp.Name(), filepath.Join(dir, p.name()))
}
