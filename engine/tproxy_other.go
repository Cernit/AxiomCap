//go:build !linux

package main

import (
	"context"
	"errors"
	"net"
)

func socketOriginalDst(*net.TCPConn) (net.IP, int, error) {
	return nil, 0, errors.New("当前平台不支持透明代理原始目标查询")
}

func (e *Engine) listenRelay(context.Context, ownerLookup, *axiomCapCA) string { return "" }
