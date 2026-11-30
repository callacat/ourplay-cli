//go:build !windows

package main

// Android 壳适配：核心以 CGO_ENABLED=0 的纯 Go 解析器运行在 app 沙箱里，
// 而 Android 没有可读的 /etc/resolv.conf，纯 Go 解析器会退到 [::1]:53 并
// connection refused（真机 PHM110 实测 2026-11-30）。
//
// 壳通过 OURPLAY_DNS 注入一个可达的 DNS 服务器地址（如 223.5.5.5 或
// 223.5.5.5:53），这里只改 net.DefaultResolver 的拨号目标。
// 这是运行环境适配，不涉及 OurPlay 协议逻辑（协议实现全在 main.go，未改动）。

import (
	"context"
	"net"
	"os"
	"strings"
	"time"
)

func init() {
	dns := strings.TrimSpace(os.Getenv("OURPLAY_DNS"))
	if dns == "" {
		return
	}
	if !strings.Contains(dns, ":") {
		dns += ":53"
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			d := net.Dialer{Timeout: 5 * time.Second}
			return d.DialContext(ctx, "udp", dns)
		},
	}
}
