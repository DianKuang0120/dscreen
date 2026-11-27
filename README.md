# dscreen — 硬件编码的 Linux 屏幕串流（SM8650 / venus）

在 SM8650（OnePlus 13R / giulia，Arch Linux ARM）上用 **C** 实现的低延迟屏幕串流：
Wayland `wlr-screencopy` 抓屏 → NV12 → **V4L2 M2M 硬件 H.264 编码（venus）** → UDP 发送，
键鼠通过 TCP 回传并用 `wlr-virtual-pointer` / `zwp_virtual_keyboard` 注入。
配套 Android 客户端（MediaCodec 硬解）。

```
┌─────────────── 板子 (host) ───────────────┐         ┌──── 平板 (Android) ────┐
│ sway/wlroots seat                          │         │                        │
│   ├─ wlr-screencopy ──> XRGB 帧            │  UDP    │  MediaCodec (H.264)    │
│   ├─ convert.c ───────> NV12               │ 4712 ──>│      ↓                 │
│   ├─ venc.c (V4L2 M2M venus) ──> H.264     │         │  SurfaceView           │
│   └─ net.c ──> 分片/发包                    │         │                        │
│                                            │  TCP    │                        │
│   wl.c <── 键鼠注入 <── net.c 解析输入事件   │ 4711 <──│  touch / keyboard      │
└────────────────────────────────────────────┘         └────────────────────────┘
```

## 为什么不用 GStreamer / Sunshine / VNC

* venus 硬编只有 GStreamer 的 `v4l2h264enc` 和直接 V4L2 M2M 两条路可用；
  **ffmpeg 的 `h264_v4l2m2m` 在这颗 SoC 上会段错误**。
* Sunshine 在 KWin Wayland 下抓不到屏（KMS 抢不到 DRM master），也没有 VAAPI；
* VNC 的 RFB 编码传 1920x1200 一张原始帧就要 9 MB —— 10 Mbit 链路必然 1 FPS。

本机实测（见下）venus 编码 1920x1200 可达 **576 fps**，x264 软编也有 236 fps，
所以瓶颈从来不是编码，而是抓屏路径 + 传输方式。

## 实测数据（本机，2026-11-27）

| 项目 | 数值 |
|---|---|
| venus 硬编 1920x1200@30 | 300 帧 / 0.92 s ≈ **327 fps**（含 videotestsrc） |
| venus 硬编 1280x800@30 | ≈ 471 fps |
| dscreen 端到端（1920x1200） | 抓屏 12–17 ms + 转换 8–10 ms + 编码 <1 ms ≈ **25–28 fps** |
| 码率（静态桌面） | 0.3–0.5 Mbit/s；含滚动/视频内容按 `--bitrate` 上限 |
| ffmpeg `h264_v4l2m2m` | ❌ core dump，勿用 |

## 构建

```sh
cd host
make            # 需要 wayland-client + xkbcommon 开发包
```

## 运行

板子端（默认抓当前 Wayland display 的第一个输出）：

```sh
# 推荐把"平板用的桌面"跑成独立的 headless seat（不动你小屏上的 Plasma）
WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=1 WLR_LIBINPUT_NO_DEVICES=1 \
  sway -c ~/.config/tablet-seat/sway.conf &

WAYLAND_DISPLAY=wayland-2 ./dscreen --fps 30 --bitrate 6000000
```

### 平板=第二块屏（虚拟显示器，推荐）

KDE 的 ScreenCast portal 支持 **虚拟监视器**（`types=4`）：KWin 会真的给 Plasma
加一块 1920x1080 的副屏（`kscreen-doctor -o` 里能看到
`Virtual-virtual-xdp-kde-...  1589,0 1920x1080`），我们只抓这块屏推给平板。
这样 Plasma 把它当第二块显示器：把窗口 `Meta+Shift+Right` 挪过去、全屏，
平板就是一块真正的 1080p 副屏，键鼠仍然由 Plasma 处理。

```sh
host/dscreen --source portal --virtual --fps 30 --bitrate 5000000
# 或 tools/monitor.sh（默认就是 --virtual，4 Mbit/s 上限 + QP18）
```

虚拟屏的分辨率由 portal 决定（1920x1080，`kscreen-doctor` 里不能加自定义模式）；
平板 16:10 会有细黑边。dscreen 退出时虚拟屏消失，窗口自动回到小屏。

### 平板=显示器（镜像整块屏）

sway seat 是没有输入设备的（KWin 独占着 libinput，你接的蓝牙键盘只会进 Plasma），
所以"平板当显示器"应该直接抓 Plasma：

```sh
tools/monitor.sh            # 等价于 --source portal --fps 30 --bitrate 5000000
```

抓真实桌面（Plasma/KWin）用 portal 后端：

```sh
WAYLAND_DISPLAY=wayland-1 ./dscreen --source portal --fps 30 --bitrate 6000000
# 首次运行合成器会弹一次"共享屏幕"确认，点 Share 即可；
# 之后同一会话可以反复用（退出时会 Close 掉 session，不会卡下一次）
```

portal 模式抓的是物理分辨率（这台机是 **2780x1264**），实测 29.8 fps / 5.66 Mbit/s、
客户端 0 丢帧。注意 portal 模式**没有键鼠注入**（KWin 不提供 wlr virtual pointer），
键盘鼠标要真实接在板子上——正好就是"平板当显示器"的用法。

常用参数：

```
--output NAME     指定 wl_output（默认第一个）
--device PATH     编码器节点（默认 /dev/video-enc0）
--bitrate N       CBR 码率（默认 6 Mbps）
--fps N           帧率上限（默认 30）
--tcp/--udp PORT  监听端口（默认 4711/4712）
--file OUT --frames N   只写 Annex-B 文件（自测用）
--keyoffset N     键盘码偏移（默认 0 = 直接发 evdev 码，wlroots 内部 +8）
--source wl|portal  抓 wlroots 输出（默认）或走 xdg-desktop-portal 抓真实桌面
--virtual         portal 模式请求一块虚拟副屏（KWin 真的给 Plasma 加一块 1920x1080 屏）
--qp N            编码器 I/P QP（默认 18，范围窗口 N-4 .. N+10）；越小越清晰越费带宽
--keepalive N     静止时也按 N fps 重发最后一帧（默认 15，0=关闭）。重发的是重新编码的
                  P 帧，通常几百字节，让平板解码器保持“热”状态、画面节奏连续
--codec h264|hevc 编码器（默认 h264）。venus 的 HEVC 硬编可用，但实测同设置下
                  体积更大、QP 控制基本无效，暂时不划算；H.264 调 --qp 更实在
```

## Android 客户端

```sh
cd android
./build.sh          # aapt2 -> javac -> d8 -> zipalign -> apksigner，无需 Gradle
# 产物: android/dscreen.apk（org.diankuang.dscreen v1.0, minSdk 26, targetSdk 34）
adb install -r android/dscreen.apk 或直接拷到平板点安装
```

打开后点右上角 ⚙ 填板子 IP（默认写的是 `192.168.42.1`），Connect。

**默认「仅显示」模式**：平板就是一台外接显示器，触控/键盘都不回传，长按屏幕才打开设置。
键盘鼠标直接接在板子上（蓝牙或 USB），平板只负责显示，输入没有网络往返。
需要远程操作时在设置里取消勾选即可恢复：触摸=左键、长按=右键、拖动=移动、
双指上下=滚轮、硬件键盘转发 evdev 码。断线后自动每 2 秒重连（最多 60 次），
手动 Disconnect 才停止。

蓝牙键盘配对到板子：

```sh
bluetoothctl power on
bluetoothctl agent on
bluetoothctl scan on          # 找到键盘 MAC
bluetoothctl pair XX:XX:XX:XX:XX:XX
bluetoothctl trust XX:XX:XX:XX:XX:XX
bluetoothctl connect XX:XX:XX:XX:XX:XX
```

客户端类是纯 Java（`Wire`/`Reassembler`/`ControlClient`/`VideoReceiver` 不依赖 Android API），
可以用 JVM 直接对着板子跑协议联调：

```sh
javac -d /tmp/integ android/src/org/diankuang/dscreen/{Wire,Reassembler,ControlClient,VideoReceiver}.java tools/IntegTest.java
java -cp /tmp/integ org.diankuang.dscreen.IntegTest <板子IP> 6
```

实测（板子 loopback）：`STREAM_INFO 1920x1200@30`，首帧 142 ms，
6 s 收到 146 帧 / 0 丢帧 / 0 畸形包，解码出的画面正常。

## 自测

```sh
# 1) 只抓屏+编码，落盘检查
WAYLAND_DISPLAY=wayland-2 ./dscreen --file /tmp/shot.h264 --frames 30 --fps 30
ffmpeg -i /tmp/shot.h264 -frames:v 1 /tmp/shot.png

# 2) 完整协议 + 键盘注入（linux 上跑，不需要平板）
python3 tools/test_client.py 127.0.0.1 5 "echo hi"
```

## 目录

```
PROTOCOL.md            线协议（TCP 控制 + UDP 视频）
host/                  C 服务端
  Makefile             协议代码由 proto/*.xml 自动生成（需要 wayland-scanner）
  src/wl.c             wlr-screencopy 抓屏 + wlr 虚拟键鼠注入
  src/portal.c         xdg-desktop-portal ScreenCast + libpipewire（可抓 Plasma，支持虚拟副屏）
  src/convert.c        XRGB8888 → NV12（NEON luma）
  src/venc.c           V4L2 M2M 硬件编码（venus，H.264/HEVC）
  src/net.c            TCP 控制 / UDP 视频分片、NACK 重传、帧历史
  src/main.c           主循环：抓屏 → 转换 → 编码 → 发送 + 保活
  proto/*.xml          wlroots / wayland 协议定义
  tests/venc_test.c    独立编码器冒烟测试（不依赖 wayland）
tools/
  monitor.sh           一键：portal 抓 Plasma 虚拟副屏并打印平板地址
  test_client.py       协议自测客户端（无需平板）
  IntegTest.java       用 Android 客户端的纯 Java 协议栈对真服务端做联调
android/               Android 客户端（MediaCodec 硬解，纯 framework API，无 Gradle/AndroidX）
  src/org/diankuang/dscreen/  Activity / 解码 / 重组 / 协议实现
  selftest/            协议自测（JVM，77 项）
  build.sh             aapt2 + javac + d8 + apksigner，无 Gradle
```

## 依赖

```sh
# 板端
sudo pacman -S --needed base-devel wayland wayland-protocols libpipewire glib2 gcc
# 客户端构建
#   /opt/android-sdk/build-tools/34.0.0 + platforms/android-34 + JDK 17
```

## 已知限制 / TODO

* portal 后端已实现（D-Bus ScreenCast + libpipewire，MemFd 缓冲），支持虚拟副屏（types=4）。
* HEVC：`--codec hevc` 已端到端打通（APK 也支持），但 venus 的 HEVC 在本机实测不如 H.264：
  同一帧 HEVC IDR 39.7 dB / 106–135 KB，H.264(QP20) 35.3 dB / 77–94 KB，且 HEVC 的
  QP 控制几乎不起作用。想省带宽用 `--qp 22`（H.264）比换 HEVC 更划算。
* 静止保活：`--keepalive N`（默认 15 fps）——屏幕没变化时重编上帧发出去，
  避免长时间静默后重新出帧时的顿挫；实测空闲码率增加 <0.1 Mbit/s（重发的是 P 帧）。
* 画面糊的根因是 venus 默认码率控制会为文字画面选很粗糙的 QP（默认窗口 1..51），
  现在把 I/P QP 钉在 18、窗口 14..28：同一张文字测试帧 PSNR 从 **44.5 dB → ~62 dB**。
* portal 模式没有输入注入（KWin 无 wlr virtual pointer），仅显示。
* 缩放未实现：抓多少发多少（`--size` 目前只是提示）。
* `TEXT`（软键盘 Unicode）在 host 侧还没有落地注入，需要板上 IME（如 fcitx5）配合。
* 客户端未在真机上跑过（开发时没有平板可连），MediaCodec 路径只做了编译/字节码与协议自测验证。
* 转换是标量实现，可换 NEON 再省 5–8 ms。
* 单客户端、无重传（丢包即丢帧）；靠 2 s 一次的 IDR 恢复。
