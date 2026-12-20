# 手表经典蓝牙会话的兼容范围

HP 的独立手表功能只使用标准 Android 蓝牙 API，不加载 WatchLink、华为运动健康或 OPPO
健康的进程、数据库密钥和已保存绑定。`xyz.orachen.health.panel.watch` 包中的 Kotlin
实现使用 HP 自己的偏好文件 `health_panel_watch_bindings` 与 AndroidKeyStore 别名
`HealthPanel.Watch.Binding.v1`。

当前接入的是华为穿戴设备通用的经典蓝牙 RFCOMM 服务
`82ff3820-8411-400c-b85a-55bdb32cf060`，包括：

- TLV 字段、CRC16 与分片帧的编解码；
- 通信参数、连接状态和认证方式协商；
- HiChain JSON 的首次绑定、保存绑定并重新认证，以及根据 `1/0x33` 明确回复选择的
  HiChain Lite PIN、挑战/应答、`1/0x0F` 绑定参数与 `1/0x0E` Bond 流程；
- AES-CBC/GCM 会话报文；
- `0x37` 扩展能力查询、`1/3` 健康服务能力查询与 `1/8` 电量读取。
- 服务 `0x07` 的步数/活动/连续心率/血氧分页、基础睡眠分页和当日活动汇总；
- 服务 `0x2C` 的自动压力 RRI 文件和 `700013` 类真睡眠 `sequence_data` 文件；
- 服务 `0x2C/0x01` 的文件类型 `0x16`，按字典 `700004` 读取脉搏波心律失常原始记录；
  HP 根据设备对文件名 `sequence_data` / `SampleSequence` 的实际回复判定能力，不按
  商品型号硬编码。文件摘要包含 `rriArray`（700004616）、`waveClass`（700004095）、
  `rriArrayLen`（700004347）和 `firstValley`（700004809）；每条明细为 28 字节的
  PPG 时间戳与 5 路振幅包。
- 服务 `0x17` 的运动列表、运动摘要和 `0x0A` 运动心率分页；
- 服务 `1/0x31` 的 GPS 文件能力查询和 `0x2C/0x11` 的 `<运动编号>_gps.bin` 下载；
- 服务 `0x2C/0x18` 的 `ecg_analysis_data.bin` 自动心电图文件；
- 服务 `0x34/1` 的 Wear Engine 体征字典握手、分页和 ACK；WATCH Air 当前固件对 HRV、
  腕温、体温请求返回空 `RECEIVED` ACK 时不写入任何占位值。
- 服务 `2/1` 的普通通知投递和 `2/6` 的同步撤回。通知和撤回共用同一条连接生成的随机
  `wireKey`，并在撤回后从活跃集合移除。
- 服务 `1/47` 的 Wi-Fi 记录同步。扩展位 241 决定是否附加无线能力字段；缺少新能力表时
  在能力未知的情况下尝试一次，并以手表 ACK 的 `100000` 成功码作为结果。
- 服务 `7/15` 的设备实时睡眠状态报告。载荷 TLV 字段 1 的值为 16 表示设备检测到
  入睡，为 4 表示醒来；该事件只在设备声明扩展位 136 时启用。HP 前台服务会保持认证
  会话监听，并定期切换会话以继续后台健康同步。
- 服务 `8/9` 的原生闹钟提醒开启、`8/10` 的停止/延后回传与关闭。WATCH Air 会把用户动作
  以相同的提醒编号送回，HP 再把动作映射回 ColorOS Clock 的原生状态转换。

通知能力协商先查询 `1/3` 的通用连接命令，再查询 `2/3` 的通知命令。WATCH Air
`7.0.0.118(SP10C00M01)` 对后一个查询返回 `100000` 成功 ACK，但不附带 `0x81`
命令标志表。HP 将这种情况视为兼容路径，继续发送 `2/1` 通知和 `2/6` 撤回；只有手表
明确返回失败码时才中止。此路径已在测试机与 WATCH Air 上确认通知实际显示，并确认
手机侧收起通知后手表同步撤回。

WATCH Air 是当前已经完成真机验证的设备样本，不是代码中的型号判断。菜单、设备和协议层
统一面向公开相同华为服务的穿戴设备；实况窗、静默推送、Wi-Fi、健康和睡眠状态等能力
按设备声明位与服务回复启用。完整矩阵见 `docs/WATCH_COMPATIBILITY.md`。

## 认证通道选择

HP 只依据手表对 `1/0x33` 的回复选择后续握手。回复选择 HiChain 时继续使用 HP 自己的
ISO 身份与绑定；回复选择 HiChain Lite 时，HP 读取加密 PIN 数据，用认证版本对应的摘要
秘密完成挑战/应答，再从 `1/0x0F` 取得初始加密计数器，通过 `1/0x0E` 提交由 HP 新生成的
长期密钥。Bond 的 IV 先消耗一个计数器值，之后第一个普通加密命令继续递增，避免重放窗口
与手表不一致。设备类型 4 使用独立随机 IV；其他现代/旧设备使用随机前 12 字节加 32 位
递增计数器。

HiChain Lite 支持认证版本 `1 / 3 / 4`、摘要算法 `0 / 1` 和加密方式 `0 / 1`。版本 2
需要设备事先已有同一预共享认证密钥，不能由 HP 通过一次独立配对生成；PAKE/STS 与旧
Normal Mode 也不能用 Lite 报文替代，因此 HP 对这些协商结果明确拒绝。认证结果和实际使用
的通道会写入不含密钥的兼容报告。

导入结果只写 HP 自己的 `daily_summary`、`sleep_sessions`、`vitals_points`、`workouts`、
`ecg_records`、`pulse_arrhythmia_local` 和 `sync_meta`。脉搏波心律失常文件只写入
“本软件算法”表，并保留逐拍 RR 间期、心搏分类和 PPG 振幅；这些记录直接复用现有
「心脏健康研究」页面，不新增独立的脉搏波页面或「华为穿戴设备互联」入口。设备返回空结果码
`207` 或拒绝文件初始化时记录为“不支持”且不产生 `700004` 来源记录，传输中断不会抹掉以前已确认的
支持状态。
结果字典 `500007` 在 WATCH Air 当前固件上返回空页，因此 HP 不会伪造华为官方结论。
WATCH Air 的独立会话约 30 秒后到期，文件服务会把后续分块请求以
`0x2C/0x04`、字段 `127=100004` 拒绝。HP 不能把该响应当作“暂无分片”继续等待，而要在
识别后保存已完成的窗口并从游标重连。一次最多请求 1,952 字节，避免依赖手表连续推送
整个 `maxBlock`；3.5 秒内没有数据分片时也只短暂重发一次，随后把当前窗口保留为续扫
任务。后台服务立即建立仅读取脉搏波历史的新会话，不再重复下载其他健康数据。大于
128 KB 的时间窗口继续按时间对半拆分，使单个文件在会话有效期内完成。续扫游标写入
`sync_meta`；完整历史扫完后自动切换为按最新记录时间做增量同步。连接中断不会撤销此前
确认的支持状态或已入库记录。
运动心率分页使用表头声明的采样间隔、行宽和心率列开关，
每段最多接受 4096 个并限制为生理范围和运动起止时间。GPS 文件按小端相对米增量投影到
WGS84 坐标，跳过暂停点并最多保留 12000 个路径点；较旧或不可解析的运动仍保留摘要。
自动 ECG 按 WatchLink Air 验证的 56 字节记录头和 15000 个 500 Hz 浮点采样解析，转换
为 HP 的微伏差分压缩格式后幂等写入；无效记录跳过，结构错误会拒绝完成确认。

后台自动同步使用 HP 自己保存的 `watch_device_prefs` 地址与 `watch_feature_prefs`
开关。`WatchAutoSyncService` 是 connected-device 前台服务，复用同一套 RFCOMM、
WatchSession 和导入器；健康同步按约 10 分钟检查一次，失败后 1 分钟重试。打开 HP 时若
距离上次成功健康同步已超过 2 分钟会立即补检；通知、提醒、电量、实况窗、Wi-Fi 和设备
空间操作按事件触发，事件处理不会把已经到期的健康同步再推迟一整轮。它不读取或启动华为
运动健康，也不依赖已卸载的原版 WatchLink。通知监听由系统
`NotificationListenerService` 绑定；即使周期同步关闭，只要通知镜像开关开启，服务也会
按新通知和撤回事件连接手表交付，不额外拉取健康历史。

同一连接内的发送顺序是交互优先：认证后先重新检查当前队列并发送到达的实况、通知、提醒
和其他即时操作，然后继续本次健康同步。这样在蓝牙连接或认证期间生成的导航撤回不会被
连接开始时取得的旧队列快照漏过；健康同步仍会在交互完成后照常执行。

协议字段布局和互操作常量经过以下公开资料与实测结果交叉核对：

- [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/7413fc897f47a060c5e51517f425e4f937f2c3c4)
  的 Huawei 连接、认证、DeviceConfig 与文件传输实现（AGPL-3.0-or-later，版权归其贡献者）；
- WatchLink Air 0.9.x 的 `air/NOTICE.md` 及其在 WATCH Air
  `7.0.0.118(SP10C00M01)` 上验证过的协议说明；
- 本机对测试机与 WATCH Air 的 SDP、RFCOMM、配对确认、电量和扩展能力进行的实测。

HP 这里只接入完成独立会话所需的最小协议层，代码按 HP 的结构和测试框架重新实现。
步数体征与基础睡眠的七/三十天查询超过单轮页预算时，优先读取手表返回的最新页尾，
避免七天内页数较多时反复只导入最旧几小时而看不到当前心率、血氧、活动与睡眠。
运动心率、GPS 轨迹和自动 ECG 已完成协议解析、入库及完整会话的模拟报文验证；自动 ECG
还已在测试机上从 WATCH Air 下载 60124 字节文件、解析 1 条并写入 HP。运动心率和 GPS
仍需在手表保存对应运动记录后做实表验收。独立的闹钟/计时器/日历反控已完成：ColorOS
Clock 的真实响铃不会发布普通响铃通知，因此 HP 包含一个静态作用域为 Clock 的轻量
LSPosed 适配器，截获 `AlarmKlaxon.start`，以受控 ContentProvider 送入 HP 服务，并把
手表返回的动作经随机令牌送回 Clock 进程。测试机与 WATCH Air 已确认手表出现强提醒，
点击停止后 Clock 执行原生 `setDismissState` 并停止 `AlarmService`。
计时器部分同样完成：HP 截获 `TimerFloatingViewService` 的真实倒计时结束事件，手表显示
计时名称并回传动作；停止动作调用 Clock 的完整停止方法，`TimerKlaxon` 与计时提醒界面
均立即关闭。测试机与 WATCH Air 已确认“示例提醒”标题和停止反控。

设备空间桥接按当前 `com.heytap.mydevices 17.25.30` 的 `DeviceAppConfigManager`、
`ConfigurationManager`、`DeviceAppScannerImpl`、`DeviceAppProviderQuery` 和
`QuickAppCardAction` 结构校验后安装。HP 进程不读取 MyDevices 的数据库；MyDevices 只
投影虚拟手表名称、连接、电量和充电状态。宿主重启后会向 HP 发 `PULL_V1` 请求，HP
校验调用 UID 后返回最近状态；关闭开关会发送禁用快照并让宿主移除卡片。已在测试机
上确认卡片创建、关闭、重启恢复和点击打开 HP。

## 致谢与实现边界

- 感谢 [Health Panel](https://github.com/CCCche/huawei-health-panel) 项目、作者
  **Orachen（CCCche）** 及贡献者提供本地健康面板、数据库模型、展示页面和 Android
  工程基础。本改动沿用其 MIT 许可证。
- 感谢 [WatchLink](https://github.com/maimaiguanfan/WatchLink) 项目、作者
  **maimaiguanfan** 及贡献者公开的华为设备协议研究、ColorOS 联动行为与 Air 实验路径
  说明。实现参考了这些公开事实和行为，但 HP 的协议层、绑定存储、队列、设置页和 LSPosed
  桥接均按自身结构独立编写，没有复制 WatchLink 的 GPLv3 源代码或产品图片素材。
- 感谢 [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) 贡献者公开的
  华为设备连接、认证和设备配置资料（AGPL-3.0-or-later）；这里仅参考协议事实并独立实现。
