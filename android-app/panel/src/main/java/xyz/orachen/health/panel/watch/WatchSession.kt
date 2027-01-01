package xyz.orachen.health.panel.watch

import xyz.orachen.health.panel.WatchSyncDiagnostics
import xyz.orachen.health.panel.WatchSyncPhase
import xyz.orachen.health.panel.WatchSyncStage

import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

internal data class WatchBattery(val percent: Int, val charging: Boolean)

internal class WatchSessionRestartRequiredException(message: String) :
    WatchProtocolException(message)

internal class WatchCapabilities(raw: ByteArray) {
    private val bits = raw.copyOf()

    val byteCount: Int get() = bits.size

    fun supports(index: Int): Boolean =
        index >= 0 && index / 8 < bits.size && bits[index / 8].toInt() and (1 shl (index % 8)) != 0

    fun supportedSummary(): String {
        val labels = listOf(
            56 to "双通道",
            83 to "数据同步配置",
            142 to "路由表",
            84 to "实况窗基础能力",
            219 to "实况窗扩展能力",
            94 to "静默通知（旧）",
            120 to "静默通知",
            74 to "来电接通同步",
            130 to "微信来电",
            136 to "睡眠状态",
            143 to "真睡眠字典",
            199 to "睡眠卧床时间",
            154 to "健身圆环",
            157 to "微体检报告",
            206 to "情绪状态",
            235 to "日间 HRV",
            29 to "腕温",
            72 to "全天海拔",
            107 to "睡眠呼吸暂停",
            206 to "情绪健康",
            106 to "心电图",
            226 to "心电图扩展",
            241 to "新 Wi-Fi 能力",
        )
        val supported = labels.filter { (bit, _) -> supports(bit) }.map { it.second }
        return if (supported.isEmpty()) "未声明此版本已识别的扩展能力"
        else supported.joinToString("、")
    }
}

internal data class WatchSessionSummary(
    val authenticationProtocol: WatchAuthenticationProtocol,
    val protocolVersion: Int,
    val deviceType: Int,
    val authenticationVersion: Int,
    val encryptionMethod: Int,
    val fragmentSize: Int,
    val createdBinding: Boolean,
    val battery: WatchBattery,
    val capabilities: WatchCapabilities,
    val healthCapabilities: WatchHealthCapabilities.Report?,
) {
    fun message(): String = buildString {
        appendLine("本应用与设备的独立连接已建立。")
        append("绑定：")
        if (createdBinding) appendLine("已在设备确认，并把本应用的绑定保存在本机安全存储中。")
        else appendLine("正在使用本应用保存在本机的绑定。")
        appendLine("设备电量：${battery.percent}%（${if (battery.charging) "充电中" else "未充电"}）。")
        appendLine("连接方式：协议 $protocolVersion，认证 ${authenticationProtocol.label}。")
        append(
            "设备支持的能力：" +
                capabilities.supportedSummary() + "。",
        )
        healthCapabilities?.let {
            appendLine()
            append("健康服务：${it.supportedSummary()}。")
        }
    }
}

/**
 * One authentication and inspection session over a Huawei Bluetooth transport.
 *
 * This class only exchanges session control data. Health-file transfer and continuous background
 * syncing are layered on top once the session and its independent binding have been verified.
 */
internal class WatchSession(
    input: InputStream,
    private val output: OutputStream,
    private val progress: (String) -> Unit = {},
    private val random: WatchRandomSource = WatchCrypto.random,
    private val requestId: Long = System.currentTimeMillis(),
    private val accountId: String? = null,
    private val appVersion: Int = 0,
    private val report: (String, String, Int) -> Unit = { _, _, _ -> },
    private val maxFrameBytes: Int = 65_535,
    private val diagnostics: WatchSyncDiagnostics? = null,
) : WatchExchange, WatchReminderTransport, WatchCallTransport {
    private fun <T> traced(
        feature: String? = null,
        stage: WatchSyncStage? = null,
        phase: WatchSyncPhase? = null,
        work: () -> T,
    ): T = if (diagnostics == null) work() else diagnostics.at(feature, stage, phase, work)

    private val input = DataInputStream(input)
    private var fragmentSize = 244
    private var deviceType = 0
    private var useGcm = false
    private var sessionKey: ByteArray? = null
    private var authenticationProtocol = WatchAuthenticationProtocol.HICHAIN
    private var ivGenerator = WatchIvGenerator(0, 0L, random)
    private var authenticated = false
    private var accountVerified = false
    private var pendingPhoneInfo: WatchFields? = null
    private var phoneInfoSent = false
    private var connectedStatusSent = false
    private var notificationChannelReady: Boolean? = null
    private var notificationConstraintsSupported = false
    private var callConstraints: WatchCallConstraints? = null
    private val pendingAsyncPages = ArrayDeque<WatchDictionaryReply>()
    // A fallback request in the same session must not match an earlier page's ACK.
    private var dictionarySequence = (requestId % 32_000L).toInt()
    private var inspectedHealthCapabilities: WatchHealthCapabilities.Report? = null
    private var extendedCapabilities: WatchCapabilities? = null
    private val serviceSupportCache = HashMap<Int, WatchWifiSupport>()
    private var healthBoundary: (() -> Unit)? = null
    private var fileExchangeDepth = 0
    private val writeLock = Any()

    internal fun <T> runHealthWork(onBoundary: (() -> Unit)?, work: () -> T): T {
        val previous = healthBoundary
        healthBoundary = onBoundary
        return try {
            dispatchHealthBoundary()
            work()
        } finally {
            healthBoundary = previous
        }
    }

    private fun dispatchHealthBoundary() {
        val callback = healthBoundary ?: return
        // Reminder I/O runs on this same worker and must not re-enter the callback.
        healthBoundary = null
        try {
            traced("notifications", WatchSyncStage.INTERACTION) { callback() }
        } finally {
            healthBoundary = callback
        }
    }

    private inline fun <T> runFileExchange(work: () -> T): T {
        if (fileExchangeDepth == 0) dispatchHealthBoundary()
        fileExchangeDepth++
        try {
            return work()
        } finally {
            fileExchangeDepth--
        }
    }

    @Throws(Exception::class)
    fun authenticateAndInspect(
        identity: WatchIdentity,
        phoneModel: String,
    ): WatchSessionSummary {
        val link = call(
            1,
            WatchFields().put(1).put(2).put(3).put(4),
            "协商通信参数",
        )
        fragmentSize = link.unsigned(2, 244)
        deviceType = link.unsigned(7, 0)
        val encryptionMethod = link.unsigned(12, 0)
        val nonce = link.requireBytes(5)
        if (nonce.size < 2) throw WatchProtocolException("设备没有返回认证版本")
        val authenticationVersion = nonce[1].toInt() and 0xff
        val authAlgorithm = link.unsigned(8, 0)
        val serverNonce = if (nonce.size >= 18) nonce.copyOfRange(2, 18) else ByteArray(0)
        val protocolVersion = link.unsigned(1, 0)
        if (fragmentSize !in 16..65535) {
            throw WatchProtocolException("设备协商了无效的分片长度：$fragmentSize")
        }
        progress(
            "通信参数：协议 $protocolVersion，设备类型 $deviceType，" +
                "认证版本 $authenticationVersion，加密方式 $encryptionMethod，" +
                "分片 $fragmentSize",
        )
        if (deviceType !in setOf(1, 2, 3, 4)) {
            throw WatchProtocolException(
                "尚未适配当前华为穿戴设备类型：$deviceType（本应用不会对该类型猜测认证流程）",
            )
        }
        if (encryptionMethod > 1) {
            throw WatchProtocolException("尚未适配该加密方式：$encryptionMethod")
        }

        val connectionStatus = call(
            0x16,
            WatchFields().number(1, 1),
            "查询设备连接状态",
        ).unsigned(1, 255)
        if (connectionStatus != 0 && connectionStatus != 1 && connectionStatus != 255) {
            throw WatchProtocolException(
                "设备返回连接状态 $connectionStatus，请确认它未连接其他应用",
            )
        }

        val phoneIdentifier = identity.phoneIdentifier()
        var binding = identity.binding()
        val authenticationMode = if (deviceType == 4) 4 else 2
        val negotiationRequest = WatchFields()
            .number(1, authenticationMode)
            .number(2, 1)
            .put(5, phoneIdentifier)
            .number(3, 1)
            .number(4, 0)
        if (authenticationMode == 4) {
            negotiationRequest.put(6)
                .put(7, phoneModel.toByteArray(Charsets.UTF_8))
        }
        if (encryptionMethod == 1) negotiationRequest.number(13, 1)
        val negotiated = call(
            0x33,
            negotiationRequest,
            "协商认证方式",
        )
        val first = negotiated.unsigned(1, -1)
        val second = negotiated.unsigned(2, -1)
        authenticationProtocol = try {
            WatchAuthenticationNegotiation.resolve(negotiated)
        } catch (error: WatchProtocolException) {
            throw WatchProtocolException(
                "${error.message}（协商回复 $first/$second）",
                error,
            )
        }

        useGcm = encryptionMethod == 1 || deviceType == 4
        ivGenerator = WatchIvGenerator(deviceType, 0L, random)
        var createdBinding = false
        if (authenticationProtocol == WatchAuthenticationProtocol.HICHAIN) {
            if (binding == null) {
                val pin = call(
                    0x2c,
                    WatchFields().put(1),
                    "等待设备确认配对（如设备出现提示，请在设备上确认）",
                )
                val pairingSecret = WatchCrypto.pairingSecret(
                    pin,
                    authenticationVersion,
                    useGcm = encryptionMethod == 1,
                )
                val issued = WatchHiChain(
                    exchange = this,
                    localIdentity = phoneIdentifier,
                    creatingBinding = true,
                    random = random,
                    requestId = requestId,
                ).run(pairingSecret)
                identity.saveBinding(issued)
                binding = issued
                createdBinding = true
                progress("本应用的独立绑定已保存到本机安全存储")
            }

            sessionKey = WatchHiChain(
                exchange = this,
                localIdentity = phoneIdentifier,
                creatingBinding = false,
                random = random,
                requestId = requestId,
            ).run(binding)
        } else {
            if (authenticationVersion == 2) {
                throw WatchProtocolException(
                    "该设备使用旧的预共享密钥认证方式；本应用无法在不导入其他应用数据的情况下完成首次绑定",
                )
            }
            if (serverNonce.isEmpty()) {
                throw WatchProtocolException("HiChain Lite 握手缺少远端随机数")
            }
            val legacy = WatchHiChainLite(
                exchange = this,
                savedBinding = binding,
                phoneIdentifier = phoneIdentifier,
                serverNonce = serverNonce,
                authVersion = authenticationVersion,
                authAlgorithm = authAlgorithm,
                encryptMethod = encryptionMethod,
                ivGenerator = ivGenerator,
                random = random,
            ).run()
            sessionKey = legacy.sessionKey
            createdBinding = legacy.createdBinding
            if (createdBinding) {
                identity.saveBinding(legacy.sessionKey)
                progress("本应用保存的旧设备绑定已写入本机安全存储")
            }
        }
        authenticated = true
        accountVerified = false
        progress("本应用已完成设备认证（${authenticationProtocol.label}）")

        val validAccountId = accountId?.trim()?.takeIf { it.length >= 6 && it.all(Char::isDigit) }
        if (validAccountId != null) {
            runCatching {
                request(0x07, WatchFields().put(1).put(2).put(3).put(4), "读取设备版本")
            }
            runCatching {
                val nowSec = (System.currentTimeMillis() / 1000L).toInt()
                val tz = java.util.TimeZone.getDefault()
                val offsetSec = tz.getOffset(System.currentTimeMillis()) / 1000
                val tzHour = offsetSec / 3600
                val tzMin = kotlin.math.abs((offsetSec % 3600) / 60)
                val tzHourByte = if (tzHour < 0) (0x80 or kotlin.math.abs(tzHour)) else tzHour
                val timeFields = WatchFields()
                    .integer(1, nowSec)
                    .put(2, byteArrayOf(tzHourByte.toByte(), tzMin.toByte()))
                request(0x05, timeFields, "同步设备时间")
            }
            runCatching {
                val svcList = byteArrayOf(
                    2, 7, 9, 10, 12, 15, 22, 23, 24, 26, 27, 28,
                    32, 33, 35, 39, 40, 44, 48, 50, 52, 53, 55, 57,
                )
                request(0x02, WatchFields().put(1, svcList), "查询设备服务能力")
                request(0x03, commandsQuery(0x34, 1), "查询体征字典通道能力")
            }
        }

        val capabilityReply = request(
            0x37,
            WatchFields().put(1),
            "查询设备扩展能力",
        )
        val capabilities = WatchCapabilities(capabilityReply.requireBytes(1))
        if (validAccountId != null) {
            runCatching {
                val acctFields = WatchFields().put(1, validAccountId.toByteArray(Charsets.UTF_8))
                if (capabilities.supports(172)) {
                    acctFields.number(3, 1)
                }
                val acctReply = requestService(0x1a, 0x05, acctFields, "校验账号会话状态")
                val mode = acctReply.unsigned(2, -1)
                if (mode == 0 || mode == 4) {
                    accountVerified = true
                }
            }
            runCatching {
                request(
                    0x31,
                    WatchFields().put(1).put(2).put(3).put(4).put(5).put(6),
                    "查询设备设置能力",
                )
            }
            runCatching {
                write(1, 0x35, WatchFields().number(1, 1))
                connectedStatusSent = true
            }
        }
        extendedCapabilities = capabilities
        var healthCapabilities: WatchHealthCapabilities.Report? = null
        try {
            healthCapabilities = traced("health", WatchSyncStage.CAPABILITIES) {
                val reply = request(
                    3,
                    WatchHealthCapabilities.query(),
                    "查询健康服务能力",
                )
                traced(phase = WatchSyncPhase.PARSE) { WatchHealthCapabilities.parse(reply) }
            }
            if (healthCapabilities == null) {
                progress("设备未确认健康服务能力，继续读取电量")
            } else {
                inspectedHealthCapabilities = healthCapabilities
            }
        } catch (_: WatchProtocolException) {
            progress("健康服务能力查询未确认，继续读取电量")
        }
        val battery = traced("battery", WatchSyncStage.QUERY) {
            val reply = request(8, WatchFields().put(1), "读取设备电量")
            traced(phase = WatchSyncPhase.PARSE) { parseBattery(reply) }
        }
        return WatchSessionSummary(
            authenticationProtocol = authenticationProtocol,
            protocolVersion = protocolVersion,
            deviceType = deviceType,
            authenticationVersion = authenticationVersion,
            encryptionMethod = encryptionMethod,
            fragmentSize = fragmentSize,
            createdBinding = createdBinding,
            battery = battery,
            capabilities = capabilities,
            healthCapabilities = healthCapabilities,
        )
    }

    fun pullFitnessData(
        ecgStartSeconds: Int? = null,
        pulseArrhythmiaHint: WatchPulseArrhythmiaSyncHint? = null,
        pulseOnly: Boolean = false,
        manualRefresh: Boolean = false,
        history: WatchHealthHistory = WatchHealthHistory(System.currentTimeMillis()),
        fileSync: WatchHealthFileSync = WatchHealthFileSync(history.nowMs, manualRefresh),
    ): WatchFitnessData {
        if (!authenticated) throw WatchProtocolException("会话尚未认证")
        if (pulseOnly && pulseArrhythmiaHint != null) {
            val pulse = pullPulseArrhythmiaSafely(pulseArrhythmiaHint)
            return WatchFitnessData(
                samples = emptyList(),
                sleepSegments = emptyList(),
                dailyTotals = null,
                pulseArrhythmiaRecords = pulse.records,
                pulseArrhythmiaCapability = pulse.capability,
                pulseArrhythmiaProgress = pulse.progress,
            )
        }
        val healthStarted = System.nanoTime()
        val capabilities = inspectedHealthCapabilities
        val supportsEmotion =
            capabilities?.supports(WatchDictionaryWire.SERVICE, WatchDictionaryWire.COMMAND) == true &&
                extendedCapabilities?.supports(WatchDictionaryMetric.EMOTION.capabilityBit) == true
        val queryEmotion = supportsEmotion &&
            (manualRefresh || history.scheduled(WatchHealthStream.EMOTION_RECHECK, 30 * 60_000L))
        if (!queryEmotion) report("emotion_status", if (supportsEmotion) "cooldown" else "unsupported", 0)
        if (queryEmotion) announceConnected()
        val supportsTemperature =
            extendedCapabilities?.supports(WatchDictionaryMetric.WRIST_TEMPERATURE.capabilityBit) == true
        if (supportsTemperature && extendedCapabilities?.supports(67) == true) {
            // Huawei Health queries the temperature-study switch on a capable connection.
            // Do not send the alert threshold or enable switch unless the watch confirms study mode.
            write(
                WatchTemperatureProtocol.SERVICE,
                WatchTemperatureProtocol.COMMAND,
                WatchTemperatureProtocol.studyStatus(),
            )
        }
        val samples = ArrayList<WatchFitnessSample>()
        val sleep = ArrayList<WatchSleepSegment>()
        if (supportsTemperature) {
            // 400012 exposes absolute skin temperature. The SDK does not declare
            // a watch-side baseline delta, so keep that dashboard field unset.
            report("skin_temperature_baseline", "unsupported", 0)
        }
        val supportsSteps = capabilities == null ||
            (capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_COUNT) &&
                capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_DATA))
        if (supportsSteps && capabilities?.supports(0x07, 0x23) == true &&
            history.scheduled(WatchHealthStream.REST_CONFIG, 86_400_000L)
        ) {
            // Tell the device that the phone understands the resting-HR field in fitness pages.
            write(7, 0x23, WatchFields().number(1, 1))
            history.confirm(WatchHealthStream.REST_CONFIG)
        }
        if (supportsSteps) {
            val window = fitnessPageWindow(
                history,
                WatchHealthStream.ACTIVITY,
                WatchFitnessProtocol.STEP_COUNT,
                WatchActivityBackfill.PAGE_LIMIT,
                "读取步数、心率与血氧页数",
            )
            val pageIndexes = WatchFitnessProtocol.latestPageIndexes(window.count, WatchActivityBackfill.PAGE_LIMIT)
            val capped = window.count > WatchActivityBackfill.PAGE_LIMIT
            report("activity_live", if (capped) "pages_capped" else "page_count", window.count)
            for ((offset, page) in pageIndexes.withIndex()) {
                progress("同步步数、心率与血氧 ${offset + 1}/${pageIndexes.size}")
                samples += traced("activity", WatchSyncStage.PAGE_DATA) {
                    val reply = readFitnessPage(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.STEP_DATA,
                        pageRequest(page),
                        "同步步数分页 ${page + 1}",
                    )
                    traced(phase = WatchSyncPhase.PARSE) { WatchFitnessProtocol.stepPage(reply) }
                }
            }
            history.confirm(WatchHealthStream.FITNESS_FIELDS)
            val oldest = samples.minOfOrNull { it.startMs }
            if (window.count == 0 || oldest != null) {
                history.confirmPageWindow(WatchHealthStream.ACTIVITY, window.end, capped, oldest)
            }
            report("activity_live", "heart_rate_samples", samples.count { it.heartRate != null })
            history.activityBackfillRange(oldest.takeIf { capped })?.let { range ->
                try {
                    val older = traced("activity_backfill", WatchSyncStage.SYNC) {
                        readActivityBackfill(range)
                    }
                    if (older != null) {
                        samples.addAll(0, older.rows)
                        history.confirmActivityBackfill(older.range.first)
                        report("activity_backfill", "complete_window_minutes", (older.range.last - older.range.first) / 60)
                        report("activity_backfill", "heart_rate_samples", older.rows.count { it.heartRate != null })
                    }
                } catch (error: WatchSessionRestartRequiredException) {
                    throw error
                } catch (_: IOException) {
                    report("activity_backfill", "read_failed", 0)
                    progress("历史活动补读未完成，下次重试")
                }
            }
        } else {
            progress("设备未声明步数/体征分页命令，已跳过")
        }

        val supportsSleep = capabilities == null ||
            (capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.SLEEP_COUNT) &&
                capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.SLEEP_DATA))
        if (supportsSleep) {
            val window = fitnessPageWindow(
                history,
                WatchHealthStream.BASIC_SLEEP,
                WatchFitnessProtocol.SLEEP_COUNT,
                28,
                "读取基础睡眠页数",
            )
            val pageIndexes = WatchFitnessProtocol.latestPageIndexes(window.count, 28)
            for ((offset, page) in pageIndexes.withIndex()) {
                progress("同步基础睡眠 ${offset + 1}/${pageIndexes.size}")
                sleep += traced("basic_sleep", WatchSyncStage.PAGE_DATA) {
                    val reply = readFitnessPage(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.SLEEP_DATA,
                        pageRequest(page),
                        "同步睡眠分页 ${page + 1}",
                    )
                    traced(phase = WatchSyncPhase.PARSE) { WatchFitnessProtocol.sleepPage(reply) }
                }
            }
            history.confirmPageWindow(
                WatchHealthStream.BASIC_SLEEP, window.end, window.count > 28,
                sleep.minOfOrNull { it.startMs },
            )
        } else {
            progress("设备未声明基础睡眠分页命令，已跳过")
        }

        var totals: WatchDailyTotals? = null
        if (capabilities?.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.TOTALS) != false) {
            totals = try {
                traced("daily_totals", WatchSyncStage.QUERY) {
                    val reply = requestService(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.TOTALS,
                        WatchFields().put(1),
                        "读取当日活动汇总",
                    )
                    traced(phase = WatchSyncPhase.PARSE) { WatchFitnessProtocol.totals(reply) }
                }
            } catch (_: WatchProtocolException) {
                progress("当日活动汇总未确认，已保留分页数据")
                null
            }
        }
        val stress = if (capabilities?.supports(0x20, 0x09) == true) {
            readHealthFile(WatchHealthFile.STRESS, history, fileSync) { pullStressFile(history) }.orEmpty()
        } else {
            progress("设备未声明自动压力文件命令，已跳过")
            emptyList()
        }
        val workouts = if (capabilities?.supports(WatchWorkoutProtocol.SERVICE, 0x01) == true) {
            try {
                traced("workout", WatchSyncStage.SYNC) { pullWorkoutSummaries(history) }
            } catch (error: WatchProtocolException) {
                progress("运动记录未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明运动记录命令，已跳过")
            emptyList()
        }
        val trueSleep = if (
            capabilities?.supports(WatchFitnessProtocol.SERVICE, 0x16) == true
        ) {
            readHealthFile(WatchHealthFile.TRUE_SLEEP, history, fileSync) {
                pullTrueSleepFile(history).also { history.confirm(WatchHealthStream.TRUE_SLEEP_DETAILS) }
            }.orEmpty()
        } else {
            progress("设备未声明真睡眠文件命令，已保留基础睡眠")
            emptyList()
        }
        val rawDaytimeHrv = if (
            extendedCapabilities?.supports(WatchDictionaryMetric.HRV.capabilityBit) == true
        ) {
            readHealthFile(WatchHealthFile.RRI, history, fileSync) { pullRawDaytimeHrv(history) }.orEmpty()
        } else {
            progress("设备未声明原始日间 HRV 文件命令，已跳过")
            emptyList()
        }
        val reportedCompactBit =
            extendedCapabilities?.supports(WatchCompactDictionaryWire.CAPABILITY_BIT) == true
        // WATCH Air sets bit 307, but that service carries watch-initiated health-cloud
        // proxy requests rather than dictionary pages. Keep the experimental query
        // disabled until a real compact response format is verified.
        val supportsCompactBit = false
        runCatching {
            android.util.Log.i(
                "WatchAutoSync",
                "dict_ext_caps: bytes=${extendedCapabilities?.byteCount ?: -1} bit307=$reportedCompactBit bit72=${extendedCapabilities?.supports(72)} bit107=${extendedCapabilities?.supports(107)} bit206=${extendedCapabilities?.supports(206)} bit235=${extendedCapabilities?.supports(235)} bit29=${extendedCapabilities?.supports(29)}",
            )
        }
        val compactDictionary = if (supportsCompactBit) {
            val compactSupported = ArrayList<WatchDictionaryMetric>()
            if (queryEmotion) {
                compactSupported += WatchDictionaryMetric.EMOTION
            }
            if (extendedCapabilities?.supports(WatchDictionaryMetric.ALTITUDE.capabilityBit) == true) {
                compactSupported += WatchDictionaryMetric.ALTITUDE
            }
            if (extendedCapabilities?.supports(WatchDictionaryMetric.OSA.capabilityBit) == true) {
                compactSupported += WatchDictionaryMetric.OSA
            }
            if (
                rawDaytimeHrv.isEmpty() &&
                extendedCapabilities?.supports(WatchDictionaryMetric.HRV.capabilityBit) == true
            ) {
                compactSupported += WatchDictionaryMetric.HRV
            }
            if (extendedCapabilities?.supports(WatchDictionaryMetric.WRIST_TEMPERATURE.capabilityBit) == true) {
                compactSupported += WatchDictionaryMetric.WRIST_TEMPERATURE
                compactSupported += WatchDictionaryMetric.BODY_TEMPERATURE
            }
            runCatching {
                android.util.Log.i(
                    "WatchAutoSync",
                    "dict_compact_caps: bit307=$supportsCompactBit supported=${compactSupported.map { it.kind }}",
                )
            }
            try {
                traced("dictionary", WatchSyncStage.QUERY) {
                    pullCompactDictionaryData(compactSupported, history, manualRefresh)
                }
            } catch (error: WatchProtocolException) {
                progress("紧凑体征字典未完成：${error.message ?: "设备未返回有效数据"}")
                emptyList()
            }
        } else {
            emptyList()
        }
        val compactKinds = compactDictionary.mapTo(HashSet()) { it.metric }
        val hasIntervals = capabilities?.supports(7, 0x1f) == true && capabilities.supports(7, 0x20)
        val hasRings = capabilities?.supports(WatchDictionaryWire.SERVICE, WatchDictionaryWire.COMMAND) == true &&
            extendedCapabilities?.supports(WatchDictionaryMetric.RINGS.capabilityBit) == true
        val ringsDue = manualRefresh ||
            history.scheduled(WatchHealthStream.RINGS_RECHECK, 2 * 3_600_000L) ||
            history.needsUpgrade(WatchHealthStream.RINGS_GOALS)
        val dictionary = if (
            capabilities?.supports(WatchDictionaryWire.SERVICE, WatchDictionaryWire.COMMAND) == true
        ) {
            val supported = ArrayList<WatchDictionaryMetric>()
            // Air-class watches return some dictionary pages only after the request
            // has been waiting for several seconds. Ask emotion first so its full
            // deadline is not consumed by ordinary synchronous metric traffic.
            if (queryEmotion && WatchDictionaryMetric.EMOTION.kind !in compactKinds) {
                supported += WatchDictionaryMetric.EMOTION
            }
            if (hasRings && !hasIntervals && ringsDue) {
                supported += WatchDictionaryMetric.RINGS
            }
            if (
                rawDaytimeHrv.isEmpty() &&
                WatchDictionaryMetric.HRV.kind !in compactKinds &&
                extendedCapabilities?.supports(WatchDictionaryMetric.HRV.capabilityBit) == true &&
                (manualRefresh ||
                    history.scheduled(WatchHealthStream.HRV_RECHECK, 2 * 3_600_000L))
            ) {
                supported += WatchDictionaryMetric.HRV
            }
            if (extendedCapabilities?.supports(WatchDictionaryMetric.WRIST_TEMPERATURE.capabilityBit) == true) {
                if (
                    WatchDictionaryMetric.WRIST_TEMPERATURE.kind !in compactKinds &&
                    (manualRefresh || history.scheduled(WatchHealthStream.SKIN_RECHECK, 30 * 60_000L))
                ) {
                    supported += WatchDictionaryMetric.WRIST_TEMPERATURE
                }
                if (
                    WatchDictionaryMetric.BODY_TEMPERATURE.kind !in compactKinds &&
                    (manualRefresh || history.scheduled(WatchHealthStream.BODY_RECHECK, 30 * 60_000L))
                ) {
                    supported += WatchDictionaryMetric.BODY_TEMPERATURE
                }
            }
            val altitudeBitSupported =
                extendedCapabilities?.supports(WatchDictionaryMetric.ALTITUDE.capabilityBit) == true
            if (
                altitudeBitSupported &&
                WatchDictionaryMetric.ALTITUDE.kind !in compactKinds &&
                (manualRefresh ||
                    history.scheduled(WatchHealthStream.ALTITUDE_RECHECK, 2 * 3_600_000L))
            ) {
                supported += WatchDictionaryMetric.ALTITUDE
            }
            if (
                extendedCapabilities?.supports(WatchDictionaryMetric.OSA.capabilityBit) == true &&
                WatchDictionaryMetric.OSA.kind !in compactKinds &&
                (manualRefresh ||
                    history.scheduled(WatchHealthStream.OSA_RECHECK, 2 * 3_600_000L))
            ) {
                supported += WatchDictionaryMetric.OSA
            }
            runCatching {
                android.util.Log.i(
                    "WatchAutoSync",
                    "dict_caps: altitudeBit72=$altitudeBitSupported supported=${supported.map { it.kind }}",
                )
            }
            try {
                traced("dictionary", WatchSyncStage.QUERY) { pullDictionaryData(
                    supported,
                    history,
                    forceTemperature = manualRefresh,
                ) }
            } catch (error: WatchProtocolException) {
                report("dictionary", "protocol_error", 0)
                progress("体征字典未完成：${error.message ?: "设备未返回有效数据"}")
                WatchDictionaryPull()
            }
        } else {
            progress("设备未声明体征字典命令，已跳过 HRV 与腕温")
            WatchDictionaryPull()
        }
        val glance = if (extendedCapabilities?.supports(157) == true &&
            history.scheduled(WatchHealthStream.GLANCE_RECHECK, if (manualRefresh) 60_000L else 3_600_000L)
        ) {
            history.confirm(WatchHealthStream.GLANCE_RECHECK)
            try {
                var parsed = WatchGlanceReport()
                val file = traced(WatchHealthStream.GLANCE.key, WatchSyncStage.SYNC) { downloadHealthFileWindow(
                    "sequence_data", FILE_SEQUENCE_DATA, history.startSeconds(WatchHealthStream.GLANCE),
                    history.endSeconds, WatchGlanceProtocol.DICTIONARY, "微体检报告",
                    MAX_HEALTH_FILE_BYTES, completeEmpty = false, allowEmptyResultCodes = EMPTY_PULSE_RESULTS,
                    allow144001WithFileFields = true,
                    beforeComplete = { parsed = WatchGlanceProtocol.parse(it, history.nowMs) },
                ) }
                if (file != null) history.confirm(WatchHealthStream.GLANCE)
                history.confirm(WatchHealthStream.GLANCE_DETAILS)
                fun record(metric: String, count: Int) {
                    report("glance_$metric", when {
                        file == null -> "no_report"
                        count > 0 -> "parsed"
                        metric in parsed.fieldsPresent -> "invalid"
                        else -> "missing"
                    }, count)
                }
                record("emotion", parsed.emotions.size)
                for (kind in listOf("skin_temperature", "body_temperature")) {
                    record(kind, parsed.temperatures.count { it.metric == kind })
                }
                fun recordReport(source: String, metric: String, count: Int) {
                    report("glance_$metric", when {
                        file == null -> "no_report"
                        count > 0 -> "parsed"
                        source in parsed.unavailable -> "no_measurement"
                        source in parsed.fieldsPresent -> "invalid"
                        else -> "missing"
                    }, count)
                }
                recordReport(
                    "averageHeartRate",
                    "heart_rate",
                    parsed.records.count { "averageHeartRate" in it.fields },
                )
                recordReport(
                    "heartRateVariability",
                    "hrv",
                    parsed.records.count { "heartRateVariability" in it.fields },
                )
                recordReport(
                    "bloodOxygen",
                    "spo2",
                    parsed.records.count { "bloodOxygen" in it.fields },
                )
                recordReport(
                    "pressure",
                    "stress",
                    parsed.records.count { "pressure" in it.fields },
                )
                recordReport(
                    "systolicPressure",
                    "blood_pressure",
                    parsed.records.count { "systolicPressure" in it.fields },
                )
                recordReport(
                    "arrhythmiaTotal",
                    "arrhythmia",
                    parsed.records.count { "arrhythmiaTotal" in it.fields },
                )
                recordReport(
                    "sleepApneaGrade",
                    "sleep_apnea",
                    parsed.records.count { "sleepApneaGrade" in it.fields },
                )
                recordReport(
                    "heartResult",
                    "heart_extra",
                    parsed.records.count {
                        "heartType" in it.fields || "heartResult" in it.fields
                    },
                )
                parsed
            } catch (_: WatchProtocolException) {
                report("glance_report", "unconfirmed", 0)
                WatchGlanceReport()
            }
        } else WatchGlanceReport()
        if (manualRefresh && supportsTemperature) {
            probeTemperatureFiles(history)
        }
        val combinedDictionary = LinkedHashMap<String, WatchDictionarySample>()
        for (sample in dictionary.samples + compactDictionary + glance.temperatures + rawDaytimeHrv) {
            combinedDictionary["${sample.metric}:${sample.startMs}"] = sample
        }
        val ecg = if (
            extendedCapabilities?.supports(106) == true ||
            extendedCapabilities?.supports(226) == true
        ) {
            try {
                traced("ecg", WatchSyncStage.SYNC) {
                    pullEcgFile(ecgStartSeconds ?: history.startSeconds(WatchHealthStream.ECG))
                        .also { history.confirm(WatchHealthStream.ECG) }
                }
            } catch (error: WatchProtocolException) {
                progress("自动心电图文件未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明自动心电图文件能力，已跳过")
            emptyList()
        }
        report("exercise_intensity", "samples", samples.count { it.exerciseIntensity != null })
        if (hasIntervals) {
            val minutes = try {
                traced("intensity", WatchSyncStage.SYNC) { pullIntensityMinutes(history) }
                    .also { report("exercise_intervals", "minutes", it.size) }
            } catch (_: WatchProtocolException) {
                report("exercise_intervals", "unconfirmed", 0)
                null
            }
            for (ms in minutes.orEmpty()) {
                samples += WatchFitnessSample(ms, null, null, null, null, null, exerciseIntensity = 1)
            }
            // Goals and stand hours are not part of the exercise interval service.
            if (minutes.isNullOrEmpty() || (hasRings && ringsDue)) {
                when {
                    !hasRings -> report("activity_rings", "unsupported", 0)
                    !ringsDue -> report("activity_rings", "cooldown", 0)
                    else -> {
                        report("activity_rings", when {
                            minutes == null -> "fallback_error"
                            minutes.isEmpty() -> "fallback_empty"
                            else -> "goals"
                        }, 0)
                        // Keep this optional query isolated from already collected health data.
                        try {
                            val rings = pullDictionaryData(listOf(WatchDictionaryMetric.RINGS), history, false)
                            history.confirm(WatchHealthStream.RINGS_GOALS)
                            if (rings.samples.isEmpty()) history.confirm(WatchHealthStream.RINGS_RECHECK)
                            for (sample in rings.samples) {
                                combinedDictionary["${sample.metric}:${sample.startMs}"] = sample
                            }
                        } catch (_: WatchProtocolException) {
                            history.confirm(WatchHealthStream.RINGS_RECHECK)
                            report("activity_rings", "protocol_error", 0)
                        }
                    }
                }
            }
        } else {
            report("exercise_intervals", "unsupported", 0)
        }
        val recent = pullPulseArrhythmiaSafely(pulseArrhythmiaHint)
        val backfill = pulseArrhythmiaHint?.backfill
        // Never open another connection for history. Only use a short, healthy session.
        val pulseArrhythmia = if (backfill != null && recent.progress?.historyComplete == true &&
            System.nanoTime() - healthStarted < 10_000_000_000L
        ) {
            val older = pullPulseArrhythmiaSafely(backfill)
            val fits = recent.records.size + older.records.size <= WatchPulseArrhythmiaProtocol.MAX_RECORDS
            recent.copy(
                records = if (fits) recent.records + older.records else recent.records,
                progress = recent.progress.copy(
                    backfillAttempted = true,
                    backfill = older.progress.takeIf { fits },
                ),
            )
        } else recent
        recent.capability?.let { report("pulse_recent", it.reasonCode, recent.records.size) }
        pulseArrhythmia.progress?.takeIf { it.backfillAttempted }?.let {
            report("pulse_history", when (it.backfill?.historyComplete) {
                true -> "complete"
                false -> "partial"
                null -> "deferred"
            }, pulseArrhythmia.records.size - recent.records.size)
        }
        report("resting_hr", "samples", samples.count { it.restingHeartRate != null })
        val late = drainPendingAsyncPages(
            history,
            history.endSeconds * 1000L,
        )
        if (supportsTemperature && extendedCapabilities?.supports(67) != true) {
            runCatching {
                write(
                    WatchTemperatureProtocol.SERVICE,
                    WatchTemperatureProtocol.COMMAND,
                    WatchTemperatureProtocol.enableCollection(),
                )
            }
        }
        return WatchFitnessData(
            samples = samples,
            sleepSegments = sleep,
            dailyTotals = totals,
            trueSleepNights = trueSleep,
            stressSamples = stress,
            emotionSamples = (dictionary.emotions + glance.emotions + late.emotions)
                .distinctBy { it.startMs to (it.status != null) },
            dictionarySamples = (combinedDictionary.values + late.samples)
                .distinctBy { it.metric to it.startMs },
            glanceReports = glance.records,
            workouts = workouts,
            ecgRecords = ecg,
            pulseArrhythmiaRecords = pulseArrhythmia.records,
            pulseArrhythmiaCapability = pulseArrhythmia.capability,
            pulseArrhythmiaProgress = pulseArrhythmia.progress,
            historyCheckpoints = history.checkpoints(),
            workoutBacklog = history.workoutUpdates(),
        )
    }

    private fun probeTemperatureFiles(history: WatchHealthHistory) {
        val start = (history.endSeconds - 86_400).coerceAtLeast(1)
        for (dictionary in listOf(700022, 400011, 400012, 400026, 400013)) {
            val feature = "temperature_file_$dictionary"
            try {
                val file = downloadHealthFileWindow(
                    name = "sequence_data",
                    fileType = FILE_SEQUENCE_DATA,
                    startSeconds = start,
                    endSeconds = history.endSeconds,
                    dictionaryClass = dictionary,
                    label = "体温研究序列 $dictionary",
                    maxBytes = MAX_HEALTH_FILE_BYTES,
                    completeEmpty = false,
                    allowEmptyResultCodes = EMPTY_PULSE_RESULTS,
                    allow144001WithEmptySize = true,
                )
                report(feature, if (file == null) "no_file" else "bytes", file?.size ?: 0)
            } catch (_: WatchProtocolException) {
                report(feature, "unconfirmed", 0)
            }
        }
    }

    private fun pullIntensityMinutes(history: WatchHealthHistory): Set<Long> {
        val stream = WatchHealthStream.INTENSITY
        val from = history.startSeconds(stream)
        val until = history.endSeconds
        val reply = requestService(
            7, 0x1f, WatchFields().integer(2, from).integer(3, until).number(4, 0),
            "读取中高强度活动页数",
        )
        val count = WatchDictionaryWire.integerValue(reply.bytesOrEmpty(1))
        if (count !in 0..65535 || reply.has(127)) throw WatchProtocolException("活动页数未确认")
        report("exercise_intervals", if (count > 8) "pages_capped" else "pages", count)
        val minutes = linkedSetOf<Long>()
        val stats = WatchFitnessProtocol.IntervalStats()
        for (index in WatchFitnessProtocol.latestPageIndexes(count, 8)) {
            dispatchHealthBoundary()
            val page = requestService(
                7, 0x20, WatchFields().put(1, ByteBuffer.allocate(2).putShort(index.toShort()).array()),
                "同步中高强度活动",
            )
            minutes += WatchFitnessProtocol.intensityMinutes(page, from, until, stats)
        }
        if (count > 0 && stats.entries == 0) report("exercise_intervals", "empty_pages", count)
        if (stats.invalid > 0) report("exercise_intervals", "invalid_intervals", stats.invalid)
        if (stats.unknown > 0) report("exercise_intervals", "unknown_type", stats.unknown)
        if (stats.clipped > 0) report("exercise_intervals", "no_full_minute", stats.clipped)
        if (count <= 8 && (count == 0 || minutes.isNotEmpty())) history.confirm(stream)
        return minutes
    }

    private fun pullPulseArrhythmiaSafely(
        hint: WatchPulseArrhythmiaSyncHint?,
    ): WatchPulseArrhythmiaPull {
        if (hint == null || hint.mode == WatchPulseArrhythmiaSyncHint.DEFERRED) {
            return WatchPulseArrhythmiaPull(emptyList(), null)
        }
        return try {
            traced("pulse", WatchSyncStage.SYNC) { runFileExchange { pullPulseArrhythmiaFile(hint) } }
        } catch (error: Exception) {
            progress("脉搏波心律失常未完成：${error.message ?: "无法读取设备文件"}")
            WatchPulseArrhythmiaPull(
                records = emptyList(),
                capability = WatchPulseArrhythmiaCapability.failed(
                    reasonCode = "read_failed",
                    message = "未能检查当前设备是否提供脉搏波心律失常原始记录（" +
                        "${error.message ?: error.javaClass.simpleName}）。",
                ),
            )
        }
    }

    fun write(service: Int, command: Int, data: WatchFields) {
        if (!authenticated) throw WatchProtocolException("会话尚未认证")
        synchronized(writeLock) {
            writePacket(service, command, encrypted(data))
        }
    }

    override fun openReminder(id: Int, title: String, snoozeMinutes: Int) {
        write(
            WatchReminderProtocol.SERVICE,
            WatchReminderProtocol.OPEN,
            WatchReminderProtocol.open(id, title, snoozeMinutes),
        )
    }

    override fun closeReminder(id: Int) {
        write(
            WatchReminderProtocol.SERVICE,
            WatchReminderProtocol.ACTION_OR_CLOSE,
            WatchReminderProtocol.close(id),
        )
    }

    /**
     * Sends one ColorOS/Android live window through Huawei's independent SmartEdge data channel.
     *
     * Unlike the health and dictionary lanes, live-window support is explicitly declared by
     * ExpandCapability bit 84. Huawei Health and WatchLink are not involved.
     */
    fun sendLiveCard(card: WatchLiveCard) {
        if (!supportsLiveWindow()) {
            throw WatchProtocolException("当前华为穿戴设备未声明实况窗能力")
        }
        val json = card.toSmartEdgeJson().toByteArray(Charsets.UTF_8)
        val fields = WatchFields()
            .put(0x01, LIVE_SOURCE.toByteArray(Charsets.UTF_8))
            .put(0x02, LIVE_TARGET.toByteArray(Charsets.UTF_8))
            .integer(0x03, LIVE_EVENT_ID)
            .integer(0x04, 0)
            .put(0x05, json)
        write(LIVE_SERVICE, LIVE_COMMAND, fields)
    }

    fun announceConnected() {
        if (connectedStatusSent || serviceCommandSupport(1, 0x35, "连接状态") != WatchWifiSupport.SUPPORTED) return
        write(1, 0x35, WatchFields().number(1, 1))
        connectedStatusSent = true
    }

    fun sendWeather(weather: WatchWeather): String {
        announceConnected()
        val commands = intArrayOf(1, 2, 5, 6, 8, 9, 10)
        fun ask(cmd: Int, data: WatchFields): WatchFields {
            dispatchHealthBoundary()
            write(15, cmd, data)
            return clear(WatchFields.parse(receiveResponseBytes(15, cmd, 900)))
        }
        write(1, 3, commandsQuery(15, *commands))
        val response = clear(WatchFields.parse(receiveResponseBytes(1, 3, 900)))
        val supported = commandFlagsOrNull(response, 15, commands.size, "天气能力") ?: return "unsupported"
        if (!supported[0] || !supported[1]) return "unsupported"
        if (supported[5] && ask(9, WatchFields().number(1, 3)).resultCode() !in setOf(100000, 100003)) {
            return "start_rejected"
        }
        val flags = ask(2, WatchFields().put(1)).unsigned(1, 0)
        if (flags and 0x29 == 0) return "unsupported"
        if (supported[2] && flags and 64 != 0) write(15, 5, WatchFields().number(1, 0))
        val extended = if (supported[3]) ask(6, WatchFields().put(1)).unsigned(1, 0) else 0
        val sun = supported[6] && (ask(10, WatchFields().put(1)).intValue(1, 0) and 1 != 0)
        write(15, 1, weather.currentFields(flags, extended))
        if (!supported[4]) return "current_sent"
        write(15, 8, weather.forecastFields(flags, extended, sun))
        return "forecast_sent"
    }

    fun supportsLiveWindow(): Boolean =
        extendedCapabilities?.supports(84) == true

    fun supportsSilentNotifications(): Boolean =
        extendedCapabilities?.let { it.supports(94) || it.supports(120) } == true

    override fun supportsSplitCallAnswer(): Boolean =
        extendedCapabilities?.supports(WatchCallProtocol.CAPABILITY_SPLIT_CALL_ANSWER) == true

    override fun supportsHfpConnectCount(): Boolean =
        extendedCapabilities?.supports(WatchCallProtocol.CAPABILITY_HFP_CONNECT_COUNT) == true

    override fun supportsWechatCallPush(): Boolean =
        extendedCapabilities?.supports(WatchCallProtocol.CAPABILITY_WECHAT_CALL_PUSH) == true

    override fun supportsIncomingNumber(): Boolean =
        callConstraints?.supportsIncomingNumber == true

    override fun incomingNumberMaxBytes(): Int =
        callConstraints?.incomingNumberMaxBytes ?: 30

    override fun writeCallPacket(service: Int, command: Int, fields: WatchFields) =
        write(service, command, fields)

    override fun enableCallChannel(): Boolean {
        if (!enableNotifications()) return false
        if (callConstraints == null && notificationConstraintsSupported) {
            runCatching {
                val raw = exchangeBytes(
                    WatchCallProtocol.NOTIFICATION_SERVICE,
                    WatchCallProtocol.NOTIFICATION_CONSTRAINTS,
                    WatchCallProtocol.NOTIFICATION_CONSTRAINTS,
                    encrypted(WatchFields().put(1)),
                    "读取设备来电显示约束",
                    firstByteTimeoutMs = 450,
                )
                val clearRaw = runCatching { clearBytes(WatchFields.parse(raw)) }.getOrDefault(raw)
                callConstraints = WatchCallProtocol.parseConstraints(clearRaw)
            }
        }
        return true
    }

    override fun receiveCallAction(firstByteTimeoutMs: Int): WatchCallAction? {
        val deadline = System.nanoTime() + firstByteTimeoutMs * 1_000_000L
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            val reply = try {
                WatchWire.read(input, ((remaining + 999_999) / 1_000_000).toInt())
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (reply.size < 2) continue
            val service = reply[0].toInt() and 0xff
            val command = reply[1].toInt() and 0xff
            val payload = reply.copyOfRange(2, reply.size)
            if (service == 1 && command == 0x10) {
                runCatching {
                    val plain = clearBytes(WatchFields.parse(payload))
                    val tags = WatchWire.records(plain).map { it.tag }
                    if (127 !in tags && tags.isNotEmpty()) {
                        write(1, 0x10, buildPhoneInfoReply(tags))
                    }
                }
                continue
            }
            if (service == WatchCallProtocol.NOTIFICATION_SERVICE &&
                command == WatchCallProtocol.NOTIFICATION_CONSTRAINTS
            ) {
                runCatching {
                    val clearRaw = runCatching { clearBytes(WatchFields.parse(payload)) }.getOrDefault(payload)
                    callConstraints = WatchCallProtocol.parseConstraints(clearRaw)
                }
                continue
            }
            if (service != WatchCallProtocol.CALL_SERVICE ||
                command != WatchCallProtocol.CALL_ACTION
            ) {
                continue
            }
            val clearPayload = runCatching {
                val fields = WatchFields.parse(payload)
                if (fields.unsigned(124, 0) == 1) clearBytes(fields) else payload
            }.getOrDefault(payload)
            WatchCallProtocol.parseCallAction(clearPayload)?.let { return it }
        }
    }

    /**
     * Device-style Wi-Fi credentials use service 1 / command 47 and a raw TLV command body.
     * Some watches implement only the legacy form; callers can still attempt the command when
     * capability discovery is inconclusive and use the device acknowledgement as the verdict.
     */
    fun wifiSyncSupport(): WatchWifiSupport {
        if (extendedCapabilities?.supports(NEW_WIFI_CAPABILITY_BIT) == true) {
            return WatchWifiSupport.SUPPORTED
        }
        return serviceCommandSupport(1, WatchWifiProtocol.COMMAND, "Wi-Fi 同步能力")
    }

    override fun reminderSupport(): WatchWifiSupport =
        serviceCommandSupport(
            WatchReminderProtocol.SERVICE,
            WatchReminderProtocol.OPEN,
            "原生提醒能力",
        )

    private fun serviceCommandSupport(
        service: Int,
        command: Int,
        label: String,
    ): WatchWifiSupport {
        val cacheKey = (service shl 8) or command
        serviceSupportCache[cacheKey]?.let { return it }
        val support = try {
            val reply = requestService(
                1,
                3,
                commandsQuery(service, command),
                "查询$label",
            )
            val flags = commandFlagsOrNull(reply, service, 1, label)
            when (flags?.getOrNull(0)) {
                true -> WatchWifiSupport.SUPPORTED
                false -> WatchWifiSupport.UNSUPPORTED
                null -> WatchWifiSupport.UNKNOWN
            }
        } catch (_: WatchProtocolException) {
            WatchWifiSupport.UNKNOWN
        }
        serviceSupportCache[cacheKey] = support
        return support
    }

    fun sendWifiNetwork(network: WatchWifiNetwork): WatchWifiAcknowledgement {
        val includeCapabilities =
            extendedCapabilities?.supports(NEW_WIFI_CAPABILITY_BIT) == true
        val payload = WatchWifiProtocol.encode(network, includeCapabilities)
        writePacket(
            WatchWifiProtocol.SERVICE,
            WatchWifiProtocol.COMMAND,
            encryptedBytes(payload),
        )
        val rawReply = receiveResponseBytes(
            WatchWifiProtocol.SERVICE,
            WatchWifiProtocol.COMMAND,
        )
        val clearReply = runCatching {
            clearBytes(WatchFields.parse(rawReply))
        }.getOrDefault(rawReply)
        return WatchWifiProtocol.decodeAcknowledgement(clearReply)
    }

    /**
     * Blocks while the alert is active and ignores unrelated push replies until the device sends
     * a Snooze/Dismiss action on service 8. The socket watchdog bounds this wait.
     */
    override fun receiveReminderAction(firstByteTimeoutMs: Int): WatchReminderAction? {
        val deadline = System.nanoTime() + firstByteTimeoutMs * 1_000_000L
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            val reply = try {
                WatchWire.read(input, ((remaining + 999_999) / 1_000_000).toInt())
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (reply.size < 2) continue
            val service = reply[0].toInt() and 0xff
            val command = reply[1].toInt() and 0xff
            if (service != WatchReminderProtocol.SERVICE ||
                command != WatchReminderProtocol.ACTION_OR_CLOSE
            ) {
                continue
            }
            val fields = clear(WatchFields.parse(reply.copyOfRange(2, reply.size)))
            WatchReminderProtocol.parseAction(fields)?.let { return it }
        }
    }

    fun supportsSleepStatus(): Boolean =
        extendedCapabilities?.supports(136) == true

    /**
     * Waits for an unsolicited service 7 / command 15 sleep report. Socket closure is the
     * lifecycle deadline and is controlled by HP's foreground service watchdog.
     */
    fun receiveSleepAction(): WatchSleepEvent {
        while (true) {
            val reply = WatchWire.read(input)
            if (reply.size < 3) continue
            val service = reply[0].toInt() and 0xff
            val command = reply[1].toInt() and 0xff
            if (service != WatchSleepProtocol.SERVICE ||
                command != WatchSleepProtocol.COMMAND
            ) {
                continue
            }
            val payload = reply.copyOfRange(2, reply.size)
            val clear = runCatching {
                val fields = WatchFields.parse(payload)
                if (fields.unsigned(124, 0) == 1) clearBytes(fields) else payload
            }.getOrDefault(payload)
            WatchSleepProtocol.parseAction(clear)?.let { return it }
        }
    }

    /**
     * Reads one packet for a long-lived listener, decrypting encrypted payloads and answering
     * phone-info queries inline so the link stays alive while waiting for watch events.
     * Must only be called from a single reader thread.
     */
    fun readIncomingPayload(): Triple<Int, Int, ByteArray> {
        while (true) {
            val reply = WatchWire.read(input)
            if (reply.size < 2) continue
            val service = reply[0].toInt() and 0xff
            val command = reply[1].toInt() and 0xff
            val payload = reply.copyOfRange(2, reply.size)
            if (service == 1 && command == 0x10) {
                runCatching {
                    val plain = clearBytes(WatchFields.parse(payload))
                    val tags = WatchWire.records(plain).map { it.tag }
                    if (127 !in tags && tags.isNotEmpty()) {
                        synchronized(writeLock) {
                            writePacket(1, 0x10, encrypted(buildPhoneInfoReply(tags)))
                        }
                    }
                }
                continue
            }
            val clear = runCatching {
                val fields = WatchFields.parse(payload)
                if (fields.unsigned(124, 0) == 1) clearBytes(fields) else payload
            }.getOrDefault(payload)
            return Triple(service, command, clear)
        }
    }

    fun enableNotifications(): Boolean {
        if (!authenticated) throw WatchProtocolException("会话尚未认证")
        notificationChannelReady?.let { return it }
        // Compatible devices advertise service 2 only after the generic device-command
        // capability query has completed. Querying service 2 directly returns result 127.
        val deviceReply = requestService(
            1,
            3,
            commandsQuery(1, 8, 0x35, 0x2f),
            "查询设备连接服务",
        )
        val deviceFlags = commandFlagsOrNull(deviceReply, 1, 3, "设备指令能力")
        if (!connectedStatusSent && deviceFlags?.getOrNull(1) == true) {
            write(1, 0x35, WatchFields().number(1, 1))
            connectedStatusSent = true
        }
        val reply = requestService(
            2,
            3,
            commandsQuery(2, 1, 4, 5, 6, 8),
            "查询设备通知能力",
        )
        val flags = commandFlagsOrNull(reply, 2, 5, "通知指令能力")
        if (flags == null) {
            // Some firmware acknowledges this query with result 100000 but no 0x81 command
            // table. Like the validated reference client, still try the notification lane.
            progress("设备未返回通知能力标志，将直接尝试通知通道")
        } else {
            if (!flags[0]) {
                notificationChannelReady = false
                return false
            }
            if (flags[1]) {
                write(
                    2,
                    4,
                    WatchFields().put(
                        0x81,
                        WatchFields().number(2, 1).number(3, 1).encode(),
                    ),
                )
            }
            if (flags[2]) {
                write(2, 5, WatchFields().put(1))
            }
            if (flags[3]) {
                notificationConstraintsSupported = true
                write(2, 2, WatchFields().put(1))
            }
            progress("设备通知通道已启用")
        }
        notificationChannelReady = true
        return true
    }

    private fun pullWorkoutSummaries(history: WatchHealthHistory): List<WatchWorkoutSummary> {
        var end = history.endSeconds
        var start = history.startSeconds(WatchHealthStream.WORKOUT)
        val checkpoint = history.checkedThroughMs(WatchHealthStream.WORKOUT)?.div(1000)?.toInt()
        fun listing(): List<WatchWorkoutProtocol.WorkoutId> = traced(stage = WatchSyncStage.PAGE_COUNT) {
            val reply = requestService(
                WatchWorkoutProtocol.SERVICE,
                WatchWorkoutProtocol.COUNT,
                WatchWorkoutProtocol.countRequest(start, end),
                "读取运动记录列表",
            )
            traced(phase = WatchSyncPhase.PARSE) { WatchWorkoutProtocol.count(reply) }
        }
        val listed = try {
            var list = listing()
            if (list.size > 32 && checkpoint != null && checkpoint in (start + 1) until end) {
                // The overlap was already scanned. Spend the bounded batch on the unscanned gap.
                start = checkpoint
                list = listing()
            }
            repeat(12) {
                if (list.size > 32 && end - start > 1) {
                    end = start + (end - start) / 2
                    list = listing()
                }
            }
            list
        } catch (error: WatchProtocolException) {
            progress("运动记录列表暂不可用，继续处理已排队明细")
            null
        }
        val newIds = listed.orEmpty().take(32).associateBy { it.number }
        val savedTasks = history.workoutBacklog.associateBy { it.window }
        val dueTasks = history.workoutBacklog.asSequence()
            .filter { it.retryAtMs <= history.nowMs }
            .sortedBy { it.window.startMs }
            .take(6)
            .associateBy { it.number }
        val ids = (dueTasks.keys + newIds.keys).map { number ->
            newIds[number] ?: dueTasks.getValue(number).let {
                WatchWorkoutProtocol.WorkoutId(number, it.pageCount, hasTrajectory = it.needsGps)
            }
        }
        val result = ArrayList<WatchWorkoutSummary>()
        val gpsCandidates =
            ArrayList<Pair<WatchWorkoutProtocol.WorkoutId, WatchWorkoutSummary>>()
        val updates = linkedMapOf<WatchWorkoutWindow, Triple<WatchWorkoutBacklog, Int, Boolean>>()
        val detailDeadlineNanos =
            System.nanoTime() + MAX_WORKOUT_DETAIL_DURATION_MS * 1_000_000L
        var detailSamples = 0
        var workoutsWithHeartRate = 0
        var summariesComplete = listed != null && listed.size <= 32
        for ((index, workout) in ids.withIndex()) {
            progress("同步运动摘要 ${index + 1}/${ids.size}")
            try {
                val summary = traced(stage = WatchSyncStage.PAGE_DATA) {
                    val reply = requestService(
                        WatchWorkoutProtocol.SERVICE,
                        WatchWorkoutProtocol.TOTALS,
                        WatchWorkoutProtocol.totalsRequest(workout.number),
                        "读取运动摘要 ${workout.number}",
                    )
                    traced(phase = WatchSyncPhase.PARSE) { WatchWorkoutProtocol.totals(reply, workout.number) }
                }
                val workoutWindow = WatchWorkoutWindow(summary.startMs, summary.endMs)
                val due = dueTasks[workout.number]
                if (due != null && due.window != workoutWindow) {
                    // An identifier may be reused on the device. Keep the old summary but never
                    // attach the new workout's samples to it.
                    history.updateWorkoutBacklog(due.copy(nextPage = due.pageCount, needsGps = false))
                    if (workout.number !in newIds) continue
                }
                val previous = savedTasks[workoutWindow]
                val pages = workout.dataCount.takeIf { it in 1..WatchWorkoutProtocol.MAX_DATA_PAGES } ?: 0
                val task = WatchWorkoutBacklog(
                    window = workoutWindow,
                    number = workout.number,
                    pageCount = pages,
                    nextPage = when {
                        previous?.pageCount == pages -> previous.nextPage
                        workoutWindow in history.savedWorkoutHeart &&
                            !history.needsUpgrade(WatchHealthStream.WORKOUT_DETAILS) -> pages
                        else -> 0
                    },
                    needsGps = (workout.hasTrajectory || previous?.needsGps == true) &&
                        workoutWindow !in history.savedGps,
                    retryAtMs = previous?.retryAtMs ?: 0,
                    failures = previous?.failures ?: 0,
                )
                var nextPage = task.nextPage
                var attemptedHeart = false
                val splits = pullWorkoutSplits(workout, detailDeadlineNanos)
                val detailed = if (
                    nextPage < pages && task.retryAtMs <= history.nowMs &&
                    detailSamples < MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES &&
                    System.nanoTime() < detailDeadlineNanos
                ) {
                    val heartRates = java.util.TreeMap<Long, Int>()
                    val cadences = java.util.TreeMap<Long, Int>()
                    for (page in nextPage until pages) {
                        try {
                            if (
                                detailSamples + maxOf(heartRates.size, cadences.size) >=
                                MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES ||
                                System.nanoTime() >= detailDeadlineNanos
                            ) {
                                break
                            }
                            attemptedHeart = true
                            progress(
                                "同步运动心率明细 ${index + 1}/${ids.size} " +
                                    "第 ${page + 1}/${workout.dataCount} 页",
                            )
                            val detailPage = traced("workout_heart_rate", WatchSyncStage.PAGE_DATA) {
                                val reply = requestService(
                                    WatchWorkoutProtocol.SERVICE,
                                    WatchWorkoutProtocol.DATA,
                                    WatchWorkoutProtocol.dataRequest(workout.number, page),
                                    "读取运动心率明细 ${workout.number}/$page",
                                )
                                traced(phase = WatchSyncPhase.PARSE) {
                                    WatchWorkoutProtocol.detailPage(reply, workout.number, page, summary)
                                }
                            }
                            if (
                                detailSamples + maxOf(
                                    heartRates.size + detailPage.heartRates.size,
                                    cadences.size + detailPage.cadences.size,
                                ) > MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES
                            ) break
                            for (sample in detailPage.heartRates) {
                                val previous = heartRates.putIfAbsent(sample.startMs, sample.bpm)
                                if (previous != null && previous != sample.bpm) {
                                    throw WatchProtocolException("运动心率重复时间值冲突")
                                }
                            }
                            for (sample in detailPage.cadences) {
                                val previous = cadences.putIfAbsent(sample.startMs, sample.spm)
                                if (previous != null && previous != sample.spm) {
                                    throw WatchProtocolException("运动步频重复时间值冲突")
                                }
                            }
                            nextPage = page + 1
                        } catch (error: WatchProtocolException) {
                            progress(
                                "运动心率已保留，未读完的分页将在后续继续：" +
                                    (error.message ?: "格式无法识别"),
                            )
                            break
                        }
                    }
                    val accepted = heartRates.entries.map { WatchWorkoutHeartRate(it.key, it.value) }
                    val acceptedCadences = cadences.entries.map { WatchWorkoutCadence(it.key, it.value) }
                    val cadenceAvg = summary.cadenceAvgSpm ?: acceptedCadences
                        .takeIf { it.isNotEmpty() }
                        ?.let { list -> kotlin.math.round(list.map { it.spm }.average()).toInt() }
                    val cadenceBest = acceptedCadences.maxOfOrNull { it.spm } ?: summary.cadenceBestSpm
                    detailSamples += maxOf(accepted.size, acceptedCadences.size)
                    if (accepted.isNotEmpty()) workoutsWithHeartRate++
                    if (acceptedCadences.isNotEmpty()) {
                        report("workout_cadence", "parsed", acceptedCadences.size)
                    } else {
                        report(
                            "workout_cadence",
                            if (nextPage == pages) "empty" else "incomplete",
                            0,
                        )
                    }
                    summary.copy(
                        heartRates = accepted,
                        heartRatesComplete = nextPage == pages,
                        cadenceAvgSpm = cadenceAvg,
                        cadenceBestSpm = cadenceBest,
                        cadences = acceptedCadences,
                        cadenceComplete = nextPage == pages,
                    )
                } else {
                    summary.copy(splits = splits)
                }
                result += detailed.copy(splits = splits)
                updates[workoutWindow] = Triple(task, nextPage, attemptedHeart)
                if (task.needsGps && task.retryAtMs <= history.nowMs) {
                    gpsCandidates += workout to detailed
                }
            } catch (_: WatchProtocolException) {
                if (workout.number in newIds) summariesComplete = false
                dueTasks[workout.number]?.let { task ->
                    history.updateWorkoutBacklog(
                        WatchWorkoutRetryPolicy.afterAttempt(history.nowMs, task, task.nextPage, task.needsGps, true)
                    )
                }
            }
        }
        val attemptedGps = hashSetOf<WatchWorkoutWindow>()
        val (gpsRoutes, gpsPoints, gpsUnavailable) = attachWorkoutGpsRoutes(result, gpsCandidates, attemptedGps)
        val completedGps = result.filter { it.gpsPoints.size >= 2 }
            .mapTo(hashSetOf()) { WatchWorkoutWindow(it.startMs, it.endMs) }
        for ((window, update) in updates) {
            val (task, nextPage, attemptedHeart) = update
            val needsGps = task.needsGps && window !in completedGps &&
                !(gpsUnavailable && window in attemptedGps)
            history.updateWorkoutBacklog(WatchWorkoutRetryPolicy.afterAttempt(
                history.nowMs, task, nextPage, needsGps, attemptedHeart || window in attemptedGps,
            ))
        }
        if (summariesComplete) history.confirm(WatchHealthStream.WORKOUT, end.toLong() * 1000)
        if (
            summariesComplete &&
            updates.values.all { (task, nextPage) -> nextPage >= task.pageCount }
        ) {
            history.confirm(WatchHealthStream.WORKOUT_DETAILS)
        }
        val summary = buildString {
            append("运动摘要解析完成：${result.size} 条")
            if (workoutsWithHeartRate > 0) {
                append("；心率明细 $workoutsWithHeartRate 组、$detailSamples 个采样")
            }
            if (gpsRoutes > 0) {
                append("；GPS $gpsRoutes 条、$gpsPoints 个点")
            }
        }
        progress(summary)
        return result
    }

    private fun pullWorkoutSplits(
        workout: WatchWorkoutProtocol.WorkoutId,
        deadlineNanos: Long,
    ): List<WatchPaceSplit> {
        if (workout.paceCount !in 1..WatchWorkoutProtocol.MAX_DATA_PAGES) {
            report("workout_pace", "none", 0)
            return emptyList()
        }
        if (
            inspectedHealthCapabilities?.supports(
                WatchWorkoutProtocol.SERVICE,
                WatchWorkoutProtocol.PACE,
            ) != true
        ) {
            report("workout_pace", "unsupported", 0)
            return emptyList()
        }
        val splits = mutableListOf<WatchPaceSplit>()
        try {
            for (page in 0 until workout.paceCount) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw WatchProtocolException("配速分页已到本轮时限")
                }
                dispatchHealthBoundary()
                val response = traced("workout_pace", WatchSyncStage.PAGE_DATA) { requestService(
                    WatchWorkoutProtocol.SERVICE,
                    WatchWorkoutProtocol.PACE,
                    WatchWorkoutProtocol.paceRequest(workout.number, page),
                    "读取运动配速",
                ) }
                splits += traced("workout_pace", WatchSyncStage.PAGE_DATA, WatchSyncPhase.PARSE) {
                    WatchWorkoutProtocol.pacePage(response, workout.number, page)
                }
                if (splits.size > 512) throw WatchProtocolException("配速分段过多")
            }
            report("workout_pace", "parsed", splits.size)
            return splits
        } catch (_: WatchProtocolException) {
            report("workout_pace", "incomplete", 0)
            return emptyList()
        }
    }

    private fun attachWorkoutGpsRoutes(
        workouts: MutableList<WatchWorkoutSummary>,
        candidates: List<Pair<WatchWorkoutProtocol.WorkoutId, WatchWorkoutSummary>>,
        attempted: MutableSet<WatchWorkoutWindow>,
    ): Triple<Int, Int, Boolean> {
        if (candidates.isEmpty()) return Triple(0, 0, false)
        val settings = try {
            requestService(
                WatchWorkoutGps.SETTINGS_SERVICE,
                WatchWorkoutGps.SETTINGS_COMMAND,
                WatchWorkoutGps.settingsRequest(),
                "查询运动 GPS 文件下载能力",
            )
        } catch (error: WatchProtocolException) {
            candidates.forEach { (_, s) -> attempted += WatchWorkoutWindow(s.startMs, s.endMs) }
            progress(
                "运动 GPS 下载能力未确认，已保留运动摘要：" +
                    (error.message ?: "格式无法识别"),
            )
            return Triple(0, 0, false)
        }
        if (!WatchWorkoutGps.supportsFileDownload(settings)) {
            candidates.forEach { (_, s) -> attempted += WatchWorkoutWindow(s.startMs, s.endMs) }
            val explicitNegative = (!settings.has(127) || settings.resultCode() == 100000) &&
                settings.bytesOrEmpty(2).size == 1
            progress(if (explicitNegative) "设备未声明运动 GPS 文件下载能力，已保留运动摘要"
                else "运动 GPS 能力应答未确认，明细将在以后的同步中重试")
            return Triple(0, 0, explicitNegative)
        }
        val deadlineNanos =
            System.nanoTime() + MAX_WORKOUT_GPS_DURATION_MS * 1_000_000L
        var routes = 0
        var points = 0
        for ((id, summary) in candidates.take(3)) {
            if (System.nanoTime() >= deadlineNanos) break
            attempted += WatchWorkoutWindow(summary.startMs, summary.endMs)
            progress("同步运动 GPS 轨迹")
            try {
                val file = traced("workout_gps", WatchSyncStage.SYNC) {
                    downloadWorkoutGpsFile(id.number, "运动 GPS 轨迹")
                }
                if (file == null) continue
                val route = traced("workout_gps", WatchSyncStage.FILE_BLOCK, WatchSyncPhase.PARSE) {
                    WatchWorkoutGps.parse(file, summary)
                }
                if (route.size < 2) {
                    progress("运动 GPS 文件没有有效轨迹点，已保留摘要")
                    continue
                }
                val workoutIndex = workouts.indexOfFirst {
                    it.startMs == summary.startMs && it.endMs == summary.endMs
                }
                if (workoutIndex < 0) continue
                workouts[workoutIndex] = workouts[workoutIndex].copy(gpsPoints = route)
                routes++
                points += route.size
            } catch (error: WatchProtocolException) {
                progress(
                    "运动 GPS 轨迹暂未取得，已保留摘要：" +
                        (error.message ?: "格式无法识别"),
                )
            }
        }
        return Triple(routes, points, false)
    }

    private fun pullCompactDictionaryData(
        metrics: List<WatchDictionaryMetric>,
        history: WatchHealthHistory,
        manualRefresh: Boolean,
    ): List<WatchDictionarySample> {
        if (metrics.isEmpty()) return emptyList()
        val until = history.nowMs
        val result = ArrayList<WatchDictionarySample>()
        for (metric in metrics) {
            val stream = when (metric) {
                WatchDictionaryMetric.HRV -> WatchHealthStream.HRV
                WatchDictionaryMetric.WRIST_TEMPERATURE -> WatchHealthStream.SKIN
                WatchDictionaryMetric.BODY_TEMPERATURE -> WatchHealthStream.BODY
                WatchDictionaryMetric.ALTITUDE -> WatchHealthStream.ALTITUDE
                WatchDictionaryMetric.EMOTION -> WatchHealthStream.EMOTION
                WatchDictionaryMetric.RINGS -> WatchHealthStream.RINGS
                WatchDictionaryMetric.OSA -> WatchHealthStream.OSA
            }
            var from = history.startMs(stream)
            var pages = 0
            val maxPages = if (accountVerified) 160 else 16
            while (pages < maxPages && from < until) {
                dispatchHealthBoundary()
                pages++
                progress("同步${metric.label}（紧凑字典）$pages")
                val payload = try {
                    traced(stream.key, WatchSyncStage.PAGE_DATA) {
                        writePacket(
                            WatchCompactDictionaryWire.SERVICE,
                            WatchCompactDictionaryWire.COMMAND,
                            encrypted(WatchCompactDictionaryWire.read(metric, from, until)),
                        )
                        receiveResponseBytes(
                            WatchCompactDictionaryWire.SERVICE,
                            WatchCompactDictionaryWire.COMMAND,
                            firstByteTimeoutMs = DICTIONARY_REPLY_TIMEOUT_MS,
                        )
                    }
                } catch (_: SocketTimeoutException) {
                    runCatching {
                        android.util.Log.w("WatchAutoSync", "dict_compact_timeout metric=${metric.kind} page=$pages")
                    }
                    break
                }
                val clear = traced(stream.key, WatchSyncStage.PAGE_DATA, WatchSyncPhase.DECODE) {
                    clear(WatchFields.parse(payload))
                }
                val page = traced(stream.key, WatchSyncStage.PAGE_DATA, WatchSyncPhase.PARSE) {
                    WatchCompactDictionaryParser.read(clear, metric, from, until)
                }
                runCatching {
                    android.util.Log.i(
                        "WatchAutoSync",
                        "dict_compact_page metric=${metric.kind} page=$pages rc=${if (clear.has(127)) clear.resultCode() else 0} bytes=${payload.size} entries=${page?.entries ?: -1} samples=${page?.samples?.size ?: 0} watermark=${page?.watermark ?: 0}",
                    )
                }
                if (page == null || page.entries <= 0) {
                    if (pages > 1) history.confirm(stream)
                    break
                }
                result += page.samples
                val next = page.watermark + 1_000L
                if (page.watermark > 0L) history.confirm(stream, page.watermark)
                if (next <= from || next >= until) {
                    history.confirm(stream)
                    break
                }
                from = next
            }
        }
        return result
    }

    private fun pullDictionaryData(
        metrics: List<WatchDictionaryMetric>,
        history: WatchHealthHistory,
        forceTemperature: Boolean,
    ): WatchDictionaryPull {
        if (metrics.isEmpty()) return WatchDictionaryPull()
        val pingSequence = ++dictionarySequence
        progress("握手设备体征字典")
        writePacket(
            WatchDictionaryWire.SERVICE,
            WatchDictionaryWire.COMMAND,
            encrypted(WatchDictionaryWire.ping(pingSequence)),
        )
        var available = false
        for (attempt in 0 until 8) {
            val reply = try {
                readDictionaryReply(DICTIONARY_REPLY_TIMEOUT_MS)
            } catch (_: SocketTimeoutException) {
                break
            } ?: continue
            if (queueAsyncPage(reply)) continue
            if (reply.sequence == pingSequence &&
                reply.type == WatchDictionaryWire.ACK &&
                reply.code == WatchDictionaryWire.AVAILABLE
            ) {
                available = true
                break
            }
        }
        if (!available) {
            report("dictionary", "unavailable", 0)
            progress("设备没有确认本应用能否读取体征字典")
            return WatchDictionaryPull()
        }
        enableEmotionCollectionIfNeeded(
            history,
            WatchDictionaryMetric.EMOTION in metrics,
            forceTemperature,
        )
        // Use the same precision as startMs: even a partial second can exceed a 24h window.
        val until = history.endSeconds * 1000L
        val result = ArrayList<WatchDictionarySample>()
        val emotions = ArrayList<WatchEmotionSample>()
        for (metric in metrics) {
            val stream = when (metric) {
                WatchDictionaryMetric.HRV -> WatchHealthStream.HRV
                WatchDictionaryMetric.WRIST_TEMPERATURE -> WatchHealthStream.SKIN
                WatchDictionaryMetric.BODY_TEMPERATURE -> WatchHealthStream.BODY
                WatchDictionaryMetric.ALTITUDE -> WatchHealthStream.ALTITUDE
                WatchDictionaryMetric.EMOTION -> WatchHealthStream.EMOTION
                WatchDictionaryMetric.OSA -> WatchHealthStream.OSA
                WatchDictionaryMetric.RINGS -> WatchHealthStream.RINGS
            }
            var from = history.startMs(stream)
            var pages = 0
            var received = 0
            var entries = 0
            var parsedCount = 0
            val maxPages = if (accountVerified) 160 else 16
            while (pages < maxPages && from < until) {
                dispatchHealthBoundary()
                pages++
                val sequence = ++dictionarySequence
                progress("同步${metric.label} $pages")
                val page = traced(stream.key, WatchSyncStage.PAGE_DATA) {
                    writePacket(
                        WatchDictionaryWire.SERVICE,
                        WatchDictionaryWire.COMMAND,
                        encrypted(WatchDictionaryWire.read(sequence, metric, from, until)),
                    )
                    awaitDictionaryPage(sequence, metric, from, until) { payload ->
                        if (metric == WatchDictionaryMetric.EMOTION) {
                            val parsed = WatchDictionaryParser.readEmotion(payload, from, until)
                            WatchDictionaryPageData(
                                emotions = parsed.samples,
                                watermark = parsed.watermark,
                                entries = parsed.entries,
                            )
                        } else {
                            val parsed = WatchDictionaryParser.read(payload, metric, from, until)
                            WatchDictionaryPageData(
                                samples = parsed.samples,
                                watermark = parsed.watermark,
                                entries = parsed.entries,
                            )
                        }
                    }
                }
                if (page == null) {
                    // A receipt without a data page does not advance the data cursor.
                    // On devices without this feed, avoid retrying the same empty request on every pass.
                    when (stream) {
                        WatchHealthStream.RINGS -> history.confirm(WatchHealthStream.RINGS_RECHECK)
                        WatchHealthStream.HRV -> history.confirm(WatchHealthStream.HRV_RECHECK)
                        WatchHealthStream.SKIN -> if (!forceTemperature) {
                            history.confirm(WatchHealthStream.SKIN_RECHECK)
                        }
                        WatchHealthStream.BODY -> if (!forceTemperature) {
                            history.confirm(WatchHealthStream.BODY_RECHECK)
                        }
                        WatchHealthStream.ALTITUDE -> history.confirm(WatchHealthStream.ALTITUDE_RECHECK)
                        WatchHealthStream.EMOTION -> history.confirm(WatchHealthStream.EMOTION_RECHECK)
                        WatchHealthStream.OSA -> history.confirm(WatchHealthStream.OSA_RECHECK)
                        else -> Unit
                    }
                    progress("${metric.label}：设备未返回新数据")
                    break
                }
                received++
                entries += page.entries
                parsedCount += page.samples.size + page.emotions.size
                if (metric == WatchDictionaryMetric.RINGS && page.entries > 0 && page.samples.isEmpty()) break
                result += page.samples
                emotions += page.emotions
                val samples = page.samples.size + page.emotions.size
                if (samples == 0) {
                    progress("${metric.label}：本次没有新记录")
                }
                val next = page.watermark + 1_000L
                if (samples > 0 || page.entries > 0) history.confirm(stream, page.watermark)
                if (page.entries <= 0 || next >= until) {
                    history.confirm(stream)
                    break
                }
                if (next <= from) break
                from = next
            }
            if (received > 0) {
                val outcome = when {
                    parsedCount > 0 -> "parsed"
                    entries > 0 -> "no_usable_samples"
                    else -> "empty_page"
                }
                report(metric.kind, outcome, parsedCount)
            }
        }
        return WatchDictionaryPull(result, emotions)
    }

    private data class WatchDictionaryPageData(
        val samples: List<WatchDictionarySample> = emptyList(),
        val emotions: List<WatchEmotionSample> = emptyList(),
        val watermark: Long,
        val entries: Int,
    )

    private data class PendingAsyncData(
        val samples: List<WatchDictionarySample> = emptyList(),
        val emotions: List<WatchEmotionSample> = emptyList(),
    )

    private fun drainPendingAsyncPages(
        history: WatchHealthHistory,
        upperMs: Long,
    ): PendingAsyncData {
        if (pendingAsyncPages.isEmpty()) return PendingAsyncData()
        val samples = ArrayList<WatchDictionarySample>()
        val emotions = ArrayList<WatchEmotionSample>()
        while (pendingAsyncPages.isNotEmpty()) {
            val reply = pendingAsyncPages.removeFirst()
            val metric = asyncMetricFor(reply) ?: continue
            val stream = when (metric) {
                WatchDictionaryMetric.WRIST_TEMPERATURE -> WatchHealthStream.SKIN
                WatchDictionaryMetric.BODY_TEMPERATURE -> WatchHealthStream.BODY
                WatchDictionaryMetric.EMOTION -> WatchHealthStream.EMOTION
                WatchDictionaryMetric.RINGS -> WatchHealthStream.RINGS
                WatchDictionaryMetric.ALTITUDE -> WatchHealthStream.ALTITUDE
                WatchDictionaryMetric.OSA -> WatchHealthStream.OSA
                else -> continue
            }
            val lowerMs = history.startMs(stream)
            if (metric == WatchDictionaryMetric.EMOTION) {
                val page = runCatching {
                    WatchDictionaryParser.readEmotion(reply.payload, lowerMs, upperMs)
                }.getOrNull()
                if (page == null) {
                    report("emotion", "invalid_late_page", 0)
                    continue
                }
                acknowledgeDictionaryPage(reply)
                emotions += page.samples
                if (page.samples.isNotEmpty() || page.entries > 0) {
                    history.confirm(stream, page.watermark)
                }
                report("emotion", "late_page", page.samples.size)
                continue
            }
            val page = runCatching {
                WatchDictionaryParser.read(reply.payload, metric, lowerMs, upperMs)
            }.getOrNull()
            if (page == null) {
                report(metric.kind, "invalid_late_page", 0)
                continue
            }
            acknowledgeDictionaryPage(reply)
            samples += page.samples
            if (page.samples.isNotEmpty() || page.entries > 0) {
                history.confirm(stream, page.watermark)
            }
            report(metric.kind, "late_page", page.samples.size)
        }
        return PendingAsyncData(samples, emotions)
    }

    private fun acknowledgeDictionaryPage(reply: WatchDictionaryReply) {
        writePacket(
            WatchDictionaryWire.SERVICE,
            WatchDictionaryWire.COMMAND,
            encrypted(WatchDictionaryWire.acknowledge(reply.sequence)),
        )
    }

    private fun enableEmotionCollectionIfNeeded(
        history: WatchHealthHistory,
        queryEmotion: Boolean,
        manualRefresh: Boolean,
    ) {
        if (!queryEmotion ||
            extendedCapabilities?.supports(83) != true ||
            !(manualRefresh ||
                history.scheduled(WatchHealthStream.EMOTION_CONFIG, 86_400_000L))
        ) return
        progress("请求设备开启情绪状态采集")
        write(
            WatchEmotionProtocol.SERVICE,
            WatchEmotionProtocol.COMMAND,
            WatchEmotionProtocol.enableRequest(),
        )
        history.confirm(WatchHealthStream.EMOTION_CONFIG)
    }

    private data class WatchDictionaryPull(
        val samples: List<WatchDictionarySample> = emptyList(),
        val emotions: List<WatchEmotionSample> = emptyList(),
    )

    private fun <T> awaitDictionaryPage(
        sequence: Int,
        metric: WatchDictionaryMetric,
        fromMs: Long,
        untilMs: Long,
        parse: (ByteArray) -> T,
    ): T? {
        val asynchronous = metric == WatchDictionaryMetric.EMOTION ||
            metric == WatchDictionaryMetric.RINGS ||
            metric == WatchDictionaryMetric.WRIST_TEMPERATURE ||
            metric == WatchDictionaryMetric.BODY_TEMPERATURE ||
            metric == WatchDictionaryMetric.ALTITUDE ||
            metric == WatchDictionaryMetric.OSA
        val waitNs = if (asynchronous) 5_000_000_000L else 1_500_000_000L
        val deadline = System.nanoTime() + waitNs
        var reason = "timeout"
        fun missing(): T? {
            if (asynchronous) report(metric.kind, reason, 0)
            return null
        }
        var frames = 0
        // Asynchronous dictionaries are driven by the full reply deadline. A fixed frame
        // budget otherwise lets unrelated ACK/PING traffic for earlier metrics consume every
        // iteration before the watch has time to send the data page.
        val maxFrames = if (asynchronous) 128 else 8
        while (frames < maxFrames) {
            frames++
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (asynchronous && remaining <= 0) {
                traced(phase = WatchSyncPhase.RECEIVE) { diagnostics?.record(SocketTimeoutException()) }
                return missing()
            }
            val pending = if (asynchronous) {
                pendingAsyncPages.firstOrNull { asyncMetricFor(it) == metric }
                    ?.also(pendingAsyncPages::remove)
            } else {
                null
            }
            val reply = try {
                pending ?: readDictionaryReply(if (asynchronous) remaining.toInt() else 0)
            } catch (_: SocketTimeoutException) {
                return missing()
            } ?: run {
                reason = "unmatched_endpoint"
                continue
            }
            if (asyncMetricFor(reply) != metric && queueAsyncPage(reply)) continue
            if (reply.type == WatchDictionaryWire.PING) {
                writePacket(WatchDictionaryWire.SERVICE, WatchDictionaryWire.COMMAND,
                    encrypted(WatchDictionaryWire.acknowledge(reply.sequence)))
                reason = "ping"
                continue
            }
            if (reply.type == WatchDictionaryWire.ACK) {
                if (reply.sequence != sequence) {
                    reason = "other_ack"
                    continue
                }
                reason = "ack_${reply.code}"
                if (reply.code !in setOf(0, WatchDictionaryWire.RECEIVED, WatchDictionaryWire.AVAILABLE)) {
                    return missing()
                }
                if (reply.payload.isEmpty()) {
                    if (asynchronous) continue
                    return missing()
                }
            } else if (!asynchronous && reply.sequence != sequence) {
                continue
            }
            // A watch-initiated DATA frame has its own sequence. Match its dictionary and
            // acknowledge the sequence actually received, never the phone's request ID.
            if (reply.payload.isEmpty() ||
                WatchDictionaryParser.replyDictionary(reply.payload) != metric.dictionary
            ) {
                reason = "other_page"
                continue
            }
            val page = traced(phase = WatchSyncPhase.PARSE) { parse(reply.payload) }
            acknowledgeDictionaryPage(reply)
            return page
        }
        return missing()
    }

    private fun asyncMetricFor(reply: WatchDictionaryReply): WatchDictionaryMetric? {
        if (reply.type != WatchDictionaryWire.DATA || reply.payload.isEmpty()) return null
        return when (WatchDictionaryParser.replyDictionary(reply.payload)) {
            WatchDictionaryMetric.EMOTION.dictionary -> WatchDictionaryMetric.EMOTION
            WatchDictionaryMetric.RINGS.dictionary -> WatchDictionaryMetric.RINGS
            WatchDictionaryMetric.WRIST_TEMPERATURE.dictionary -> WatchDictionaryMetric.WRIST_TEMPERATURE
            WatchDictionaryMetric.BODY_TEMPERATURE.dictionary -> WatchDictionaryMetric.BODY_TEMPERATURE
            WatchDictionaryMetric.ALTITUDE.dictionary -> WatchDictionaryMetric.ALTITUDE
            WatchDictionaryMetric.OSA.dictionary -> WatchDictionaryMetric.OSA
            else -> null
        }
    }

    private fun queueAsyncPage(reply: WatchDictionaryReply): Boolean {
        val metric = asyncMetricFor(reply) ?: return false
        if (pendingAsyncPages.size >= 16) return false
        pendingAsyncPages.addLast(reply)
        report(metric.kind, "early_page", pendingAsyncPages.size)
        return true
    }

    private fun readDictionaryReply(
        timeoutMs: Int = DICTIONARY_REPLY_TIMEOUT_MS,
    ): WatchDictionaryReply? {
        val payload = receiveResponseBytes(
            WatchDictionaryWire.SERVICE,
            WatchDictionaryWire.COMMAND,
            firstByteTimeoutMs = timeoutMs,
        )
        val clear = traced(phase = WatchSyncPhase.DECODE) { clear(WatchFields.parse(payload)) }
        if (clear.has(127) && clear.resultCode() != 100000) {
            throw WatchProtocolException("设备未接受体征字典请求（${clear.resultCode()}）")
        }
        val incoming = WatchDictionaryWire.parse(clear)
        if (incoming == null) {
            report(
                "dictionary_packet",
                "reject_${WatchDictionaryWire.rejectionReason(clear)}",
                payload.size,
            )
        }
        return incoming
    }

    private fun <T> readHealthFile(
        file: WatchHealthFile,
        history: WatchHealthHistory,
        sync: WatchHealthFileSync,
        fetch: () -> T,
    ): T? = sync.read(
        file,
        history,
        onFailure = { progress("${file.label}未同步，稍后重试") },
    ) {
        traced(file.stream.key, WatchSyncStage.SYNC, work = fetch)
    }

    private fun pullStressFile(history: WatchHealthHistory): List<WatchStressSample> {
        val file = downloadHealthFile(
            name = "rrisqi_data.bin",
            fileType = FILE_STRESS,
            history = history,
            stream = WatchHealthStream.STRESS,
            dictionaryClass = 0,
            label = "自动压力",
        ) ?: return emptyList()
        return traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.PARSE) {
            WatchStressFileParser.parse(file)
        }.also {
            progress("自动压力文件解析完成：${it.size} 条")
        }
    }

    private fun pullTrueSleepFile(history: WatchHealthHistory): List<WatchTrueSleepNight> {
        val file = downloadHealthFile(
            name = "sequence_data",
            fileType = FILE_SEQUENCE_DATA,
            history = history,
            stream = WatchHealthStream.TRUE_SLEEP,
            dictionaryClass = WatchTrueSleepParser.DICTIONARY_CLASS,
            label = "真睡眠",
        ) ?: return emptyList()
        progress("解析真睡眠分期与摘要")
        return traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.PARSE) {
            WatchTrueSleepParser.parse(
                file,
                supportsBedTime = extendedCapabilities?.supports(199) == true,
            )
        }.also {
            progress("真睡眠解析完成：${it.size} 晚")
        }
    }

    private fun pullEcgFile(ecgStartSeconds: Int?): List<WatchEcgRecord> {
        val nowSeconds = (System.currentTimeMillis() / 1000L)
            .coerceIn(1L, Int.MAX_VALUE.toLong())
            .toInt()
        val floor = (nowSeconds.toLong() - 30L * 86400L)
            .coerceAtLeast(1L)
            .toInt()
        val start = ecgStartSeconds
            ?.coerceIn(floor, (nowSeconds - 1).coerceAtLeast(1))
            ?: floor
        var parsed: WatchEcgFile? = null
        progress(
            if (ecgStartSeconds == null) {
                "请求最近 30 天自动心电图文件"
            } else {
                "请求上次同步之后的新心电图文件"
            },
        )
        val file = downloadHealthFileWindow(
            name = "ecg_analysis_data.bin",
            fileType = WatchEcgFileParser.FILE_TYPE,
            startSeconds = start,
            endSeconds = nowSeconds,
            dictionaryClass = 0,
            label = "自动心电图",
            maxBytes = WatchEcgFileParser.MAX_FILE_BYTES,
            completeEmpty = true,
            allowEmptyResultCodes = WatchFileInitResult.EMPTY_CODES,
            allow144001WithFileFields = true,
            beforeComplete = { bytes ->
                parsed = WatchEcgFileParser.parse(bytes)
            },
        ) ?: return emptyList()
        val result = parsed
            ?: throw WatchProtocolException("心电图文件已下载但未经解析")
        progress(
            "自动心电图解析完成：${result.records.size} 条" +
                if (result.skipped > 0) "，跳过 ${result.skipped} 条无效记录" else "",
        )
        return result.records
    }

    private fun pullPulseArrhythmiaFile(
        hint: WatchPulseArrhythmiaSyncHint,
    ): WatchPulseArrhythmiaPull {
        val start = hint.startSeconds
        val nowSeconds = hint.endSeconds.coerceAtLeast(start)
        var rejectedCode: Int? = null
        var lastError: String? = null
        for (fileName in WatchPulseArrhythmiaProtocol.FILE_NAMES) {
            progress(
                if (hint.mode == WatchPulseArrhythmiaSyncHint.HISTORY) {
                    "分段读取脉搏波心律失常历史（$fileName）"
                } else {
                    "读取新的脉搏波心律失常记录（$fileName）"
                },
            )
            val state = PulseRangeState(start, hint.mode == WatchPulseArrhythmiaSyncHint.HISTORY).apply {
                // Incremental hints are only produced after a prior history pass confirmed
                // the file service. Empty 207/144001 replies then mean "no new records".
                confirmedSupport = hint.confirmedSupport
            }
            val recordsByStart = LinkedHashMap<Long, WatchPulseArrhythmiaRecord>()
            var failure: WatchPulseFileRead? = null
            var chunkEnd = nowSeconds
            while (chunkEnd >= start) {
                val chunkStart = maxOf(
                    start.toLong(),
                    chunkEnd.toLong() - MAX_INITIAL_PULSE_CHUNK_SECONDS.toLong(),
                ).toInt()
                failure = collectPulseTimeRange(
                    fileName,
                    chunkStart,
                    chunkEnd,
                    state,
                    recordsByStart,
                    0,
                )
                if (failure != null || state.pausedEndSeconds != null) break
                if (chunkStart <= start) break
                chunkEnd = chunkStart - 1
            }
            if (failure == null) {
                val records = recordsByStart.values.sortedBy { it.startMs }
                val partial = state.pausedEndSeconds != null
                val transferProgress = WatchPulseArrhythmiaProgress(
                    mode = hint.mode,
                    floorMs = hint.floorMs,
                    resumeEndMs = state.pausedEndSeconds?.let { it.toLong() * 1000L }
                        ?: if (hint.mode == WatchPulseArrhythmiaSyncHint.HISTORY) {
                            hint.startMs
                        } else {
                            hint.endMs
                        },
                    historyComplete = !partial,
                    windowStartMs = start.toLong() * 1000,
                    windowEndMs = hint.windowEndMs / 1000 * 1000,
                )
                progress("已解析 ${records.size} 条脉搏波心律失常记录")
                return WatchPulseArrhythmiaPull(
                    records = records,
                    capability = WatchPulseArrhythmiaCapability.supported(
                        reasonCode = if (partial) "partial" else if (records.isEmpty()) "no_records" else "ok",
                        message = if (partial) {
                            "已读取 ${records.size} 条记录，较早的历史会在后续同步中继续补齐。"
                        } else if (records.isEmpty()) {
                            "当前设备支持读取脉搏波心律失常原始记录，本次没有新的测量。"
                        } else {
                            "已从当前设备读取 ${records.size} 条脉搏波心律失常原始记录。"
                        },
                    ),
                    progress = transferProgress,
                )
            }
            when (failure) {
                is WatchPulseFileRead.Rejected -> {
                    rejectedCode = failure.resultCode
                    lastError = "设备返回码 ${failure.resultCode}"
                    continue
                }
                is WatchPulseFileRead.Failed -> {
                    if (failure.deviceSupported) {
                        return WatchPulseArrhythmiaPull(
                            records = emptyList(),
                            capability = WatchPulseArrhythmiaCapability.supported(
                                reasonCode = "format_incompatible",
                                message = "当前设备提供脉搏波心律失常文件，但数据暂不可用：" +
                                    "${failure.message}。",
                            ),
                        )
                    }
                    return WatchPulseArrhythmiaPull(
                        records = emptyList(),
                        capability = WatchPulseArrhythmiaCapability.failed(
                            reasonCode = "file_read_failed",
                            message = "未能检查当前设备是否提供脉搏波心律失常原始记录（" +
                                "${failure.message}）。",
                        ),
                    )
                }
                is WatchPulseFileRead.Success -> error("unreachable")
            }
        }
        return WatchPulseArrhythmiaPull(
            records = emptyList(),
            capability = WatchPulseArrhythmiaCapability.unsupported(
                resultCode = rejectedCode,
                message = if (rejectedCode != null) {
                    "当前设备未向 Health Panel 提供脉搏波心律失常原始记录（设备返回码 " +
                        "$rejectedCode）。"
                } else {
                    "当前设备未提供脉搏波心律失常原始记录" +
                        (lastError?.let { "（$it）" } ?: "") + "。"
                },
            ),
        )
    }

    private class PulseRangeState(val originStartSeconds: Int, val backfill: Boolean) {
        var confirmedSupport: Boolean = false
        var pausedEndSeconds: Int? = null
    }

    private fun collectPulseTimeRange(
        fileName: String,
        startSeconds: Int,
        endSeconds: Int,
        state: PulseRangeState,
        output: LinkedHashMap<Long, WatchPulseArrhythmiaRecord>,
        depth: Int,
    ): WatchPulseFileRead? {
        // No file offer is open at a split boundary; do not interrupt an active block transfer.
        dispatchHealthBoundary()
        if (depth > WatchPulseArrhythmiaProtocol.MAX_WINDOW_SPLIT_DEPTH) {
            return WatchPulseFileRead.Failed(
                "时间窗口拆分超过安全深度",
                deviceSupported = state.confirmedSupport,
            )
        }
        val offer = try {
            requestService(
                FILE_SERVICE,
                FILE_INIT,
                WatchFields()
                    .put(1, fileName.toByteArray(Charsets.UTF_8))
                    .number(2, WatchPulseArrhythmiaProtocol.FILE_TYPE)
                    .integer(5, startSeconds)
                    .integer(6, endSeconds)
                    .integer(12, WatchPulseArrhythmiaProtocol.DICTIONARY_CLASS),
                "初始化脉搏波心律失常文件",
                firstByteTimeoutMs = PULSE_INIT_TIMEOUT_MS,
            )
        } catch (_: SocketTimeoutException) {
            if (state.confirmedSupport) {
                state.pausedEndSeconds = maxOf(
                    state.pausedEndSeconds ?: 0,
                    endSeconds,
                )
                progress("脉搏波心律失常初始化暂未响应，将在下次同步继续")
                return null
            }
            return WatchPulseFileRead.Failed(
                "文件初始化等待超时",
                deviceSupported = false,
            )
        } catch (error: WatchProtocolException) {
            return WatchPulseFileRead.Failed(
                error.message ?: "文件初始化失败",
                deviceSupported = state.confirmedSupport,
            )
        }
        if (offer.has(127) && offer.resultCode() != 100000) {
            val code = offer.resultCode()
            if (code == 100004) {
                state.pausedEndSeconds = maxOf(
                    state.pausedEndSeconds ?: 0,
                    endSeconds,
                )
                progress("脉搏波心律失常会话已到期，将在下次同步继续")
                return null
            }
            if (state.confirmedSupport && code in EMPTY_PULSE_RESULTS) return null
            return WatchPulseFileRead.Rejected(code)
        }
        state.confirmedSupport = true
        if (!pulseFileOfferMatches(offer)) {
            abandonPulseFileOffer(offer)
            return WatchPulseFileRead.Failed(
                "设备返回的文件名称或类型不匹配",
                deviceSupported = true,
            )
        }
        val fileId = offer.unsigned(3, -1)
        val fileSize = offer.intValue(4, -1)
        if (fileId < 0 || fileSize < 0 ||
            fileSize > WatchPulseArrhythmiaProtocol.MAX_FILE_BYTES
        ) {
            abandonPulseFileOffer(offer)
            return WatchPulseFileRead.Failed(
                "文件编号无效或超过安全上限",
                deviceSupported = true,
            )
        }
        if (fileSize == 0) {
            checkPulseComplete(fileId, success = true, state)?.let { return it }
            return null
        }
        if (WatchPulseArrhythmiaProtocol.requiresWindowSplit(fileSize, state.backfill) &&
            (startSeconds < endSeconds || fileSize > WatchPulseArrhythmiaProtocol.SAFE_WINDOW_BYTES)
        ) {
            val releaseError = checkPulseComplete(fileId, success = false, state)
            if (releaseError != null) {
                if (state.confirmedSupport) {
                    state.pausedEndSeconds = maxOf(state.pausedEndSeconds ?: 0, endSeconds)
                    return null
                }
                return releaseError
            }
            if (startSeconds >= endSeconds) {
                return WatchPulseFileRead.Failed(
                    "单条脉搏波记录超过单次传输安全上限",
                    deviceSupported = true,
                )
            }
            val middle = ((startSeconds.toLong() + endSeconds.toLong() + 1L) / 2L).toInt()
            collectPulseTimeRange(
                fileName,
                middle,
                endSeconds,
                state,
                output,
                depth + 1,
            )?.let { return it }
            if (state.pausedEndSeconds != null) return null
            if (middle <= startSeconds) return null
            return collectPulseTimeRange(
                fileName,
                startSeconds,
                middle - 1,
                state,
                output,
                depth + 1,
            )
        }
        val bytes = try {
            downloadPulseWindow(fileId, fileSize, startSeconds, endSeconds)
        } catch (error: WatchSessionRestartRequiredException) {
            state.pausedEndSeconds = maxOf(
                state.pausedEndSeconds ?: 0,
                endSeconds,
            )
            progress(
                "脉搏波心律失常分片暂未响应，将在重连后继续：" +
                    (error.message ?: "设备传输会话暂时停止"),
            )
            return null
        } catch (error: WatchProtocolException) {
            return WatchPulseFileRead.Failed(
                error.message ?: "文件下载失败",
                deviceSupported = true,
            )
        }
        val records = try {
            traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.PARSE) {
                WatchPulseArrhythmiaProtocol.parse(bytes)
            }
        } catch (error: WatchProtocolException) {
            return WatchPulseFileRead.Failed(
                error.message ?: "文件格式无法识别",
                deviceSupported = true,
            )
        }
        for (record in records) output[record.startMs] = record
        if (startSeconds > state.originStartSeconds) {
            state.pausedEndSeconds = startSeconds - 1
        }
        return null
    }

    private fun downloadPulseWindow(
        fileId: Int,
        fileSize: Int,
        startSeconds: Int,
        endSeconds: Int,
    ): ByteArray {
        val info = requestService(
            FILE_SERVICE,
            FILE_INFO,
            WatchFields()
                .put(1, byteArrayOf(fileId.toByte()))
                .put(2)
                .put(3)
                .put(4)
                .put(5),
            "读取脉搏波心律失常文件参数",
        )
        if (info.has(127) && info.resultCode() != 100000 ||
            info.unsigned(1, -1) != fileId
        ) {
            throw WatchProtocolException("文件参数未确认")
        }
        val timeout = info.unsigned(2, -1)
        val maxBlock = info.intValue(4, -1)
        val encryptionFlag = info.bytesOrEmpty(5)
        if (timeout !in 1..120 ||
            maxBlock !in 1..(1024 * 1024) ||
            encryptionFlag.size != 1
        ) {
            throw WatchProtocolException("文件分块参数无效")
        }
        val noEncrypt = (encryptionFlag[0].toInt() and 0xff) == 1
        val file = ByteArray(fileSize)
        var offset = 0
        var reportedPercent = 0
        progress("下载脉搏波心律失常")
        while (offset < fileSize) {
            val requestSize = minOf(
                maxBlock,
                fileSize - offset,
                PULSE_BLOCK_REQUEST_BYTES,
            )
            val blockEnd = offset + requestSize
            var timeoutsAtOffset = 0
            while (offset < blockEnd) {
                val remaining = blockEnd - offset
                val request = WatchFields()
                    .put(1, byteArrayOf(fileId.toByte()))
                    .integer(2, offset)
                    .integer(3, remaining)
                    .integer(4, WatchPulseArrhythmiaProtocol.DICTIONARY_CLASS)
                writePacket(
                    FILE_SERVICE,
                    FILE_BLOCK,
                    if (noEncrypt) request else encrypted(request),
                )
                try {
                    while (offset < blockEnd) {
                        val payload = receiveResponseBytes(
                            FILE_SERVICE,
                            FILE_BLOCK_RESPONSE,
                            PULSE_BLOCK_RESPONSE_TIMEOUT_MS,
                        )
                        val block = traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.DECODE) {
                            decodeFileBlock(payload)
                        }
                        val data = block.bytesOrEmpty(4)
                        if (block.unsigned(1, -1) != fileId) {
                            throw WatchProtocolException("文件分片编号不匹配")
                        }
                        val blockOffset = block.intValue(2, -1)
                        if (blockOffset < offset) {
                            continue
                        }
                        if (blockOffset != offset ||
                            data.isEmpty() ||
                            offset + data.size > blockEnd
                        ) {
                            throw WatchProtocolException("文件分片不连续")
                        }
                        data.copyInto(file, offset)
                        offset += data.size
                        timeoutsAtOffset = 0
                        val percent = (offset.toLong() * 100L / fileSize).toInt()
                        if (percent >= reportedPercent + 5) {
                            reportedPercent = percent
                            progress("下载脉搏波心律失常 $percent%")
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    timeoutsAtOffset++
                    if (timeoutsAtOffset > MAX_PULSE_BLOCK_TIMEOUTS) {
                        throw WatchSessionRestartRequiredException(
                            "脉搏波心律失常分片连续无响应，已下载 $offset/$fileSize 字节",
                        )
                    }
                    progress(
                        "正在续传脉搏波心律失常 " +
                            "${(offset.toLong() * 100L / fileSize).toInt()}%",
                    )
                }
            }
        }
        if (reportedPercent < 100) progress("下载脉搏波心律失常 100%")
        val complete = completePulseFile(fileId, success = true)
        if (complete.has(127) && complete.resultCode() != 100000) {
            throw WatchProtocolException("文件完成确认失败")
        }
        return file
    }

    private fun checkPulseComplete(
        fileId: Int,
        success: Boolean,
        state: PulseRangeState,
    ): WatchPulseFileRead.Failed? {
        val result = completePulseFile(fileId, success)
        return if (result.has(127) && result.resultCode() != 100000) {
            WatchPulseFileRead.Failed(
                if (success) "文件完成确认失败" else "时间窗口释放确认失败",
                deviceSupported = state.confirmedSupport,
            )
        } else {
            null
        }
    }

    private fun completePulseFile(fileId: Int, success: Boolean): WatchFields =
        requestService(
            FILE_SERVICE,
            FILE_COMPLETE,
            WatchFields()
                .put(1, byteArrayOf(fileId.toByte()))
                .number(2, if (success) 1 else 2),
            if (success) "确认脉搏波心律失常文件完成" else "释放脉搏波心律失常分段",
        )

    private fun pulseFileOfferMatches(offer: WatchFields): Boolean {
        if (offer.has(127) && offer.resultCode() != 100000) return false
        val name = runCatching {
            String(offer.requireBytes(1), Charsets.UTF_8)
        }.getOrDefault("")
        return name in WatchPulseArrhythmiaProtocol.FILE_NAMES &&
            offer.unsigned(2, -1) == WatchPulseArrhythmiaProtocol.FILE_TYPE
    }

    private fun abandonPulseFileOffer(offer: WatchFields) {
        if (offer.has(127) && offer.resultCode() != 100000) return
        val fileId = offer.unsigned(3, -1)
        if (fileId < 0) return
        runCatching { completePulseFile(fileId, success = false) }
    }

    private fun downloadHealthFile(
        name: String,
        fileType: Int,
        history: WatchHealthHistory,
        stream: WatchHealthStream,
        dictionaryClass: Int,
        label: String,
    ): ByteArray? {
        val nowSeconds = history.endSeconds
        val start = history.startSeconds(stream)
        progress("检查${label}新增数据")
        return downloadHealthFileWindow(
            name = name,
            fileType = fileType,
            startSeconds = start,
            endSeconds = nowSeconds,
            dictionaryClass = dictionaryClass,
            label = label,
            maxBytes = MAX_HEALTH_FILE_BYTES,
            completeEmpty = false,
            healthFile = true,
        )
    }

    private fun downloadWorkoutGpsFile(
        workoutNumber: Int,
        label: String,
    ): ByteArray? = downloadHealthFileWindow(
        name = WatchWorkoutGps.fileName(workoutNumber),
        fileType = WatchWorkoutGps.FILE_TYPE,
        startSeconds = 0,
        endSeconds = 0,
        dictionaryClass = 0,
        label = label,
        maxBytes = WatchWorkoutGps.MAX_FILE_BYTES,
        completeEmpty = true,
    )

    private fun downloadHealthFileWindow(
        name: String,
        fileType: Int,
        startSeconds: Int,
        endSeconds: Int,
        dictionaryClass: Int,
        label: String,
        maxBytes: Int,
        completeEmpty: Boolean,
        allowEmptyResultCodes: Set<Int> = emptySet(),
        allow144001WithFileFields: Boolean = false,
        healthFile: Boolean = false,
        allow144001WithEmptySize: Boolean = false,
        beforeComplete: ((ByteArray) -> Unit)? = null,
    ): ByteArray? = runFileExchange {
        val initRequest = WatchFields()
            .put(1, name.toByteArray(Charsets.UTF_8))
            .number(2, fileType)
            .integer(5, startSeconds)
            .integer(6, endSeconds)
        if (dictionaryClass > 0) initRequest.integer(12, dictionaryClass)
        val initial = requestService(
            FILE_SERVICE,
            FILE_INIT,
            initRequest,
            "初始化${label}文件",
        )
        val deviceCode = initial.resultCode().takeIf { initial.has(127) }
        when (WatchFileInitResult.classify(
            initial, allowEmptyResultCodes, allow144001WithFileFields, healthFile, allow144001WithEmptySize,
        )) {
            WatchFileInitResult.ACCEPTED -> Unit
            WatchFileInitResult.EMPTY -> {
                if (healthFile) diagnostics?.noDownloadableFile() else diagnostics?.fileEmpty(deviceCode)
                progress("设备暂无可下载的${label}文件")
                return null
            }
            WatchFileInitResult.REJECTED -> traced(stage = WatchSyncStage.FILE_INIT) {
                throw WatchFileInitRejected(initial.resultCode())
            }
        }
        val returnedName = String(initial.requireBytes(1), Charsets.UTF_8)
        if (returnedName != name || initial.unsigned(2, -1) != fileType) {
            fileFailure(WatchSyncStage.FILE_INIT, "${label}文件类型或名称不匹配", WatchSyncPhase.DECODE)
        }
        val fileId = initial.unsigned(3, -1)
        val fileSize = initial.intValue(4, -1)
        if (fileId < 0 || fileSize < 0 || fileSize > maxBytes) {
            fileFailure(WatchSyncStage.FILE_INIT, "${label}文件编号或大小无效", WatchSyncPhase.DECODE)
        }
        if (fileSize == 0) {
            if (completeEmpty) {
                val complete = requestService(
                    FILE_SERVICE,
                    FILE_COMPLETE,
                    WatchFields()
                        .put(1, byteArrayOf(fileId.toByte()))
                        .number(2, 1),
                    "确认空的${label}文件",
                )
                if (complete.has(127) && complete.resultCode() != 100000) {
                    fileFailure(WatchSyncStage.FILE_COMPLETE, "${label}空文件完成确认失败")
                }
            }
            progress("设备暂无可下载的${label}文件")
            if (healthFile) diagnostics?.noDownloadableFile() else diagnostics?.fileEmpty(deviceCode)
            return null
        }
        if (healthFile) diagnostics?.fileOffered()
        progress(if (healthFile) "读取${label}文件" else "${label}文件大小：$fileSize 字节")

        val info = requestService(
            FILE_SERVICE,
            FILE_INFO,
            WatchFields()
                .put(1, byteArrayOf(fileId.toByte()))
                .put(2)
                .put(3)
                .put(4)
                .put(5),
            "读取${label}文件参数",
        )
        if (info.has(127) && info.resultCode() != 100000) {
            fileFailure(WatchSyncStage.FILE_INFO, "${label}文件参数未确认")
        }
        if (info.unsigned(1, -1) != fileId) {
            fileFailure(WatchSyncStage.FILE_INFO, "${label}文件编号不匹配", WatchSyncPhase.DECODE)
        }
        val timeout = info.unsigned(2, -1)
        val maxBlock = info.intValue(4, -1)
        val encryptionFlag = info.bytesOrEmpty(5)
        if (timeout !in 1..120 ||
            maxBlock !in 1..(1024 * 1024) ||
            encryptionFlag.size != 1
        ) {
            fileFailure(WatchSyncStage.FILE_INFO, "${label}文件参数无效", WatchSyncPhase.DECODE)
        }
        val noEncrypt = (encryptionFlag[0].toInt() and 0xff) == 1
        val file = ByteArray(fileSize)
        var offset = 0
        while (offset < fileSize) {
            val size = minOf(maxBlock, fileSize - offset)
            val blockEnd = offset + size
            progress("下载${label}文件 ${offset * 100 / fileSize}%")
            val request = WatchFields()
                .put(1, byteArrayOf(fileId.toByte()))
                .integer(2, offset)
                .integer(3, size)
            if (dictionaryClass > 0) request.integer(4, dictionaryClass)
            val outgoing = if (noEncrypt) request else encrypted(request)
            progress("下载${label}分片")
            writePacket(FILE_SERVICE, FILE_BLOCK, outgoing)
            while (offset < blockEnd) {
                // One block request can produce several BLOCK_RESPONSE packets. Keep reading
                // that response stream until the requested range is complete before asking
                // for the next range; requesting early leaves stale fragments in the stream.
                val payload = receiveResponseBytes(FILE_SERVICE, FILE_BLOCK_RESPONSE)
                val block = traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.DECODE) {
                    decodeFileBlock(payload)
                }
                val blockId = block.unsigned(1, -1)
                val blockOffset = block.intValue(2, -1)
                val data = block.bytesOrEmpty(4)
                if (blockId != fileId ||
                    blockOffset != offset ||
                    data.isEmpty() ||
                    offset + data.size > fileSize
                ) {
                    fileFailure(WatchSyncStage.FILE_BLOCK, "${label}文件分片不连续", WatchSyncPhase.DECODE)
                }
                data.copyInto(file, offset)
                offset += data.size
            }
        }
        if (beforeComplete != null) {
            try {
                traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.PARSE) { beforeComplete(file) }
            } catch (error: WatchProtocolException) {
                runCatching {
                    requestService(
                        FILE_SERVICE,
                        FILE_COMPLETE,
                        WatchFields()
                            .put(1, byteArrayOf(fileId.toByte()))
                            .number(2, 2),
                        "拒绝无法校验的${label}文件",
                    )
                }
                throw error
            }
        }
        val complete = requestService(
            FILE_SERVICE,
            FILE_COMPLETE,
            WatchFields()
                .put(1, byteArrayOf(fileId.toByte()))
                .number(2, 1),
            "确认${label}文件下载完成",
        )
        if (complete.has(127) && complete.resultCode() != 100000) {
            fileFailure(WatchSyncStage.FILE_COMPLETE, "${label}文件完成确认失败")
        }
        return file
    }

    private fun fileFailure(stage: WatchSyncStage, message: String, phase: WatchSyncPhase? = null): Nothing =
        traced(stage = stage, phase = phase) { throw WatchProtocolException(message) }

    private fun decodeFileBlock(payload: ByteArray): WatchFields {
        val raw = if (
            payload.size >= 3 &&
            (payload[0].toInt() and 0xff) == 124 &&
            payload[1].toInt() == 1 &&
            payload[2].toInt() == 1
        ) {
            clearBytes(WatchFields.parse(payload))
        } else {
            payload
        }
        if (raw.size < 6) throw WatchProtocolException("文件分片过短")
        return WatchFields()
            .put(1, byteArrayOf(raw[0]))
            .put(2, raw.copyOfRange(1, 5))
            .number(3, raw[5].toInt() and 0xff)
            .put(4, raw.copyOfRange(6, raw.size))
    }

    private fun pageCount(
        service: Int,
        command: Int,
        startSeconds: Int,
        endSeconds: Int,
        stage: String,
    ): Int {
        val range = WatchFields()
            .integer(3, startSeconds)
            .integer(4, endSeconds)
        return traced(
            feature = if (command == WatchFitnessProtocol.STEP_COUNT) "activity" else "basic_sleep",
            stage = WatchSyncStage.PAGE_COUNT,
        ) {
            val reply = requestService(service, command, WatchFields().put(0x81, range.encode()), stage)
            if (reply.has(127) && reply.resultCode() != 100000) {
                throw WatchProtocolException("$stage 未确认（返回码 ${reply.resultCode()}）")
            }
            traced(phase = WatchSyncPhase.PARSE) { WatchFitnessProtocol.pageCount(reply) }
        }
    }

    private data class FitnessPageWindow(val count: Int, val end: Int)

    private fun readActivityBackfill(range: IntRange): WatchActivityBackfill.Window? {
        val deadline = System.nanoTime() + 4_000_000_000L
        return WatchActivityBackfill.read(
            requested = range,
            canRead = { System.nanoTime() < deadline },
            countPages = { window ->
                val filter = WatchFields().integer(3, window.first).integer(4, window.last)
                val reply = traced(stage = WatchSyncStage.PAGE_COUNT) { requestService(
                    WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_COUNT,
                    WatchFields().put(0x81, filter.encode()), "查询历史活动页数",
                    firstByteTimeoutMs = 2_000,
                ) }
                // A success ACK without the count TLV cannot prove that the interval is empty.
                if (!reply.has(0x81) || (reply.has(127) && reply.resultCode() != 100000)) null
                else WatchFields.parse(reply.requireBytes(0x81)).unsigned(2, -1).takeIf { it >= 0 }
            },
            readPage = { page, count ->
                progress("补读历史步数、心率与血氧 ${page + 1}/$count")
                val reply = traced(stage = WatchSyncStage.PAGE_DATA) { requestService(
                    WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_DATA,
                    pageRequest(page), "补读历史活动", firstByteTimeoutMs = 2_000,
                ) }
                traced(stage = WatchSyncStage.PAGE_DATA, phase = WatchSyncPhase.PARSE) {
                    WatchFitnessProtocol.stepPage(reply)
                }
            },
            report = { result, value -> report("activity_backfill", result, value) },
        )
    }

    private fun fitnessPageWindow(
        history: WatchHealthHistory,
        stream: WatchHealthStream,
        command: Int,
        limit: Int,
        label: String,
    ): FitnessPageWindow {
        val start = history.startSeconds(stream)
        val checkpoint = history.checkedThroughMs(stream)?.div(1000)?.toInt()
        var end = history.endSeconds
        var count = pageCount(WatchFitnessProtocol.SERVICE, command, start, end, label)
        repeat(5) {
            if (count <= limit || checkpoint == null || end - checkpoint <= 3600) {
                return FitnessPageWindow(count, end)
            }
            end = checkpoint + (end - checkpoint) / 2
            count = pageCount(WatchFitnessProtocol.SERVICE, command, start, end, label)
        }
        return FitnessPageWindow(count, end)
    }

    private fun readFitnessPage(service: Int, command: Int, fields: WatchFields, stage: String): WatchFields =
        requestService(service, command, fields, stage).also { reply ->
            if (reply.has(127) && reply.resultCode() != 100000) {
                throw WatchProtocolException("$stage 未确认（返回码 ${reply.resultCode()}）")
            }
        }

    private fun pageRequest(index: Int): WatchFields {
        val nested = WatchFields().put(
            2,
            ByteBuffer.allocate(2).putShort((index and 0xffff).toShort()).array(),
        )
        return WatchFields().put(0x81, nested.encode())
    }

    override fun call(
        command: Int,
        fields: WatchFields,
        stage: String,
    ): WatchFields = exchange(1, command, fields, stage)

    private fun exchange(
        service: Int,
        command: Int,
        fields: WatchFields,
        stage: String,
        firstByteTimeoutMs: Int = 0,
    ): WatchFields {
        val raw = exchangeBytes(service, command, command, fields, stage, firstByteTimeoutMs)
        return traced(stage = fileStage(service, command), phase = WatchSyncPhase.DECODE) {
            WatchFields.parse(raw)
        }
    }

    private fun exchangeBytes(
        service: Int,
        requestCommand: Int,
        responseCommand: Int,
        fields: WatchFields,
        stage: String,
        firstByteTimeoutMs: Int = 0,
    ): ByteArray {
        if (fileExchangeDepth == 0) dispatchHealthBoundary()
        progress(stage)
        writePacket(service, requestCommand, fields)
        return receiveResponseBytes(service, responseCommand, firstByteTimeoutMs)
    }

    private fun writePacket(service: Int, command: Int, fields: WatchFields) {
        synchronized(writeLock) {
            val packet = WatchCrypto.concat(
                byteArrayOf(
                    (service and 0xff).toByte(),
                    (command and 0xff).toByte(),
                ),
                fields.encode(),
            )
            traced(stage = fileStage(service, command), phase = WatchSyncPhase.SEND) {
                WatchWire.write(output, minOf(fragmentSize, maxFrameBytes), packet)
            }
        }
    }

    private fun receiveResponseBytes(
        service: Int,
        command: Int,
        firstByteTimeoutMs: Int = 0,
    ): ByteArray {
        repeat(128) {
            val reply = traced(stage = fileStage(service, command), phase = WatchSyncPhase.RECEIVE) {
                WatchWire.read(input, firstByteTimeoutMs)
            }
            if (reply.size < 2) throw WatchProtocolException("蓝牙应答缺少服务与指令编号")
            val replyService = reply[0].toInt() and 0xff
            val replyCommand = reply[1].toInt() and 0xff
            val payload = reply.copyOfRange(2, reply.size)
            if (authenticated && service != WatchDictionaryWire.SERVICE &&
                replyService == WatchDictionaryWire.SERVICE && replyCommand == WatchDictionaryWire.COMMAND
            ) {
                val clear = runCatching { clear(WatchFields.parse(payload)) }.getOrNull()
                if (clear == null) {
                    report("dictionary_packet", "decrypt_failed", payload.size)
                    return@repeat
                }
                val parsed = runCatching { WatchDictionaryWire.parse(clear) }
                val dictionaryReply = parsed.getOrNull()
                if (dictionaryReply == null) {
                    report(
                        "dictionary_packet",
                        if (parsed.isFailure) "invalid" else
                            "reject_${WatchDictionaryWire.rejectionReason(clear)}",
                        payload.size,
                    )
                } else if (!queueAsyncPage(dictionaryReply)) {
                    report(
                        "dictionary_packet",
                        if (dictionaryReply.type == WatchDictionaryWire.DATA) "ignored_data" else
                            "ignored_type_${dictionaryReply.type}",
                        payload.size,
                    )
                }
                return@repeat
            }
            if (authenticated &&
                replyService == WatchTemperatureProtocol.SERVICE &&
                replyCommand == WatchTemperatureProtocol.COMMAND &&
                !(service == WatchTemperatureProtocol.SERVICE && command == WatchTemperatureProtocol.COMMAND)
            ) {
                runCatching {
                    val fields = clear(WatchFields.parse(payload))
                    WatchTemperatureProtocol.parseStudy(fields)?.let { state ->
                        report(
                            "temperature_study",
                            if (state.active) "active" else "inactive",
                            state.detail,
                        )
                    }
                }
                return@repeat
            }
            if (firstByteTimeoutMs > 0 &&
                service == FILE_SERVICE &&
                replyService == FILE_SERVICE &&
                replyCommand == FILE_BLOCK
            ) {
                val rejection = clear(WatchFields.parse(payload))
                if (rejection.has(127) && rejection.resultCode() != 100000) {
                    throw WatchSessionRestartRequiredException(
                        "手表文件会话已到期（返回码 ${rejection.resultCode()}）",
                    )
                }
            }
            if (replyService == 1 && replyCommand == 0x10) {
                pendingPhoneInfo = WatchFields.parse(payload)
                if (authenticated && connectedStatusSent && !phoneInfoSent) {
                    runCatching {
                        val plain = clearBytes(pendingPhoneInfo!!)
                        val tags = WatchWire.records(plain).map { it.tag }
                        if (127 !in tags && tags.isNotEmpty()) {
                            write(1, 0x10, buildPhoneInfoReply(tags))
                            phoneInfoSent = true
                            report("phone_info", "sent", 1)
                        }
                    }
                }
                return@repeat
            }
            if (authenticated &&
                replyService == WatchCallProtocol.NOTIFICATION_SERVICE &&
                replyCommand == WatchCallProtocol.NOTIFICATION_CONSTRAINTS &&
                !(service == WatchCallProtocol.NOTIFICATION_SERVICE &&
                    command == WatchCallProtocol.NOTIFICATION_CONSTRAINTS)
            ) {
                runCatching {
                    val clearRaw = runCatching { clearBytes(WatchFields.parse(payload)) }.getOrDefault(payload)
                    callConstraints = WatchCallProtocol.parseConstraints(clearRaw)
                }
                return@repeat
            }
            if (replyService == (service and 0xff) &&
                replyCommand == (command and 0xff)
            ) {
                return payload
            }
        }
        throw WatchProtocolException("设备未返回预期指令 $command")
    }

    private fun buildPhoneInfoReply(tags: List<Int>): WatchFields {
        val fields = WatchFields()
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        val offsetSec = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        val tzHour = offsetSec / 3600
        val tzMin = kotlin.math.abs((offsetSec % 3600) / 60)
        val tzHourByte = if (tzHour < 0) (0x80 or kotlin.math.abs(tzHour)) else tzHour
        for (tag in tags) {
            when (tag) {
                1 -> fields.put(1, android.os.Build.BOARD.toByteArray(Charsets.UTF_8))
                2 -> fields.put(2, android.os.Build.BRAND.toByteArray(Charsets.UTF_8))
                3 -> fields.put(3, android.os.Build.DEVICE.toByteArray(Charsets.UTF_8))
                4 -> fields.put(4, android.os.Build.MODEL.toByteArray(Charsets.UTF_8))
                5 -> fields.put(5, android.os.Build.HARDWARE.toByteArray(Charsets.UTF_8))
                6 -> fields.put(6, android.os.Build.PRODUCT.toByteArray(Charsets.UTF_8))
                7 -> fields.put(7, android.os.Build.MANUFACTURER.toByteArray(Charsets.UTF_8))
                8 -> fields.put(8, android.os.Build.VERSION.RELEASE.toByteArray(Charsets.UTF_8))
                9 -> fields.number(9, android.os.Build.VERSION.SDK_INT)
                10 -> fields.put(10, "16.0.10.300".toByteArray(Charsets.UTF_8))
                11 -> fields.integer(11, nowSec)
                12 -> fields.put(12, byteArrayOf(tzHourByte.toByte(), tzMin.toByte()))
                13 -> fields.number(13, 2)
                14 -> fields.number(14, 1)
                16 -> fields.number(16, 0)
                17 -> fields.integer(17, appVersion.takeIf { it > 0 } ?: 1)
                18 -> fields.put(18, "CN".toByteArray(Charsets.UTF_8))
                19 -> fields.number(19, 0)
                20 -> fields.number(20, 0)
                21 -> fields.put(21, ByteArray(0))
                22 -> fields.number(22, 0)
            }
        }
        return fields
    }

    private fun encrypted(fields: WatchFields): WatchFields {
        return encryptedBytes(fields.encode())
    }

    private fun encryptedBytes(plain: ByteArray): WatchFields {
        val key = sessionKey ?: throw WatchProtocolException("会话尚未认证")
        val iv = ivGenerator.next()
        val ciphertext = WatchCrypto.aes(
            encrypt = true,
            gcm = useGcm,
            key = key,
            iv = iv,
            additionalData = null,
            input = plain,
        )
        return WatchFields()
            .number(124, 1)
            .put(125, iv)
            .put(126, ciphertext)
    }

    private fun clear(result: WatchFields): WatchFields {
        return WatchFields.parse(clearBytes(result))
    }

    private fun clearBytes(result: WatchFields): ByteArray {
        if (result.unsigned(124, 0) != 1) return result.encode()
        val key = sessionKey ?: throw WatchProtocolException("会话尚未认证")
        return WatchCrypto.aes(
            encrypt = false,
            gcm = useGcm,
            key = key,
            iv = result.requireBytes(125),
            additionalData = null,
            input = result.requireBytes(126),
        )
    }

    private fun pullRawDaytimeHrv(history: WatchHealthHistory): List<WatchDictionarySample> {
        val file = downloadHealthFile(
            name = "sequence_data",
            fileType = FILE_SEQUENCE_DATA,
            history = history,
            stream = WatchHealthStream.RRI,
            dictionaryClass = WatchRriHrvParser.DICTIONARY_CLASS,
            label = "原始心搏间期",
        ) ?: return emptyList()
        return traced(stage = WatchSyncStage.FILE_BLOCK, phase = WatchSyncPhase.PARSE) {
            WatchRriHrvParser.parse(file)
        }.also {
            progress("日间 HRV 解析完成：${it.size} 条 RMSSD")
        }
    }

    private fun request(command: Int, data: WatchFields, stage: String): WatchFields =
        requestService(1, command, data, stage)

    private fun requestService(
        service: Int,
        command: Int,
        data: WatchFields,
        stage: String,
        firstByteTimeoutMs: Int = 0,
    ): WatchFields {
        val reply = exchange(service, command, encrypted(data), stage, firstByteTimeoutMs)
        return traced(stage = fileStage(service, command), phase = WatchSyncPhase.DECODE) { clear(reply) }
    }

    private fun fileStage(service: Int, command: Int): WatchSyncStage? =
        if (service != FILE_SERVICE) null else when (command) {
            FILE_INIT -> WatchSyncStage.FILE_INIT
            FILE_INFO -> WatchSyncStage.FILE_INFO
            FILE_BLOCK, FILE_BLOCK_RESPONSE -> WatchSyncStage.FILE_BLOCK
            FILE_COMPLETE -> WatchSyncStage.FILE_COMPLETE
            else -> null
        }

    companion object {
        private const val FILE_SERVICE = 0x2c
        private const val FILE_INIT = 0x01
        private const val FILE_INFO = 0x03
        private const val FILE_BLOCK = 0x04
        private const val FILE_BLOCK_RESPONSE = 0x05
        private const val FILE_COMPLETE = 0x06
        private const val FILE_STRESS = 0x10
        private const val FILE_SEQUENCE_DATA = 0x16
        private const val MAX_HEALTH_FILE_BYTES = 4 * 1024 * 1024
        private const val PULSE_BLOCK_REQUEST_BYTES = 1_952
        private const val PULSE_BLOCK_RESPONSE_TIMEOUT_MS = 3_500
        private const val PULSE_INIT_TIMEOUT_MS = 8_000
        private const val DICTIONARY_REPLY_TIMEOUT_MS = 6_000
        private const val DICTIONARY_DATA_AFTER_ACK_TIMEOUT_MS = 3_000
        private const val MAX_PULSE_BLOCK_TIMEOUTS = 1
        private const val MAX_INITIAL_PULSE_CHUNK_SECONDS = 6 * 3_600
        private const val LIVE_SERVICE = 0x37
        private const val LIVE_COMMAND = 0x02
        private const val LIVE_EVENT_ID = 800100013
        private const val LIVE_SOURCE = "hw.unitedevice.smartedge"
        private const val LIVE_TARGET = "hw.watch.message.smartedge"
        private const val NEW_WIFI_CAPABILITY_BIT = 241
        private const val MAX_WORKOUT_DETAIL_DURATION_MS = 12_000L
        private const val MAX_WORKOUT_GPS_DURATION_MS = 7_000L
        private const val MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES = 16_384
        private val EMPTY_PULSE_RESULTS = setOf(144001, 207)

        fun commandsQuery(service: Int, vararg commands: Int): WatchFields =
            WatchFields().put(
                0x81,
                WatchFields()
                    .number(2, service)
                    .put(3, commands.map { it.toByte() }.toByteArray())
                    .encode(),
            )

        fun commandFlags(
            response: WatchFields,
            serviceId: Int,
            count: Int,
            label: String = "指令能力",
        ): BooleanArray = commandFlagsOrNull(response, serviceId, count, label)
            ?: throw WatchProtocolException("设备未返回${label}标志")

        private fun commandFlagsOrNull(
            response: WatchFields,
            serviceId: Int,
            count: Int,
            label: String,
        ): BooleanArray? {
            if (response.has(127) && response.resultCode() != 100000) {
                throw WatchProtocolException(
                    "设备未确认${label}（返回码 ${response.resultCode()}）",
                )
            }
            val serviceBytes = response.bytesOrEmpty(0x81)
            if (serviceBytes.isEmpty()) {
                if (response.has(127) && response.resultCode() == 100000) return null
                throw WatchProtocolException("设备未返回${label}标志")
            }
            val service = WatchFields.parse(serviceBytes)
            val flags = service.requireBytes(4)
            if (service.unsigned(2, 0) != serviceId || flags.size != count) {
                throw WatchProtocolException("设备能力格式不匹配")
            }
            return BooleanArray(count) { index ->
                when (flags[index].toInt() and 0xff) {
                    0 -> false
                    1 -> true
                    else -> throw WatchProtocolException("设备能力标志异常")
                }
            }
        }

        fun parseBattery(result: WatchFields): WatchBattery {
            if (result.has(127) && result.resultCode() != 100000) {
                throw WatchProtocolException("设备未确认电量读取（返回码 ${result.resultCode()}）")
            }
            val level = result.unsigned(1, -1)
            if (level !in 0..100) throw WatchProtocolException("设备未返回有效电量")
            val status = result.bytesOrEmpty(3)
            return WatchBattery(
                percent = level,
                charging = status.isNotEmpty() && (status[0].toInt() and 0xff) == 1,
            )
        }
    }
}
