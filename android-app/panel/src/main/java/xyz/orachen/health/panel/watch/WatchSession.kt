package xyz.orachen.health.panel.watch

import java.io.DataInputStream
import java.io.InputStream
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
            142 to "路由表",
            84 to "实况窗基础能力",
            219 to "实况窗扩展能力",
            94 to "静默通知（旧）",
            120 to "静默通知",
            136 to "睡眠状态",
            143 to "真睡眠字典",
            199 to "睡眠卧床时间",
            235 to "日间 HRV",
            29 to "腕温",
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
 * One foreground authentication and inspection session over the Huawei RFCOMM channel.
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
) : WatchExchange, WatchReminderTransport {
    private val input = DataInputStream(input)
    private var fragmentSize = 244
    private var deviceType = 0
    private var useGcm = false
    private var sessionKey: ByteArray? = null
    private var authenticationProtocol = WatchAuthenticationProtocol.HICHAIN
    private var ivGenerator = WatchIvGenerator(0, 0L, random)
    private var authenticated = false
    private var pendingPhoneInfo: WatchFields? = null
    private var inspectedHealthCapabilities: WatchHealthCapabilities.Report? = null
    private var extendedCapabilities: WatchCapabilities? = null
    private val serviceSupportCache = HashMap<Int, WatchWifiSupport>()
    private var healthBoundary: (() -> Unit)? = null
    private var fileExchangeDepth = 0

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
            callback()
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
        progress("本应用已完成设备认证（${authenticationProtocol.label}）")

        val capabilityReply = request(
            0x37,
            WatchFields().put(1),
            "查询设备扩展能力",
        )
        val capabilities = WatchCapabilities(capabilityReply.requireBytes(1))
        extendedCapabilities = capabilities
        var healthCapabilities: WatchHealthCapabilities.Report? = null
        try {
            healthCapabilities = WatchHealthCapabilities.parse(
                request(
                    3,
                    WatchHealthCapabilities.query(),
                    "查询健康服务能力",
                ),
            )
            if (healthCapabilities == null) {
                progress("设备未确认健康服务能力，继续读取电量")
            } else {
                inspectedHealthCapabilities = healthCapabilities
            }
        } catch (_: WatchProtocolException) {
            progress("健康服务能力查询未确认，继续读取电量")
        }
        val batteryReply = clear(
            call(
                8,
                encrypted(WatchFields().put(1)),
                "读取设备电量",
            ),
        )
        val battery = parseBattery(batteryReply)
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
        history: WatchHealthHistory = WatchHealthHistory(System.currentTimeMillis()),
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
        val capabilities = inspectedHealthCapabilities
        val samples = ArrayList<WatchFitnessSample>()
        val sleep = ArrayList<WatchSleepSegment>()
        val supportsSteps = capabilities == null ||
            (capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_COUNT) &&
                capabilities.supports(WatchFitnessProtocol.SERVICE, WatchFitnessProtocol.STEP_DATA))
        if (supportsSteps) {
            val window = fitnessPageWindow(
                history,
                WatchHealthStream.ACTIVITY,
                WatchFitnessProtocol.STEP_COUNT,
                14,
                "读取步数、心率与血氧页数",
            )
            val pageIndexes = WatchFitnessProtocol.latestPageIndexes(window.count, 14)
            for ((offset, page) in pageIndexes.withIndex()) {
                progress("同步步数、心率与血氧 ${offset + 1}/${pageIndexes.size}")
                samples += WatchFitnessProtocol.stepPage(
                    readFitnessPage(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.STEP_DATA,
                        pageRequest(page),
                        "同步步数分页 ${page + 1}",
                    ),
                )
            }
            history.confirmPageWindow(
                WatchHealthStream.ACTIVITY, window.end, window.count > 14,
                samples.minOfOrNull { it.startMs },
            )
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
                sleep += WatchFitnessProtocol.sleepPage(
                    readFitnessPage(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.SLEEP_DATA,
                        pageRequest(page),
                        "同步睡眠分页 ${page + 1}",
                    ),
                )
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
                WatchFitnessProtocol.totals(
                    requestService(
                        WatchFitnessProtocol.SERVICE,
                        WatchFitnessProtocol.TOTALS,
                        WatchFields().put(1),
                        "读取当日活动汇总",
                    ),
                )
            } catch (_: WatchProtocolException) {
                progress("当日活动汇总未确认，已保留分页数据")
                null
            }
        }
        val workouts = if (capabilities?.supports(WatchWorkoutProtocol.SERVICE, 0x01) == true) {
            try {
                pullWorkoutSummaries(history)
            } catch (error: WatchProtocolException) {
                progress("运动记录未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明运动记录命令，已跳过")
            emptyList()
        }
        val stress = if (capabilities?.supports(0x20, 0x09) == true) {
            try {
                pullStressFile(history).also { history.confirm(WatchHealthStream.STRESS) }
            } catch (error: WatchProtocolException) {
                progress("自动压力文件未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明自动压力文件命令，已跳过")
            emptyList()
        }
        val trueSleep = if (
            capabilities?.supports(WatchFitnessProtocol.SERVICE, 0x16) == true
        ) {
            try {
                pullTrueSleepFile(history).also { history.confirm(WatchHealthStream.TRUE_SLEEP) }
            } catch (error: WatchProtocolException) {
                progress("真睡眠文件未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明真睡眠文件命令，已保留基础睡眠")
            emptyList()
        }
        val rawDaytimeHrv = if (
            extendedCapabilities?.supports(WatchDictionaryMetric.HRV.capabilityBit) == true
        ) {
            try {
                pullRawDaytimeHrv(history).also { history.confirm(WatchHealthStream.RRI) }
            } catch (error: WatchProtocolException) {
                progress(
                    "日间 HRV 原始心搏间期未完成：${error.message ?: "格式无法识别"}",
                )
                emptyList()
            }
        } else {
            progress("设备未声明原始日间 HRV 文件命令，已跳过")
            emptyList()
        }
        val dictionary = if (
            capabilities?.supports(WatchDictionaryWire.SERVICE, WatchDictionaryWire.COMMAND) == true
        ) {
            val supported = ArrayList<WatchDictionaryMetric>()
            if (
                rawDaytimeHrv.isEmpty() &&
                extendedCapabilities?.supports(WatchDictionaryMetric.HRV.capabilityBit) == true &&
                history.scheduled(WatchHealthStream.HRV_RECHECK, 2 * 3_600_000L)
            ) {
                supported += WatchDictionaryMetric.HRV
            }
            if (extendedCapabilities?.supports(WatchDictionaryMetric.WRIST_TEMPERATURE.capabilityBit) == true) {
                if (history.scheduled(WatchHealthStream.SKIN_RECHECK, 86_400_000L)) {
                    supported += WatchDictionaryMetric.WRIST_TEMPERATURE
                }
                if (history.scheduled(WatchHealthStream.BODY_RECHECK, 86_400_000L)) {
                    supported += WatchDictionaryMetric.BODY_TEMPERATURE
                }
            }
            try {
                pullDictionaryData(supported, history)
            } catch (error: WatchProtocolException) {
                progress("体征字典未完成：${error.message ?: "设备未返回有效数据"}")
                emptyList()
            }
        } else {
            progress("设备未声明体征字典命令，已跳过 HRV 与腕温")
            emptyList()
        }
        val combinedDictionary = LinkedHashMap<String, WatchDictionarySample>()
        for (sample in dictionary + rawDaytimeHrv) {
            combinedDictionary["${sample.metric}:${sample.startMs}"] = sample
        }
        val ecg = if (
            extendedCapabilities?.supports(106) == true ||
            extendedCapabilities?.supports(226) == true
        ) {
            try {
                pullEcgFile(ecgStartSeconds ?: history.startSeconds(WatchHealthStream.ECG))
                    .also { history.confirm(WatchHealthStream.ECG) }
            } catch (error: WatchProtocolException) {
                progress("自动心电图文件未完成：${error.message ?: "格式无法识别"}")
                emptyList()
            }
        } else {
            progress("设备未声明自动心电图文件能力，已跳过")
            emptyList()
        }
        val pulseArrhythmia = pullPulseArrhythmiaSafely(pulseArrhythmiaHint)
        return WatchFitnessData(
            samples = samples,
            sleepSegments = sleep,
            dailyTotals = totals,
            trueSleepNights = trueSleep,
            stressSamples = stress,
            dictionarySamples = combinedDictionary.values.toList(),
            workouts = workouts,
            ecgRecords = ecg,
            pulseArrhythmiaRecords = pulseArrhythmia.records,
            pulseArrhythmiaCapability = pulseArrhythmia.capability,
            pulseArrhythmiaProgress = pulseArrhythmia.progress,
            historyCheckpoints = history.checkpoints(),
            workoutBacklog = history.workoutUpdates(),
        )
    }

    private fun pullPulseArrhythmiaSafely(
        hint: WatchPulseArrhythmiaSyncHint?,
    ): WatchPulseArrhythmiaPull {
        if (hint == null || hint.mode == WatchPulseArrhythmiaSyncHint.DEFERRED) {
            return WatchPulseArrhythmiaPull(emptyList(), null)
        }
        return try {
            runFileExchange { pullPulseArrhythmiaFile(hint) }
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
        writePacket(service, command, encrypted(data))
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

    fun supportsLiveWindow(): Boolean =
        extendedCapabilities?.supports(84) == true

    fun supportsSilentNotifications(): Boolean =
        extendedCapabilities?.let { it.supports(94) || it.supports(120) } == true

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

    fun enableNotifications(): Boolean {
        if (!authenticated) throw WatchProtocolException("会话尚未认证")
        // Compatible devices advertise service 2 only after the generic device-command
        // capability query has completed. Querying service 2 directly returns result 127.
        val deviceReply = requestService(
            1,
            3,
            commandsQuery(1, 8, 0x35, 0x2f),
            "查询设备连接服务",
        )
        val deviceFlags = commandFlagsOrNull(deviceReply, 1, 3, "设备指令能力")
        if (deviceFlags?.getOrNull(1) == true) {
            write(1, 0x35, WatchFields().number(1, 1))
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
            if (!flags[0]) return false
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
                write(2, 2, WatchFields().put(1))
            }
            progress("设备通知通道已启用")
        }
        return true
    }

    private fun pullWorkoutSummaries(history: WatchHealthHistory): List<WatchWorkoutSummary> {
        var end = history.endSeconds
        var start = history.startSeconds(WatchHealthStream.WORKOUT)
        val checkpoint = history.checkedThroughMs(WatchHealthStream.WORKOUT)?.div(1000)?.toInt()
        fun listing(): List<WatchWorkoutProtocol.WorkoutId> = WatchWorkoutProtocol.count(
            requestService(
                WatchWorkoutProtocol.SERVICE,
                WatchWorkoutProtocol.COUNT,
                WatchWorkoutProtocol.countRequest(start, end),
                "读取运动记录列表",
            ),
        )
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
                val summary = WatchWorkoutProtocol.totals(
                    requestService(
                        WatchWorkoutProtocol.SERVICE,
                        WatchWorkoutProtocol.TOTALS,
                        WatchWorkoutProtocol.totalsRequest(workout.number),
                        "读取运动摘要 ${workout.number}",
                    ),
                    workout.number,
                )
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
                    nextPage = if (workoutWindow in history.savedWorkoutHeart) pages
                        else previous?.takeIf { it.pageCount == pages }?.nextPage ?: 0,
                    needsGps = (workout.hasTrajectory || previous?.needsGps == true) &&
                        workoutWindow !in history.savedGps,
                    retryAtMs = previous?.retryAtMs ?: 0,
                    failures = previous?.failures ?: 0,
                )
                var nextPage = task.nextPage
                var attemptedHeart = false
                val detailed = if (
                    nextPage < pages && task.retryAtMs <= history.nowMs &&
                    detailSamples < MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES &&
                    System.nanoTime() < detailDeadlineNanos
                ) {
                    val heartRates = java.util.TreeMap<Long, Int>()
                    for (page in nextPage until pages) {
                        try {
                            if (
                                detailSamples + heartRates.size >=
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
                            val samples = WatchWorkoutProtocol.heartRatePage(
                                requestService(
                                    WatchWorkoutProtocol.SERVICE,
                                    WatchWorkoutProtocol.DATA,
                                    WatchWorkoutProtocol.dataRequest(workout.number, page),
                                    "读取运动心率明细 ${workout.number}/$page",
                                ),
                                workout.number,
                                page,
                                summary,
                            )
                            if (detailSamples + heartRates.size + samples.size > MAX_TOTAL_WORKOUT_HEART_RATE_SAMPLES) break
                            for (sample in samples) {
                                val previous = heartRates.putIfAbsent(
                                    sample.startMs,
                                    sample.bpm,
                                )
                                if (previous != null && previous != sample.bpm) {
                                    throw WatchProtocolException("运动心率重复时间值冲突")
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
                    detailSamples += accepted.size
                    if (accepted.isNotEmpty()) workoutsWithHeartRate++
                    summary.copy(heartRates = accepted, heartRatesComplete = nextPage == pages)
                } else {
                    summary
                }
                result += detailed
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
                val file = downloadWorkoutGpsFile(id.number, "运动 GPS 轨迹")
                if (file == null) continue
                val route = WatchWorkoutGps.parse(file, summary)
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

    private fun pullDictionaryData(
        metrics: List<WatchDictionaryMetric>,
        history: WatchHealthHistory,
    ): List<WatchDictionarySample> {
        if (metrics.isEmpty()) return emptyList()
        var sequence = 1
        progress("握手设备体征字典")
        writePacket(
            WatchDictionaryWire.SERVICE,
            WatchDictionaryWire.COMMAND,
            encrypted(WatchDictionaryWire.ping(sequence)),
        )
        var available = false
        for (attempt in 0 until 8) {
            val reply = readDictionaryReply() ?: continue
            if (reply.sequence == sequence &&
                reply.type == WatchDictionaryWire.ACK &&
                reply.code == WatchDictionaryWire.AVAILABLE
            ) {
                available = true
                break
            }
        }
        if (!available) {
            progress("设备没有确认本应用能否读取体征字典")
            return emptyList()
        }

        val until = history.nowMs
        val result = ArrayList<WatchDictionarySample>()
        for (metric in metrics) {
            val stream = when (metric) {
                WatchDictionaryMetric.HRV -> WatchHealthStream.HRV
                WatchDictionaryMetric.WRIST_TEMPERATURE -> WatchHealthStream.SKIN
                WatchDictionaryMetric.BODY_TEMPERATURE -> WatchHealthStream.BODY
            }
            var from = history.startMs(stream)
            var pages = 0
            while (pages < 8 && from < until) {
                dispatchHealthBoundary()
                pages++
                sequence++
                progress("同步${metric.label} ${pages}/4")
                writePacket(
                    WatchDictionaryWire.SERVICE,
                    WatchDictionaryWire.COMMAND,
                    encrypted(
                        WatchDictionaryWire.read(sequence, metric, from, until),
                    ),
                )
                val page = awaitDictionaryPage(sequence, metric, from, until)
                if (page == null) {
                    // A receipt without a data page does not advance the data cursor.
                    // On devices without this feed, avoid retrying the same empty request on every pass.
                    when (stream) {
                        WatchHealthStream.HRV -> history.confirm(WatchHealthStream.HRV_RECHECK)
                        WatchHealthStream.SKIN -> history.confirm(WatchHealthStream.SKIN_RECHECK)
                        WatchHealthStream.BODY -> history.confirm(WatchHealthStream.BODY_RECHECK)
                        else -> Unit
                    }
                    progress("${metric.label}：设备未返回新数据")
                    break
                }
                result += page.samples
                if (page.samples.isEmpty()) {
                    progress("${metric.label}：本次没有新记录")
                }
                val next = page.watermark + 1
                if (page.samples.isNotEmpty() || page.entries > 0) history.confirm(stream, page.watermark)
                if (page.entries <= 0 || next >= until) {
                    history.confirm(stream)
                    break
                }
                if (next <= from) break
                from = next
            }
        }
        return result
    }

    private fun awaitDictionaryPage(
        sequence: Int,
        metric: WatchDictionaryMetric,
        fromMs: Long,
        untilMs: Long,
    ): WatchDictionaryPage? {
        repeat(8) {
            val reply = readDictionaryReply() ?: return@repeat
            if (reply.sequence != sequence) return@repeat
            if (reply.type == WatchDictionaryWire.ACK) {
                if (reply.code !in setOf(
                        0,
                        WatchDictionaryWire.RECEIVED,
                        WatchDictionaryWire.AVAILABLE,
                    )
                ) {
                    return null
                }
                // WatchLink's validated flow treats an empty acknowledgement as "no page for
                // this metric" and advances immediately; some firmware never sends a DATA
                // packet after it.
                if (reply.payload.isEmpty()) return null
            }
            if (reply.type == WatchDictionaryWire.DATA &&
                (reply.payload.isEmpty() ||
                    WatchDictionaryParser.replyDictionary(reply.payload) != metric.dictionary)
            ) {
                return@repeat
            }
            if (reply.payload.isEmpty()) return@repeat
            val page = WatchDictionaryParser.read(
                reply.payload,
                metric,
                fromMs,
                untilMs,
            )
            writePacket(
                WatchDictionaryWire.SERVICE,
                WatchDictionaryWire.COMMAND,
                encrypted(WatchDictionaryWire.acknowledge(sequence)),
            )
            return page
        }
        return null
    }

    private fun readDictionaryReply(): WatchDictionaryReply? {
        val payload = receiveResponseBytes(
            WatchDictionaryWire.SERVICE,
            WatchDictionaryWire.COMMAND,
        )
        val clear = clear(WatchFields.parse(payload))
        if (clear.has(127) && clear.resultCode() != 100000) {
            throw WatchProtocolException("设备未接受体征字典请求（${clear.resultCode()}）")
        }
        return WatchDictionaryWire.parse(clear)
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
        return WatchStressFileParser.parse(file).also {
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
        return WatchTrueSleepParser.parse(
            file,
            supportsBedTime = extendedCapabilities?.supports(199) == true,
        ).also {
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
            allowEmptyResultCodes = setOf(144001, 207),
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
            val state = PulseRangeState(start).apply {
                // Incremental hints are only produced after a prior history pass confirmed
                // the file service. Empty 207/144001 replies then mean "no new records".
                confirmedSupport =
                    hint.mode == WatchPulseArrhythmiaSyncHint.INCREMENTAL
            }
            val recordsByStart = LinkedHashMap<Long, WatchPulseArrhythmiaRecord>()
            val failure = collectPulseTimeRange(
                fileName,
                start,
                nowSeconds,
                state,
                recordsByStart,
                0,
            )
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

    private class PulseRangeState(val originStartSeconds: Int) {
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
            )
        } catch (error: WatchProtocolException) {
            return WatchPulseFileRead.Failed(
                error.message ?: "文件初始化失败",
                deviceSupported = state.confirmedSupport,
            )
        }
        if (offer.has(127) && offer.resultCode() != 100000) {
            val code = offer.resultCode()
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
        if (WatchPulseArrhythmiaProtocol.requiresWindowSplit(fileSize)) {
            checkPulseComplete(fileId, success = false, state)?.let { return it }
            if (startSeconds >= endSeconds) {
                return WatchPulseFileRead.Failed(
                    "单条脉搏波记录超过单次传输安全上限",
                    deviceSupported = true,
                )
            }
            val middle = ((startSeconds.toLong() + endSeconds.toLong()) / 2L).toInt()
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
            WatchPulseArrhythmiaProtocol.parse(bytes)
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
                        val block = decodeFileBlock(payload)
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
        if (initial.has(127) && initial.resultCode() != 100000) {
            val resultCode = initial.resultCode()
            if (resultCode in allowEmptyResultCodes) {
                progress("设备暂无可下载的${label}文件")
                return null
            }
            throw WatchProtocolException("${label}文件初始化未确认（设备返回码 $resultCode）")
        }
        val returnedName = String(initial.requireBytes(1), Charsets.UTF_8)
        if (returnedName != name || initial.unsigned(2, -1) != fileType) {
            throw WatchProtocolException("${label}文件类型或名称不匹配")
        }
        val fileId = initial.unsigned(3, -1)
        val fileSize = initial.intValue(4, -1)
        if (fileId < 0 || fileSize < 0 || fileSize > maxBytes) {
            throw WatchProtocolException("${label}文件编号或大小无效")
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
                    throw WatchProtocolException("${label}空文件完成确认失败")
                }
            }
            progress("设备暂无可下载的${label}文件")
            return null
        }
        progress("${label}文件大小：$fileSize 字节")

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
            throw WatchProtocolException("${label}文件参数未确认")
        }
        if (info.unsigned(1, -1) != fileId) {
            throw WatchProtocolException("${label}文件编号不匹配")
        }
        val timeout = info.unsigned(2, -1)
        val maxBlock = info.intValue(4, -1)
        val encryptionFlag = info.bytesOrEmpty(5)
        if (timeout !in 1..120 ||
            maxBlock !in 1..(1024 * 1024) ||
            encryptionFlag.size != 1
        ) {
            throw WatchProtocolException("${label}文件参数无效")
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
                val block = decodeFileBlock(payload)
                val blockId = block.unsigned(1, -1)
                val blockOffset = block.intValue(2, -1)
                val data = block.bytesOrEmpty(4)
                if (blockId != fileId ||
                    blockOffset != offset ||
                    data.isEmpty() ||
                    offset + data.size > fileSize
                ) {
                    throw WatchProtocolException("${label}文件分片不连续")
                }
                data.copyInto(file, offset)
                offset += data.size
            }
        }
        if (beforeComplete != null) {
            try {
                beforeComplete(file)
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
            throw WatchProtocolException("${label}文件完成确认失败")
        }
        return file
    }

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
        val reply = requestService(
            service,
            command,
            WatchFields().put(0x81, range.encode()),
            stage,
        )
        if (reply.has(127) && reply.resultCode() != 100000) {
            throw WatchProtocolException("$stage 未确认（返回码 ${reply.resultCode()}）")
        }
        return WatchFitnessProtocol.pageCount(reply)
    }

    private data class FitnessPageWindow(val count: Int, val end: Int)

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
    ): WatchFields = WatchFields.parse(
        exchangeBytes(service, command, command, fields, stage),
    )

    private fun exchangeBytes(
        service: Int,
        requestCommand: Int,
        responseCommand: Int,
        fields: WatchFields,
        stage: String,
    ): ByteArray {
        if (fileExchangeDepth == 0) dispatchHealthBoundary()
        progress(stage)
        writePacket(service, requestCommand, fields)
        return receiveResponseBytes(service, responseCommand)
    }

    private fun writePacket(service: Int, command: Int, fields: WatchFields) {
        val packet = WatchCrypto.concat(
            byteArrayOf(
                (service and 0xff).toByte(),
                (command and 0xff).toByte(),
            ),
            fields.encode(),
        )
        WatchWire.write(output, fragmentSize, packet)
    }

    private fun receiveResponseBytes(
        service: Int,
        command: Int,
        firstByteTimeoutMs: Int = 0,
    ): ByteArray {
        repeat(128) {
            val reply = WatchWire.read(input, firstByteTimeoutMs)
            if (reply.size < 2) throw WatchProtocolException("蓝牙应答缺少服务与指令编号")
            val replyService = reply[0].toInt() and 0xff
            val replyCommand = reply[1].toInt() and 0xff
            val payload = reply.copyOfRange(2, reply.size)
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
        return WatchRriHrvParser.parse(file).also {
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
    ): WatchFields = clear(exchange(service, command, encrypted(data), stage))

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
        private const val MAX_PULSE_BLOCK_TIMEOUTS = 1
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
