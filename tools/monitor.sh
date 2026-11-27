#!/bin/sh
# monitor.sh — 把板子上的桌面投到平板，平板当"副屏"或"镜像屏"。
#
#   tools/monitor.sh              # 虚拟副屏 1920x1080（KWin 真的会多一块屏）
#   tools/monitor.sh --mirror     # 镜像整块 DSI 屏（2780x1264）
#   tools/monitor.sh --bitrate 8000000 --fps 30 ...
#
# 默认 fps 0（有变化就出帧）+ 4 Mbit/s 上限 + QP18：
# 文字仍然锐利（QP 决定文字清晰度），4M 只是给滚动/视频内容设的上限。
# 想更省：--qp 20 --bitrate 3000000；想更清晰：--qp 16 --bitrate 6000000。
#
# 用 xdg-desktop-portal ScreenCast 抓屏，所以不需要 sway，键鼠仍由 Plasma 处理。
set -e
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../host"

[ -x ./dscreen ] || make

mode=virtual
args=""
for a in "$@"; do
	case "$a" in
	--mirror) mode=mirror ;;
	*) args="$args $a" ;;
	esac
done

ip=$(ip -4 -br addr show 2>/dev/null \
     | awk '$1 ~ /^(wlan0|usb0|eth0)$/ && $3 ~ /^[0-9]/ {print $3}' \
     | cut -d/ -f1 | head -1)

printf '\n平板 DScreen 里填地址: %s   (TCP 4711 / UDP 4712)\n' "${ip:-<板子IP>}"
if [ "$mode" = virtual ]; then
	printf '模式: 虚拟副屏 1920x1080 —— 用 Meta+Shift+Right 把窗口挪过去\n\n'
	set -- --virtual $args
else
	printf '模式: 镜像整块 DSI 屏（2780x1264）\n\n'
	set -- $args
fi

exec ./dscreen --source portal --fps 0 --bitrate 4000000 --qp 18 "$@"
