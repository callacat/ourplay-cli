# Changelog

本项目的重要变更记录于此。格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [SemVer](https://semver.org/lang/zh-CN/)。

## [Unreleased]

## [1.1.4] - 2026-12-01

### Fixed

- **VPN 模式断联不自愈 / UI 假绿（CMP-513，东哥真机三场景：前台长跑 / 切后台 / 换网）**：
  - VPN 模式补齐数据面看门狗：每 15s 经 SOCKS5 CONNECT `www.gstatic.com:443` 并做真实 TLS 握手
    端到端探活（总预算 8s；不用 80 端口——实测节点对 80 支持不一致会假失败），
    连续 3 次失败即**完全重建**（停 hev/关 TUN/停内核 → 重建 TUN → 重启内核）；
    此前该看门狗只在「仅端口模式」存在，VPN 模式完全没有覆盖。
  - 注册网络变化回调（`registerDefaultNetworkCallback` + 全量 INTERNET 网络回调兜底），
    换网（WiFi↔蜂窝）立即触发一次探测，失败立即重建，不再等 15s 轮询。
  - UI 真实健康态：新增 `OurplayRuntime.healthy`，连接判定改为「内核在听（ready）**且**数据面探测通
    （healthy）」；数据面死亡时显示「重连中（自动恢复）」而非「已连接」，延迟数字置「—」，
    不再出现「显示已连接、实际无网」。
  - 可观测：重建时打 `[watchdog] rebuild reason=<why> ok=<bool>` 并记录最近一次重建原因。

### Changed

- CI：ci-latest 滚动预览只保留最新 APK（此前历史资产按次 +22MB 无限堆积）。

## [1.1.3] - 2026-12-01

### Fixed

- **加速后地区卡片的延迟数字被裁切（东哥真机反馈）**：卡片内容（旗 22sp + 地区名 15sp +
  延迟 11sp + 内边距）实际需要约 91dp，1.1.2 把卡片压到 88dp 后 `LinearLayout` 把最后一行
  压成半个字高（实测 23px/44px）。卡片高度 88→**96dp**、行距 7/3→5/2dp，延迟行恢复完整高度。

### Changed

- **节点入口下移**：与地区分页点之间留白 4→**24dp**，不会紧贴地区卡片。

## [1.1.2] - 2026-12-01

### Changed

- **主界面尺寸与可点性调整（东哥真机反馈）**：
  - 连接开关圆按钮 150→**122dp**（外圈光晕 172→140dp，图标 30→26dp、文字 18→16sp）；
  - 地区卡片 88×102→**76×88dp**（滚动渐变遮罩同步），腾出首屏纵向空间；
  - 节点入口 12→**16sp**、版本号 10→**14sp**，两个入口触控高度均 **≥48dp**（原来字太小、难点中）。
  - **分应用代理 / 外观 两张卡片严格对齐**：等高（`match_parent`，行高由较高者决定）、
    标题强制单行（`ellipsize`，避免「分应用代理」换行把副标题顶下去）、文本列左右留白统一，
    两卡图标/标题/副标题/箭头逐项同基线。

## [1.1.1] - 2026-12-01

### Fixed

- **仅端口模式断连**（东哥 realme 实测）：
  - 保活改 **AlarmManager 系统级兜底**（每 30min 检查并拉起内核），不再依赖 App 主进程存活；
    这正是旧实现（进程内 watchdogThread）兜不住 ColorOS 杀进程的根因。
  - `BOOT_COMPLETED` 开机自启 + `MainActivity.onResume` 补挂（force-stop 清挂起闹钟是系统行为）。
  - 切回 VPN 模式自动取消闹钟，不与 VpnService 抢端口。
  - **去掉 WakeLock**（实测耗电明显），存活判定改用内核进程存在性（端口探测会被冻结内核误判为存活）。
  - 内核停止改强制 `pkill -9`（冻结内核占端口导致看门狗重启失败）。
- 长连接可持续性：accept 分级退避 / 并发上限 / relay 空闲超时 / 节点切换时断旧隧道。
- 「端口在听但不响应」：建连总超时、accept 退避、孤儿自退。


### Fixed

- **仅端口模式「用一段时间后连不上 / 端口在听但不响应」加固（CMP-493 复测打回）**：
  - SOCKS5 CONNECT 建连增加总预算 25s，单节点建连超时 5s（此前逐候选 10s、无总上限，
    节点抖动时可拖到分钟级，客户端表现与「卡死」无异）；握手/请求读取 15s 超时；
  - accept 错误分级：临时错误（fd 耗尽、连接被重置等）退避重试，只有 listener 真关闭才退出，
    退出前 `Close()`，不再留下「还在 LISTEN 但没人 accept」的假活状态；
  - 并发连接上限 256，超限快速拒绝并记日志（不再静默耗尽 fd）；
  - relay 增加整连接空闲超时（双向 10 分钟无数据即回收），半关闭/静默丢包不再永久占 fd；
  - 节点切换时主动断开所有在用隧道，逼客户端重连到新节点（对应「TG 用一阵子连不上、
    重建客户端才恢复」的症状）；
  - 内核检测父进程退出即自退（Android 壳注入 `OURPLAY_PARENT_WATCH=1`），杜绝孤儿内核占着端口不响应；
  - Android 仅端口模式加进程内内核看门狗（15s 探测、连续 3 次无响应自动重启内核）；
    停止内核 SIGTERM 2s 未退则 `destroyForcibly`。
  - 回归测试：dial 卡死快速回错、连→断→再连 10 次、长连接期间新连接可用、空闲回收、节点切换断隧道。
- **仅端口模式保活改 AlarmManager 兜底（CMP-499，移植 ccspeed CMP-495）**：
  进程内看门狗线程在主进程被 ColorOS 回收时一起死，round44 实测仍断。新增
  `PortKeepaliveReceiver` + `OurplayPortKeepalive`：`setExactAndAllowWhileIdle` 每 **30 分钟**
  （非唤醒型，ccspeed 实测 10min+WAKEUP 耗电明显）检查内核进程是否存活，掉了且模式仍是
  「仅端口」才重新拉起；被 ROM 拒绝起前台服务时降级只拉内核（关闭父进程监护防被收养自退）；
  切回 VPN / 用户断开时同步取消闹钟，绝不与 VpnService 抢端口；BOOT_COMPLETED 开机自启；
  精确闹钟被 Android 13+ 拒绝时自动退 `setAndAllowWhileIdle`。force-stop 清闹钟由
  `MainActivity.onResume` 补挂。同时去掉 452b606 引入的 `PARTIAL_WAKE_LOCK`（耗电主因）。

## [1.1.0] - 2026-11-30

### Added

- **开放 SOCKS5 端口给其他应用（CMP-493）**：
  - CLI：Windows 默认 `-listen 0.0.0.0:1080`（其它平台仍为 `127.0.0.1:1080`）；
    **非回环监听强制 `-auth user:pass`**，空认证直接拒绝启动（防开放代理）；
  - Windows 新增 `start-socks5.bat`：双击提示输入账号密码后以 `0.0.0.0:1080` 启动，
    **不修改系统代理**；`set-proxy.ps1` 保持为可选的系统代理开关；
  - Android 新增**仅端口模式**（首页「连接模式」卡切换，与 VPN 模式互斥）：
    只起 Go 内核监听 `0.0.0.0:<端口>`（默认 1080，可改），不启 VpnService；
    前台服务常驻通知显示端口；页面显示同机/同网可连地址与局域网 IP；
    开放监听强制认证（首次随机生成 `user:pass` 并持久化）；
  - CI：Windows smoke 增加「`0.0.0.0` 带认证可连 / 无认证拒绝启动」门禁，
    Release 附 `start-socks5.bat`。

## [1.0.3] - 2026-11-30

### Added

- **支持选择具体节点**（原来只能选地区，节点由客户端内部自选、用户不可见）：
  - CLI `-node <ip:port>`：固定节点，跳过自动选择（探活失败回退自动 + 明确日志）
  - CLI `-list-nodes -json`：机器可读输出 `{server, port, isp, region, alive, latency_ms}`，延迟为实测探活
  - App 节点列表页：地区卡片下「节点 · ip:port ›」入口 → 列表显示 ISP + ip:port + 实测延迟（颜色分级）
    + 「自动选择（默认）」；选择持久化，节点失效自动回退

## [1.0.2] - 2026-11-30

### Changed

- 分应用代理列表每项显示包名（名称下 12sp 灰色小字），同名应用可区分；搜索本就匹配包名。

### Fixed

- 设置入口改**并排两张卡**：原来两行全宽卡在 1080×1920@480dpi 下差约 100px，
  「外观」入口被挤出屏幕需滚动才能看到（实测 uiautomator）。并排后两张卡均完整可见，
  实测高度 55dp（≥48dp 触控底线），值文本单行省略。
- `PerAppConfig.summary()` 去掉与卡片标题重复的「分应用代理：」前缀。

## [1.0.1] - 2026-11-30

### Changed

- **设置入口改为整行卡片**：分应用代理 / 外观从 12sp 小字改成 `minHeight=72dp` 可点卡片
  （24dp 图标 + 15sp 标题 + 13sp 当前值 + 右箭头），触控目标 ≥48dp（CI AVD 门断言），
  解决「不明显、不好点、太小」。
- 新增 `ic_shield` / `ic_theme` vector 图标。

### Fixed

- 分应用代理页应用列表改后台加载，修复慢盘设备首次进入 ANR（CMP-491）。

## [1.0.0] - 2026-11-30

首个正式版：协议自研、全平台、Android 壳功能完整。

### Added

- **协议客户端（单文件 Go，纯 stdlib 零依赖）**
  - guest 会话 → 节点目录 → zs 票据 → Shadowsocks 2017 AEAD 隧道（完整链路见 README）
  - SOCKS5 TCP 出口；`-auth` 用户名口令；`-refresh` 定时换节点
  - 7 个地区：`hk` `jp` `tw` `us` `kr` `sea`（新加坡）`eu`（德国）
  - 节点抖动自愈：探活全失败退避重试、首连健康自检、启动失败不退出
- **Android 壳（VpnService 全流量接管）**
  - 深色 / 白天双主题，三档切换（跟随系统 / 白天 / 夜间），SharedPreferences 持久化
  - 地区卡片横向滑动 + 分页点提示（7 地区）
  - 检查更新：GitHub Release API，版本比较 + 一键跳转
  - 分应用代理：全量 / 白名单（`addAllowedApplication`），应用列表搜索
- **跨平台产物**：linux / windows / darwin × amd64 / arm64，静态交叉编译
- **CI**：`vet`（gofmt/vet/test）→ `build`（6 平台）→ `windows-smoke`（真 Windows runner 端到端）→ `android`（编 libourplay.so + gradle + 签名/版本三处断言 + AVD 硬门）→ tag `v*` 触发 `release`

### 已知限制

- 仅 TCP：服务端 `routeMode=tcp_only`，UDP 不可用（游戏联机/语音不支持）
- 仅 guest 会话：未实现账号登录（协议无登录端点，VIP 线路不可用）
- 节点为短租约：服务端存在整批抖动窗口，客户端已做退避重试
