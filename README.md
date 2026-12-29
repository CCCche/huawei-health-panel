<div align="center">
  <img src="docs/assets/icon.png" alt="Health Panel Icon" width="112" />
  <h1>Health Panel</h1>
  <p>离线隐私优先的华为运动健康 Android 本地面板（Liquid Glass UI &amp; 容器变换动效）+ 内置本机只读 MCP Server。</p>
  <p>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" /></a>
    <a href="#环境要求与构建"><img src="https://img.shields.io/badge/Android-API%2031%2B%20(arm64--v8a)-3DDC84.svg" alt="Android" /></a>
    <a href="#环境要求与构建"><img src="https://img.shields.io/badge/Root-Local%20DB-red.svg" alt="Root Required" /></a>
    <a href="#更新日志"><img src="https://img.shields.io/badge/Version-v1.7.9-orange.svg" alt="Version v1.7.9" /></a>
  </p>
</div>

<p align="center">
  <img src="docs/assets/preview.webp" alt="Health Panel 界面与功能介绍" width="100%" />
</p>

> [!IMPORTANT]
> **自动读取本机数据库需要 Root 权限。** 自动读取本机「华为运动健康」数据库（`hihealth_003.db`）并恢复 SQLCipher 密钥需要设备已获取 **Root 权限**（Magisk / KernelSU / APatch）；未 Root 设备可使用穿戴设备互联，或手动导入已准备好的本地数据库或全量解密 ZIP。

> [!NOTE]
> **UI 现状说明：** 随着功能的日益完善以及多个分支 / PR 的持续合入，目前部分页面的 UI 界面会稍显混乱，存在视觉与交互不统一的情况。在接下来的 **1～2 个月内**，我们将着重优化并统一整体 UI 表现。

---

## 核心特性

Health Panel 现支持通过可选的独立会话连接华为穿戴设备，在保留原有本地健康面板的同时，把设备数据直接导入 HP 自己的数据库：

- **无需把华为运动健康作为数据桥接**：HP 通过经典蓝牙 RFCOMM 或低功耗蓝牙 GATT 建立自己的会话；华为手环 9 的 BLE 路径待真机验证。首次仍需按设备要求完成系统配对及设备确认，功能以设备实际声明为准。兼容范围见 [`docs/WATCH_COMPATIBILITY.md`](docs/WATCH_COMPATIBILITY.md) 和 [`docs/WATCH_PROTOCOL.md`](docs/WATCH_PROTOCOL.md)。
- **健康数据进入现有页面**：同步步数、活动、心率、血氧、压力、设备声明支持时的独立情绪状态、睡眠、HRV、腕温、体温、运动摘要、运动心率、GPS 轨迹与心电到 HP 原有数据表和展示页面；健康同步约每 10 分钟检查，失败后约 1 分钟重试，交互事件会优先发送。
- **脉搏波心律失常原始记录**：设备实际提供字典 `700004` 时，同步 RR 间期、逐拍分类和 PPG 振幅，并直接显示在现有「心脏健康研究」的“本软件算法”数据源中；不新增独立的脉搏波页面，也不在「华为穿戴设备互联」中重复放入口。不支持的设备不会产生 `700004` 来源记录，连接结果保留原因。HP 不会把本软件分类伪装成华为官方结论。
- **穿戴联动**：「健康数据来源」可在本地与互联两种来源间切换；「华为穿戴设备互联」集中管理连接、通知来源与静默规则、提醒模式、电量提醒、Wi-Fi、入睡联动和后台保活。ColorOS 的闹钟/计时器/日历反控、流体云实况、媒体实况与设备空间通过 HP 自身 LSPosed 模块接入，未启用作用域时不影响宿主应用。
- **统一健康数据查询**：日汇总、心率/血氧/压力/HRV/体温、睡眠、运动和心电图在导入后都写入 HP 原有的归一化表，因此仪表盘、趋势图、AI 解读、Health Connect 和聚合接口无需区分数据来自华为运动健康还是互联直读设备。脉搏波是唯一同时存在厂商结论与 HP 本地分类的指标；心率详情、时间范围和详情弹窗会在两份记录中选择时间较新的来源，并在界面里明确标注“华为运动健康”或“本软件算法”。
- **外观与图片**：界面默认跟随手机日夜模式，可手动覆盖；设备空间优先使用手动图片，其次读取本机华为设备资料缓存取得的产品图，最后回退通用手表图。具体适配说明见 [`docs/UI_ADAPTATION.md`](docs/UI_ADAPTATION.md)。

独立会话、通知正文、配对密钥、Wi-Fi 密码和诊断日志均按各自边界保存在 HP 的进程或私有存储内；诊断导出只包含字段白名单中的状态代码。原有本地模式、数据库导入、地图、AI 解读、训练计划、MCP 与网页服务保持不变。

### 1. 全本地离线健康面板（`:panel`）
- **纯本地解析**：通过 Root 自动恢复 SQLCipher 4 原始密钥并在本机解密 `hihealth_003.db`，结合 Chaquopy 内嵌 Python 3.12 与本地 SQLite 完成数据汇总与图表渲染，无需云端上传。
- **全面健康看板**：
  - **摘要与深度洞察**：活动三环、训练准备度（Readiness）、睡眠、静息心率、HRV、血氧、呼吸频率、皮肤温度，以及 ACWR 训练负荷、睡眠关联与有氧效率分析。
  - **心脏健康研究 & 心率 / 心电图**：解析华为心脏健康研究真实记录、华为运动健康「脉搏波心律失常分析」以及本软件独立 RR 间期心律分类算法；支持 ECG 波形与本地单导联节律识别、自定义预警阈值与板块开关。
  - **身体测量（华为体脂秤）**：15 项核心体征、人体成分环图、8 电极分段矢量肌群图及同龄参考对比。
  - **体能训练**：多运动类型检索、分段（Splits）、心率区间、跑姿指标与高德地图轨迹；支持 JSON 导出。
  - **交互体验**：支持页面板块自定义显示与排序、主流图表长按拖动游标读数、日夜主题切换动画。

### 2. 内置本机只读 MCP Server（`PanelMcpService`）
- 轻量级 HTTP JSON-RPC 2.0 服务，默认监听 `127.0.0.1:18765/mcp`（支持 MCP `2025-11-25` / `2025-06-18` / `2025-03-26`）。
- 默认仅绑定回环地址，强制校验 256-bit `Bearer Token`、`Host` 与请求体大小并拒绝浏览器跨域；所有工具均为只读（`readOnlyHint: true`），底层 SQLite 以只读模式打开。
- 提供 1 个摘要资源（`health://overview`）与 9 个只读工具：`get_health_overview`、`get_daily_summary`、`get_day_detail`、`get_metric_detail`、`list_workouts`、`get_workout_detail`、`get_sleep_sessions`、`get_ecg_records`、`get_pro_insights`。

### 3. 可选 AI 解读与训练计划（默认关闭）
- **AI 解读**：在摘要页生成今日健康总结与分级状态徽标，支持多轮对话、思考模式与按天分组历史会话；与 MCP 共用同一套 9 个只读健康工具。
- **AI 训练计划**：在体能训练页结合个人信息、设备条件与近期恢复/负荷数据生成并动态调整 7 天计划，支持手动编辑与完成度自动评估。
- **自定义服务商与隐私**：内置 DeepSeek、通义千问、智谱 GLM、Kimi、豆包、硅基流动、OpenAI、Gemini、本地 Ollama 及任意 OpenAI 兼容接口，模型列表从 `/models` 实时拉取；API Key 经 AndroidKeyStore（AES-256-GCM）加密存储，关闭时不发起任何外网请求。*AI 内容仅供参考，不构成医疗建议。*

### 4. Health Connect 写入与本地网页服务（均为可选）
- **Health Connect 写入**：支持将步数、心率、HRV、血氧、睡眠、运动、身体成分、体温等 13 类数据按类开关并幂等写入 Android Health Connect。
- **本地网页服务**：默认监听 `127.0.0.1:18766`，可通过 `adb forward tcp:18766 tcp:18766` 或可选局域网模式，在电脑浏览器以桌面布局只读访问健康面板。

### 5. 独立离线解密 CLI（[`decrypt_db.py`](decrypt_db.py)）
- 基于 OpenSSL `libcrypto` 离线解密 `hihealth_003.db`（SQLCipher 4）与华为创新研究数据库快照，支持 `--recover-key` 密钥恢复与 `--verify-all-hmac` 逐页校验。

---

## 快速开始

### 1. 安装应用
1. 下载 [Release APK](https://github.com/CCCche/huawei-health-panel/releases) 或自行编译调试包（`android-app/panel/build/outputs/apk/debug/panel-debug.apk`；自行构建的签名可能与发行版不同，切换前请先备份数据）。
2. 打开 **Health Panel**：已 Root 设备可直接点击同步自动解密导入，也可在「更多」中手动导入本地数据库或已解密的全量 ZIP。

### 2. 测试内置 MCP Server
```bash
curl -sS -X POST http://127.0.0.1:18765/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer YOUR_TOKEN' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

### 3. 离线解密数据库（可选）
```bash
# 解密 hihealth_003.db（指定密钥或 --recover-key 自动恢复）
python3 decrypt_db.py --src /path/to/hihealth_003.db --dst /path/to/hihealth_plain.sqlite --key-hex <64-char-hex-key> --verify-all-hmac

# 华为创新研究全量解密
python3 decrypt_db.py --research-dir /path/to/research-snapshot/databases --research-apk /path/to/research-snapshot/base.apk --dst /path/to/new-research-export
```

---

## 仓库结构

```text
.
├── decrypt_db.py              # 独立 SQLCipher 4 离线解密与密钥恢复 CLI
├── docs/                      # 应用图标、预览图与迭代记录
└── android-app/
    ├── panel/                 # 核心主面板 APK（Kotlin + Chaquopy Python 3.12 + WebView + MCP + AI）
    ├── offline/               # Compose + COUI-Kit 原生离线实验模块
    └── app/                   # 早期示例壳工程（已脱敏）
```

---

## 环境要求与构建

- **运行环境**：Android 12+（`minSdk = 31`，`arm64-v8a`）；自动同步本机数据需 Root 权限。
- **构建环境**：JDK 17+、Android SDK（`compileSdk 37` / `targetSdk 36`）、Android NDK（推荐 `28.2.13676358`，支持 Linux / macOS / Windows，可通过 `ANDROID_NDK_HOME` 指定）、Python 3.12+、Node.js（可选）。

```bash
# 1. 前端脚本语法检查
for f in app ai-insight health-connect web-server body-anatomy; do
  node --check "android-app/panel/src/main/assets/static/${f}.js"
done

# 2. Python 单元测试
PYTHONPATH=android-app/panel/src/main/python \
  python3 -m unittest discover -s android-app/panel/src/test/python -v

# 3. Android 单元测试与调试包构建
cd android-app
./gradlew :panel:testDebugUnitTest :offline:testDebugUnitTest :panel:assembleDebug
```

---

## 隐私与安全声明

- 默认启动时会访问 GitHub Releases API 检查更新，可在「更多」中关闭。

- 仓库不包含任何个人健康数据库、凭据、密钥或真实个人域名。
- 数据默认 100% 本地离线解析；地图轨迹仅放行高德公开瓦片域名（`autonavi.com`）。
- Root 提权仅用于恢复本机数据库密钥，请仅在个人可控设备运行并妥善保管导出的明文 SQLite 与 MCP Token。
- AI 解读与训练计划默认关闭，开启并授权后仅向你配置的服务商发送健康摘要（明文 HTTP 仅放行 `127.0.0.1` / `localhost`）。

---

## 致谢与开源引用

| 项目 / 库 / 规范 | 用途说明 | 协议 / 来源 |
| :--- | :--- | :--- |
| **Liquid Glass UI** | 仪表盘玻璃拟态卡片、触控高光与底栏基础样式 | MIT（`dashboard-glass-LICENSE.txt`） |
| **React & React DOM (19.2.0)** | 内嵌于 `dashboard-glass.js` 的 UI 渲染运行时 | MIT |
| **Leaflet (1.9.4)** | 运动路线地图与轨迹图层渲染 | BSD-2-Clause（`vendor/Leaflet-LICENSE.txt`） |
| **react-native-body-highlighter** | 8 电极体脂秤分段矢量肌群路径 | MIT（`body-anatomy-LICENSE.txt`） |
| **Chaquopy (17.2.0)** | Android APK 内嵌 Python 3.12 运行时 | Chaquopy License |
| **COUI-Kit** | ColorOS 风格 Compose 组件库（`:offline` / `:app`） | MPL-2.0（[ItosEO/COUI-Kit](https://github.com/ItosEO/COUI-Kit)） |
| **AndroidX / Jetpack Compose** | Android 导航、边到边适配与原生 UI 容器 | Apache-2.0 |
| **Model Context Protocol (MCP)** | 本地只读 JSON-RPC 2.0 Tool / Resource 协议适配 | MCP Specification |
| **SQLCipher 4 & OpenSSL** | 页级 HMAC-SHA512 校验与 AES-256-CBC 离线解密规范 | BSD-style / Apache-2.0 |
| **AutoNavi（高德地图）** | 运动轨迹公开 HTTPS 地图瓦片服务 | 第三方公开瓦片条款 |
| **WatchLink** | 华为穿戴设备协议与 ColorOS 联动行为研究；实现按 HP 结构独立编写，不复制源码或素材 | [GPL-3.0](https://github.com/maimaiguanfan/WatchLink)（仅作互操作参考） |
| **Gadgetbridge** | 华为设备连接、认证、DeviceConfig 与文件传输协议资料 | [AGPL-3.0-or-later](https://codeberg.org/Freeyourgadget/Gadgetbridge)（仅作协议参考） |
| **Huawei HMS Health Kit / Apple Health / ColorOS** | 数据点常量规范与卡片排版 / 容器变换动效设计参考 | 文档与视觉设计参考 |

---

## 更新日志

### `v1.7.9`（`versionCode = 99`）

- 合入 [PR #13](https://github.com/CCCche/huawei-health-panel/pull/13)，华为穿戴设备独立互联新增 BLE/GATT 通道与自动选路，并优化增量同步游标与连接进度反馈。
- 新增「从华为运动健康补全」历史数据合并入口，完善首次授权、保活引导、醒来睡眠时长通知与启动遮罩体验。
- 重构互联菜单分组与设备能力提示，优化诊断日志分类与隐私过滤。

### `v1.7.8`（`versionCode = 98`）

- 合入 [PR #11](https://github.com/CCCche/huawei-health-panel/pull/11)，体能训练页新增「导出 TCX 压缩包」入口，支持将全部已同步运动批量导出为标准 Garmin TCX 格式 ZIP。
- 补齐无 GPS 室内运动与蓝牙直连运动的心率/步频轨迹导出、数据库读写并发保护、桌面网页端提示与窄屏顶栏排版适配。

### `v1.7.7`（`versionCode = 97`）

- 合入 [PR #9](https://github.com/CCCche/huawei-health-panel/pull/9)，完善蓝牙直连的健康数据同步、后台唤醒恢复、ColorOS 系统天气同步与卡片时间范围联动。
- 新增蓝牙直连来电提醒，支持多系统电话与微信语音/视频来电同步、接通与挂断自动停震以及手表端拒接来电。

### `v1.7.3`（`versionCode = 93`）

- 增加了海拔数据获取与显示。
- 优化了部分动画。

### `v1.7.2`（`versionCode = 92`）

- 修复睡眠摘要和详情误选短片段的问题，保留独立小睡记录。
- 按设备和数据类型保存同步进度，减少脉搏波历史数据重复查询。运动心率和 GPS 轨迹可在后续同步中继续补传。
- 优先处理同步期间到达的闹钟提醒，分开展示健康同步、设备连接和交互结果，避免通知覆盖同步失败状态。

### `v1.7.1`（`versionCode = 91`）

- 修复华为穿戴设备互联同步完成后，页面仍显示旧数据的问题。
- 分开展示皮肤温度与夜间温度偏差，避免把实际温度误读为偏差值。下次增量同步时会从已有源数据中补录温度记录。

### `v1.7.0`（`versionCode = 90`）

- 合入 [PR #4](https://github.com/CCCche/huawei-health-panel/pull/4)，支持直接连接华为穿戴设备。可在「健康数据来源」切换本地与互联数据，具体功能取决于设备支持情况。
- 优化压力与情绪页面、睡眠作息展示和中文文案，调整顶部穿戴设备电量显示。
- 新增启动时自动检查 GitHub 正式版，发现新版后可点击下载 APK 并手动安装。可在「更多」中关闭自动检查或随时手动检查。
- 修复部分心搏间期数据导致同步失败的问题，改善穿戴设备会话过期后的重试和同步状态显示。

### `v1.6.1 – v1.6.15`（`versionCode = 89`）
- **心脏健康研究与心率页增强**：解析 `Plugin_heartstudy_heart.db` 真实测量记录与报告；导入华为运动健康「脉搏波心律失常分析」；新增本软件独立 RR 间期心律分类算法（`IMPORT_SCHEMA = 10`）。
- **详情页与交互升级**：重构心脏健康研究页与心率页自定义板块；新增脉搏波日期范围弹窗、分级异常占比提示与长按自定义预警阈值；测量统计、脉搏波、睡眠呼吸暂停、活动逐时图等支持长按游标拖动读数。

### `v1.2.0 – v1.6.0`（`versionCode = 64 – 74`）
- **可选 AI 解读与训练计划**：摘要页新增 AI 解读卡片与全屏原生对话页（复用 9 个只读 MCP 工具、多服务商云端拉取模型、思考模式、按天历史会话）；体能训练页新增 7 天 AI 训练计划、设备条件配置与完成度评估。
- **生态与体验扩展**：新增 Health Connect 13 类数据写入、本地网页服务（桌面版只读视图）、摘要/浏览页板块自定义排序，以及可自定义的日夜主题切换动画。

### `v1.1.0 – v1.1.1`（`versionCode = 62 – 63`）
- 新增华为体脂秤「身体测量数据」（15 项体征、人体成分环图、8 电极分段肌群图与同龄参考）。
- 新增华为创新研究分类（心脏、血管、呼吸、睡眠呼吸暂停、高原血氧、血压）与全量解密 ZIP 导入。

### `v1.0.0 – v1.0.9`（`versionCode = 22 – 31`）
- 发布 `:panel` 首个稳定版；陆续加入心电图本地波形节律识别、骑行速度与游泳百米配速、准备度趋势长按选线、空闲预加载与容器变换动效优化。
