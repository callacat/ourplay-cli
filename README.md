# ourplay-cli

OurPlay 加速器协议自研客户端（单文件 Go，纯 stdlib，零外部依赖）。
不依赖模拟器、App、官方网关或任何第三方二进制，直接按协议联网取节点、建隧道、开 SOCKS5。

## 协议链路

```
POST https://api.ourplay.com.cn/apiservice/user/guestlogin        -> token
POST https://api.ourplay.com.cn/apiservice/deloydload/pkgnode     -> 节点池 + zsApiServer 地址
GET  http://<zsApiServer>/zsapi/v1?c=1&n=..&ri=300&s=..&t=..&ts=.. -> zs 票据
TCP  <node>:<port>  Shadowsocks 2017 AEAD 帧 + 自定义 preamble     -> 隧道
本地 SOCKS5（CONNECT only，TCP only）
```

要点（全部实测核对，详见 `../ourplay-protocol/PROTOCOL.md`）：

- `s=3530228387` 这类 `s` 参数是 **djb2_32**：`h=0x7a73; h=h*33+byte`，输入是
  `"c=1&n=<n>&ri=300&t=<t>&ts=<ts>"`。
- **`t` 参数内容不被校验**：任意值（甚至 `hello`）只要 `s` 与之一致都返回 200。
- preamble 明文结构（逐字节核对）：
  `E3 | domainLen | domain | port(BE16) | uidLen | "pkg:0,<16hex deviceId>" | ticketLen(BE16) | ticket`
- 隧道加密 = Shadowsocks 2017：`EVP_BytesToKey(MD5)` + `HKDF-SHA1("ss-subkey")` + AES-256-GCM，
  nonce 前 8 字节小端计数器；双向各自独立 salt。

## 用法

```bash
./ourplay-cli -listen 127.0.0.1:1080 -region hk
curl -x socks5h://127.0.0.1:1080 https://www.cloudflare.com/cdn-cgi/trace
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `-listen` | Windows `0.0.0.0:1080`，其它 `127.0.0.1:1080` | SOCKS5 监听地址 |
| `-region` | `auto` | 地区代码，支持逗号多选（`hk,jp,tw,us`） |
| `-node` | 空 | 固定节点 `ip:port`，跳过自动选择；探活失败/已下线则回退自动并打日志 |
| `-node-file` | `~/.ourplay/nodes.json` | 节点快照文件：`-list-nodes` 写入（0600），`-node` 从这里解析租约凭据 |
| `-auth` | 空 | SOCKS5 用户名密码认证 `user:pass` |
| `-pkg` | `com.proxima.dfm` | 取节点目录用的包名 |
| `-refresh` | `15m` | 节点刷新间隔，`0` = 不刷新 |
| `-v` | `true` | 详细日志 |

> **开放监听强制认证**：`-listen` 不是回环地址（`0.0.0.0` / `::` / 具体网卡 IP / `:1080`）
> 时必须同时给 `-auth user:pass`，否则直接拒绝启动——避免本机变成人人可用的开放代理。
> 仅 `127.0.0.1` / `::1` / `localhost` 可以不带认证。

### Windows：只开端口给其他应用（不改系统代理）

双击 `start-socks5.bat`（与 exe 放同一目录）即可：脚本提示输入 `user:pass`，
然后以 `-listen 0.0.0.0:1080 -auth user:pass -region hk` 启动，**不修改系统代理、
不接管系统流量**；其他应用/设备自行配 `socks5h://user:pass@<本机IP>:1080`。

```bat
start-socks5.bat                    :: 双击/命令行，提示输入账号密码
start-socks5.bat user pass          :: 或直接带参数
```

想接管系统全局流量才需要额外运行 `windows/set-proxy.ps1`（可选，`-Off` 还原）。

辅助命令：

```bash
./ourplay-cli -list-regions                  # 服务端当前提供的地区
./ourplay-cli -list-nodes -region hk         # 该地区节点（含 ISP/加密方式）
./ourplay-cli -list-nodes -json -region hk   # 机器可读 + 真实探活（alive/latency_ms）
./ourplay-cli -version
```

### 指定节点（`-node`）

服务端每次取目录只下发**随机短租约子集**（实测同一地区 5 次调用并集 56 个、两两几乎无重合），
所以「先列节点、再另起进程连接」时，选中的地址通常已不在新目录里。处理方式：

1. `-list-nodes`（含 `-json`）把本次全量目录写入 `-node-file`（默认 `~/.ourplay/nodes.json`，权限 0600，
   含短租约隧道凭据，勿外传）；
2. `-node <ip:port>` 先查实时目录，查不到再查快照，用快照里的凭据建隧道；
3. 实时目录与快照都找不到、或探活失败 → 打印 `[node] 固定节点 … 回退自动选择`，按原逻辑自动选路；
4. 固定节点生效后不再轮询其它候选（`candidates()` 只返回它），失效时自动回退。

```bash
./ourplay-cli -list-nodes -json -region hk        # 同时写快照
./ourplay-cli -listen 127.0.0.1:1080 -node 1.2.3.4:30001
```

## 构建

```bash
go vet ./... && go build ./...
go test ./...            # 含抓包实测向量的 djb2 / preamble 断言
```

交叉编译（已产出 6 平台，见 `dist/`）：

```bash
for t in linux/amd64 linux/arm64 windows/amd64 windows/arm64 darwin/amd64 darwin/arm64; do
  os=${t%/*}; arch=${t#*/}; ext=""; [ "$os" = windows ] && ext=".exe"
  CGO_ENABLED=0 GOOS=$os GOARCH=$arch go build -trimpath -ldflags "-s -w -X main.version=0.1.0" \
    -o "dist/ourplay-cli-$os-$arch$ext" .
done
```

## Android 壳

`android/` 是 Kotlin 薄壳（包名 `com.callacat.ourplay`，应用名「OurPlay 加速」）：

- VpnService 全流量接管（TUN → libhev-socks5-tunnel → 本机 SOCKS5 127.0.0.1:1080）
- **两种连接模式**（首页「连接模式」卡切换，两模式互斥，切换时自动停旧启新）：
  - **VPN 模式**（默认，现状不变）：TUN 全流量接管；
  - **仅端口模式**：只起 Go 内核监听 `0.0.0.0:<端口>`（默认 1080，可改），
    **不启 VpnService、不接管流量**；前台服务 + 常驻通知显示端口，页面显示
    `127.0.0.1:<端口>`（同机）与 `<局域网IP>:<端口>`（同网）及 SOCKS5 认证账号。
    由于对局域网开放，端口模式强制带认证（首次启动随机生成 `user:pass` 并持久化）；
    局域网 IP 需自行配 `socks5h://user:pass@<手机IP>:<端口>`，游戏等应用按 SOCKS5 代理填。
- Go 核心以 `jniLibs/<abi>/libourplay.so` 嵌入（nativeLibraryDir exec，绕 Android 10+ SELinux 限制）
- 单页 UI：地区卡片（香港/日本/台湾/美国/韩国/东南亚/欧洲）、大圆连接按钮、连接时长、上下行流量、经隧道实测延迟
- **白天/夜间主题**：跟随系统默认，可在首页「外观」切 跟随系统/白天/夜间（`AppCompatDelegate` + SharedPreferences，切换即时生效）；
  颜色走 `values/colors.xml`（白天）与 `values-night/colors.xml`（夜间）两套；白天按钮降饱和、发光改柔和阴影
- 地区列表带滚动暗示：左右渐变遮罩 + 分页点（点按跳转），一眼可见共 7 个地区
- **节点列表**：地区卡片下方「节点 · 自动选择」入口（长按地区卡片同效），列出该地区节点
  （ISP / `ip:port` / 实测延迟；不可用灰显），选中持久化；固定节点失效自动回退「自动选择」
- **分应用代理**：默认全量；可在「分应用代理」页勾选模式（仅选中应用走 VPN），列表带搜索，改选自动重启 VPN
- **检查更新**：首页版本号可点，有新版本显示 `v旧 → v新` 并可跳转下载；
  版本源由构建期 `-PupdateFeedUrl=<URL>` 注入（`BuildConfig.UPDATE_FEED_URL`），
  支持 GitHub Release API JSON（`tag_name`/`html_url`）或自定义 `{"version","url"}` 清单；
  3s 超时、失败静默、成功缓存 6h。未配置则关闭该功能。
  本仓公开后，仓库变量 `UPDATE_FEED_URL` 指向
  `https://api.github.com/repos/callacat/ourplay-cli/releases/tags/ci-latest`：
  ci-latest 是滚动预览（tag 本身不含版本号），App 从资产名 `ourplay-<version>-debug.apk` 取最高版本；
  手机网络直连 github.com 的 release 下载常超时（实测 16s 失败），故版本源走 api.github.com（实测 0.8s）。
  CI 同时在 ci-latest 附带 `ourplay-version.json`（`{"version","url"}` 清单），作为备用版本源
- DNS 走底层网络直连（隧道仅 TCP，UDP 不进 TUN），LAN / CGNAT 网段排除，内网管理面不失联
- 切换地区 = 重启隧道（Go 进程以新 `-region` 重启）
- **断联自愈**：VPN 模式下每 15s 经隧道做一次端到端探活（SOCKS5 CONNECT + TLS 握手），
  连续 3 次失败即整体重建（停 hev / 关 TUN / 重启内核）；网络切换（WiFi↔蜂窝）立即触发探测与重建；
  数据面不通时首页显示「重连中（自动恢复）」而非「已连接」，不再出现「假绿」

APK 由 CI 构建，push main 时覆盖发布到 **ci-latest**（滚动预览 prerelease，非发版）：
`https://github.com/callacat/ourplay-cli/releases/tag/ci-latest`。tag 发布时随正式 Release 附出。

## 节点自愈（服务端抖动）

服务端会出现整批节点同时抖动（TCP 能连、隧道不回数据）的窗口，客户端处理：

- **探活**：选节点前对候选做真实 `HEAD /generate_204`（隧道内 HTTP），任意字节返回才算活
- **全失败**：5/10/15s 退避重试（最多 3 次，30s 内），不再硬选死节点
- **健康巡检**：每 20s 对当前节点做一次真实隧道自检，失败立即重新取节点 →
  抖动窗口结束后 ≤60s 自愈，无需人工重启
- **启动兜底**：首轮取节点失败不退出，SOCKS5 照常监听、后台持续自愈
- 日志区分：`[resolve] 探活失败` / `[health] 隧道不可用` / `[health] 自愈成功：节点 …`

## CI / 发布

`.github/workflows/build.yml`：

1. `vet`：gofmt / go vet / go test / PowerShell 语法
2. `windows-smoke`：真 Windows runner 构建 exe → 起 SOCKS5（回环免认证 + `0.0.0.0` 带认证）
   → 无认证开放监听必须拒绝启动 → 经隧道取出口 IP
   → `set-proxy.ps1` 应用/还原注册表断言 → 退出释放端口
3. `build`：linux、windows、darwin × amd64/arm64 交叉编译（CGO_ENABLED=0）+ sha256
4. `android`：嵌入 `libourplay.so`（arm64/x86_64）→ gradle 打包 → 签名/版本三处同源断言
   → 发布 ci-latest → AVD 硬门（tun0 / native 进程 / SOCKS5 / 经隧道真实出口 IP ≠ 直连 + loc 校验）
5. tag `v*` → `release`：全部产物 + APK + sha256 发布

> 注：GitHub Actions artifact 配额（账户级）紧张，本仓不使用 `upload-artifact`；
> emulator 与构建同 job，滚动 APK 走 ci-latest release assets。

调试 APK versionName = `0.1.0-round<CI运行号>`，每次构建递增；签名 keystore 不入库，
由 CI Secret `OURPLAY_DEBUG_KEYSTORE_B64` 注入，保证跨次构建签名一致（`-r` 覆盖升级不卸载）。

## 已知限制

- **仅 TCP**：服务端 `routeMode=tcp_only` 且未启用 gate 模式，UDP（游戏语音/联机）不可用。
- **节点短租约**：节点地址每次请求都可能变；见上文「节点自愈」处理抖动窗口。
- **guest 档位**：只能拿普通线路，`viphk` 等高速线路需账号权益。
- **风控**：同一设备标识高频拉取节点目录会把地址替换成占位 `10.0.0.1`。
- 节点密码/票据只在内存中使用，不落盘、不打印。

## 免责

仅用于自有网络的协议研究与连通性测试。请遵守服务条款与当地法律法规。
