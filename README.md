# AlphaPi 骑行 HUD（EbikeBridge）

给 **AlphaPi One S**（ESP32-S2R2 / 160×128 ST7789 / A·B·C·D 四键 / MicroPython）做的电动自行车外挂 HUD：
手机上的桥接 App 读取导航信息，通过 Wi-Fi UDP 发给车把上的小板子，板子用大字显示**车速、行进方向、红绿灯读秒、转向提示、下一路名、全程剩余距离/预计时间**。

项目只包含自己写的两部分：**板端 MicroPython 固件** 和 **Android 桥接 App（EbikeBridge）**。
不包含、也不分发任何高德（Amap）的安装包、SDK、反编译代码或修改工具；App 只是读取高德 App 在系统里已经公开展示的通知/广播信息。

> 许可：**PolyForm Noncommercial 1.0.0**（个人学习、实验、爱好项目等非商业用途可自由使用和修改；禁止任何商业用途、售卖或盈利，详见 [LICENSE](LICENSE)）。

> **直接下载安装包**：到 [Releases](https://github.com/DavidXu007/alphapi-ebike-hud/releases/latest) 下载 `EbikeBridge-v3.21.apk`（手机 App）和 `alphapi-ebike-hud-firmware-v4.9.zip`（板端固件 + 一键安装脚本）。

---

## 界面预览

> 以下图片由 `firmware/sim/sim_hud.py` 在 PC 上**真实运行板端 `hud.py` / `main.py`** 后导出（160×128 原始像素放大 5 倍），不是手绘示意图。

| 导航页 | 漫游 HUD 页 |
|---|---|
| ![导航页](docs/images/navi.png) | ![漫游 HUD](docs/images/cruise.png) |

| 连接进度页（三勾就绪） | 等待 WiFi |
|---|---|
| ![连接就绪](docs/images/connect_ready.png) | ![等待 WiFi](docs/images/connect_wait.png) |

导航页信息：第一行 红灯/绿灯读秒；第二行 转向词 + 路口距离；第三行上排 方位 + 下一路名，下排大字 `12.3km 25分` 全程剩余距离 / 预计剩余时间；左上角 当前车速。

---

## 工作原理

```
高德 App（手机，照常导航/巡航）
        │  系统通知 / 标准广播 / 无障碍节点
        ▼
EbikeBridge App（Android）
  ├─ 解析出 车速、方向、灯色、秒数、转向词、路名、全程距离/时间
  ├─ 打包成一行 key=value 文本
  └─ UDP 7777 发到板子（单播 + 全网段广播双发）
        ▼
AlphaPi One S（firmware/）
  ├─ main.py       开机图 3 秒 → 连接进度页 / 维护模式
  ├─ hud.py        UDP 监听 7777 → 连接检测 + 漫游 HUD + 导航页
  └─ config_ap.py  维护模式：板子开热点，手机配网 / 上传 .py 更新
```

- **自动发现**：板子每隔几秒向 App 回 `HELLO <ip>`；App 拿到后更新目标 IP，同时**每个 UDP 帧都会再向本机所有网卡的广播地址广播一份**，所以换手机 / 换热点 / 板子 IP 变化 / HELLO 丢失都不会失联。App 里填的「板子 IP」只是兜底默认值。
- **连接进度页**（开机第一屏）：① WiFi 已连 ② 收到 App 心跳 ③ 15 秒内收到过高德数据，三步打勾保持 1.5 秒自动进 HUD；骑行中任一断链（WiFi 断开 / App 6 秒没帧 / 高德 15 秒没数据）自动退回此页。
- **维护模式**：开机 3 秒开机图期间长按 A ≥1.5 秒进入（或上电前就按住 A）。板子开热点 `EbikeHUD-Setup`（密码 `12345678`），浏览器访问 `http://192.168.4.1` 配网，或在 App 里「更新板子程序」多选 `.py` 文件上传。只写 vfs 区白名单文件，不碰 MicroPython 系统本体。

数据帧字段与上传接口见 [docs/protocol.md](docs/protocol.md)。

---

## 目录结构

```
alphapi-ebike-hud/
├── firmware/                 # 板端 MicroPython 源码（上传到板子 /、/lib）
│   ├── main.py               #   开机入口：splash 3s / 非阻塞连 WiFi / 长按 A 进维护模式
│   ├── hud.py                #   连接进度页 + 漫游 HUD + 导航页（UDP 7777）
│   ├── config_ap.py          #   维护模式：配网页 + .py 上传（流式写 + 校验 + 原子替换）
│   ├── _board.py             #   AlphaPi 板级公共模块（屏幕、按键、颜色、WiFi 配置路径）
│   ├── _zh.py/_zhstr.py      #   GB2312 点阵渲染（板载 /HZK16）
│   ├── _fontbig.py/_font6x12.py  # 数字大字 / ASCII 小字点阵
│   ├── fonts/HZK16           #   16×16 中文字库（放到板子根目录 /HZK16）
│   ├── install.py            #   USB 一键安装（mpremote，逐文件 CRC32 校验）
│   ├── install_manifest.json #   安装清单：板上路径 ↔ 仓库内文件
│   ├── make_boot_splash.py   #   把任意图片转成 160×128 RGB565 开机图 boot_splash.bin
│   ├── preview_hud.py        #   PC 端快速预览（PIL 近似绘制，仅看布局）
│   └── sim/sim_hud.py        #   PC 端仿真：桩掉 MicroPython 模块后真跑 hud.py/main.py 并导出 PNG
├── android/                  # Android 桥接 App（Java，无 Gradle 手工构建）
│   ├── app/src/main/AndroidManifest.xml
│   ├── app/src/main/java/com/ebike/bridge/
│   │   ├── MainActivity.java          # 主界面：IP/端口、测试、权限引导、链路自检
│   │   ├── BridgeService.java         # 前台服务：保活 + 注册广播
│   │   ├── BridgeState.java           # 状态中心（三个数据源汇总成完整一帧）
│   │   ├── NavNotificationListener.java  # 读高德导航通知（主数据源）
│   │   ├── AmapReceiver.java          # 高德标准广播接收（含 KEY_TYPE=10001/60073 解析）
│   │   ├── SuperxAccessibilityService.java # 实验性：无障碍读胶囊文字
│   │   ├── Sender.java                # UDP 打包发送（单播 + 广播 + HELLO 发现）
│   │   ├── WifiSetupDialog.java       # App 内给板子配网（写 /wifi.txt）
│   │   ├── FirmwareUpdateActivity.java# 选 .py 上传到板子 /upload（支持多选批量）
│   │   ├── CapsuleLog.java            # 骑行日志落盘 / 导出
│   │   └── BootReceiver.java          # 开机自启
│   └── build.sh              # 手工构建脚本（aapt2 + javac + d8 + zipalign + apksigner）
├── tests/
│   └── test_config_ap_upload.py  # PC 上测维护模式上传处理器（假 socket，含批量与回滚）
└── docs/
    ├── protocol.md           # UDP 数据帧字段 + 上传 HTTP 接口
    └── images/               # 仿真导出的界面截图
```

---

## 硬件与前置条件

- **板子**：AlphaPi One S（ESP32-S2R2，8MB Flash，160×128 ST7789，A/B/C/D 四键，无触摸）
- **板上环境**：MicroPython 1.19.1；`/HZK16` 中文字库；`/wifi.txt`（两行：热点名、密码，可由维护模式写入）
- **手机**：Android（minSdk 21 / targetSdk 34），需要授予「通知使用权」；部分机型还需按 App 内引导开启后台保活 / 悬浮窗 / 忽略电池优化

## 固件安装

首次（或系统层损坏需要重刷）用 USB 安装；之后日常更新走维护模式 Wi‑Fi 上传即可。

**一键安装（推荐）**：`firmware/` 里自带 `install.py` 和 `install_manifest.json`：

```bash
pip install mpremote pyserial
cd firmware
python install.py COM3            # 串口号按实际改；Linux 如 /dev/ttyACM0；也可用环境变量 MP_PORT
python install.py --dry-run       # 只看会传哪些文件，不连板子
```

脚本会按清单把公共库传到 `/lib`、`_fontbig.py` 传到 `/apps`、主程序传到 `/`、字库传到 `/HZK16`，每个文件传完校验长度 + CRC32（不一致自动分块重传），最后复位板子。

**手动安装（等价于 `install.py` 做的事）**：

```bash
# 在 firmware/ 目录下，把公共库放到板子 /lib，主程序放到板子 /，字库放到根目录
mpremote connect COMx fs mkdir :/lib        # 已存在会报错，忽略
mpremote connect COMx fs mkdir :/apps
mpremote connect COMx fs cp _board.py _zh.py _zhstr.py _font6x12.py :/lib/
mpremote connect COMx fs cp _fontbig.py :/apps/
mpremote connect COMx fs cp fonts/HZK16 :/HZK16
mpremote connect COMx fs cp config_ap.py hud.py main.py :/
mpremote connect COMx reset
```

首次使用先在手机连板子热点 `EbikeHUD-Setup`（密码 `12345678`），在 App 的「⑥ 板子配网」里写入手机热点名/密码（或浏览器打开 `http://192.168.4.1` 填写），板子重启后会连接该热点。

> 串口号按实际修改（Windows 一般是 `COMx`，Linux `/dev/ttyACM0`）。`mpremote` 一次只能跑一个，Thonny 等串口工具先关掉。

## 构建 Android App

脚本不依赖 Gradle，只需要 JDK 17、Android SDK（`platforms/android-34`、`build-tools/34.0.0`）和 Python 3：

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
bash android/build.sh        # 产物：android/app/build/EbikeBridge.apk
```

可选环境变量：`BUILD_DIR`（纯英文编译工作区，默认 `android/build-work`）、`PYTHON`（默认 `python3`/`python`）。
首次构建会用 debug keystore 签名；要发布正式版请换成自己的 keystore。

## 本地验证（不需要板子）

```bash
# 1) 板端逻辑仿真：跑真实 hud.py / main.py，导出 20 张界面 PNG 到 firmware/sim/out/
pip install pillow
python firmware/sim/sim_hud.py
python firmware/sim/sim_hud.py --scenario r01_edges   # 只跑某场景

# 2) 维护模式上传处理器测试（假 socket、流式写、CRC 校验、批量提交/回滚）
python tests/test_config_ap_upload.py
```

依赖：Python 3.8+、Pillow。`preview_hud.py` 是早期 PIL 近似预览，字体用系统 Arial/微软雅黑，仅看布局用；要看与实机一致的像素请用 `sim/sim_hud.py`。

## 已知限制

- 红绿灯读秒依赖高德把数据放进系统通知/广播；高德版本或手机 ROM 改变通知格式时可能读不到，读不到时板子显示 `--`，不猜数。
- 高德手机版在部分机型（如 vivo 灵动岛）不发标准广播，所以 App 同时保留了通知监听和无障碍两种实验性数据源。
- 开机黑屏 2~5 秒是 MicroPython 加载字库的固有开销；开机图固定 3 秒。
- 板载屏幕只能显示 ASCII + GB2312 常用汉字，生僻字/繁体路名可能显示不全。

## 版本记录

| 版本 | 说明 |
|---|---|
| 板端 v4.9 / App v3.21 | 连接进度页（三步判定，高德超时 15s）；导航页大字显示全程距离/时间；维护模式流式上传 + 多选批量原子更新；App 日志导出 |
| 板端 v4.4 / App v3.18 | 漫游 HUD + 导航页、UDP 双发（单播+广播）防失联、HELLO 自动发现 |
| 更早 | BLE 数据源验证、WiFi UDP 方案原型 |

## 免责声明

本项目是个人 DIY 作品，与高德 / AlphaPi 官方无关，未获其认可或授权。App 仅读取本机系统已公开的通知与广播内容用于个人骑行辅助显示，不修改、不破解、不再分发任何第三方软件。使用前请确认符合你所在地区关于骑行看屏、道路安全的法律法规；骑行中请以道路实际情况为准。

## License

[PolyForm Noncommercial 1.0.0](LICENSE) — 允许个人学习、实验、爱好项目等**非商业**使用与修改；**禁止任何商业用途、销售、付费分发或盈利**。商业授权请联系作者。
