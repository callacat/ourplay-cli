#!/usr/bin/env bash
# ourplay-cli Android AVD 验收链：装机 → VpnService 授权 → 硬门判据 → 停止释放。
# 在 CI 由 reactivecircus/android-emulator-runner 的 script: 调起（adb 已在 PATH）。
#
# 硬门（任一失败 exit 1）：tun0 接管 / libourplay.so 进程存活 / SOCKS5 1080 监听 /
# 经 SOCKS5 从外部服务取到真实出口 IP 且 ≠ 直连出口。
# 出口 IP 只能来自外部服务；核心日志里的节点地址禁止当出口证据。
set -uo pipefail

[ "${AVD_VERIFY_FAST:-0}" = "1" ] && sleep() { :; }

PKG=com.callacat.ourplay
SOCKS_PORT=1080
# /proc/net/tcp 端口是 4 位十六进制：1080 = 0x0438
SOCKS_HEX=":0438 "
APK=${APK_PATH_OVERRIDE:-}
if [ -z "$APK" ]; then
    shopt -s nullglob
    candidates=(app/build/outputs/apk/debug/ourplay-*-debug.apk)
    shopt -u nullglob
    if [ "${#candidates[@]}" -ne 1 ]; then
        echo "FATAL: 期望恰好 1 个 debug APK，实际 ${#candidates[@]} 个：${candidates[*]:-<none>}" >&2
        exit 1
    fi
    APK="${candidates[0]}"
fi
echo "APK=$APK"
EGRESS_URL=${EGRESS_URL:-https://www.cloudflare.com/cdn-cgi/trace}
EXPECT_LOC=${EXPECT_LOC:-HK}
SHOTS="$(cd "$(dirname "$0")" && pwd)/screenshots"
mkdir -p "$SHOTS"

say() { echo "=== $* ==="; }
FAILURES=()
fail() { echo "FAIL: $*"; FAILURES+=("$*"); }

capture_main() {
    adb shell am force-stop "$PKG" >/dev/null 2>&1
    adb shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
    sleep 3
    adb exec-out screencap -p > "$SHOTS/main-dark.png" 2>/dev/null
    echo "screenshot: $SHOTS/main-dark.png ($(stat -c%s "$SHOTS/main-dark.png" 2>/dev/null || echo 0) bytes)"
    adb shell uiautomator dump /sdcard/du.xml >/dev/null 2>&1
    adb pull /sdcard/du.xml "$SHOTS/main-dark.xml" >/dev/null 2>&1
}

# 设置入口卡片硬门：dump 里 bounds 是物理像素，48dp = 48 * density / 160 px。
# 两个入口必须是 clickable=true 且高度 ≥48dp（布局 minHeight 72dp 留余量）。
check_entry_rows() {
    python3 - "$1" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET
dump, density = sys.argv[1], int(sys.argv[2])
need = 48 * density / 160.0
try:
    root = ET.parse(dump).getroot()
except Exception as e:
    print(f"FAIL: uiautomator dump 不可解析（{e}）")
    sys.exit(1)
nodes = {}
for n in root.iter("node"):
    rid = n.get("resource-id") or ""
    if rid:
        nodes[rid] = n
ok = True
for name in ("perAppRow", "appearanceRow"):
    rid = f"com.callacat.ourplay:id/{name}"
    n = nodes.get(rid)
    if n is None:
        print(f"FAIL: 未找到入口节点 {rid}")
        ok = False
        continue
    x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", n.get("bounds", "")))
    h = y2 - y1
    print(f"{name}: bounds={n.get('bounds')} clickable={n.get('clickable')} "
          f"height={h}px ({h * 160 // density}dp)")
    if n.get("clickable") != "true":
        print(f"FAIL: {name} 不可点击")
        ok = False
    if h < need:
        print(f"FAIL: {name} 高度 {h}px < 48dp（{need:.0f}px @ density {density}）")
        ok = False
sys.exit(0 if ok else 1)
PY
}

# dump 后断言给定文本全部出现（可带重试：页面跳转/弹窗有动画延迟）
wait_ui_text() {
    local dump=$1; shift
    local i pat
    for i in 1 2 3 4 5; do
        adb shell uiautomator dump "/sdcard/$dump" >/dev/null 2>&1
        adb pull "/sdcard/$dump" "/tmp/$dump" >/dev/null 2>&1
        for pat in "$@"; do
            grep -q -- "$pat" "/tmp/$dump" 2>/dev/null || { pat=""; break; }
        done
        [ -n "$pat" ] && return 0
        sleep 1
    done
    return 1
}

is_ip() {
    local v=$1
    [[ "$v" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]] && return 0
    [[ "$v" == *:* && "$v" =~ ^[0-9a-fA-F:]+$ ]]
}

tap_via_uiautomator() {
    local dump="$1"; shift
    adb shell uiautomator dump "/sdcard/${dump}" >/dev/null 2>&1
    adb pull "/sdcard/${dump}" "/tmp/${dump}" >/dev/null 2>&1
    python3 - "$dump" "$@" <<'PY'
import re, subprocess, sys
dump = sys.argv[1]
try:
    xml = open(f'/tmp/{dump}').read()
except Exception:
    sys.exit(1)
for txt in sys.argv[2:]:
    if txt.startswith("@id/"):
        pat = rf'resource-id="[^"]*{re.escape(txt[4:])}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    else:
        pat = rf'text="{re.escape(txt)}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    m = re.search(pat, xml)
    if m:
        x = (int(m.group(1)) + int(m.group(3))) // 2
        y = (int(m.group(2)) + int(m.group(4))) // 2
        print(f"tap {txt} at ({x},{y})")
        subprocess.run(["adb", "shell", "input", "tap", str(x), str(y)], check=True)
        sys.exit(0)
print(f"button not found among {sys.argv[2:]}")
sys.exit(1)
PY
}

# 只认 ourplay 原生可执行（libourplay.so）。Kotlin 壳进程也叫 com.callacat.ourplay，
# 不能 grep 包名，否则 native 死了壳还在会误判 PASS。
native_pids() {
    adb shell "ps -A 2>/dev/null | grep -E 'libourplay\.so' | grep -v grep" | tr -d '\r'
}

socks5_listen() {
    adb shell "grep -i '${SOCKS_HEX}' /proc/net/tcp /proc/net/tcp6 2>/dev/null" | tr -d '\r'
}

tun0_up() {
    adb shell "ip -o addr show tun0 2>/dev/null" | tr -d '\r'
}

say "adb devices"
adb devices
say "wait-for-device"
adb wait-for-device
say "unlock + 保持唤醒"
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true

say "install APK"
adb install -r "$APK" || fail "APK 安装失败"

# 预授权通知权限：Android 13+ 首次启动会弹系统授权框（GrantPermissionsActivity），
# 挡住主界面 uiautomator 断言。壳首次进入也会自行申请，这里只是在 CI 里预置。
adb shell "pm grant $PKG android.permission.POST_NOTIFICATIONS" >/dev/null 2>&1 || true

# 预置 Doze 白名单：否则点「连接」后 MainActivity 会拉起电池优化引导页，
# 该页落在同一 task 栈顶，后续 uiautomator 点不到「连接」。
adb shell "dumpsys deviceidle whitelist +$PKG" >/dev/null 2>&1 || true
adb shell "cmd deviceidle whitelist +$PKG" >/dev/null 2>&1 || true

say "launch MainActivity + 主界面截图（深色）"
adb shell am start -W -n "$PKG/.MainActivity"
sleep 5
capture_main

say "UI 硬门：设置入口卡片 ≥48dp + 点击进入分应用页/外观对话框"
DENSITY=$(adb shell wm density 2>/dev/null | sed -n 's/.*Physical density: *\([0-9]*\).*/\1/p' | head -1)
[ -z "$DENSITY" ] && DENSITY=420
echo "density=${DENSITY}dpi"
# 小屏（如 AVD 320x640dp）首屏放不下两张卡片，外层 ScrollView 本来就允许滚动：
# 先滚到底部再断言完整节点，避免把「被屏幕裁掉」误判成「卡片高度不够」。
adb shell input swipe 300 450 300 150 300
sleep 1
adb shell uiautomator dump /sdcard/ui_scrolled.xml >/dev/null 2>&1
adb pull /sdcard/ui_scrolled.xml "$SHOTS/main-dark-scrolled.xml" >/dev/null 2>&1
adb exec-out screencap -p > "$SHOTS/main-dark-scrolled.png" 2>/dev/null
echo "screenshot: $SHOTS/main-dark-scrolled.png ($(stat -c%s "$SHOTS/main-dark-scrolled.png" 2>/dev/null || echo 0) bytes)"
check_entry_rows "$SHOTS/main-dark-scrolled.xml" "$DENSITY" || fail "设置入口卡片触控目标 <48dp 或不可点击"

if tap_via_uiautomator ui_perapp.xml "分应用代理"; then
    if wait_ui_text ui_perapp2.xml "仅选中应用走 VPN"; then
        echo "PASS: 点击「分应用代理」进入选择页"
    else
        fail "点击「分应用代理」未进入选择页"
    fi
    adb shell input keyevent 4
    sleep 1
else
    fail "uiautomator 未找到「分应用代理」入口节点"
fi

if tap_via_uiautomator ui_appearance.xml "外观"; then
    # 副标题只会显示当前档位（三选一），同时出现「白天」「夜间」= 外观对话框已弹出
    if wait_ui_text ui_appearance2.xml "白天" "夜间"; then
        echo "PASS: 点击「外观」弹出外观对话框"
    else
        fail "点击「外观」未弹出外观对话框"
    fi
    adb shell input keyevent 4
    sleep 1
else
    fail "uiautomator 未找到「外观」入口节点"
fi

say "节点列表：入口 → 列表页 → 实测延迟/不可用 → 截图"
# 回到页面顶部：节点入口在地区卡片下方，上面的断言可能已把页面滚到底部
adb shell input swipe 300 150 300 600 300 >/dev/null 2>&1
sleep 1
if tap_via_uiautomator ui_nodeentry.xml "@id/nodeEntry"; then
    NODES_OPEN=0
    for i in {1..10}; do
        if wait_ui_text ui_nodes.xml "自动选择（默认）"; then NODES_OPEN=1; break; fi
        sleep 2
    done
    if [ "$NODES_OPEN" = "1" ]; then
        echo "PASS: 「节点」入口进入节点列表页（自动选择项可见）"
        # 探活是真实隧道请求：12 节点并发 8 约 2 批，单节点最长 ~12s，给 150s
        NODES_READY=0
        for i in {1..50}; do
            adb shell uiautomator dump /sdcard/ui_nodes2.xml >/dev/null 2>&1
            adb pull /sdcard/ui_nodes2.xml /tmp/ui_nodes2.xml >/dev/null 2>&1
            if grep -qE '加载节点失败|[0-9]+ ms|不可用' /tmp/ui_nodes2.xml 2>/dev/null; then NODES_READY=1; break; fi
            sleep 3
        done
        adb exec-out screencap -p > "$SHOTS/node-list.png" 2>/dev/null
        echo "screenshot: $SHOTS/node-list.png ($(stat -c%s "$SHOTS/node-list.png" 2>/dev/null || echo 0) bytes)"
        if grep -q '加载节点失败' /tmp/ui_nodes2.xml 2>/dev/null; then
            echo "WARN: 节点列表加载失败（AVD 环境到 api.ourplay.com.cn 不通）——截图留证，不计 PASS"
        elif [ "$NODES_READY" = "1" ]; then
            N_ROWS=$(grep -oE '[0-9]+ ms|不可用' /tmp/ui_nodes2.xml | wc -l)
            echo "PASS: 节点列表已渲染实测结果（${N_ROWS} 行延迟/不可用）"
        else
            fail "节点列表 150s 内未出现实测结果"
        fi
        adb shell input keyevent 4
        sleep 1
    else
        fail "「节点」入口未进入节点列表页"
    fi
else
    fail "uiautomator 未找到「节点」入口"
fi

say "tap 连接 -> VpnService.prepare 弹窗"
if ! tap_via_uiautomator ui.xml "连接" "Connect"; then
    echo "WARN: uiautomator 未命中，用中心坐标兜底"
    SIZE=$(adb shell wm size | head -1 | awk '{print $NF}')
    W=$(echo "${SIZE%%x*}"); H=$(echo "${SIZE##*x}")
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell input tap $((W/2)) $((H/2))
fi
sleep 2

say "tap 授权对话框（OK/确定/允许/Allow）"
AUTH_TAPPED=0
for i in 1 2 3 4 5; do
    if tap_via_uiautomator "ui2_${i}.xml" "OK" "确定" "允许" "Allow"; then
        AUTH_TAPPED=1
        echo "authorization tapped at attempt $i"
        break
    fi
    sleep 2
done
if [ "$AUTH_TAPPED" = "0" ]; then
    echo "WARN: 授权弹窗按钮未出现，尝试中心坐标兜底"
    SIZE=$(adb shell wm size | head -1 | awk '{print $NF}')
    W=$(echo "${SIZE%%x*}"); H=$(echo "${SIZE##*x}")
    adb shell input tap $((W/2)) $((H/2))
fi
sleep 3

say "logcat / 核心启动日志"
adb logcat -d -s ourplay-runtime:D ourplay-vpn:D ourplay-main:D | tail -80
adb logcat -d | grep -iE "libourplay|ourplay-cli|VpnService|avc:.*denied|AndroidRuntime" | tail -40

say "硬门：tun0 / libourplay.so / SOCKS5 127.0.0.1:${SOCKS_PORT}（最多等 120s）"
TUN0=""; NATIVE=""; SOCKS=""
for i in {1..60}; do
    TUN0=$(tun0_up)
    NATIVE=$(native_pids)
    SOCKS=$(socks5_listen)
    if [ -n "$TUN0" ] && [ -n "$NATIVE" ] && [ -n "$SOCKS" ]; then
        echo "core gates ready after $((i * 2))s"
        break
    fi
    sleep 2
done
echo "--- tun0 ---";   echo "${TUN0:-<none>}"
echo "--- native ---"; echo "${NATIVE:-<none>}"
echo "--- socks5 ---"; echo "${SOCKS:-<none>}"
[ -n "$TUN0" ]   || fail "tun0 未接管"
[ -n "$NATIVE" ] || fail "ourplay-cli native 进程未存活（未见 libourplay.so）"
[ -n "$SOCKS" ]  || fail "SOCKS5 127.0.0.1:${SOCKS_PORT} 未监听"

# 连接成功后的 UI 截图（状态灯应为绿色「已连接」）
sleep 2
adb exec-out screencap -p > "$SHOTS/main-connected.png" 2>/dev/null
echo "screenshot: $SHOTS/main-connected.png ($(stat -c%s "$SHOTS/main-connected.png" 2>/dev/null || echo 0) bytes)"

EGRESS_SKIPPED=0
DIRECT_IP=""
say "硬门：经 SOCKS5 从外部服务取真实出口（$EGRESS_URL）"
if ! command -v curl >/dev/null 2>&1; then
    fail "runner 无 curl，无法验证真实出口"
fi
for i in 1 2 3; do
    DIRECT_IP="$(curl -s -m 20 "$EGRESS_URL" 2>/dev/null | sed -n 's/^ip=//p' | head -1 | tr -d '\r\n ')"
    is_ip "$DIRECT_IP" && break
    echo "direct egress attempt $i failed (${DIRECT_IP:-empty})"
    sleep 3
done
echo "直连出口基线 (runner/AVD NAT): ${DIRECT_IP:-<empty>}"

if ! is_ip "$DIRECT_IP"; then
    echo "SKIP: 直连出口不可达 —— 模拟器环境无外网，出口门本次跳过（不得记为 PASS）"
    EGRESS_SKIPPED=1
elif [ -z "$SOCKS" ]; then
    fail "SOCKS5 未监听，无法验证真实出口"
else
    TUNNEL_TRACE=""
    adb forward tcp:$SOCKS_PORT tcp:$SOCKS_PORT >/dev/null 2>&1
    # 节点选路 + 首连可能几十秒，给 120s 窗口
    for i in {1..20}; do
        TUNNEL_TRACE=$(curl -s -m 20 --socks5-hostname 127.0.0.1:$SOCKS_PORT "$EGRESS_URL" 2>/dev/null | tr -d '\r')
        if echo "$TUNNEL_TRACE" | grep -q '^ip='; then break; fi
        echo "socks5 egress attempt $i/20 failed"
        sleep 5
    done
    adb forward --remove tcp:$SOCKS_PORT >/dev/null 2>&1
    TUNNEL_IP=$(echo "$TUNNEL_TRACE" | sed -n 's/^ip=//p' | head -1 | tr -d '\r\n ')
    TUNNEL_LOC=$(echo "$TUNNEL_TRACE" | sed -n 's/^loc=//p' | head -1 | tr -d '\r\n ')
    echo "经 SOCKS5 出口 IP: ${TUNNEL_IP:-<empty>} loc=${TUNNEL_LOC:-<empty>}"
    if ! is_ip "$TUNNEL_IP"; then
        # 区分「环境到节点不通」与「App 假通」：runner 直连节点端口都不通 ⇒ 环境限制，显式 SKIP。
        NODE_ADDR=$(adb logcat -d 2>/dev/null | grep -oE '节点 [0-9.]+:[0-9]+' | tail -1 | awk '{print $2}')
        if [ -n "$NODE_ADDR" ] && ! timeout 6 bash -c "exec 3<>/dev/tcp/${NODE_ADDR%:*}/${NODE_ADDR#*:}" 2>/dev/null; then
            echo "SKIP: 节点 $NODE_ADDR 从 runner 不可达 —— 环境限制，出口门 SKIP（不计 PASS）"
            EGRESS_SKIPPED=1
        else
            echo "runner 到节点 ${NODE_ADDR:-unknown} 可达（或未解析到节点）"
            fail "经 SOCKS5 取出口 IP 失败（TCP 假通/数据零返回）"
        fi
    elif [ "$TUNNEL_IP" = "$DIRECT_IP" ]; then
        fail "经 SOCKS5 的出口 IP 与直连相同（$TUNNEL_IP），未真正经隧道出网"
    else
        echo "PASS: 隧道出口 $TUNNEL_IP ≠ 直连 $DIRECT_IP"
        if [ -n "$TUNNEL_LOC" ]; then
            echo "出口地区 loc=$TUNNEL_LOC（期望 ${EXPECT_LOC}）"
            [ "$TUNNEL_LOC" = "$EXPECT_LOC" ] \
                && echo "PASS: 出口地区与所选地区一致" \
                || echo "WARN: 出口地区 $TUNNEL_LOC ≠ 期望 $EXPECT_LOC（线路调度以服务端为准）"
        fi
    fi
fi

say "停止：force-stop 后 tun0 必须释放"
adb shell "am force-stop $PKG" 2>/dev/null || true
sleep 3
if adb shell "ip -o addr show tun0" 2>/dev/null | grep -q "tun0"; then
    fail "停止后 tun0 仍在"
else
    echo "stop: tun0 已释放 OK"
fi

say "结果"
if [ "${#FAILURES[@]}" -gt 0 ]; then
    echo "RESULT: FAIL（${#FAILURES[@]} 项硬门未过）"
    for f in "${FAILURES[@]}"; do echo "  - $f"; done
    exit 1
fi
if [ "$EGRESS_SKIPPED" = "1" ]; then
    echo "RESULT: SKIP（核心 3 门通过；出口门 SKIP：环境无外网，未验证真实出口，不计 PASS）"
    exit 0
fi
echo "RESULT: PASS（核心 3 门 + SOCKS5 真实出口均通过）"