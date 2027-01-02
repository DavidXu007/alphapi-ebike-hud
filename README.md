# AlphaPi 骑行 HUD（EbikeBridge）

给 **AlphaPi One S**（ESP32-S2R2 / 160×128 ST7789 / A·B·C·D 四键 / MicroPython）做的电动自行车外挂 HUD：
手机上的桥接 App 读取导航信息，通过 Wi-Fi UDP 发给车把上的小板子，板子用大字显示**车速、行进方向、红绿灯读秒、转向提示、下一路名、全程剩余距离/预计时间**。

项目只包含自己写的两部分：**板端 MicroPython 固件** 和 **Android 桥接 App（EbikeBridge）**。
不包含、也不分发任何高德（Amap）的安装包、SDK、反编译代码或修改工具；App 只是读取高德 App 在系统里已经公开展示的通知/广播信息。

> 许可：**PolyForm Noncommercial 1.0.0**（个人学习、实验、爱好项目等非商业用途可自由使用和修改；禁止任何商业用途、售卖或盈利，详见 [LICENSE](LICENSE)）。

> **直接下载安装包**：到 [Releases](https://github.com/DavidXu007/alphapi-ebike-hud/releases/latest) 下载 `EbikeBridge-v3.24.apk`（手机 App）和 `alphapi-ebike-hud-firmware-v4.9.zip`（板端固件 + 一键安装脚本）。

[可选界面 Ride A5.1](ride-a5/README.md) 支持昼夜切换，导航时按转向匹配信号灯读秒。可先查看[右转画面对照](ride-a5/images/compare.png)和[昼夜动图](ride-a5/images/ride.gif)。默认安装流程保持不变。

---

## 由来

自己每天骑电动车，想要两样东西：一是能提前看到下一个红绿灯还有几秒，好控制车速，不用急刹或猛拧；二是知道真实车速 —— 新国标电动车表显最高只到 25 km/h，实际骑了多少心里没数。

没把手机夹在车把上，是因为支架震动可能震坏手机摄像头的防抖马达，我自己就曾被震坏过一台 iPhone 12 Pro Max。于是把一块掌机大小的 AlphaPi 放到车把上，手机留在兜里读导航、通过 UDP 把数据发给板子显示。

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
│   ├── app/src/main/res/             # v3.24 无障碍服务配置（canTakeScreenshot 周期截图）
│   ├── app/src/main/java/com/ebike/bridge/
│   │   ├── MainActivity.java          # 主界面：IP/端口、测试、权限引导、链路自检
│   │   ├── BridgeService.java         # 前台服务：保活 + 注册广播
│   │   ├── BridgeState.java           # 状态中心（三个数据源汇总成完整一帧）
│   │   ├── NavNotificationListener.java  # 读高德导航通知（主数据源）
│   │   ├── AmapReceiver.java          # 高德标准广播接收（含 KEY_TYPE=10001/60073 解析）
│   │   ├── SuperxAccessibilityService.java # 无障碍：读胶囊文字 + v3.24 骑行周期截图高德界面
│   │   ├── ScreenShotLog.java         # v3.24 截图落盘 / 轮转 / 打包导出 zip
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
- 高德广播里实测只有红/绿两态（实骑 189 条 lightsData 未见黄值）；绿灯归零后的「黄灯 3→2→1」是 App 按真实过渡推演的，不是高德给的；若高德以后发非红非绿的值，App 会自动按黄灯显示。
- 高德手机版在部分机型（如 vivo 灵动岛）不发标准广播，所以 App 同时保留了通知监听和无障碍两种实验性数据源。
- 开机黑屏 2~5 秒是 MicroPython 加载字库的固有开销；开机图固定 3 秒。
- 板载屏幕只能显示 ASCII + GB2312 常用汉字，生僻字/繁体路名可能显示不全。

## 更新日志

> 只列对外发布的版本；板端 v4.9 自首次公开以来未变，下面 v3.22 / v3.23 / v3.24 都是**只更新手机 App**，板子不需要重刷、不需要重传任何文件，装上 APK 覆盖安装即可。

### App v3.24（2026-12-31）

**为什么**：12-31 早实骑日志复盘出一个新坑：主灯（直行）还剩 7 秒时，高德突然发来一帧孤立的「红 30」，1 秒后又是一条空列表清灯（被 15 秒守卫拦下），之后 51 秒再无任何灯帧——旧逻辑在第一帧就立即换相，板子按这个错误的「红 30」倒数走完、变横杠，直到 51 秒后高德恢复推送才点亮真绿灯。另外，「高德屏幕上当前灯明明已高亮、广播却 51 秒沉默」这个差异静态反汇编看不到答案，所以这版顺带加入骑行截图采集，把屏幕画面也留证。

**改了什么**（只更新手机 App，板端仍 v4.9）
- **异色早换相候补**：主灯旧相位还剩 >3 秒时高德报变色，不再立即跳——先挂候补、板子继续按旧灯倒数，下一帧同色且秒数对得上（差 ≤2 秒）且距首帧 ≥300ms 才确认切换；期间空列表 CLEAR（含被守卫拦下的）、对不上号的帧、旧相位走到 0 都会作废候补。到点换相（≤3 秒）和黄灯推演后的红灯帧仍立即采纳，真实早换相最多慢 0.3~1 秒；左转小字保持 v3.23 约定照实立即显示，不做候补。
- **骑行截图采集**（无障碍服务，Android 11+）：亮屏且高德在前台（手机版 / 车机版均识别）时每 2 秒自动截一张导航界面，压成长边 1280 的 JPEG 存 App 专属目录，文件名时间戳与采集日志对齐，上限 6000 张 / 300MB 自动删最旧。用于回来对照「屏幕高亮的当前灯」与广播数据的差异。
- **日志 / 截图清理**：主页新增「⑦ 清理日志 / 截图」——删 3 天前截图、删全部截图、清空采集日志（均带确认与先导出提醒）；打开 App 自动清理 7 天前旧截图；采集日志超 1MB 自动截尾保留 400KB。
- **主页可滚动**：内容变多后小屏显示不全，整页包进 ScrollView 可上下滑动。
- 诊断标签新增 `CD PHASE-PEND / CD PHASE(确认) / CD PHASE-REJECT`、快照 `phPend=1`、LSTAT `phaseStart/phaseOk/phaseRej`、`A11Y SHOT ok|FAIL|skip`；导出头/速查升为 `v3.24`。真机已验证：截图每 2 秒落盘、界面可滚动、清理按钮可用。

### App v3.23（2026-12-30）

**为什么**：12-30 晚实骑反馈四个问题——① 读秒偶尔「加一下又减回去」；② 绿变红后板子长时间横杠 `--`；③ 骑完停下 / 刚开 App 时板子显示一个不存在的速度和方向；④ 高德同时给直行和左转两个秒数时，左转数字要不要隐藏。23 号前后又陆续补了 2 个实骑日志才暴露的问题（见下）。现场实测：室内「获取位置中」时板上已稳定显示 `--` + 「等待进入漫游状态」，不再出假速度。

**改了什么**
- **读秒大跳变先观察 4 秒**：同色新值比当前值大 ≥10 秒（或 ≤3 秒时突然变大）时不再立刻采纳，先挂起候补、继续按旧倒数走；4 秒内同色帧连续印证才正式切换，期间被别的帧打断就作废，旧倒数走完仍无人反驳则到期采纳（左转小字同样规则）。→ 解决「加一下又减回去」的尖峰。
- **绿灯归零后推演 3 秒黄灯**：高德广播实际只给红/绿（`status` 0/1），绿灭到红灯帧到达之间常空几秒；现在绿走到 0 时 App 自行推演黄灯 `3→2→1`（板子 `light=3` 本来就是黄块+黄字），期间忽略高德发的空列表 CLEAR；红灯帧一到立即切红。
- **停车等红灯显示红色 `--`**：黄灯 3 秒走完仍没有红灯帧时，如果此时车速 ≤5 km/h（停着等灯），发 `light=1` + `countdown=-1`，板子显示**红色块 + 红色 `--`**，含义是「红灯、秒数还没到」；起步（>5 km/h）自动退回灰 `--`；红灯帧到了立刻显示数字；这段期间的空列表 CLEAR 被忽略，不会把红 `--` 打回灰。→ 解决「已变红却长时间横杠」的观感（根因是高德/wrapper 在这段时间一条 `lightsData` 都不发，App 造不出秒数）。
- **启动等待占位「等待进入漫游状态」**：服务重建/冷启动时不再补发上次的速度/方向/路名/灯（只续「距上次高德广播秒数」，连接页第③步不卡）；在收到真正的高德数据前，板子显示车速 `--`、方位 `--`、灯 `--`、底部「等待进入漫游状态」。
- **收紧「真数据」判据**：`10001` 导航/模拟导航（TYPE 0/1）直接算真；巡航（TYPE 2）必须路名非空才算真漫游——高德刚起、室内还在「获取位置中」时会发空路名 TYPE=2 的帧，旧版会被它 1 秒顶掉等待占位。
- **GPS 旧点/低精度点过滤**：手机 GPS 在室内会给出上次骑行的缓存点/飘点（比如 speed 15 km/h、旧方位），1Hz 覆盖高德给的 0；现在 GPS 点必须 age ≤10 秒、精度 ≤100 米，等待期间一律不用。
- **左转照实显示**：删掉全部「隐藏/镜像」判断（曾试过同色且差 ≤1 秒就隐藏）。19:24 实骑日志里有 55 对双组帧，同路口整相位恒差 +1/+2/+3 真实存在，也有差 0 的、还有独立左转相位的，无法判断是不是重复数据——所以高德给左转组就照实显示到右侧小字。顺带修了导航编码 `status=4`（绿）被误判成黄的问题。
- **日志与诊断增强**（配合 `tools/analyze_ride_log.py` 自动判读，发布仓内不含分析脚本，风格一致的标签如下）：`CD ROUND-PEND/确认/REJECT/到期采纳`、`CD GREEN→YELLOW`、`CD YELLOW EXPIRE -> 红--`、`CD RED-WAIT 起步`、`CLEAR IGNORED (yellow-infer|red-wait)`、`WAIT 继续: 10001 TYPE=2 但 road=""`、`GPS 忽略 why=old|inaccurate|waiting`、`GPS 更新`；LSTAT 增加 `pendStart/pendOk/pendRej/yellow/waitEnd/redWait`；导出日志单文件上限 1MB（超限保留尾部 400KB，界面查看保留最后 60000 字）。
- 日志导出头/速查更新为 `【诊断速查 v3.23】`，新增上述标签的读法。

### App v3.22（2026-12-30 下午，已包含在 v3.23 里）

**为什么**：① 变灯后板子显 `--` 但实际已红；② 读秒一秒内前后抖（16→17→16→15）。根因是旧算法在异色/清灯后/delta 边界时无条件重置基准，滞后或抖动的旧帧会把已递减的秒数拉回去；另外 `countdown=0` 的帧被整体丢弃、清灯判断先于 lightsData 检查。

**改了什么**
- 新灯算法：单调保护不再依赖灯色（异色但秒数差在 ±3~4 内按噪声挡掉，保留旧相位）；同色非新一轮且 `delta ≥ -2` 拒绝并恢复旧值；真换相（颜色变 + 秒数大幅跳变）才接受。
- 左转组缺席只隐藏 5 秒、不清基准；`clearLights=true` 但 `lightsData` 非空时按数据用；只有左转帧的 8 秒内不顶替主灯；`countdown=0` 不再一票否决。
- 新增清灯前后诊断：`60073 CLEAR PRE`（最近 8 帧）、`CLEAR … before=[…] sincePrevFrame=Ns`、清灯后 15 秒内侧帧 `POST FIRST-VALID / POST NONE 5/15/30/60s`、`DROP why=…`、`NOTE why=color|up|tail`、`CD BLOCK stale/color`、`TR light=… cd=… nx=…`（触发跳变后 8 秒逐秒显示值）、`FSTAT` / `LSTAT` 每分钟统计。

## 版本记录

| 版本 | 说明 |
|---|---|
| 板端 v4.9 / App v3.24 | 异色早换相候补（孤立坏帧不再带跑读秒）、骑行截图采集（抓高德屏幕对照广播）、⑦清理日志/截图、主页可滚动（只换 App，板端仍 v4.9） |
| 板端 v4.9 / App v3.23 | 读秒大跳变候补 4s、绿灯推演 3s 黄、停车等红灯红 `--`、等待占位「等待进入漫游状态」+ GPS 旧点过滤、左转照实显示、诊断标签增强（只换 App，板端仍 v4.9） |
| 板端 v4.9 / App v3.22 | 读秒回跳修复（单调保护不依赖灯色）、清灯后 `--` 诊断增强、`CLEAR-SIGNAL IGNORED`、日志上限 1MB 轮转 |
| 板端 v4.9 / App v3.21 | 连接进度页（三步判定，高德超时 15s）；导航页大字显示全程距离/时间；维护模式流式上传 + 多选批量原子更新；App 日志导出 |
| 板端 v4.4 / App v3.18 | 漫游 HUD + 导航页、UDP 双发（单播+广播）防失联、HELLO 自动发现 |
| 更早 | BLE 数据源验证、WiFi UDP 方案原型 |

## 免责声明

本项目是个人 DIY 作品，与高德 / AlphaPi 官方无关，未获其认可或授权。App 仅读取本机系统已公开的通知与广播内容用于个人骑行辅助显示，不修改、不破解、不再分发任何第三方软件。使用前请确认符合你所在地区关于骑行看屏、道路安全的法律法规；骑行中请以道路实际情况为准。

## License

[PolyForm Noncommercial 1.0.0](LICENSE) — 允许个人学习、实验、爱好项目等**非商业**使用与修改；**禁止任何商业用途、销售、付费分发或盈利**。商业授权请联系作者。
