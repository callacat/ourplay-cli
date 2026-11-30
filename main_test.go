package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

// 抓包实测向量：23:34:16 从 ourplay-gw 发往 zsApiServer 的真实请求参数。
// t 是请求侧的随机填充参数，服务端不校验其内容（实测 garbage 也返回 200），不是凭据。
const (
	vecN  = "118553151"
	vecTS = "1795966456"
	vecT  = "qNjo+7Nq9O5x5v/xZS1lYnJzVhndUEZZw9+BJZ0c9a10PddYHr0py/oRKgVyjmOPyi3h+6A1l4jtjUwKeDrF2OE8MefBhG89lBmCv//hjvVwlMfPWLr7wIcGg9uNiTIJ"
	vecS  = 3530228387
)

func TestDjb2MatchesCapture(t *testing.T) {
	got := signToken("1", vecN, "300", vecT, vecTS)
	if got != vecS {
		t.Fatalf("s=%d 期望 %d", got, vecS)
	}
}

func TestPreambleShape(t *testing.T) {
	tk := "t=AAAAAAAA"
	p := preamble("www.gstatic.com", 443, "com.proxima.dfm", "0123456789abcdef", tk)

	want := []byte{
		0xE3, 15,
	}
	want = append(want, []byte("www.gstatic.com")...)
	want = append(want, 0x01, 0xBB) // port 443 BE16
	want = append(want, 34)         // uid 长度
	want = append(want, []byte("com.proxima.dfm:0,0123456789abcdef")...)
	want = append(want, 0x00, byte(len(tk))) // ticket 长度 BE16
	want = append(want, []byte(tk)...)

	if !bytes.Equal(p, want) {
		t.Fatalf("preamble 结构不符\n got=%x\nwant=%x", p, want)
	}
}

func TestEvpBytesToKeyLength(t *testing.T) {
	k := evpBytesToKey([]byte("secret"), 32)
	if len(k) != 32 {
		t.Fatalf("key len=%d", len(k))
	}
}

func TestCollectNodesFindsNested(t *testing.T) {
	tree := map[string]any{
		"a": map[string]any{
			"zsGameNodeList": []any{
				map[string]any{"server": "1.2.3.4", "server_port": float64(30001), "password": "p", "region": "hk"},
			},
		},
		"b": []any{map[string]any{"ip": "5.6.7.8", "port": "443", "key": "k", "nodeRegion": "us"}},
		"c": map[string]any{"server": "1.1.1.1", "port": float64(1)}, // 无密钥，应忽略
	}
	var got []node
	collectNodes(tree, &got)
	if len(got) != 2 {
		t.Fatalf("收到 %d 个节点，期望 2: %+v", len(got), got)
	}
	// collectNodes 递归遍历 map，顺序随机（Go map 迭代顺序不确定）——按内容断言，不按下标。
	var hk, us *node
	for i := range got {
		switch got[i].Host {
		case "1.2.3.4":
			hk = &got[i]
		case "5.6.7.8":
			us = &got[i]
		}
	}
	if hk == nil || hk.Region != "hk" || hk.Port != 30001 {
		t.Fatalf("hk 节点解析错误: %+v", got)
	}
	if us == nil || us.Port != 443 || us.Region != "us" {
		t.Fatalf("us 节点解析错误: %+v", got)
	}
}

func TestFilterByRegion(t *testing.T) {
	nodes := []node{
		{Host: "1.1.1.1", Port: 1, Region: "hk"},
		{Host: "2.2.2.2", Port: 2, Region: "us"},
		{Host: "3.3.3.3", Port: 3, Region: ""},
		{Host: "4.4.4.4", Port: 4, Region: "HK"},
	}
	if got := filterByRegion(nodes, "hk"); len(got) != 2 {
		t.Fatalf("hk 过滤得到 %d 个，期望 2（大小写不敏感）: %+v", len(got), got)
	}
	if got := filterByRegion(nodes, "auto"); len(got) != 4 {
		t.Fatalf("auto 应返回全部 4 个，实际 %d", len(got))
	}
	// 无 region 的节点不能出现在具体地区列表里
	for _, n := range filterByRegion(nodes, "us") {
		if n.Region == "" {
			t.Fatalf("us 过滤混入了无 region 节点: %+v", n)
		}
	}
}

func TestCandidatesPin(t *testing.T) {
	p := &pool{
		region: "us",
		pin:    "1.1.1.1:30001",
		nodes: []node{
			{Host: "1.1.1.1", Port: 30001, Region: "hk"},
			{Host: "2.2.2.2", Port: 30002, Region: "us"},
		},
	}
	got, err := p.candidates()
	if err != nil {
		t.Fatalf("candidates: %v", err)
	}
	// 固定节点优先于地区：手动指定就该用它，不能被 -region 过滤掉
	if len(got) != 1 || got[0].addr() != p.pin {
		t.Fatalf("固定节点应只返回 %s，实际 %+v", p.pin, got)
	}

	p.pin = "9.9.9.9:1"
	if _, err := p.candidates(); err == nil {
		t.Fatal("固定节点不在目录中时应报错")
	}

	// 快照解析出的节点不在实时目录里，但 candidates 仍应返回它（直接用它，不轮询）
	p.pin = "5.5.5.5:1"
	p.pinned = &node{Host: "5.5.5.5", Port: 1, Region: "jp"}
	got, err = p.candidates()
	if err != nil || len(got) != 1 || got[0].addr() != p.pin {
		t.Fatalf("快照固定节点应被返回: %+v err=%v", got, err)
	}
}

func TestNodeSnapshotRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "nodes.json")
	nodes := []node{{Host: "1.2.3.4", Port: 30001, Password: "pw", Method: "aes-256-gcm", Region: "hk", ISP: "联通"}}
	if err := writeNodeSnapshot(path, nodes); err != nil {
		t.Fatal(err)
	}
	fi, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if fi.Mode().Perm() != 0o600 {
		t.Fatalf("快照权限 %v，期望 0600", fi.Mode().Perm())
	}
	got, ok := findNodeInFile(path, "1.2.3.4:30001")
	if !ok || got.Password != "pw" || got.Region != "hk" || got.ISP != "联通" {
		t.Fatalf("快照查节点失败: %+v ok=%v", got, ok)
	}
	if _, ok := findNodeInFile(path, "9.9.9.9:1"); ok {
		t.Fatal("不存在的地址不应命中")
	}
}

func TestNodeInfoJSONShape(t *testing.T) {
	b, err := json.Marshal(nodeInfo{Server: "1.2.3.4", Port: 30001, ISP: "联通", Region: "hk", Alive: true, LatencyMS: 42})
	if err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{`"server"`, `"port"`, `"isp"`, `"region"`, `"alive"`, `"latency_ms"`} {
		if !bytes.Contains(b, []byte(key)) {
			t.Fatalf("JSON 缺字段 %s: %s", key, b)
		}
	}
	if bytes.Contains(b, []byte("password")) {
		t.Fatalf("JSON 不得包含密码: %s", b)
	}
}

// 开放监听（非回环）必须要求认证：只有真正的回环地址免认证。
func TestListenIsLoopback(t *testing.T) {
	loopback := []string{"127.0.0.1:1080", "127.1.2.3:1080", "localhost:1080", "[::1]:1080"}
	for _, a := range loopback {
		if !listenIsLoopback(a) {
			t.Errorf("%s 应判定为回环（可免认证）", a)
		}
	}
	open := []string{
		"0.0.0.0:1080", ":1080", "[::]:1080",
		"192.168.1.5:1080", "10.0.0.1:1080", "example.com:1080", "bad-addr",
	}
	for _, a := range open {
		if listenIsLoopback(a) {
			t.Errorf("%s 应判定为对外开放（必须要求 -auth）", a)
		}
	}
}

func TestDefaultListenByOS(t *testing.T) {
	want := "127.0.0.1:1080"
	if runtime.GOOS == "windows" {
		want = "0.0.0.0:1080"
	}
	if got := defaultListen(); got != want {
		t.Fatalf("defaultListen()=%s，期望 %s（GOOS=%s）", got, want, runtime.GOOS)
	}
}

// 建连（dial）超过总预算时必须尽快回 REP 错误，且不影响后续连接被 accept——
// 这是「端口还在 LISTEN 但客户端全部卡死」的回归门。
func TestSocksDialTimeoutDoesNotWedgeServer(t *testing.T) {
	srv := &socksServer{
		handshakeTimeout: time.Second,
		dialTimeout:      200 * time.Millisecond,
		dial: func(ctx context.Context, _ string) (net.Conn, error) {
			<-ctx.Done()
			return nil, ctx.Err()
		},
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go srv.serve(ln)
	addr := ln.Addr().String()

	connect := func() byte {
		c, err := net.DialTimeout("tcp", addr, 2*time.Second)
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(3 * time.Second))
		c.Write([]byte{5, 1, 0})
		hello := make([]byte, 2)
		if _, err := io.ReadFull(c, hello); err != nil {
			t.Fatalf("greeting 无响应: %v", err)
		}
		if hello[0] != 5 || hello[1] != 0 {
			t.Fatalf("greeting 回复异常: %v", hello)
		}
		host := "example.com"
		req := append([]byte{5, 1, 0, 3, byte(len(host))}, []byte(host)...)
		req = append(req, 0, 80)
		c.Write(req)
		rep := make([]byte, 4)
		if _, err := io.ReadFull(c, rep); err != nil {
			t.Fatalf("CONNECT 回复超时: %v", err)
		}
		return rep[1]
	}

	start := time.Now()
	if rep := connect(); rep == 0 {
		t.Fatal("dial 超时应回非 0 REP")
	}
	if took := time.Since(start); took > 2*time.Second {
		t.Fatalf("CONNECT 失败回复耗时 %v，期望 ≤2s（总预算失效）", took)
	}
	if rep := connect(); rep == 0 {
		t.Fatal("第二次连接仍应被 accept 并回非 0 REP")
	}
}

// 验收判据：连→断→再连连续 10 次不退化；保持一条长连接期间，新连接仍能建立。
func TestSocksServerMultiConnAndLongConn(t *testing.T) {
	pipes := make(chan net.Conn, 64)
	srv := &socksServer{
		handshakeTimeout: time.Second,
		dialTimeout:      time.Second,
		dial: func(context.Context, string) (net.Conn, error) {
			server, client := net.Pipe()
			pipes <- client // 保留客户端侧，模拟不主动关闭的长连接
			return server, nil
		},
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go srv.serve(ln)
	addr := ln.Addr().String()

	open := func() net.Conn {
		c, err := net.DialTimeout("tcp", addr, 2*time.Second)
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		c.SetDeadline(time.Now().Add(3 * time.Second))
		c.Write([]byte{5, 1, 0})
		hello := make([]byte, 2)
		if _, err := io.ReadFull(c, hello); err != nil {
			t.Fatalf("greeting 无响应: %v", err)
		}
		host := "example.com"
		req := append([]byte{5, 1, 0, 3, byte(len(host))}, []byte(host)...)
		req = append(req, 0, 80)
		c.Write(req)
		rep := make([]byte, 4)
		if _, err := io.ReadFull(c, rep); err != nil {
			t.Fatalf("CONNECT 回复超时: %v", err)
		}
		if rep[1] != 0 {
			t.Fatalf("CONNECT 应成功，REP=%d", rep[1])
		}
		c.SetDeadline(time.Time{})
		return c
	}

	for i := 0; i < 10; i++ {
		open().Close()
	}
	longLived := open()
	defer longLived.Close()
	for i := 0; i < 5; i++ {
		open().Close()
	}
	close(pipes)
	for p := range pipes {
		p.Close()
	}
}

// 长连接空闲超时必须回收（上游静默丢包时释放 fd，让客户端重连）。
func TestRelayIdleTimeoutReclaims(t *testing.T) {
	old := relayIdleTimeout
	relayIdleTimeout = 120 * time.Millisecond
	defer func() { relayIdleTimeout = old }()

	aServer, aClient := net.Pipe()
	bServer, bClient := net.Pipe()
	defer aClient.Close()
	defer bClient.Close()
	go relay(aServer, bServer)

	aClient.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := aClient.Read(make([]byte, 1)); err == nil {
		t.Fatal("空闲连接应被回收")
	}
}

// 节点切换后应主动断开旧隧道（否则长连接一直挂在失效节点上）。
func TestPoolDropTunnelsOnNodeChange(t *testing.T) {
	p := &pool{tunnels: map[net.Conn]struct{}{}}
	c1, c2 := net.Pipe()
	defer c2.Close()
	p.trackTunnel(c1)

	same := node{Host: "1.1.1.1", Port: 1}
	p.dropTunnelsIfChanged(same, same)
	c2.SetReadDeadline(time.Now().Add(80 * time.Millisecond))
	if _, err := c2.Read(make([]byte, 1)); !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("同节点不应断开隧道，got %v", err)
	}

	p.dropTunnelsIfChanged(same, node{Host: "2.2.2.2", Port: 2})
	c2.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c2.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("节点切换应断开隧道，got %v", err)
	}
}
