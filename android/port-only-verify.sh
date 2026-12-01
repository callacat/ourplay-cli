#!/usr/bin/env bash
# CMP-499 仅端口模式 + AlarmManager 保活 AVD 硬门（跑在 avd-verify.sh 之后：App 已停止、模式为默认 VPN）：
#   1) 切「仅端口模式」→ 连接 → 内核监听 0.0.0.0:1080 且不建 tun0
#   2) 服务是前台服务；AlarmManager 已挂 30 分钟非唤醒型检查；没有 PARTIAL_WAKE_LOCK
#   3) am force-stop（闹钟被系统清掉）→ 手动投递 ACTION_CHECK → 内核自行拉起（不开 App）
#   4) 重启设备（BOOT_COMPLETED）→ 仅端口模式自启监听
#   5) 切回 VPN 模式 → 闹钟清除；连接后 tun0 接管、内核回 127.0.0.1:1080、1080 不再通配监听
# 判据口径与 avd-verify.sh 一致：/proc/net/tcp 里 00000000:0438 = 0.0.0.0:1080。
#
# 说明：debug 清单把 PortKeepaliveReceiver 置为 exported，只为让 adb shell 能手动投递
# ACTION_CHECK（模拟闹钟到点）；release 里 receiver 不导出，系统闹钟投递不受影响。
set -uo pipefail

# 自测复用性：AVD_VERIFY_FAST=1 跳过所有等待
[ "${AVD_VERIFY_FAST:-0}" = "1" ] && sleep() { :; }

PKG=com.callacat.ourplay
PORT_HEX=0438
ACTION_CHECK=com.callacat.ourplay.action.PORT_KEEPALIVE_CHECK

say() { echo "=== $* ==="; }
FAILURES=()
fail() { echo "FAIL: $*"; FAILURES+=("$*"); }

# 通配监听（IPv4 0.0.0.0 或 Go 双栈 [::]，后者 v6only=0 同样接受 IPv4 局域网连接）
lan_listen_line() {
    local t4 t6
    t4=$(adb shell "cat /proc/net/tcp 2>/dev/null" | tr -d '\r' \
        | awk -v p="00000000:$PORT_HEX" '$2 == p && $4 == "0A" { print }')
    t6=$(adb shell "cat /proc/net/tcp6 2>/dev/null" | tr -d '\r' \
        | awk -v p="00000000000000000000000000000000:$PORT_HEX" '$2 == p && $4 == "0A" { print }')
    if [ -n "$t4" ]; then echo "$t4"; return 0; fi
    if [ -n "$t6" ]; then echo "$t6"; return 0; fi
    return 1
}

# 回环监听行（VPN 模式内核应绑 127.0.0.1:1080）
loop_listen_line() {
    adb shell "cat /proc/net/tcp 2>/dev/null" | tr -d '\r' \
        | awk -v p="0100007F:$PORT_HEX" '$2 == p && $4 == "0A" { print }'
}

native_pids() {
    adb shell "ps -A 2>/dev/null | grep -E 'libourplay\.so' | grep -v grep" | tr -d '\r'
}

# 只取「Pending alarm batches」段：dumpsys alarm 的 Alarm Stats 历史区取消后仍会保留条目，
# 不能直接 grep 包名。挂起项是带 Alarm{...包名} 的行。
ourplay_alarms() {
    adb shell "dumpsys alarm 2>/dev/null" | tr -d '\r' \
        | grep -E 'Alarm\{[^}]*callacat\.ourplay' | head -5
}

diag() {
    echo "--- diag: $* ---"
    echo "resumed: $(adb shell dumpsys activity activities 2>/dev/null | grep -E 'ResumedActivity' | head -1 | tr -d '\r')"
    adb shell "dumpsys activity services $PKG" 2>/dev/null | grep -E 'ServiceRecord|isForeground=' | head -6 | tr -d '\r'
    echo "native: $(native_pids | head -3)"
    adb logcat -d -s ourplay-keepalive:D ourplay-vpn:D ourplay-runtime:D AndroidRuntime:E 2>/dev/null | tail -30 | tr -d '\r'
}

dump_ui() {
    adb shell uiautomator dump "/sdcard/$1.xml" >/dev/null 2>&1
    adb pull "/sdcard/$1.xml" "/tmp/$1.xml" >/dev/null 2>&1
}

tap_text() { # usage: tap_text <dump名> <文案...>；任一文案命中即点击并返回 0
    local dump="$1"; shift
    dump_ui "$dump"
    python3 - "$dump" "$@" <<'PY'
import re, subprocess, sys
dump = sys.argv[1]
try:
    xml = open(f'/tmp/{dump}.xml', encoding='utf-8').read()
except OSError:
    sys.exit(1)
for txt in sys.argv[2:]:
    m = re.search(rf'text="{re.escape(txt)}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if m:
        x = (int(m.group(1)) + int(m.group(3))) // 2
        y = (int(m.group(2)) + int(m.group(4))) // 2
        print(f"tap {txt} at ({x},{y})")
        subprocess.run(["adb", "shell", "input", "tap", str(x), str(y)], check=True)
        sys.exit(0)
print(f"not found among {sys.argv[2:]}")
sys.exit(1)
PY
}

wait_core() { # $1 = 超时秒数；等 native + 通配监听同时就绪
    local deadline=$((SECONDS + $1))
    while [ $SECONDS -lt $deadline ]; do
        [ -n "$(native_pids)" ] && [ -n "$(lan_listen_line)" ] && return 0
        sleep 2
    done
    return 1
}

SHOTS="$(cd "$(dirname "$0")" && pwd)/screenshots"
mkdir -p "$SHOTS"

# 主界面是可滚动 ScrollView：模式入口在底部、连接按钮在上方，uiautomator dump 只含屏内节点。
SIZE=$(adb shell wm size 2>/dev/null | head -1 | awk '{print $NF}')
W=$(echo "${SIZE:-1080x1920}" | cut -dx -f1)
H=$(echo "${SIZE:-1080x1920}" | cut -dx -f2)
scroll_bottom() { adb shell input swipe $((W / 2)) $((H * 70 / 100)) $((W / 2)) $((H * 25 / 100)) 300 >/dev/null 2>&1 || true; }
scroll_top() { adb shell input swipe $((W / 2)) $((H * 25 / 100)) $((W / 2)) $((H * 70 / 100)) 300 >/dev/null 2>&1 || true; }

say "前置：App 停止，1080 不在通配监听"
adb shell am force-stop "$PKG" >/dev/null 2>&1
sleep 2
[ -z "$(lan_listen_line)" ] || fail "前置状态异常：1080 已在通配地址监听"

say "启动 App，切到仅端口模式并连接"
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb shell "dumpsys deviceidle whitelist +$PKG" >/dev/null 2>&1 || true
adb shell "cmd deviceidle whitelist +$PKG" >/dev/null 2>&1 || true
adb shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 4

SWITCHED=0
for i in 1 2 3 4 5 6; do
    if tap_text "ui_mode_$i" "VPN 模式（全流量）"; then SWITCHED=1; break; fi
    scroll_bottom
    sleep 2
done
[ "$SWITCHED" = "1" ] || fail "未找到连接模式入口"

PICKED=0
for i in 1 2 3 4 5; do
    if tap_text "ui_mode_port_$i" "仅端口模式 · 1080"; then PICKED=1; break; fi
    sleep 2
done
[ "$PICKED" = "1" ] || fail "模式对话框未出现「仅端口模式」选项"
# 端口确认框（EditText 预填 1080，直接确定）
for i in 1 2 3; do
    tap_text "ui_port_ok_$i" "确定" "OK" || break
    sleep 1
done

# 连接按钮在页面上方：滚回顶部再点
for _ in 1 2 3; do scroll_top; done
CONNECTED=0
for i in 1 2 3 4 5 6; do
    if tap_text "ui_connect_$i" "连接"; then CONNECTED=1; break; fi
    scroll_top
    sleep 2
done
[ "$CONNECTED" = "1" ] || fail "未找到「连接」按钮"

say "硬门：仅端口模式监听 0.0.0.0:1080（最多等 120s）"
LISTEN=""
for i in $(seq 1 60); do
    LISTEN=$(lan_listen_line)
    [ -n "$LISTEN" ] && break
    sleep 2
done
echo "--- listen ---"; echo "${LISTEN:-<none>}"
[ -n "$LISTEN" ] || fail "1080 未在通配地址监听"
echo "--- native ---"; echo "$(native_pids | head -3)"
[ -n "$(native_pids)" ] || fail "libourplay.so 进程未存活"
diag "仅端口连接后"

say "硬门：仅端口模式不建 tun0"
TUN0=$(adb shell "ip -o addr show tun0 2>/dev/null" | tr -d '\r')
echo "tun0: ${TUN0:-<none>}"
[ -z "$TUN0" ] || fail "仅端口模式不应建立 tun0"

say "硬门：服务是前台服务"
SVC=$(adb shell "dumpsys activity services $PKG" | tr -d '\r')
echo "$SVC" | grep -q 'OurplayVpnService' || fail "OurplayVpnService 未在运行"
echo "$SVC" | grep -q 'isForeground=true' || fail "OurplayVpnService 不是前台服务（isForeground=true 未出现）"

say "硬门：AlarmManager 已挂保活检查（30 分钟非唤醒型）"
ALARMS=$(ourplay_alarms)
echo "${ALARMS:-<none>}"
[ -n "$ALARMS" ] || fail "dumpsys alarm 中找不到 ourplay 的挂起闹钟"

say "硬门：已去掉 PARTIAL_WAKE_LOCK"
LOCKS=$(adb shell "dumpsys power" 2>/dev/null | grep -i 'ourplay' | tr -d '\r')
echo "${LOCKS:-<none>}"
[ -z "$LOCKS" ] || fail "dumpsys power 仍能看到 ourplay 唤醒锁"

adb exec-out screencap -p > "$SHOTS/port-connected.png" 2>/dev/null
echo "screenshot: $SHOTS/port-connected.png ($(stat -c%s "$SHOTS/port-connected.png" 2>/dev/null || echo 0) bytes)"

say "保活硬门：force-stop 清闹钟后手动投递 ACTION_CHECK → 内核自行拉起（不开 App）"
adb shell am force-stop "$PKG" >/dev/null 2>&1
sleep 2
echo "after force-stop native: $(native_pids | head -2)"
echo "after force-stop listen: $(lan_listen_line)"
[ -z "$(native_pids)" ] || fail "force-stop 后内核仍在（前置不成立）"
BC=$(adb shell am broadcast -a "$ACTION_CHECK" -n "$PKG/.PortKeepaliveReceiver" -f 32 2>&1 | tr -d '\r')
echo "$BC"
echo "$BC" | grep -q 'Broadcast completed' || fail "ACTION_CHECK 广播未被投递"
RESTARTED=0
if wait_core 90; then RESTARTED=1; fi
echo "after ACTION_CHECK native: $(native_pids | head -2)"
echo "after ACTION_CHECK listen: $(lan_listen_line)"
[ "$RESTARTED" = "1" ] || fail "闹钟检查触发后内核未自行拉起（不开 App）"
# 拉起后应重新挂上闹钟
sleep 2
ALARMS2=$(ourplay_alarms)
echo "--- alarm after restart ---"; echo "${ALARMS2:-<none>}"
[ -n "$ALARMS2" ] || fail "兜底拉起后未重新挂闹钟"
diag "ACTION_CHECK 拉起后"

say "开机自启硬门：重启设备（BOOT_COMPLETED），仅端口模式应自启监听"
# 先把 App 拉回前台一次，清掉 force-stop 的 stopped 标记，否则 BOOT_COMPLETED 不会投递
adb shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 4
adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
sleep 1
adb reboot >/dev/null 2>&1 || fail "adb reboot 失败"
adb wait-for-device >/dev/null 2>&1 || fail "重启后设备未重新上线"
BOOTED=0
for i in $(seq 1 90); do
    if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then BOOTED=1; break; fi
    sleep 2
done
[ "$BOOTED" = "1" ] || fail "设备重启后 180s 内未完成开机"
BOOT_CORE=0
if wait_core 120; then BOOT_CORE=1; fi
echo "after boot native: $(native_pids | head -3)"
echo "after boot listen: $(lan_listen_line)"
[ "$BOOT_CORE" = "1" ] || fail "开机后仅端口模式未自启（BOOT_COMPLETED 路径）"
diag "开机自启后"

say "验收 #2：切回 VPN 模式 → 闹钟清除 → 连接后 tun0 接管、回环监听、通配释放"
adb shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 4
for _ in 1 2 3; do scroll_bottom; done
BACK=0
for i in 1 2 3 4 5 6; do
    if tap_text "ui_back_mode_$i" "仅端口模式 · 1080"; then BACK=1; break; fi
    scroll_bottom
    sleep 2
done
[ "$BACK" = "1" ] || fail "切回 VPN：未找到模式入口"
PICK_VPN=0
for i in 1 2 3 4 5; do
    if tap_text "ui_back_vpn_$i" "VPN 模式（全流量）"; then PICK_VPN=1; break; fi
    sleep 2
done
[ "$PICK_VPN" = "1" ] || fail "切回 VPN：模式对话框未出现 VPN 选项"
sleep 2
ALARMS_GONE=$(ourplay_alarms)
echo "--- alarm after switch back ---"; echo "${ALARMS_GONE:-<none>}"
[ -z "$ALARMS_GONE" ] || fail "切回 VPN 后闹钟未取消（dumpsys alarm 仍有 ourplay）"

# 原本已连接时切模式会自动重连；未自动连则手动点「连接」
AUTO=0
for i in $(seq 1 15); do
    [ -n "$(adb shell 'ip -o addr show tun0 2>/dev/null' | tr -d '\r')" ] && { AUTO=1; break; }
    sleep 2
done
if [ "$AUTO" = "0" ]; then
    for _ in 1 2 3; do scroll_top; done
    for i in 1 2 3 4 5; do
        tap_text "ui_vpn_connect_$i" "连接" && break
        scroll_top
        sleep 2
    done
    for i in 1 2 3; do
        tap_text "ui_vpn_auth_$i" "OK" "确定" "允许" "Allow" || break
        sleep 1
    done
fi

TUN0=""; LOOP=""; WILD=""
for i in $(seq 1 45); do
    TUN0=$(adb shell "ip -o addr show tun0 2>/dev/null" | tr -d '\r')
    LOOP=$(loop_listen_line)
    WILD=$(lan_listen_line)
    if [ -n "$TUN0" ] && [ -n "$LOOP" ]; then break; fi
    sleep 2
done
echo "tun0: ${TUN0:-<none>}"
echo "loopback 1080: ${LOOP:-<none>}"
echo "wildcard 1080: ${WILD:-<none>}"
[ -n "$TUN0" ] || fail "切回 VPN 后 tun0 未建立"
[ -n "$LOOP" ] || fail "切回 VPN 后内核未回到回环监听 127.0.0.1:1080"
[ -z "$WILD" ] || fail "切回 VPN 后 1080 仍在通配地址监听（端口服务未停干净）"
diag "切回 VPN 后"

say "清单硬门：BOOT_COMPLETED receiver 与 RECEIVE_BOOT_COMPLETED 权限已声明"
PKGD=$(adb shell "dumpsys package $PKG" | tr -d '\r')
echo "$PKGD" | grep -q 'RECEIVE_BOOT_COMPLETED' || fail "清单缺 RECEIVE_BOOT_COMPLETED 权限"
echo "$PKGD" | grep -q 'PortKeepaliveReceiver' || fail "dumpsys package 未列出 PortKeepaliveReceiver"
echo "$PKGD" | grep -q 'android.intent.action.BOOT_COMPLETED' || fail "receiver 未声明 BOOT_COMPLETED"

say "logcat 证据（保活链路）"
adb logcat -d -s ourplay-keepalive:D ourplay-vpn:D ourplay-runtime:D 2>/dev/null | tail -60 | tr -d '\r'

adb shell am force-stop "$PKG" >/dev/null 2>&1 || true

say "结果"
if [ "${#FAILURES[@]}" -gt 0 ]; then
    echo "RESULT: FAIL（${#FAILURES[@]} 项硬门未过）"
    for f in "${FAILURES[@]}"; do echo "  - $f"; done
    exit 1
fi
echo "RESULT: PASS（仅端口监听 / 无 tun0 / 前台服务 / 闹钟挂起 / 无 WAKE_LOCK / 兜底拉起 / 开机自启 / 切回 VPN 释放）"
