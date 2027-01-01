package xyz.orachen.health.panel

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import java.util.UUID
import java.io.IOException
import xyz.orachen.health.panel.watch.WatchAuthenticationException
import xyz.orachen.health.panel.watch.WatchProtocolConstants
import xyz.orachen.health.panel.watch.WatchProtocolException

internal data class WatchConnectResult(
    val message: String,
    val success: Boolean,
    val retryable: Boolean = false,
    val requiresRebind: Boolean = false,
    val partial: Boolean = false,
)

/** Foreground connection and optional standard-service diagnostics for a system-bonded device. */
internal class WatchConnectionCheck(private val context: Context) {
    private companion object {
        fun standard(id: String): UUID = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
        val batteryService = standard("180f")
        val batteryLevel = standard("2a19")
        val serialPort = standard("1101")
        val huaweiSdp = WatchProtocolConstants.HUAWEI_RFCOMM_UUID
        val healthServices = mapOf(
            standard("180d") to "心率",
            standard("1822") to "血氧",
            standard("1809") to "体温",
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val app = context.applicationContext
    private var gatt: BluetoothGatt? = null
    @Volatile private var activeTransport: WatchTransport? = null
    private var receiver: BroadcastReceiver? = null
    private var immediateTimeout: Runnable? = null
    private var deliver: ((WatchConnectResult) -> Unit)? = null
    private var summary: String? = null
    private var leConnected = false
    private var ownsGate = false

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Suppress("DEPRECATION") // Handler-based overload supports the panel's Android 12 minimum.
    fun start(device: BluetoothDevice, result: (String) -> Unit) {
        cancel()
        deliver = { outcome -> result(outcome.message) }
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
                if (gatt !== connection) return
                try {
                    when {
                        status != BluetoothGatt.GATT_SUCCESS -> finish("蓝牙连接检查未完成（状态 $status）。")
                        newState == BluetoothProfile.STATE_DISCONNECTED -> finish("设备已断开蓝牙连接。")
                        newState == BluetoothProfile.STATE_CONNECTED -> {
                            leConnected = true
                            if (!connection.discoverServices()) finish("低功耗蓝牙已连接，无法启动服务检查。")
                        }
                    }
                } catch (_: SecurityException) {
                    finish("附近设备权限不可用。")
                }
            }

            override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
                if (gatt !== connection) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish("蓝牙已连接，服务检查失败（状态 $status）。")
                    return
                }
                val available = healthServices.filterKeys { connection.getService(it) != null }.values
                val services = if (available.isEmpty()) "未发现标准心率、血氧或体温服务。"
                    else "发现标准服务：${available.joinToString("、")}。"
                val details = "蓝牙已连接。$services\n此检查不读取健康历史。"
                summary = details
                try {
                    val level = connection.getService(batteryService)?.getCharacteristic(batteryLevel)
                    if (level == null || level.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0 ||
                        !connection.readCharacteristic(level)) finish("$details\n没有可读取的标准电量。")
                } catch (_: SecurityException) {
                    finish("$details\n附近设备权限不可用。")
                }
            }

            override fun onCharacteristicRead(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                              value: ByteArray, status: Int) {
                onBattery(connection, characteristic, value, status)
            }

            @Deprecated("Only used as a callback for Android 12")
            override fun onCharacteristicRead(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                              status: Int) {
                if (Build.VERSION.SDK_INT < 33) onBattery(connection, characteristic, characteristic.value, status)
            }
        }
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                finish("设备已不在系统配对列表中。")
                return
            }
            gatt = device.connectGatt(context.applicationContext, false, callback,
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, main)
            if (gatt == null) finish("无法启动蓝牙连接检查。")
            else scheduleTimeout(12_000) {
                when {
                    summary != null -> finish("$summary\n读取电量超时。")
                    leConnected -> finish("低功耗蓝牙已连接，但服务发现超时。")
                    else -> checkClassic(device)
                }
            }
        } catch (_: SecurityException) {
            finish("附近设备权限不可用。")
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Suppress("DEPRECATION")
    private fun checkClassic(device: BluetoothDevice) {
        closeGatt()
        val prefix = "低功耗蓝牙连接超时，未开始服务发现。"
        try {
            if (device.type == BluetoothDevice.DEVICE_TYPE_LE) {
                finish(prefix)
                return
            }
            val watcher = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (receiver !== this || intent.action != BluetoothDevice.ACTION_UUID) return
                    val found = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (found != device) return
                    // Read the system cache: never accept a service list from the broadcast extras.
                    finish(classicStatus(device))
                }
            }
            val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(watcher, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(watcher, filter)
            }
            receiver = watcher
            val started = if (Build.VERSION.SDK_INT >= 37) device.fetchUuids(BluetoothDevice.TRANSPORT_BREDR)
                else device.fetchUuidsWithSdp()
            if (started) scheduleTimeout(6_000) { finish(classicStatus(device)) }
            else finish(classicStatus(device))
        } catch (_: SecurityException) {
            finish("$prefix\n附近设备权限不可用。")
        }
    }

    private fun classicStatus(device: BluetoothDevice): String {
        val cached = try { device.uuids.orEmpty() } catch (_: SecurityException) { emptyArray() }
        val uuids = cached.map { it.uuid }
        return when {
            uuids.contains(huaweiSdp) ->
                "经典蓝牙 SDP 已发现 ${uuids.size} 个服务，含华为经典通道。低功耗 GATT 未连接。"
            uuids.contains(serialPort) ->
                "经典蓝牙 SDP 已发现 ${uuids.size} 个服务，含串口服务。低功耗 GATT 未连接。"
            uuids.isNotEmpty() -> "经典蓝牙 SDP 已发现 ${uuids.size} 个服务。低功耗 GATT 未连接。"
            else -> "经典蓝牙未返回服务标识。"
        }
    }

    private fun scheduleTimeout(millis: Long, action: () -> Unit) {
        immediateTimeout?.let(main::removeCallbacks)
        immediateTimeout = Runnable { action() }.also { main.postDelayed(it, millis) }
    }

    private fun onBattery(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                          value: ByteArray?, status: Int) {
        if (gatt !== connection || characteristic.uuid != batteryLevel) return
        val percent = value?.singleOrNull()?.let { it.toInt() and 255 }?.takeIf {
            status == BluetoothGatt.GATT_SUCCESS && it in 0..100
        }
        finish("$summary\n" + (percent?.let { "设备电量：$it%。" } ?: "未读取到有效电量。"))
    }

    private fun finish(
        message: String,
        success: Boolean = false,
        retryable: Boolean = false,
        requiresRebind: Boolean = false,
        partial: Boolean = false,
    ) {
        val result = deliver
        if (ownsGate && !success && !partial && !retryable) {
            WatchDevicePreferences.recordHealthSync(app, message, success = false)
            WatchDeviceSpacePublisher.publishDisconnected(app)
        }
        cancel()
        result?.invoke(WatchConnectResult(message, success, retryable, requiresRebind, partial))
    }

    fun cancel() {
        immediateTimeout?.let(main::removeCallbacks)
        immediateTimeout = null
        receiver?.let(app::unregisterReceiver)
        receiver = null
        deliver = null
        summary = null
        leConnected = false
        closeGatt()
        val link = activeTransport
        activeTransport = null
        runCatching { link?.close() }
        if (ownsGate) {
            ownsGate = false
            WatchSyncGate.release()
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startSync(
        device: BluetoothDevice,
        knownName: String,
        operation: WatchSyncOperation,
        createNewBinding: Boolean = false,
        progress: (String) -> Unit = {},
        result: (WatchConnectResult) -> Unit,
    ) {
        cancel()
        if (!WatchSyncGate.tryAcquire()) {
            result(
                WatchConnectResult(
                    message = "另一个设备同步任务正在进行，请稍后重试。",
                    success = false,
                    retryable = true,
                ),
            )
            return
        }
        ownsGate = true
        deliver = result
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            finish("设备已不在系统配对列表中。")
            return
        }
        val link = try {
            createWatchTransport(app, device, operation)
        } catch (_: SecurityException) {
            finish("附近设备权限不可用。")
            return
        }
        activeTransport = link
        val sessionTimeoutMs = if (createNewBinding) 90_000L else 45_000L
        val onSessionTimeout = {
            val message = "设备连接等待超时。请保持手机亮屏，并确认设备靠近手机后重试。"
            runCatching { link.abort(WatchTransportException("session_timeout", message)) }
            finish(message)
        }
        scheduleTimeout(link.connectTimeoutMs) { finish("${link.kind.label}连接超时。") }
        Thread({
            var connected = false
            val connectionStartedMonotonicMs = SystemClock.elapsedRealtime()
            try {
                link.connect()
                connected = true
                main.post {
                    if (activeTransport === link) {
                        scheduleTimeout(sessionTimeoutMs, onSessionTimeout)
                        progress("${link.kind.label}已连接，正在完成本应用与设备的认证")
                    }
                }
                val outcome = WatchSyncRunner.run(
                    app,
                    device.address,
                    link,
                    manualRefresh = true,
                    operation = operation,
                    progress = { stage ->
                        android.util.Log.d("WatchSync", stage)
                        main.post {
                            if (activeTransport === link) {
                                scheduleTimeout(sessionTimeoutMs, onSessionTimeout)
                                progress(stage)
                            }
                        }
                    },
                    onHealthBoundary = { session ->
                        if (WatchReminderQueue.hasSendWork()) {
                            val name = device.name ?: knownName
                            try {
                                var dispatch = WatchReminderQueue.deliver(session, name)
                                WatchReminderQueue.openActionWait(
                                    session,
                                    name,
                                    onDispatch = { dispatch = it },
                                    onHeartbeat = {
                                        main.post {
                                            if (activeTransport === link) {
                                                scheduleTimeout(sessionTimeoutMs, onSessionTimeout)
                                            }
                                        }
                                    },
                                )
                                WatchDevicePreferences.recordInteraction(app, dispatch.status.code)
                            } catch (_: WatchProtocolException) {
                                WatchDevicePreferences.recordInteraction(app, "failed")
                            }
                        }
                    },
                    allowNewBinding = true,
                    createNewBinding = createNewBinding,
                    connectionStartedMonotonicMs = connectionStartedMonotonicMs,
                )
                if (activeTransport !== link) return@Thread
                val deviceName = device.name ?: knownName
                WatchDevicePreferences.remember(app, device.address, deviceName)
                if (outcome.healthResult.stored) {
                    WatchAutoSyncService.recordHealthSyncStored(device.address)
                }
                if (WatchBatteryAlertPreferences.read(app).watchesNeedSampling) {
                    WatchBatteryAlertEngine.onWatchSample(
                        app,
                        device.address,
                        outcome.batteryPercent,
                        outcome.batteryCharging,
                    )
                }
                val displayMessage = if (outcome.healthResult.stored) {
                    outcome.message
                } else {
                    outcome.failureMessage
                }
                WatchDevicePreferences.recordHealthSync(
                    app,
                    outcome.healthMessage,
                    result = outcome.healthResult,
                )
                WatchDevicePreferences.recordConnection(app, success = true, battery = outcome.batteryPercent)
                val savedDevice = SavedWatchDevice(
                    device.address,
                    deviceName,
                )
                WatchDeviceSpacePublisher.publishConnected(
                    app,
                    savedDevice,
                    outcome.batteryPercent,
                    outcome.batteryCharging,
                )
                HuaweiHealthDeviceImageResolver.refreshAsync(app, savedDevice)
                main.post {
                    if (activeTransport === link) {
                        finish(
                            displayMessage,
                            success = outcome.healthResult == WatchHealthSyncResult.COMPLETED,
                            partial = outcome.healthResult == WatchHealthSyncResult.PARTIAL,
                        )
                    }
                }
            } catch (error: WatchAuthenticationException) {
                main.post {
                    if (activeTransport === link) {
                        finish(
                            error.message ?: "设备拒绝了本应用保存的旧绑定。",
                            success = false,
                            requiresRebind = true,
                        )
                    }
                }
            } catch (error: WatchProtocolException) {
                main.post {
                    if (activeTransport === link) {
                        finish(
                            error.message ?: "本应用的设备连接检查失败。",
                            success = false,
                        )
                    }
                }
            } catch (error: IOException) {
                val message = when {
                    error is WatchTransportException -> error.message.orEmpty()
                    connected -> "同步期间蓝牙连接中断，请确认穿戴设备靠近手机后重试。"
                    else -> "无法打开经典蓝牙 RFCOMM 通道。请确认设备在附近，且支持经典蓝牙互联。"
                }
                main.post {
                    if (activeTransport === link) {
                        finish(message, success = false)
                    }
                }
            } catch (_: SecurityException) {
                main.post {
                    if (activeTransport === link) {
                        finish("附近设备权限不可用。", success = false)
                    }
                }
            } catch (_: Exception) {
                main.post {
                    if (activeTransport === link) {
                        finish(
                            "本应用的设备连接初始化失败，请确认系统存储和蓝牙状态正常。",
                            success = false,
                        )
                    }
                }
            }
        }, "HP-watch-connect").apply {
            isDaemon = true
            start()
        }
    }

    private fun closeGatt() {
        val connection = gatt
        gatt = null
        try {
            connection?.close()
        } catch (_: SecurityException) {
            // Permission may have been revoked while the activity was open.
        }
    }
}
