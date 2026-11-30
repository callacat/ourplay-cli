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
| `-listen` | `127.0.0.1:1080` | SOCKS5 监听地址 |
| `-region` | `auto` | 地区代码，支持逗号多选（`hk,jp,tw,us`） |
| `-auth` | 空 | SOCKS5 用户名密码认证 `user:pass` |
| `-pkg` | `com.proxima.dfm` | 取节点目录用的包名 |
| `-refresh` | `15m` | 节点刷新间隔，`0` = 不刷新 |
| `-v` | `true` | 详细日志 |

辅助命令：

```bash
./ourplay-cli -list-regions            # 服务端当前提供的地区
./ourplay-cli -list-nodes -region hk   # 该地区节点（含 ISP/加密方式）
./ourplay-cli -version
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
- Go 核心以 `jniLibs/<abi>/libourplay.so` 嵌入（nativeLibraryDir exec，绕 Android 10+ SELinux 限制）
- 单页深色 UI：地区卡片（香港/日本/台湾/美国/韩国）、大圆连接按钮、连接时长、上下行流量、经隧道实测延迟
- DNS 走底层网络直连（隧道仅 TCP，UDP 不进 TUN），LAN / CGNAT 网段排除，内网管理面不失联
- 切换地区 = 重启隧道（Go 进程以新 `-region` 重启）

APK 由 CI 构建（artifact `app-debug-apk`），tag 发布时随 Release 附出。

## CI / 发布

`.github/workflows/build.yml`：

1. `vet`：gofmt / go vet / go test / PowerShell 语法
2. `build`：linux、windows、darwin × amd64/arm64 交叉编译（CGO_ENABLED=0）+ sha256
3. `android`：嵌入 `libourplay.so`（arm64/x86_64）→ gradle 打包 → 签名/版本三处同源断言
4. `android-emulator`：AVD 硬门（tun0 / native 进程 / SOCKS5 / 经隧道真实出口 IP ≠ 直连）
5. tag `v*` → `release`：全部产物 + APK + sha256 发布

调试 APK versionName = `0.1.0-round<CI运行号>`，每次构建递增；签名 keystore 不入库，
由 CI Secret `OURPLAY_DEBUG_KEYSTORE_B64` 注入，保证跨次构建签名一致（`-r` 覆盖升级不卸载）。

## 已知限制

- **仅 TCP**：服务端 `routeMode=tcp_only` 且未启用 gate 模式，UDP（游戏语音/联机）不可用。
- **节点短租约**：节点地址每次请求都可能变，且存在整批节点同时不可用的窗口；
  启动与刷新时会对候选节点探活（`HEAD /generate_204`），全部失败时退回首个候选。
- **guest 档位**：只能拿普通线路，`viphk` 等高速线路需账号权益。
- **风控**：同一设备标识高频拉取节点目录会把地址替换成占位 `10.0.0.1`。
- 节点密码/票据只在内存中使用，不落盘、不打印。

## 免责

仅用于自有网络的协议研究与连通性测试。请遵守服务条款与当地法律法规。
