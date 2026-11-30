// ourplay-cli: OurPlay 加速器协议自研客户端（单文件，纯 stdlib，零依赖）。
//
// 链路:
//
//	guestlogin (HTTPS) -> pkgnode (HTTPS) -> zsApiServer 取票 (明文 HTTP)
//	-> zs 隧道 (Shadowsocks 2017 AEAD 帧 + 自研 preamble) -> 本地 SOCKS5
//
// 协议细节见 /root/workspace/ourplay-protocol/PROTOCOL.md。
package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var version = "dev"

const (
	apiBase   = "https://api.ourplay.com.cn"
	userAgent = "okhttp/4.9.3"
	chunkMax  = 0x3FFF
)

// ---------------------------------------------------------------- 设备身份

// deviceProfile 是 Device-User 头的 JSON 体。服务端只把它当身份标识，不做签名校验。
type deviceProfile struct {
	DeviceID     string   `json:"deviceId"`
	Oaid         string   `json:"oaid"`
	Aid          string   `json:"aid"`
	Brand        string   `json:"brand"`
	BrandName    string   `json:"brand_name"`
	Model        string   `json:"model"`
	Manufacturer string   `json:"manufacturer"`
	Os           string   `json:"os"`
	OsVersion    string   `json:"osVersion"`
	Release      string   `json:"release"`
	Product      string   `json:"product"`
	ProductID    int      `json:"productId"`
	Abi          string   `json:"abi"`
	Api          int      `json:"api"`
	ApiPublicFlg int      `json:"apiPublicFlag"`
	IsHOS        int      `json:"isHOS"`
	HosVersion   string   `json:"hos_version"`
	Chid         string   `json:"chid"`
	Subchid      string   `json:"subchid"`
	Adchid       string   `json:"adchid"`
	FirstChannel string   `json:"first_channel"`
	FirstSubCh   string   `json:"first_sub_channel"`
	LastChannel  string   `json:"last_channel"`
	LastSubCh    string   `json:"last_sub_channel"`
	NowChannel   string   `json:"now_channel"`
	NowSubCh     string   `json:"now_sub_channel"`
	UidChannel   string   `json:"uid_channel"`
	Country      string   `json:"country"`
	Language     string   `json:"language"`
	NetCountry   string   `json:"network_country"`
	Mainver      string   `json:"mainver"`
	Compver      int      `json:"compver"`
	Vc           string   `json:"vc"`
	Vn           string   `json:"vn"`
	Version      string   `json:"version"`
	Ipv4         string   `json:"ipv4"`
	OperatorIP   string   `json:"operatorIp"`
	Ssid         string   `json:"ssid"`
	PrivacyAgree int      `json:"privacy_agreed"`
	AbTest       string   `json:"abTest"`
	AbInfo       []string `json:"ab_info"`
	AllAbInfo    []string `json:"all_ab_info"`
	PackageName  string   `json:"packageName"`
	Pkg          string   `json:"pkg"`
	Guestid      int      `json:"guestid"`
	NuserID      string   `json:"nuser_id"`
	UserID       int      `json:"userId"`
	Uid          int      `json:"uid"`
	Rid          int      `json:"rid"`
	Vip          int      `json:"vip"`
	UserArea     string   `json:"userArea"`
}

func newDeviceProfile(pkg string) deviceProfile {
	return deviceProfile{
		DeviceID: randomNumeric(19), Oaid: "", Aid: randomHex(8),
		Brand: "Xiaomi", BrandName: "Xiaomi", Model: "2211133C", Manufacturer: "Xiaomi",
		Os: "Android", OsVersion: "15", Release: "15", Product: "fuxi",
		ProductID: 6000, Abi: "arm64-v8a", Api: 35, ApiPublicFlg: 124,
		IsHOS: 0, HosVersion: "",
		Chid: "610035", Subchid: "99", Adchid: "",
		FirstChannel: "610035", FirstSubCh: "99", LastChannel: "610035", LastSubCh: "99",
		NowChannel: "610035", NowSubCh: "99", UidChannel: "610035",
		Country: "cn", Language: "zh", NetCountry: "CN",
		Mainver: "313700", Compver: 133900, Vc: "11220", Vn: "8.7.9", Version: "99",
		Ipv4: "", OperatorIP: "", Ssid: "", PrivacyAgree: 1,
		AbTest: "62", AbInfo: []string{"QQ-2", "QM-3", "PV-2"}, AllAbInfo: []string{"QQ-2", "QM-3", "PV-2"},
		PackageName: "com.excean.gspace", Pkg: "com.excean.gspace",
	}
}

func (d deviceProfile) encode() string {
	b, _ := json.Marshal(d)
	return base64.StdEncoding.EncodeToString(b)
}

func randomNumeric(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	for i := range b {
		b[i] = '0' + b[i]%10
	}
	if b[0] == '0' {
		b[0] = '1'
	}
	return string(b)
}

func randomHex(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}

// ---------------------------------------------------------------- 节点与状态

type node struct {
	Host     string
	Port     int
	Region   string
	ISP      string
	Password string
	Method   string
}

func (n node) addr() string { return net.JoinHostPort(n.Host, strconv.Itoa(n.Port)) }

type zsAPI struct {
	IP   string
	Port int
	Path string
	Name string
}

func firstStr(m map[string]any, keys ...string) string {
	for _, k := range keys {
		if v, ok := m[k].(string); ok && v != "" {
			return v
		}
	}
	return ""
}

func firstInt(m map[string]any, keys ...string) int {
	for _, k := range keys {
		if v, ok := m[k].(float64); ok {
			return int(v)
		}
		if v, ok := m[k].(string); ok {
			if n, err := strconv.Atoi(v); err == nil {
				return n
			}
		}
	}
	return 0
}

// collectNodes 遍历整个响应树，把任何带 (server|ip)+(server_port|port)+(password|key) 的对象当节点收下。
// 服务端的节点池分散在 zsGameNodeList / zsLoginNodeList / zsMultiRegionNodeList 等多个键下，
// 键名会随版本变化，按结构收比按键名收稳。
func collectNodes(v any, out *[]node) {
	switch t := v.(type) {
	case map[string]any:
		host := firstStr(t, "server", "ip")
		port := firstInt(t, "server_port", "port")
		pw := firstStr(t, "password", "key")
		if host != "" && port > 0 && pw != "" {
			*out = append(*out, node{
				Host: host, Port: port, Password: pw,
				Method: firstStr(t, "method"),
				Region: firstStr(t, "region", "nodeRegion"),
				ISP:    firstStr(t, "isp"),
			})
		}
		for _, sub := range t {
			collectNodes(sub, out)
		}
	case []any:
		for _, sub := range t {
			collectNodes(sub, out)
		}
	}
}

// ---------------------------------------------------------------- djb2 签名

// djb2 是 zsApiServer 的唯一校验项：s = djb2_32("c=..&n=..&ri=..&t=..&ts=..")。
// seed 与连乘常数来自 ourplayapi.SignTokenRequest 反汇编（0x7a73, *33）。
func djb2(s string, seed uint32) uint32 {
	h := seed
	for i := 0; i < len(s); i++ {
		h = h*33 + uint32(s[i])
	}
	return h
}

func signToken(c, n, ri, ticket, ts string) uint32 {
	return djb2("c="+c+"&n="+n+"&ri="+ri+"&t="+ticket+"&ts="+ts, 0x7a73)
}

// ---------------------------------------------------------------- 会话

type pool struct {
	mu       sync.RWMutex
	pkg      string
	region   string
	pin      string // 固定节点 ip:port（-node），空=自动选择；探活失败时清空回退自动
	nodeFile string // 节点快照文件（-list-nodes 写入，-node 解析凭据用）
	pinned   *node  // 固定节点解析结果（实时目录或快照）
	device   deviceProfile
	devHex   string
	token    string
	guestid  int
	nodes    []node
	cur      node
	ticket   string
	zs       zsAPI
	loadErr  error
	http     *http.Client
	// tunnels 记录在用的上游隧道；节点切换时统一断开，逼客户端重连（否则长连接
	// 会一直挂在已失效节点上，表现为「用一阵子就再也连不上，重启客户端才恢复」）。
	tunnels map[net.Conn]struct{}
}

func newPool(pkg, region, pin, nodeFile string) *pool {
	return &pool{
		pkg: pkg, region: region, pin: pin, nodeFile: nodeFile,
		device:  newDeviceProfile(pkg),
		devHex:  randomHex(8),
		http:    &http.Client{Timeout: 20 * time.Second},
		tunnels: map[net.Conn]struct{}{},
	}
}

func (p *pool) trackTunnel(c net.Conn) {
	p.mu.Lock()
	if p.tunnels == nil {
		p.tunnels = map[net.Conn]struct{}{}
	}
	p.tunnels[c] = struct{}{}
	p.mu.Unlock()
}

func (p *pool) untrackTunnel(c net.Conn) {
	p.mu.Lock()
	delete(p.tunnels, c)
	p.mu.Unlock()
}

// dropTunnels 断开所有在用隧道（节点切换后调用）。
func (p *pool) dropTunnels(reason string) {
	p.mu.Lock()
	conns := make([]net.Conn, 0, len(p.tunnels))
	for c := range p.tunnels {
		conns = append(conns, c)
	}
	p.tunnels = map[net.Conn]struct{}{}
	p.mu.Unlock()
	for _, c := range conns {
		c.Close()
	}
	if len(conns) > 0 {
		log.Printf("[health] %s：断开 %d 条旧隧道，等待客户端重连", reason, len(conns))
	}
}

func (p *pool) apiCall(ctx context.Context, path string, body []byte, withToken bool) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, apiBase+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Device-User", p.device.encode())
	if withToken {
		req.Header.Set("Token", p.token)
	}
	resp, err := p.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("http %d: %.200s", resp.StatusCode, raw)
	}
	var env struct {
		Code int             `json:"code"`
		Msg  string          `json:"msg"`
		Data json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(raw, &env); err != nil {
		return nil, fmt.Errorf("parse response: %w", err)
	}
	if env.Code != 1 {
		return nil, fmt.Errorf("code=%d msg=%s", env.Code, env.Msg)
	}
	return env.Data, nil
}

func (p *pool) guestLogin(ctx context.Context) error {
	data, err := p.apiCall(ctx, "/apiservice/user/guestlogin", []byte("{}"), false)
	if err != nil {
		return fmt.Errorf("guest login: %w", err)
	}
	var v struct {
		Token   string `json:"token"`
		Guestid int    `json:"guestid"`
	}
	if err := json.Unmarshal(data, &v); err != nil {
		return fmt.Errorf("guest login parse: %w", err)
	}
	if v.Token == "" {
		return errors.New("guest login: empty token")
	}
	p.token, p.guestid = v.Token, v.Guestid
	return nil
}

func (p *pool) pkgNode(ctx context.Context) error {
	if p.token == "" {
		if err := p.guestLogin(ctx); err != nil {
			return err
		}
	}
	data, err := p.apiCall(ctx, "/apiservice/deloydload/pkgnode?pkgname="+url.QueryEscape(p.pkg), []byte("{}"), true)
	if err != nil {
		return fmt.Errorf("pkgnode: %w", err)
	}
	var tree map[string]any
	if err := json.Unmarshal(data, &tree); err != nil {
		return fmt.Errorf("pkgnode parse: %w", err)
	}
	var nodes []node
	collectNodes(tree, &nodes)
	if len(nodes) == 0 {
		return errors.New("pkgnode: 无可用节点（可能触发风控，节点被替换为 10.0.0.1）")
	}
	p.mu.Lock()
	p.nodes = nodes
	p.zs = zsAPI{
		IP:   firstStr(tree, "zsApiServerIp"),
		Port: firstInt(tree, "zsApiServerPort"),
		Path: firstStr(tree, "zsApiPath"),
		Name: firstStr(tree, "zsApiServerName"),
	}
	if p.zs.IP == "" || p.zs.Port == 0 {
		p.zs.IP = firstStr(tree, "zsApiServerBackupIp")
		p.zs.Port = firstInt(tree, "zsApiServerBackupPort")
	}
	if p.zs.Path == "" {
		p.zs.Path = "/zsapi/v1"
	}
	p.mu.Unlock()
	if p.zs.IP == "" {
		return errors.New("pkgnode: 缺 zsApiServer 地址")
	}
	return nil
}

// fetchTicket 取 zs 票据。服务端只校验 s=djb2(...)，t 的内容不校验（实测任意值均可）。
func (p *pool) fetchTicket(ctx context.Context) error {
	p.mu.RLock()
	zs := p.zs
	p.mu.RUnlock()
	if zs.IP == "" {
		return errors.New("fetch ticket: 无 zsApiServer")
	}
	c := "1"
	n := strconv.FormatUint(uint64(randUint32()%90000000+10000000), 10)
	ri := "300"
	ts := strconv.FormatInt(time.Now().Unix(), 10)
	tk := make([]byte, 96)
	rand.Read(tk)
	t := base64.StdEncoding.EncodeToString(tk)
	s := strconv.FormatUint(uint64(signToken(c, n, ri, t, ts)), 10)

	q := url.Values{}
	q.Set("c", c)
	q.Set("n", n)
	q.Set("ri", ri)
	q.Set("s", s)
	q.Set("t", t)
	q.Set("ts", ts)
	u := fmt.Sprintf("http://%s%s?%s", net.JoinHostPort(zs.IP, strconv.Itoa(zs.Port)), zs.Path, q.Encode())

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	req.Host = fmt.Sprintf("%s:%d", zs.Name, zs.Port)
	resp, err := p.http.Do(req)
	if err != nil {
		return fmt.Errorf("zs api: %w", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if err != nil {
		return fmt.Errorf("zs api read: %w", err)
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("zs api: HTTP %s: %.100s", resp.Status, body)
	}
	raw := strings.TrimSpace(string(body))
	if un, err := url.QueryUnescape(raw); err == nil {
		raw = un
	}
	if !strings.HasPrefix(raw, "t=") || len(raw) <= 2 {
		return fmt.Errorf("zs api 返回异常: %.100s", raw)
	}
	p.mu.Lock()
	p.ticket = raw
	p.mu.Unlock()
	return nil
}

func randUint32() uint32 {
	var b [4]byte
	rand.Read(b[:])
	return binary.BigEndian.Uint32(b[:])
}

// candidates 按地区返回候选节点（保持服务端下发顺序）；region 支持逗号多选，auto/空 = 全部。
// 设了固定节点（-node）时只返回该节点：手动节点直接用它，不再轮询其它候选。
func (p *pool) candidates() ([]node, error) {
	p.mu.RLock()
	all := p.nodes
	pin := p.pin
	pinned := p.pinned
	p.mu.RUnlock()
	if len(all) == 0 {
		return nil, errors.New("节点池为空")
	}
	if pin != "" {
		// 快照解析出的节点可能不在本次目录里（服务端每次只下发随机子集），优先用它。
		if pinned != nil && pinned.addr() == pin {
			return []node{*pinned}, nil
		}
		for _, n := range all {
			if n.addr() == pin {
				return []node{n}, nil
			}
		}
		return nil, fmt.Errorf("固定节点 %s 不在节点目录中", pin)
	}
	if p.region == "" || p.region == "auto" {
		return all, nil
	}
	var out []node
	for _, w := range strings.Split(strings.ToLower(p.region), ",") {
		w = strings.TrimSpace(w)
		for _, n := range all {
			if strings.EqualFold(w, n.Region) {
				out = append(out, n)
			}
		}
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("地区 %q 无节点（可用: %s）", p.region, strings.Join(p.regions(), ","))
	}
	return out, nil
}

// findNode 在目录里按 ip:port 查节点（含该节点的密码/地区等隧道参数）。
func (p *pool) findNode(addr string) (node, bool) {
	p.mu.RLock()
	defer p.mu.RUnlock()
	for _, n := range p.nodes {
		if n.addr() == addr {
			return n, true
		}
	}
	return node{}, false
}

// findNodeInFile 从 -list-nodes 落盘的快照里按 ip:port 查节点。
// 服务端每次取目录只下发随机子集（实测 5 次并集 56 个、两两几乎无重合），
// 选了节点后另起进程连接时该地址通常已不在新目录里，只能靠快照里的租约凭据。
func findNodeInFile(path, addr string) (node, bool) {
	if path == "" {
		return node{}, false
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return node{}, false
	}
	var cached []cachedNode
	if err := json.Unmarshal(b, &cached); err != nil {
		return node{}, false
	}
	for _, c := range cached {
		n := node{Host: c.Server, Port: c.Port, Password: c.Password, Method: c.Method, Region: c.Region, ISP: c.ISP}
		if n.addr() == addr {
			return n, true
		}
	}
	return node{}, false
}

// cachedNode 是节点快照的单条记录：含短租约隧道凭据，仅写本地 0600 文件，不进 stdout。
type cachedNode struct {
	Server   string `json:"server"`
	Port     int    `json:"port"`
	Password string `json:"password"`
	Method   string `json:"method"`
	Region   string `json:"region"`
	ISP      string `json:"isp"`
}

// writeNodeSnapshot 把本次目录（全量节点，含租约凭据）原子写入 path，权限 0600。
func writeNodeSnapshot(path string, nodes []node) error {
	if path == "" {
		return nil
	}
	cached := make([]cachedNode, 0, len(nodes))
	for _, n := range nodes {
		cached = append(cached, cachedNode{
			Server: n.Host, Port: n.Port, Password: n.Password,
			Method: n.Method, Region: n.Region, ISP: n.ISP,
		})
	}
	b, err := json.MarshalIndent(cached, "", "  ")
	if err != nil {
		return err
	}
	if dir := filepath.Dir(path); dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return err
		}
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// defaultNodeFile 是 -node-file 的默认位置（Android 壳会显式传私有目录路径）。
func defaultNodeFile() string {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return filepath.Join(os.TempDir(), "ourplay-nodes.json")
	}
	return filepath.Join(home, ".ourplay", "nodes.json")
}

func (p *pool) pinAddr() string {
	p.mu.RLock()
	defer p.mu.RUnlock()
	return p.pin
}

func (p *pool) clearPin() {
	p.mu.Lock()
	p.pin = ""
	p.pinned = nil
	p.mu.Unlock()
}

func (p *pool) regions() []string {
	seen := map[string]bool{}
	var out []string
	for _, n := range p.nodes {
		if n.Region != "" && !seen[n.Region] {
			seen[n.Region] = true
			out = append(out, n.Region)
		}
	}
	return out
}

// filterByRegion 按单个地区过滤（空/auto = 全部），保持服务端下发顺序。
// 无 region 字段的节点只在 auto 时返回（它们无法归属到某张地区卡片）。
func filterByRegion(nodes []node, region string) []node {
	want := strings.TrimSpace(region)
	if want == "" || strings.EqualFold(want, "auto") {
		return append([]node(nil), nodes...)
	}
	out := make([]node, 0, len(nodes))
	for _, n := range nodes {
		if strings.EqualFold(n.Region, want) {
			out = append(out, n)
		}
	}
	return out
}

const maxProbe = 4 // 单轮探活上限，避免一池子死节点时启动过慢

// resolve 是 resolveOnce 的带退避重试包装：服务端存在整批节点同时抖动的窗口，
// 全候选探活失败时按 5/10/15s 退避重试（最多 3 次，总计 30s），
// 不再硬选死节点、干等 15m refresh 才恢复（CMP-485 实测缺陷）。
func (p *pool) resolve(ctx context.Context) error {
	var err error
	for attempt := 0; attempt < 4; attempt++ {
		if attempt > 0 {
			wait := time.Duration(5*attempt) * time.Second
			log.Printf("[resolve] %v 后重试（第 %d/3 次）", wait, attempt)
			select {
			case <-ctx.Done():
				if err == nil {
					err = ctx.Err()
				}
				return err
			case <-time.After(wait):
			}
		}
		if err = p.resolveOnce(ctx); err == nil {
			return nil
		}
	}
	return err
}

// resolveOnce 完成一轮「登录 -> 目录 -> 取票 -> 探活选节点」。
// 探活是必要的：节点 TCP 能连上但隧道不回数据的情况很常见，不试跑一遍会挑到死节点。
// 全候选探活失败时不覆盖当前节点（保留可用旧节点），由 healthLoop 继续自愈。
// 设了固定节点时先探活它；失败/已下线则明确记日志并清空 pin，回退自动选择。
func (p *pool) resolveOnce(ctx context.Context) error {
	if err := p.pkgNode(ctx); err != nil {
		return err
	}
	if err := p.fetchTicket(ctx); err != nil {
		return err
	}
	_, ticket := p.snapshot()

	if pin := p.pinAddr(); pin != "" {
		n, ok := p.findNode(pin)
		from := "目录"
		if !ok {
			if sn, sok := findNodeInFile(p.nodeFile, pin); sok {
				n, ok, from = sn, true, "快照"
			}
		}
		if !ok {
			log.Printf("[node] 固定节点 %s 不在当前节点目录/快照中，回退自动选择", pin)
			p.clearPin()
		} else if perr := p.probe(ctx, n, ticket); perr != nil {
			log.Printf("[node] 固定节点 %s 探活失败（%v，来源%s），回退自动选择", pin, perr, from)
			p.clearPin()
		} else {
			prev, _ := p.snapshot()
			p.mu.Lock()
			p.cur = n
			p.pinned = &n
			p.loadErr = nil
			p.mu.Unlock()
			p.dropTunnelsIfChanged(prev, n)
			if prev.addr() != n.addr() || prev.Password == "" {
				log.Printf("[node] 使用固定节点 %s（来源%s）region=%s isp=%s", n.addr(), from, n.Region, n.ISP)
			}
			return nil
		}
	}

	cands, err := p.candidates()
	if err != nil {
		return err
	}
	limit := len(cands)
	if limit > maxProbe {
		limit = maxProbe
	}
	var failed []string
	for i := 0; i < limit; i++ {
		n := cands[i]
		if err := p.probe(ctx, n, ticket); err != nil {
			log.Printf("[resolve] 探活失败 node=%s: %v", n.addr(), err)
			failed = append(failed, n.addr())
			continue
		}
		prev, _ := p.snapshot()
		p.mu.Lock()
		p.cur = n
		p.loadErr = nil
		p.mu.Unlock()
		p.dropTunnelsIfChanged(prev, n)
		if prev.addr() != n.addr() {
			log.Printf("[resolve] 选定节点 %s region=%s isp=%s", n.addr(), n.Region, n.ISP)
		}
		return nil
	}
	cur, _ := p.snapshot()
	if cur.Password != "" {
		return fmt.Errorf("候选全探活失败（%d 个，服务端可能抖动），保留当前节点 %s", len(failed), cur.addr())
	}
	return fmt.Errorf("候选全探活失败（%d 个，服务端可能抖动）: %s", len(failed), strings.Join(failed, ","))
}

// dropTunnelsIfChanged 在节点地址变化时断开旧隧道（同节点重连不打断在用连接）。
func (p *pool) dropTunnelsIfChanged(prev, n node) {
	if prev.addr() != "" && prev.addr() != n.addr() {
		p.dropTunnels("节点切换 " + prev.addr() + " → " + n.addr())
	}
}

// probe 用一次真实 HTTP 请求确认隧道可用（任意字节返回即算活）。
func (p *pool) probe(ctx context.Context, n node, ticket string) error {
	const phost, pport = "www.gstatic.com", 80
	c, err := p.dialOnce(ctx, n, ticket, phost, pport)
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(6 * time.Second))
	req := "HEAD /generate_204 HTTP/1.1\r\nHost: " + phost + "\r\nConnection: close\r\n\r\n"
	if _, err := c.Write([]byte(req)); err != nil {
		return err
	}
	var b [1]byte
	_, err = c.Read(b[:])
	return err
}

func (p *pool) snapshot() (node, string) {
	p.mu.RLock()
	defer p.mu.RUnlock()
	return p.cur, p.ticket
}

// nodeInfo 是 `-list-nodes -json` 的单条输出。不含密码等隧道参数，只给展示/选点用的信息。
type nodeInfo struct {
	Server    string `json:"server"`
	Port      int    `json:"port"`
	ISP       string `json:"isp"`
	Region    string `json:"region"`
	Alive     bool   `json:"alive"`
	LatencyMS int64  `json:"latency_ms"`
}

const listProbeConcurrency = 8

// probeNodes 并发实测每个节点（真实隧道 + HEAD /generate_204），返回含 alive/latency_ms 的结果。
// 顺序与输入一致；不能只列目录，死节点必须 alive=false。
func (p *pool) probeNodes(ctx context.Context, nodes []node) []nodeInfo {
	_, ticket := p.snapshot()
	infos := make([]nodeInfo, len(nodes))
	var wg sync.WaitGroup
	sem := make(chan struct{}, listProbeConcurrency)
	for i := range nodes {
		n := nodes[i]
		infos[i] = nodeInfo{Server: n.Host, Port: n.Port, ISP: n.ISP, Region: n.Region}
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			pc, cancel := context.WithTimeout(ctx, 12*time.Second)
			defer cancel()
			start := time.Now()
			if err := p.probe(pc, n, ticket); err == nil {
				infos[i].Alive = true
				infos[i].LatencyMS = time.Since(start).Milliseconds()
			}
		}(i)
	}
	wg.Wait()
	return infos
}

func (p *pool) refreshLoop(ctx context.Context, every time.Duration) {
	if every <= 0 {
		return
	}
	t := time.NewTicker(every)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			c, cancel := context.WithTimeout(ctx, 60*time.Second)
			prev, _ := p.snapshot()
			if err := p.resolve(c); err != nil {
				log.Printf("[refresh] 失败，沿用当前节点 %s: %v", prev.addr(), err)
			} else if n, _ := p.snapshot(); n.addr() != prev.addr() {
				log.Printf("[refresh] 换节点 %s region=%s isp=%s", n.addr(), n.Region, n.ISP)
			}
			cancel()
		}
	}
}

// healthLoop 每 20s 对当前节点做一次真实隧道自检（HTTP 204），失败立即重新取节点，
// 服务端抖动窗口结束后 ≤60s 自愈，无需人工重启（CMP-485 判据）。
func (p *pool) healthLoop(ctx context.Context) {
	t := time.NewTicker(20 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		cur, ticket := p.snapshot()
		if ticket == "" || cur.Password == "" {
			p.recover(ctx, "尚无可用节点")
			continue
		}
		pc, cancel := context.WithTimeout(ctx, 15*time.Second)
		err := p.probe(pc, cur, ticket)
		cancel()
		if err != nil {
			log.Printf("[health] 隧道不可用 node=%s: %v", cur.addr(), err)
			p.recover(ctx, "当前节点隧道不可用")
		}
	}
}

// recover 重新走一轮 resolve（含退避重试）并上报结果。
func (p *pool) recover(ctx context.Context, why string) {
	c, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	if err := p.resolve(c); err != nil {
		log.Printf("[health] %s，自愈失败: %v", why, err)
		return
	}
	n, _ := p.snapshot()
	log.Printf("[health] %s，自愈成功：节点 %s region=%s isp=%s", why, n.addr(), n.Region, n.ISP)
}

// ---------------------------------------------------------------- zs 隧道

// preamble 是隧道首帧明文：
//
//	e3 | domain_len | domain | port_be16 | uid_len | uid | ticket_len_be16 | ticket
//
// uid = "<pkg>:0,<deviceIdHex>"。字段边界由实测解密帧逐字节核对得到。
func preamble(domain string, port int, pkg, devHex, ticket string) []byte {
	host := domain
	if len(host) > 255 {
		host = host[:255]
	}
	uid := pkg + ":0," + devHex
	buf := make([]byte, 0, 2+len(host)+2+1+len(uid)+2+len(ticket))
	buf = append(buf, 0xE3, byte(len(host)))
	buf = append(buf, host...)
	buf = append(buf, byte(port>>8), byte(port))
	buf = append(buf, byte(len(uid)))
	buf = append(buf, uid...)
	buf = append(buf, byte(len(ticket)>>8), byte(len(ticket)))
	buf = append(buf, ticket...)
	return buf
}

func evpBytesToKey(password []byte, keyLen int) []byte {
	var m, prev []byte
	for len(m) < keyLen {
		h := md5.New()
		h.Write(prev)
		h.Write(password)
		prev = h.Sum(nil)
		m = append(m, prev...)
	}
	return m[:keyLen]
}

func hkdfSHA1(secret, salt, info []byte, length int) []byte {
	ex := hmac.New(sha1.New, salt)
	ex.Write(secret)
	prk := ex.Sum(nil)
	var out, t []byte
	for i := byte(1); len(out) < length; i++ {
		h := hmac.New(sha1.New, prk)
		h.Write(t)
		h.Write(info)
		h.Write([]byte{i})
		t = h.Sum(nil)
		out = append(out, t...)
	}
	return out[:length]
}

// ssConn 是 Shadowsocks 2017 AEAD 的双向帧承载。两个方向各自独立 salt/subkey。
type ssConn struct {
	net.Conn
	key    []byte
	waead  cipher.AEAD
	raead  cipher.AEAD
	rnonce [12]byte
	wnonce [12]byte
	rbuf   []byte
	rinit  bool
	ronce  sync.Once
	rerr   error
}

func newSSConn(c net.Conn, password string) (*ssConn, error) {
	key := evpBytesToKey([]byte(password), 32)
	salt := make([]byte, 32)
	if _, err := rand.Read(salt); err != nil {
		return nil, err
	}
	sub := hkdfSHA1(key, salt, []byte("ss-subkey"), 32)
	block, err := aes.NewCipher(sub)
	if err != nil {
		return nil, err
	}
	waead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	if _, err := c.Write(salt); err != nil {
		return nil, err
	}
	return &ssConn{Conn: c, key: key, waead: waead}, nil
}

func (s *ssConn) initReader() error {
	s.ronce.Do(func() {
		salt := make([]byte, 32)
		if _, err := io.ReadFull(s.Conn, salt); err != nil {
			s.rerr = err
			return
		}
		sub := hkdfSHA1(s.key, salt, []byte("ss-subkey"), 32)
		block, err := aes.NewCipher(sub)
		if err != nil {
			s.rerr = err
			return
		}
		s.raead, s.rerr = cipher.NewGCM(block)
	})
	return s.rerr
}

func incNonce(n []byte) {
	c := binary.LittleEndian.Uint64(n[:8])
	binary.LittleEndian.PutUint64(n[:8], c+1)
}

func (s *ssConn) Read(b []byte) (int, error) {
	if len(s.rbuf) == 0 {
		if err := s.initReader(); err != nil {
			return 0, err
		}
		var lb [18]byte
		if _, err := io.ReadFull(s.Conn, lb[:]); err != nil {
			return 0, err
		}
		plain, err := s.raead.Open(nil, s.rnonce[:], lb[:], nil)
		if err != nil {
			return 0, fmt.Errorf("zs 读长度帧: %w", err)
		}
		incNonce(s.rnonce[:])
		n := int(binary.BigEndian.Uint16(plain))
		buf := make([]byte, n+16)
		if _, err := io.ReadFull(s.Conn, buf); err != nil {
			return 0, err
		}
		payload, err := s.raead.Open(nil, s.rnonce[:], buf, nil)
		if err != nil {
			return 0, fmt.Errorf("zs 读数据帧: %w", err)
		}
		incNonce(s.rnonce[:])
		s.rbuf = payload
	}
	n := copy(b, s.rbuf)
	s.rbuf = s.rbuf[n:]
	return n, nil
}

func (s *ssConn) Write(b []byte) (int, error) {
	total := 0
	for len(b) > 0 {
		chunk := b
		if len(chunk) > chunkMax {
			chunk = chunk[:chunkMax]
		}
		var l [2]byte
		binary.BigEndian.PutUint16(l[:], uint16(len(chunk)))
		sealedLen := s.waead.Seal(nil, s.wnonce[:], l[:], nil)
		incNonce(s.wnonce[:])
		sealedPayload := s.waead.Seal(nil, s.wnonce[:], chunk, nil)
		incNonce(s.wnonce[:])
		if _, err := s.Conn.Write(append(sealedLen, sealedPayload...)); err != nil {
			return total, err
		}
		total += len(chunk)
		b = b[len(chunk):]
	}
	return total, nil
}

func (s *ssConn) Close() error                       { return s.Conn.Close() }
func (s *ssConn) LocalAddr() net.Addr                { return s.Conn.LocalAddr() }
func (s *ssConn) RemoteAddr() net.Addr               { return s.Conn.RemoteAddr() }
func (s *ssConn) SetDeadline(t time.Time) error      { return s.Conn.SetDeadline(t) }
func (s *ssConn) SetReadDeadline(t time.Time) error  { return s.Conn.SetReadDeadline(t) }
func (s *ssConn) SetWriteDeadline(t time.Time) error { return s.Conn.SetWriteDeadline(t) }

// dialTunnel 建一条到 target 的 zs 隧道连接。
func (p *pool) dialTunnel(ctx context.Context, target string) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, fmt.Errorf("目标地址非法 %q: %w", target, err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return nil, fmt.Errorf("目标端口非法 %q", portStr)
	}

	// 先按当前节点池轮换候选；全部失败再重取目录换一批，最多 2 轮。
	var lastErr error
	for round := 0; round < 2; round++ {
		cands, err := p.candidates()
		if err != nil {
			if rerr := p.resolve(ctx); rerr != nil {
				return nil, rerr
			}
			if cands, err = p.candidates(); err != nil {
				return nil, err
			}
		}
		_, ticket := p.snapshot()
		if ticket == "" {
			if err := p.resolve(ctx); err != nil {
				return nil, err
			}
			if cands, err = p.candidates(); err != nil {
				return nil, err
			}
			_, ticket = p.snapshot()
		}
		cur, _ := p.snapshot()
		ordered := make([]node, 0, len(cands))
		for _, n := range cands {
			if n == cur {
				ordered = append(ordered, n)
			}
		}
		for _, n := range cands {
			if n != cur && !(round > 0 && n == cands[0]) {
				ordered = append(ordered, n)
			}
		}
		for _, n := range ordered {
			conn, err := p.dialOnce(ctx, n, ticket, host, port)
			if err == nil {
				p.mu.Lock()
				p.cur = n
				p.mu.Unlock()
				return conn, nil
			}
			lastErr = err
			log.Printf("[zs] 节点 %s 失败: %v", n.addr(), err)
		}
		log.Printf("[zs] 本轮 %d 个候选全失败，重新取节点", len(cands))
		c, cancel := context.WithTimeout(ctx, 30*time.Second)
		if err := p.resolve(c); err != nil {
			log.Printf("[zs] 重新取节点失败: %v", err)
		}
		cancel()
	}
	return nil, fmt.Errorf("所有节点均失败: %w", lastErr)
}

func (p *pool) dialOnce(ctx context.Context, n node, ticket, host string, port int) (net.Conn, error) {
	// 单节点建连 5s：配合上层总预算，避免坏节点把一次 CONNECT 拖成分钟级。
	d := net.Dialer{Timeout: 5 * time.Second}
	raw, err := d.DialContext(ctx, "tcp", n.addr())
	if err != nil {
		return nil, err
	}
	sc, err := newSSConn(raw, n.Password)
	if err != nil {
		raw.Close()
		return nil, err
	}
	pre := preamble(host, port, p.pkg, p.devHex, ticket)
	if _, err := sc.Write(pre); err != nil {
		sc.Close()
		return nil, fmt.Errorf("写 preamble: %w", err)
	}
	return sc, nil
}

// ---------------------------------------------------------------- SOCKS5

type socksServer struct {
	pool   *pool
	user   string
	pass   string
	logger bool
	// dial 建隧道（测试可注入）；为 nil 时用 pool.dialTunnel。
	dial func(context.Context, string) (net.Conn, error)
	// 握手+请求读取的总时限、单次 CONNECT 建连总时限；0 = 不限。
	handshakeTimeout time.Duration
	dialTimeout      time.Duration
	// maxConns > 0 时限制并发处理数，超限快速拒绝并记日志（不再静默耗尽 fd）。
	maxConns int32
	active   int32
}

func (s *socksServer) serve(ln net.Listener) error {
	var backoff time.Duration
	for {
		c, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return err
			}
			var ne net.Error
			if errors.As(err, &ne) && (ne.Timeout() || ne.Temporary()) {
				// 临时错误（fd 耗尽、连接在 accept 前被重置等）不能让整个服务退出：
				// 否则表现为「端口还在 LISTEN 但再也不接受连接」。
				if backoff == 0 {
					backoff = 50 * time.Millisecond
				} else if backoff < 2*time.Second {
					backoff *= 2
				}
				log.Printf("[socks5] accept 临时失败（%v），%s 后重试", err, backoff)
				time.Sleep(backoff)
				continue
			}
			// 非临时错误 = listener 已坏：关闭后返回，避免留下「还在监听但没人 accept」。
			log.Printf("[socks5] accept 致命错误: %v，监听退出", err)
			ln.Close()
			return err
		}
		backoff = 0
		go s.handle(c)
	}
}

func (s *socksServer) handle(c net.Conn) {
	defer c.Close()
	if s.maxConns > 0 {
		if n := atomic.AddInt32(&s.active, 1); n > s.maxConns {
			atomic.AddInt32(&s.active, -1)
			log.Printf("[socks5] 并发连接达到上限 %d，拒绝 %s", s.maxConns, c.RemoteAddr())
			if s.handshakeTimeout > 0 {
				c.SetDeadline(time.Now().Add(s.handshakeTimeout))
			}
			var hdr [2]byte
			if _, err := io.ReadFull(c, hdr[:]); err == nil && hdr[0] == 5 {
				c.Write([]byte{5, 0xFF})
			}
			return
		}
		defer atomic.AddInt32(&s.active, -1)
	}
	if s.handshakeTimeout > 0 {
		c.SetDeadline(time.Now().Add(s.handshakeTimeout))
	}
	if err := s.handshake(c); err != nil {
		if s.logger {
			log.Printf("[socks5] %s 握手失败: %v", c.RemoteAddr(), err)
		}
		return
	}
	target, err := s.readRequest(c)
	if err != nil {
		if s.logger {
			log.Printf("[socks5] %s 请求失败: %v", c.RemoteAddr(), err)
		}
		return
	}
	if s.handshakeTimeout > 0 {
		c.SetDeadline(time.Time{})
	}
	// 建连必须有总预算：节点短租约/整批抖动时逐个候选 10s 会拖到分钟级，
	// 客户端只看到「卡死」。超时即回 REP=0x05，把失败尽快还给客户端。
	ctx := context.Background()
	cancel := func() {}
	if s.dialTimeout > 0 {
		ctx, cancel = context.WithTimeout(ctx, s.dialTimeout)
	}
	defer cancel()
	dial := s.dial
	if dial == nil {
		dial = s.pool.dialTunnel
	}
	up, err := dial(ctx, target)
	if err != nil {
		log.Printf("[socks5] CONNECT %s 失败: %v", target, err)
		// REP=0x05 连接被拒绝
		c.Write([]byte{5, 0x05, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	if s.pool != nil {
		s.pool.trackTunnel(up)
		defer s.pool.untrackTunnel(up)
	}
	defer up.Close()
	c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
	if s.logger {
		log.Printf("[socks5] CONNECT %s ok", target)
	}
	relay(c, up)
}

func (s *socksServer) handshake(c net.Conn) error {
	var hdr [2]byte
	if _, err := io.ReadFull(c, hdr[:]); err != nil {
		return err
	}
	if hdr[0] != 5 {
		return fmt.Errorf("不支持的 SOCKS 版本 %d", hdr[0])
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return err
	}
	if s.user == "" {
		if !bytes.Contains(methods, []byte{0}) {
			c.Write([]byte{5, 0xFF})
			return errors.New("客户端不支持无认证")
		}
		if _, err := c.Write([]byte{5, 0}); err != nil {
			return err
		}
		return nil
	}
	if !bytes.Contains(methods, []byte{2}) {
		c.Write([]byte{5, 0xFF})
		return errors.New("客户端不支持用户名密码认证")
	}
	if _, err := c.Write([]byte{5, 2}); err != nil {
		return err
	}
	var v [2]byte
	if _, err := io.ReadFull(c, v[:]); err != nil {
		return err
	}
	ub := make([]byte, v[1])
	if _, err := io.ReadFull(c, ub); err != nil {
		return err
	}
	var pl [1]byte
	if _, err := io.ReadFull(c, pl[:]); err != nil {
		return err
	}
	pb := make([]byte, pl[0])
	if _, err := io.ReadFull(c, pb); err != nil {
		return err
	}
	if string(ub) != s.user || string(pb) != s.pass {
		c.Write([]byte{1, 1})
		return errors.New("认证失败")
	}
	c.Write([]byte{1, 0})
	return nil
}

func (s *socksServer) readRequest(c net.Conn) (string, error) {
	var hdr [4]byte
	if _, err := io.ReadFull(c, hdr[:]); err != nil {
		return "", err
	}
	if hdr[0] != 5 || hdr[1] != 1 {
		return "", fmt.Errorf("只支持 CONNECT（cmd=%d）", hdr[1])
	}
	var host string
	switch hdr[3] {
	case 1:
		var ip [4]byte
		if _, err := io.ReadFull(c, ip[:]); err != nil {
			return "", err
		}
		host = net.IP(ip[:]).String()
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(c, l[:]); err != nil {
			return "", err
		}
		b := make([]byte, l[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return "", err
		}
		host = string(b)
	case 4:
		var ip [16]byte
		if _, err := io.ReadFull(c, ip[:]); err != nil {
			return "", err
		}
		host = net.IP(ip[:]).String()
	default:
		return "", fmt.Errorf("未知地址类型 %d", hdr[3])
	}
	var pb [2]byte
	if _, err := io.ReadFull(c, pb[:]); err != nil {
		return "", err
	}
	return net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(pb[:])))), nil
}

// relayIdleTimeout 整条连接「双向都无数据」超过该时长即回收：
// 上游节点被墙/静默丢弃后，老连接不会再收到任何字节，及时释放 fd 并让客户端重连。
var relayIdleTimeout = 10 * time.Minute

// activityConn 在每次成功读写时刷新活动时间（用于整连接空闲判定）。
type activityConn struct {
	net.Conn
	last *int64
}

func (c *activityConn) touch(n int) {
	if n > 0 {
		atomic.StoreInt64(c.last, time.Now().UnixNano())
	}
}

func (c *activityConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.touch(n)
	return n, err
}

func (c *activityConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.touch(n)
	return n, err
}

func (c *activityConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func relay(a, b net.Conn) {
	var last int64
	atomic.StoreInt64(&last, time.Now().UnixNano())
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		io.Copy(dst, src)
		if c, ok := dst.(interface{ CloseWrite() error }); ok {
			c.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(&activityConn{Conn: a, last: &last}, &activityConn{Conn: b, last: &last})
	go cp(&activityConn{Conn: b, last: &last}, &activityConn{Conn: a, last: &last})
	interval := relayIdleTimeout / 20
	if interval < 10*time.Millisecond {
		interval = 10 * time.Millisecond
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for finished := 0; finished < 2; {
		select {
		case <-done:
			finished++
		case <-ticker.C:
			if time.Since(time.Unix(0, atomic.LoadInt64(&last))) > relayIdleTimeout {
				log.Printf("[relay] 空闲 %s 无数据，回收连接", relayIdleTimeout)
				a.Close()
				b.Close()
				return
			}
		}
	}
}

// ---------------------------------------------------------------- main

// defaultListen：Windows 版默认对其他应用开放端口（双击 start-socks5.bat 即用的场景），
// 其它平台保持仅本机。开放监听必须配 -auth，见 main 的启动门。
func defaultListen() string {
	if runtime.GOOS == "windows" {
		return "0.0.0.0:1080"
	}
	return "127.0.0.1:1080"
}

// listenIsLoopback 判断监听地址是否只对本机开放。空 host（":1080"）、0.0.0.0、
// [::] 及具体网卡 IP 都算对外开放——开放代理必须带认证，否则会被滥用。
func listenIsLoopback(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil || host == "" {
		return false
	}
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// watchParent 每 5s 检查父进程是否变化（被 init/subreaper 收养），变了就退出。
func watchParent() {
	parent := os.Getppid()
	t := time.NewTicker(5 * time.Second)
	defer t.Stop()
	for range t.C {
		if p := os.Getppid(); p != parent || p <= 1 {
			log.Printf("[parent] 父进程已退出（%d→%d），内核退出释放端口", parent, p)
			os.Exit(0)
		}
	}
}

func main() {
	var (
		listen   = flag.String("listen", defaultListen(), "SOCKS5 监听地址（Windows 默认 0.0.0.0:1080，非本机监听必须配 -auth）")
		region   = flag.String("region", "auto", "地区代码，auto 或逗号多选（hk,jp,tw,us）")
		nodePin  = flag.String("node", "", "固定节点 ip:port，跳过自动选择（探活失败回退自动 + 日志）")
		nodeFile = flag.String("node-file", defaultNodeFile(), "节点快照文件：-list-nodes 写入（0600），-node 从这里解析凭据")
		auth     = flag.String("auth", "", "SOCKS5 认证 user:pass，空=不认证")
		pkg      = flag.String("pkg", "com.proxima.dfm", "取节点目录用的包名")
		refresh  = flag.Duration("refresh", 15*time.Minute, "节点刷新间隔，0=不刷新")
		verbose  = flag.Bool("v", true, "详细日志")
		list     = flag.Bool("list-nodes", false, "打印节点后退出")
		asJSON   = flag.Bool("json", false, "配合 -list-nodes：输出 JSON（alive/latency_ms 为实测探活值）")
		regions  = flag.Bool("list-regions", false, "打印地区代码后退出")
		ver      = flag.Bool("version", false, "打印版本")
	)
	flag.Parse()

	if *ver {
		fmt.Println("ourplay-cli", version)
		return
	}

	// Android 壳注入：内核由 App 进程创建，父进程被系统杀掉后内核会成孤儿并继续占住
	// 监听端口（表现为「端口在听但没有任何响应」）。检测到被收养即自退释放端口。
	if os.Getenv("OURPLAY_PARENT_WATCH") == "1" {
		go watchParent()
	}

	p := newPool(*pkg, *region, *nodePin, *nodeFile)
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()

	if *list || *regions {
		if err := p.pkgNode(ctx); err != nil {
			log.Fatalf("取节点目录失败: %v", err)
		}
		if *regions {
			for _, r := range p.regions() {
				fmt.Println(r)
			}
			return
		}
		chosen := filterByRegion(p.nodes, *region)
		// 落盘全量目录快照：-node 另起进程时靠它解析节点凭据（服务端目录是随机子集）。
		if err := writeNodeSnapshot(*nodeFile, p.nodes); err != nil {
			log.Printf("[list] 写节点快照失败（-node 将只能匹配实时目录）: %v", err)
		}
		if *asJSON {
			// 探活需要 zs 票据；Alive/LatencyMS 全部来自真实隧道请求，不是目录字段。
			if err := p.fetchTicket(ctx); err != nil {
				log.Fatalf("取票失败（-json 探活需要）: %v", err)
			}
			enc := json.NewEncoder(os.Stdout)
			enc.SetIndent("", "  ")
			if err := enc.Encode(p.probeNodes(ctx, chosen)); err != nil {
				log.Fatalf("输出 JSON 失败: %v", err)
			}
			return
		}
		for _, n := range chosen {
			fmt.Printf("%-21s %-6s %-8s %s\n", n.addr(), n.Region, n.ISP, n.Method)
		}
		return
	}

	// 开放监听必须带认证：0.0.0.0 / 网卡 IP / [::] 无 -auth 一律拒绝启动，
	// 防止本机成为任何人都能用的开放代理。仅回环地址（127.0.0.1 / ::1 / localhost）可不认证。
	if !listenIsLoopback(*listen) && *auth == "" {
		log.Fatalf("拒绝启动：-listen %s 对本机以外开放，必须同时设置 -auth user:pass（或用 -listen 127.0.0.1:1080 仅本机）", *listen)
	}

	if *nodePin != "" {
		log.Printf("[node] 固定节点 %s（-node），跳过自动选择", *nodePin)
	}
	if err := p.resolve(ctx); err != nil {
		// 不退出：SOCKS5 照常监听，healthLoop 后台持续自愈（服务端抖动窗口结束后自动恢复）。
		log.Printf("[startup] 初始取节点失败（后台重试中）: %v", err)
	} else {
		n, _ := p.snapshot()
		log.Printf("ourplay-cli %s 节点 %s region=%s isp=%s", version, n.addr(), n.Region, n.ISP)
	}

	srv := &socksServer{
		pool:             p,
		logger:           *verbose,
		dial:             p.dialTunnel,
		handshakeTimeout: 15 * time.Second,
		dialTimeout:      25 * time.Second,
		maxConns:         256,
	}
	if *auth != "" {
		u, pw, ok := strings.Cut(*auth, ":")
		if !ok {
			log.Fatal("-auth 需要 user:pass 形式")
		}
		srv.user, srv.pass = u, pw
	}
	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatalf("监听失败: %v", err)
	}
	log.Printf("SOCKS5 监听 %s（region=%s auth=%v pkg=%s refresh=%s）",
		*listen, *region, *auth != "", *pkg, *refresh)

	go p.refreshLoop(context.Background(), *refresh)
	go p.healthLoop(context.Background())
	log.Fatal(srv.serve(ln))
}
