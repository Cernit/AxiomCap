package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"unicode/utf8"
)

func checkJSON(data []byte, maxItems int) error {
	return scanJSON(data, maxItems, false)
}

// encoding/json matches struct fields case-insensitively and accepts repeated
// keys. A request must have one unambiguous meaning before we bind it to a
// confirmation. Preserve case-sensitive keys and nulls in file formats.
func scanJSON(data []byte, maxItems int, request bool) error {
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
		if request && token == nil {
			return errors.New("请求字段不可为 null")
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
					if request {
						key = strings.ToLower(key)
					}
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
