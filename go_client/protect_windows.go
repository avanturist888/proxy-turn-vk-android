//go:build windows

package main

import (
	"context"
	"errors"
	"os"
)

// Клиент работает только на Android; на Windows собирается ради тестов.

func protectTransportFD(name string, fd int) error {
	return errors.New("Android socket protection is unavailable on Windows")
}

func setReuseAddr(uintptr) error { return nil }

func recvTunFD(context.Context, string) (*os.File, error) {
	return nil, errors.New("передача TUN доступна только на Android")
}
