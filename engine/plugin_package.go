package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"image/png"
	"io"
	"maps"
	"path"
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	maxPluginPackage = 256 << 10
	maxPlugins       = 16
)

var (
	pluginID      = regexp.MustCompile(`^[a-z][a-z0-9_-]*(\.[a-z][a-z0-9_-]*)+$`)
	pluginKey     = regexp.MustCompile(`^[a-zA-Z][a-zA-Z0-9_-]{0,47}$`)
	pluginVersion = regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$`)
	pluginPath    = regexp.MustCompile(`^[a-zA-Z0-9_./-]{1,120}$`)
	pluginDigest  = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

type pluginScope struct {
	App    string `json:"app,omitempty"`
	Host   string `json:"host,omitempty"`
	Method string `json:"method,omitempty"`
	Path   string `json:"path,omitempty"`
}

func (s pluginScope) rule(stage string) Rule {
	return Rule{Enabled: true, Action: stage, App: s.App, Host: s.Host, Method: s.Method, Path: s.Path}
}

func (s pluginScope) validate() error {
	if len(s.App) > 256 || len(s.Host) > 255 || len(s.Path) > 2048 ||
		!safeLabel(s.App, 256) || !safeLabel(s.Host, 255) {
		return errors.New("请检查插件匹配范围")
	}
	return checkScope(s.rule("request"))
}

// Only an earlier, unconditional select can drive visibility. Conditions
// never evaluate plugin code or change the values sent to the sandbox.
type fieldVisibility struct {
	Field  string   `json:"field"`
	Values []string `json:"values"`
}

type pluginField struct {
	VisibleWhen *fieldVisibility `json:"visibleWhen,omitempty"`
	ID          string           `json:"id"`
	Title       string           `json:"title"`
	Type        string           `json:"type"`
	Options     []string         `json:"options,omitempty"`
	Max         int32            `json:"max,omitempty"`
	Default     any              `json:"default"`
	Sample      string           `json:"sample,omitempty"`
}

type contribution struct {
	ID        string        `json:"id"`
	Title     string        `json:"title"`
	Fields    []pluginField `json:"fields,omitempty"`
	Extension string        `json:"extension,omitempty"`
	Issues    []issueSpec   `json:"issues,omitempty"`
}

type pluginManifest struct {
	ID          string                    `json:"id"`
	Name        string                    `json:"name"`
	Version     string                    `json:"version"`
	API         int                       `json:"apiVersion"`
	Author      string                    `json:"author"`
	Description string                    `json:"description"`
	Entry       string                    `json:"entry"`
	Permissions []string                  `json:"permissions"`
	Scope       pluginScope               `json:"scope"`
	Settings    []pluginField             `json:"settings"`
	Contributes map[string][]contribution `json:"contributes"`
}

type pluginPackage struct {
	Manifest pluginManifest
	Digest   string
	Files    map[string]string `json:"-"`
	Icon     []byte            `json:",omitempty"`
}

func (m pluginManifest) allows(p string) bool {
	return slices.Contains(m.Permissions, p)
}

func safeLabel(s string, maxLen int) bool {
	return utf8.RuneCountInString(s) <= maxLen && strings.TrimSpace(s) == s &&
		!strings.ContainsFunc(s, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) })
}

func (f pluginField) valid(value any) bool {
	switch f.Type {
	case "boolean":
		_, ok := value.(bool)
		return ok
	case "integer":
		n, ok := value.(float64)
		return ok && n >= 0 && n <= float64(f.Max) && n == float64(int32(n))
	case "text", "multiline":
		s, ok := value.(string)
		return ok && len(s) <= 4096 && !strings.ContainsRune(s, 0)
	case "select":
		s, ok := value.(string)
		return ok && slices.Contains(f.Options, s)
	}
	return false
}

func validateFields(fields []pluginField) error {
	if len(fields) > 16 {
		return errors.New("每组表单最多 16 项")
	}
	seen := map[string]bool{}
	for i := range fields {
		f := &fields[i]
		if !pluginKey.MatchString(f.ID) || f.ID == "constructor" || seen[f.ID] || f.Title == "" || !safeLabel(f.Title, 60) {
			return errors.New("表单字段名称或 ID 无效、重复")
		}
		seen[f.ID] = true
		if f.Type == "integer" && f.Max <= 0 || f.Type != "integer" && f.Max != 0 {
			return errors.New("仅整数字段可使用 max，且必须填写正整数上限")
		}
		if condition := f.VisibleWhen; condition != nil {
			n := slices.IndexFunc(fields[:i], func(prev pluginField) bool {
				return prev.ID == condition.Field && prev.Type == "select" && prev.VisibleWhen == nil
			})
			if n < 0 || len(condition.Values) == 0 || len(condition.Values) > 16 {
				return errors.New("显示条件必须引用前面的下拉列表并指定选项")
			}
			for j, v := range condition.Values {
				if !slices.Contains(fields[n].Options, v) || slices.Contains(condition.Values[:j], v) {
					return errors.New("显示条件包含未知或重复的选项")
				}
			}
		}
		if f.Sample != "" && (f.Type != "text" && f.Type != "multiline" ||
			!slices.Contains([]string{"response.status", "response.body", "response.headers"}, f.Sample)) {
			return errors.New("样本来源或字段类型无效")
		}
		if f.Type == "select" {
			if len(f.Options) == 0 || len(f.Options) > 16 {
				return errors.New("下拉列表须有 1 至 16 个选项")
			}
			for j, opt := range f.Options {
				if opt == "" || !safeLabel(opt, 60) || slices.Contains(f.Options[:j], opt) {
					return errors.New("选项为空、过长或重复")
				}
			}
			if f.Default == nil {
				f.Default = f.Options[0]
			}
		} else if f.Default == nil {
			switch f.Type {
			case "boolean":
				f.Default = false
			case "integer":
				f.Default = float64(0)
			default:
				f.Default = ""
			}
		}
		if !f.valid(f.Default) {
			return fmt.Errorf("表单字段 %s 类型或默认值无效", f.ID)
		}
	}
	return nil
}

func fieldValues(fields []pluginField, values map[string]any) (map[string]any, error) {
	result := map[string]any{}
	for _, f := range fields {
		v, ok := values[f.ID]
		if !ok {
			v = f.Default
		}
		if !f.valid(v) {
			if f.Type == "integer" {
				return nil, fmt.Errorf("%s 须为 0 至 %d 的整数", f.Title, f.Max)
			}
			return nil, fmt.Errorf("请检查 %s 的值（文本最多 4 KiB）", f.Title)
		}
		result[f.ID] = v
	}
	for k := range values {
		if _, ok := result[k]; !ok {
			return nil, errors.New("存在未声明的字段")
		}
	}
	return result, nil
}

func (m *pluginManifest) validate(files map[string]string) error {
	if m.API != 1 {
		return errors.New("仅支持 apiVersion 1 的插件")
	}
	if len(m.ID) > 96 || !pluginID.MatchString(m.ID) || len(m.Version) > 40 || !pluginVersion.MatchString(m.Version) ||
		m.Name == "" || !safeLabel(m.Name, 48) || !safeLabel(m.Author, 64) || !safeLabel(m.Description, 256) {
		return errors.New("插件 ID、版本、名称或介绍无效")
	}
	if m.Entry == "" {
		m.Entry = "main.js"
	}
	if !strings.HasSuffix(m.Entry, ".js") || files[m.Entry] == "" {
		return errors.New("找不到入口 JS 文件")
	}
	if err := m.Scope.validate(); err != nil {
		return err
	}
	if err := validateFields(m.Settings); err != nil {
		return err
	}
	for i, p := range m.Permissions {
		switch p {
		case "network.shape":
			if len(m.Permissions) != 1 || len(m.Contributes["networkProfiles"]) != 1 {
				return errors.New("network.shape 仅用于独立的网络模拟插件")
			}
		case "request.url.read", "request.headers.read", "response.headers.read", "request.body.read", "response.body.read",
			"request.write", "response.write", "session.read", "storage", "session.storage",
			"passive.run", "headers.metadata", "response.provide":
		default:
			return errors.New("包含未知权限")
		}
		if slices.Contains(m.Permissions[:i], p) {
			return errors.New("权限重复")
		}
	}
	count := 0
	for kind, items := range m.Contributes {
		switch kind {
		case "inspectors", "annotations", "decoders", "encoders", "tools":
		case "passive":
			if len(items) != 1 || !m.allows("passive.run") {
				return errors.New("自动检查需声明一个处理器与 passive.run 权限")
			}
			if err := validateIssues(items[0].Issues); err != nil {
				return err
			}
		case "responders":
			if len(items) != 1 || !m.allows("response.provide") {
				return errors.New("本地应答需声明一个处理器与 response.provide 权限")
			}
		case "networkProfiles":
			// The entire grant lasts one capture. Don't mix it with persistent hooks.
			if len(items) != 1 || len(m.Contributes) != 1 || !m.allows("network.shape") {
				return errors.New("网络模拟需独立声明一个处理器与 network.shape 权限")
			}
		case "analyzers", "exporters":
			if !m.allows("session.read") {
				return errors.New("会话分析与导出须声明 session.read")
			}
		case "request", "response":
			if len(items) != 1 || !m.allows(kind+".write") {
				return fmt.Errorf("每阶段只能声明一个处理器，且需 %s.write", kind)
			}
		default:
			return errors.New("包含未知的插件扩展类型")
		}
		seen := map[string]bool{}
		for i := range items {
			item := &items[i]
			if item.Issues != nil && kind != "passive" {
				return errors.New("只有自动检查可以声明 issues")
			}
			if item.Title == "" {
				item.Title = item.ID
			}
			if !pluginKey.MatchString(item.ID) || seen[item.ID] || !safeLabel(item.Title, 48) {
				return errors.New("扩展 ID 或名称无效、重复")
			}
			seen[item.ID] = true
			if len(item.Fields) > 0 && kind != "tools" && kind != "analyzers" && kind != "exporters" {
				return errors.New("此扩展不支持输入表单")
			}
			if err := validateFields(item.Fields); err != nil {
				return err
			}
			if kind == "exporters" {
				if item.Extension == "" {
					item.Extension = "txt"
				}
				if !slices.Contains([]string{"txt", "json", "csv", "md", "xml", "yaml"}, item.Extension) {
					return errors.New("不支持的导出格式")
				}
			}
			count++
		}
	}
	if count == 0 || count > 16 {
		return errors.New("插件须声明 1 至 16 个扩展")
	}
	return nil
}

// Reject ambiguous, recursive or trailing input before parsing any untrusted
// JSON that will cross JNI. Android's JSONObject parser is recursive.
func strictJSON(data []byte, target any) error {
	if err := checkJSON(data, 0); err != nil {
		return err
	}
	d := json.NewDecoder(bytes.NewReader(data))
	d.DisallowUnknownFields()
	return d.Decode(target)
}

// A byte limit alone does not bound the allocation for a decoded array of
// large structs filled with empty objects. Larger session files also bound
// each container and the total number of values before typed decoding.
func checkJSON(data []byte, maxItems int) error {
	if !utf8.Valid(data) {
		return errors.New("请使用 UTF-8 编码")
	}
	d := json.NewDecoder(bytes.NewReader(data))
	values := 0
	var scan func(int) error
	scan = func(depth int) error {
		values++
		if maxItems > 0 && values > 512<<10 {
			return errors.New("JSON 字段过多")
		}
		if depth > 32 {
			return errors.New("JSON 层级过深")
		}
		token, err := d.Token()
		if err != nil {
			return err
		}
		if token == json.Delim('{') || token == json.Delim('[') {
			keys := map[string]bool{}
			for i := 0; d.More(); i++ {
				if maxItems > 0 && i >= maxItems {
					return errors.New("JSON 列表或对象过大")
				}
				if token == json.Delim('{') {
					k, err := d.Token()
					if err != nil {
						return err
					}
					key, ok := k.(string)
					if !ok || keys[key] {
						return errors.New("JSON 键无效或重复")
					}
					keys[key] = true
				}
				if err := scan(depth + 1); err != nil {
					return err
				}
			}
			_, err = d.Token()
		}
		return err
	}
	if err := scan(0); err != nil {
		return err
	}
	if _, err := d.Token(); err != io.EOF {
		return errors.New("多余的 JSON 内容")
	}
	return nil
}

// Never extract an archive to disk. Both compressed and actual expanded
// bytes are bounded, including entries with false sizes or duplicate names.
func parsePlugin(data []byte) (*pluginPackage, error) {
	if len(data) == 0 || len(data) > maxPluginPackage {
		return nil, errors.New("插件包为空或超过 256 KiB")
	}
	z, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil || len(z.File) > 32 {
		return nil, errors.New("请选择有效的 .axplugin 压缩包（最多 32 项）")
	}
	p := &pluginPackage{Files: map[string]string{}, Digest: fmt.Sprintf("%x", sha256.Sum256(data))}
	left := maxPluginPackage
	seen := map[string]bool{}
	for _, f := range z.File {
		name := strings.TrimSuffix(f.Name, "/")
		if !pluginPath.MatchString(name) || path.Clean(name) != name || strings.HasPrefix(name, "/") ||
			strings.HasPrefix(name, ".") || strings.Contains(name, "/.") || seen[name] {
			return nil, errors.New("插件包内有无效或重复的路径")
		}
		seen[name] = true
		if f.FileInfo().IsDir() {
			continue
		}
		if !f.Mode().IsRegular() || f.Flags&1 != 0 || f.UncompressedSize64 > uint64(left) {
			return nil, errors.New("插件包含特殊文件、加密文件或解压后超过 256 KiB")
		}
		r, err := f.Open()
		if err != nil {
			return nil, errors.New("无法打开插件文件")
		}
		b, err := io.ReadAll(io.LimitReader(r, int64(left)+1))
		r.Close()
		left -= len(b)
		if err != nil || left < 0 {
			return nil, errors.New("插件文件校验失败或解压后超过 256 KiB")
		}
		if name == "icon.png" {
			cfg, err := png.DecodeConfig(bytes.NewReader(b))
			if err != nil || len(b) > 32<<10 || cfg.Width > 256 || cfg.Height > 256 {
				return nil, errors.New("图标须为 PNG，最多 256 × 256 像素、32 KiB")
			}
			if _, err = png.Decode(bytes.NewReader(b)); err != nil {
				return nil, errors.New("图标数据无效")
			}
			p.Icon = b
			continue
		}
		if name != "manifest.json" && name != "settings.json" && name != "README.md" && !strings.HasSuffix(name, ".js") {
			return nil, errors.New("插件包仅支持 JS、manifest.json、settings.json、README.md 和 icon.png")
		}
		if !utf8.Valid(b) || bytes.ContainsRune(b, 0) {
			return nil, errors.New("插件文件须为 UTF-8 文本")
		}
		p.Files[name] = string(b)
	}
	if err := strictJSON([]byte(p.Files["manifest.json"]), &p.Manifest); err != nil {
		return nil, errors.New("无法解析根目录的 manifest.json，请检查格式与字段")
	}
	if raw, ok := p.Files["settings.json"]; ok {
		if p.Manifest.Settings != nil || strictJSON([]byte(raw), &p.Manifest.Settings) != nil {
			return nil, errors.New("settings.json 无效或重复声明设置")
		}
	}
	if err := p.Manifest.validate(p.Files); err != nil {
		return nil, err
	}
	return p, nil
}

func (p *pluginPackage) sources() map[string]string {
	s := maps.Clone(p.Files)
	maps.DeleteFunc(s, func(name, _ string) bool { return !strings.HasSuffix(name, ".js") })
	return s
}
