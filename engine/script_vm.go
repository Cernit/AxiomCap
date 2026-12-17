package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"runtime"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	quickjs "github.com/buke/quickjs-go"
)

//go:embed script.js
var scriptDriver string

const (
	scriptSourceLimit = 32 << 10
	scriptTimeout     = 150 * time.Millisecond
)

// Bound decompression and native heaps across HTTP streams and previews.
var scriptSlots = make(chan struct{}, 3)

var (
	errScriptBusy    = errors.New("脚本引擎繁忙")
	errScriptTimeout = errors.New("脚本执行超时（150 ms）")
	errScriptVM      = errors.New("脚本运行失败或资源不足")
)

type scriptInput struct {
	Request  scriptMessage     `json:"request"`
	Response *scriptMessage    `json:"response"`
	Context  map[string]string `json:"context"`
	Preview  bool              `json:"preview"`
}

type scriptOutput struct {
	Message scriptMessage
	Log     string
}

func reserveScript(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	// Allow short bursts of multiplexed requests without making a busy
	// proxy serialize every stream behind a slow script.
	select {
	case scriptSlots <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(20 * time.Millisecond):
		return errScriptBusy
	}
}

func scriptError(err error, source string) error {
	var ex *quickjs.Error
	if errors.As(err, &ex) {
		if ex.Uncatchable && ex.Message == "out of memory" {
			return errors.New("脚本超过 8 MiB 内存限额")
		}
		if _, frame, ok := strings.Cut(ex.Stack, "<input>:"); ok {
			num, _, _ := strings.Cut(frame, ":")
			// QuickJS adds two lines to Function bodies. The driver adds
			// one strict-mode directive. EOF errors point at the closing brace.
			if n, _ := strconv.Atoi(num); n > 3 {
				line := min(n-3, strings.Count(source, "\n")+1)
				return fmt.Errorf("第 %d 行 · %.200s", line, err.Error())
			}
		}
	}
	return fmt.Errorf("%.200s", err.Error())
}

// A fresh bare context has no std/os modules, file loader, timers or host
// callbacks. The only data crossing the boundary is source and bounded JSON.
func evalScript(ctx context.Context, source string, input *scriptInput) (out scriptOutput, err error) {
	if !utf8.ValidString(source) || strings.ContainsRune(source, 0) {
		return out, errors.New("请选择 UTF-8 文本脚本")
	}
	if strings.TrimSpace(source) == "" || len(source) > scriptSourceLimit {
		return out, errors.New("脚本不能为空或超过 32 KiB")
	}
	data, err := json.Marshal(input)
	if err != nil {
		return out, errors.New("脚本输入无法编码")
	}
	raw, err := evalJS(ctx, scriptDriver, source, data, input == nil || input.Preview)
	if err != nil {
		return out, err
	}
	if json.Unmarshal(raw, &out) != nil {
		return scriptOutput{}, errScriptVM
	}
	return out, nil
}

// Both drivers run in a fresh, bounded VM. A driver is always compiled into
// the app. Neither a package nor captured data can supply the host driver.
func evalJS(ctx context.Context, driverText, source string, data []byte, disclose bool) ([]byte, error) {
	if len(data) > 1<<20 {
		return nil, errors.New("脚本输入过大")
	}
	ctx, cancel := context.WithTimeout(ctx, scriptTimeout)
	defer cancel()

	// QuickJS records the native stack boundary at runtime creation.
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	vm := quickjs.NewRuntime(
		quickjs.WithMemoryLimit(8<<20), quickjs.WithMaxStackSize(256<<10),
		quickjs.WithCanBlock(false), quickjs.WithModuleImport(false),
	)
	defer vm.Close()
	vm.SetInterruptHandler(func() int {
		if ctx.Err() != nil {
			return 1
		}
		return 0
	})
	js := vm.NewBareContext()
	if js == nil {
		return nil, errScriptVM
	}
	defer js.Close()
	driver := js.Eval(driverText, quickjs.EvalFileName("axiom.js"))
	defer driver.Free()
	code := js.NewString(source)
	defer code.Free()
	arg := js.ParseJSON(string(data))
	defer arg.Free()
	if !driver.IsFunction() || code.IsException() || arg.IsException() {
		return nil, errScriptVM
	}
	result := driver.Execute(js.Globals(), code, arg)
	defer result.Free()
	if ctx.Err() != nil {
		return nil, errScriptTimeout
	}
	if result.IsException() {
		// Exception content may include captured data. Only disclose it to the
		// local editor, never to exchange summaries, archives or system logs.
		if disclose {
			if ex := js.Exception(); ex != nil {
				return nil, scriptError(ex, source)
			}
		}
		return nil, errScriptVM
	}
	if !result.IsString() {
		return nil, errScriptVM
	}
	raw := result.ToString()
	if len(raw) > 1<<20 {
		return nil, errScriptVM
	}
	return []byte(raw), nil
}
