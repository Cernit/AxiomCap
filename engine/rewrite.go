package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"

	"golang.org/x/net/http/httpguts"
)

// The form only generates source. Preview, validation and execution all use
// the regular Script API. Never splice form text into executable expressions.
type rewrite struct {
	Kind, Key, Value string
	Index            int
}

func jsLiteral(v any) string {
	data, _ := json.Marshal(v) // strings or paths of strings and integers
	return string(data)
}

func generateScript(stage string, changes []rewrite) (string, error) {
	if stage != "request" && stage != "response" || len(changes) == 0 {
		return "", errors.New("请选择改包阶段并添加修改项")
	}
	var source strings.Builder
	helpers := map[string]bool{}
	for i, change := range changes {
		line, err := change.statement(stage)
		if err != nil {
			return "", fmt.Errorf("第 %d 项 · %w", i+1, err)
		}
		if !helpers[change.Kind] {
			switch change.Kind {
			case "json":
				source.WriteString(setJSON)
			case "query":
				source.WriteString(setQuery)
			case "headerLine":
				source.WriteString(replaceHeader)
			}
			helpers[change.Kind] = true
		}
		source.WriteString(line + "\n")
		if source.Len() > scriptSourceLimit {
			return "", errors.New("生成的脚本超过 32 KiB，请缩短修改内容")
		}
	}
	return source.String(), nil
}

func (c rewrite) statement(stage string) (string, error) {
	key, value := c.Key, c.Value
	if strings.ContainsRune(value, 0) || strings.ContainsRune(key, 0) {
		return "", errors.New("输入不能包含空字节")
	}
	switch c.Kind {
	case "replace":
		if key == "" {
			return "", errors.New("请填写要查找的正文")
		}
		// A callback keeps $&, $1, etc. literal in the replacement.
		return fmt.Sprintf("if (%[1]s.body !== null) %[1]s.body = %[1]s.body.replaceAll(%[2]s, () => %[3]s);",
			stage, jsLiteral(key), jsLiteral(value)), nil
	case "body":
		return fmt.Sprintf("if (%s.body !== null) %s.body = %s;", stage, stage, jsLiteral(value)), nil
	case "json":
		path, err := rewritePath(strings.TrimSpace(key))
		if err != nil {
			return "", err
		}
		if !json.Valid([]byte(value)) {
			return "", errors.New("请填写有效的 JSON 值，文字需加双引号")
		}
		return fmt.Sprintf("setJSON(%s, %s, %s);", stage, jsLiteral(path), jsLiteral(value)), nil
	case "header", "removeHeader", "headerLine":
		key = strings.TrimSpace(key)
		if !httpguts.ValidHeaderFieldName(key) || privateScriptHeader(key) {
			return "", errors.New("头部名称无效或受保护")
		}
		field := stage + ".headers[" + jsLiteral(strings.ToLower(key)) + "]"
		if c.Kind == "removeHeader" {
			return "delete " + field + ";", nil
		}
		if !httpguts.ValidHeaderFieldValue(value) {
			return "", errors.New("头部值不能包含换行或控制字符")
		}
		if c.Kind == "headerLine" {
			// The script API exposes a single value as a string, repeated
			// values as an array. Never add a missing occurrence.
			if c.Index < 0 || c.Index > bodyLimit {
				return "", errors.New("头部序号无效")
			}
			return fmt.Sprintf("replaceHeader(%s.headers, %s, %d, %s);",
				stage, jsLiteral(strings.ToLower(key)), c.Index, jsLiteral(value)), nil
		}
		return field + " = " + jsLiteral(value) + ";", nil
	case "status":
		if stage != "response" {
			break
		}
		code, err := strconv.Atoi(strings.TrimSpace(value))
		if err != nil || code < 200 || code > 599 {
			return "", errors.New("状态码应为 200 到 599")
		}
		return fmt.Sprintf("response.status = %d;", code), nil
	case "query":
		if stage != "request" {
			break
		}
		if key == "" {
			return "", errors.New("请填写查询参数名")
		}
		return fmt.Sprintf("setQuery(%s, %s);", jsLiteral(key), jsLiteral(value)), nil
	case "path":
		if stage != "request" {
			break
		}
		u, err := url.ParseRequestURI(value)
		if err != nil || !strings.HasPrefix(value, "/") || u.EscapedPath() != value {
			return "", errors.New("请填写以 / 开头的编码路径，不含查询参数")
		}
		return `request.url = request.url.replace(/^(https?:\/\/[^/?]+)[^?]*/, (_, origin) => origin + ` + jsLiteral(value) + ");", nil
	case "method":
		if stage != "request" {
			break
		}
		method := strings.ToUpper(strings.TrimSpace(value))
		if len(method) > 32 || !httpguts.ValidHeaderFieldName(method) || method == "CONNECT" || method == "HEAD" {
			return "", errors.New("请检查 HTTP 方法，不支持 CONNECT 或切换 HEAD")
		}
		return "request.method = " + jsLiteral(method) + ";", nil
	}
	return "", errors.New("请重新选择适用于当前阶段的修改方式")
}

const replaceHeader = `function replaceHeader(headers, key, index, value) {
  const current = headers[key];
  if (Array.isArray(current)) {
    if (index < current.length) current[index] = value;
  } else if (index === 0 && typeof current === "string") {
    headers[key] = value;
  }
}
`

// Use the same paths as the field comparison view, including quoted keys
// containing dots. Keep array indices distinct from object names.
var pathPart = regexp.MustCompile(`^(\.?[\p{L}\p{N}_-]+|\[(0|[1-9][0-9]*|"(?:[^"\\]|\\.)*")\])`)

func rewritePath(s string) ([]any, error) {
	invalid := errors.New("请填写 JSON 字段路径，如 items[1].stock")
	var path []any
	for s != "" {
		part := pathPart.FindString(s)
		if part == "" || len(path) >= 64 {
			return nil, invalid
		}
		s = s[len(part):]
		switch {
		case part[0] != '[':
			if (part[0] == '.') != (len(path) > 0) {
				return nil, invalid
			}
			path = append(path, strings.TrimPrefix(part, "."))
		case part[1] == '"':
			var key string
			if json.Unmarshal([]byte(part[1:len(part)-1]), &key) != nil {
				return nil, invalid
			}
			path = append(path, key)
		default:
			index, err := strconv.ParseUint(part[1:len(part)-1], 10, 32)
			if err != nil {
				return nil, invalid
			}
			path = append(path, index)
		}
	}
	if len(path) == 0 {
		return nil, invalid
	}
	return path, nil
}

// Preserve number tokens (including large integer IDs) when reserializing.
// Only descend through existing, own JSON keys, never prototype properties.
const setJSON = `function setJSON(message, path, text) {
  if (message.body === null) return;
  const parse = s => JSON.parse(s, (_, v, ctx) =>
    typeof v === "number" ? JSON.rawJSON(ctx.source) : v);
  let root;
  try { root = parse(message.body); }
  catch (e) {
    if (e instanceof SyntaxError) throw Error("正文不是有效的 JSON，已保留原报文");
    throw e;
  }
  let node = root;
  for (const [i, key] of path.entries()) {
    if (!node || typeof node !== "object" || JSON.isRawJSON(node) ||
        Array.isArray(node) !== (typeof key === "number") ||
        !Object.hasOwn(node, key)) return;
    if (i === path.length - 1) {
      const value = parse(text);
      if (JSON.stringify(node[key]) === JSON.stringify(value)) return;
      node[key] = value;
      message.body = JSON.stringify(root);
    } else node = node[key];
  }
}
`

const setQuery = `function setQuery(name, value) {
  const url = request.url;
  const i = url.indexOf("?");
  const base = i < 0 ? url : url.slice(0, i);
  const parts = i < 0 || i === url.length - 1 ? [] : url.slice(i + 1).split("&");
  let found = false;
  const encoded = encodeURIComponent(value);
  for (const [n, part] of parts.entries()) {
    const key = part.split("=", 1)[0];
    try { if (decodeURIComponent(key) !== name) continue; }
    catch { continue; }
    parts[n] = key + "=" + encoded;
    found = true;
  }
  if (!found) parts.push(encodeURIComponent(name) + "=" + encoded);
  request.url = base + "?" + parts.join("&");
}
`
