#!/usr/bin/env bash
# avd-verify.sh 门禁逻辑自测：用假 adb/curl 验证「硬门失败必须 exit 1 / 出口 SKIP 不得 PASS」。
# 不接真机、不联网，秒级跑完。CI 的 android-emulator job 在起模拟器前先跑它。
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
NODEPID=""
trap 'kill $NODEPID 2>/dev/null; rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
: > "$tmp/fake.apk"

# 一个真实在听的本地端口，用来触发「runner 到节点可达 -> 假通必须 FAIL」分支。
python3 - "$tmp/node_port" <<'PY' &
import socket, sys, time
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", 0)); s.listen(50)
open(sys.argv[1], "w").write(str(s.getsockname()[1]))
while True:
    time.sleep(60)
PY
NODEPID=$!
for _ in $(seq 1 50); do [ -s "$tmp/node_port" ] && break; sleep 0.1; done
NODEPORT=$(cat "$tmp/node_port")

cat > "$tmp/bin/adb" <<'STUB'
#!/usr/bin/env bash
STATE=${FAKE_STATE:-/tmp/__avd_stopped}
ROW_H=${FAKE_ROW_H:-216}
ROW_Y1=900
ROW_Y2=$((ROW_Y1 + ROW_H))
AR_Y1=$((ROW_Y2 + 16))
AR_Y2=$((AR_Y1 + ROW_H))
FIXTURE="<?xml version=\"1.0\"?><hierarchy><node text=\"连接\" bounds=\"[0,0][100,100]\"/><node text=\"分应用代理\" bounds=\"[0,900][1080,$ROW_Y2]\"/><node text=\"外观\" bounds=\"[0,$AR_Y1][1080,$AR_Y2]\"/><node text=\"仅选中应用走 VPN\" bounds=\"[0,0][100,100]\"/><node text=\"白天\" bounds=\"[0,0][50,50]\"/><node text=\"夜间\" bounds=\"[0,0][50,50]\"/><node text=\"自动选择（默认）\" bounds=\"[0,100][500,180]\"/><node text=\"62 ms\" bounds=\"[600,200][900,260]\"/><node resource-id=\"com.callacat.ourplay:id/nodeEntry\" clickable=\"true\" bounds=\"[24,700][1056,780]\"/><node resource-id=\"com.callacat.ourplay:id/perAppRow\" clickable=\"true\" bounds=\"[24,900][1056,$ROW_Y2]\"/><node resource-id=\"com.callacat.ourplay:id/appearanceRow\" clickable=\"true\" bounds=\"[24,$AR_Y1][1056,$AR_Y2]\"/></hierarchy>"
case "$*" in
  *"uiautomator dump"*) printf '%s' "$FIXTURE" > /tmp/__avd_fixture.xml; exit 0 ;;
  *"wm density"*) echo "Physical density: 480"; exit 0 ;;
  *"pull "*) cp /tmp/__avd_fixture.xml "${@: -1}" 2>/dev/null; exit 0 ;;
  *"logcat -d"*) [ -n "${FAKE_NODE:-}" ] && echo "节点 $FAKE_NODE region=hk isp=联通"; exit 0 ;;
  *"am force-stop"*|*"stopservice"*) touch "$STATE"; exit 0 ;;
  *"am start"*) rm -f "$STATE"; exit 0 ;;
  *"ip -o addr show tun0"*) [ -n "${FAKE_TUN0:-}" ] && [ ! -f "$STATE" ] && echo "$FAKE_TUN0"; exit 0 ;;
  *"ps -A"*) [ -n "${FAKE_NATIVE:-}" ] && echo "$FAKE_NATIVE"; exit 0 ;;
  *":0438 "*) [ -n "${FAKE_SOCKS:-}" ] && echo "$FAKE_SOCKS"; exit 0 ;;
  *"deviceidle"*) exit 0 ;;
  *) exit 0 ;;
esac
STUB

cat > "$tmp/bin/curl" <<'STUB'
#!/usr/bin/env bash
case "$*" in
  *"--socks5-hostname"*) printf 'ip=%s\nloc=%s\n' "${FAKE_TUNNEL_IP:-}" "${FAKE_LOC:-HK}"; exit 0 ;;
  *cloudflare*) printf 'ip=%s\nloc=US\n' "${FAKE_DIRECT_IP:-}"; exit 0 ;;
  *) exit 0 ;;
esac
STUB

chmod +x "$tmp/bin/adb" "$tmp/bin/curl"

fails=0
run_case() {
    local name=$1 want_code=$2 want_result=$3
    shift 3
    local out code
    rm -f "$tmp/stopped"
    out=$(cd "$here" && env PATH="$tmp/bin:$PATH" AVD_VERIFY_FAST=1 \
        FAKE_STATE="$tmp/stopped" APK_PATH_OVERRIDE="$tmp/fake.apk" "$@" \
        bash "$here/avd-verify.sh" 2>&1)
    code=$?
    if [ "$code" != "$want_code" ]; then
        echo "FAIL [$name] exit=$code want=$want_code"
        echo "$out" | grep -E "RESULT|FAIL:|SKIP:" | tail -8
        fails=$((fails + 1))
        return
    fi
    if ! grep -q "RESULT: $want_result" <<<"$out"; then
        echo "FAIL [$name] RESULT 不符，期望含 'RESULT: $want_result'"
        echo "$out" | grep -E "RESULT|FAIL:|SKIP:" | tail -8
        fails=$((fails + 1))
        return
    fi
    echo "ok   [$name] exit=$code | $(grep -o 'RESULT: [^（]*' <<<"$out" | tail -1)"
}

CORE=(FAKE_TUN0='18: tun0    inet 10.200.0.2/32' FAKE_NATIVE='1234 /data/app/x/lib/x86_64/libourplay.so' FAKE_SOCKS='0100007F:0438 00000000:0000 0A')
NET=(FAKE_DIRECT_IP='1.1.1.1')

run_case "全部正常"              0 PASS  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP='2.2.2.2' FAKE_LOC='HK'
run_case "tun0 缺失"             1 FAIL  "${NET[@]}" FAKE_TUN0= FAKE_NATIVE='1 libourplay.so' FAKE_SOCKS='x:0438' FAKE_TUNNEL_IP='2.2.2.2'
run_case "native 缺失(只剩壳)"    1 FAIL  "${NET[@]}" FAKE_TUN0='tun0' FAKE_NATIVE= FAKE_SOCKS='x:0438' FAKE_TUNNEL_IP='2.2.2.2'
run_case "SOCKS5 未监听"         1 FAIL  "${NET[@]}" FAKE_TUN0='tun0' FAKE_NATIVE='1 libourplay.so' FAKE_SOCKS= FAKE_TUNNEL_IP='2.2.2.2'
run_case "假通: 隧道取不到 IP"     1 FAIL  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP= FAKE_NODE="127.0.0.1:$NODEPORT"
run_case "出口与直连相同"         1 FAIL  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP='1.1.1.1'
run_case "环境无外网 -> SKIP"     0 SKIP  "${CORE[@]}" FAKE_DIRECT_IP= FAKE_TUNNEL_IP=
run_case "节点不可达 -> SKIP"     0 SKIP  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP= FAKE_NODE='127.0.0.1:1'
run_case "地区不符仅 WARN"         0 PASS  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP='2.2.2.2' FAKE_LOC='JP'
run_case "入口卡片 <48dp"         1 FAIL  "${CORE[@]}" "${NET[@]}" FAKE_TUNNEL_IP='2.2.2.2' FAKE_ROW_H=100

if [ "$fails" -gt 0 ]; then
    echo "SELFTEST FAIL: $fails 项"
    exit 1
fi
echo "SELFTEST PASS: 10/10"