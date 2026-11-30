package main

import (
	"bytes"
	"testing"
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
