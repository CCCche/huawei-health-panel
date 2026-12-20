package xyz.orachen.health.panel

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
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
)

/** A foreground, read-only check of standard services on a system-bonded device. */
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
    private var socket: BluetoothSocket? = null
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
        finish("$summary\n" + (percent?.let { "手表电量：$it%。" } ?: "未读取到有效电量。"))
    }

    private fun finish(
        message: String,
        success: Boolean = false,
        retryable: Boolean = false,
        requiresRebind: Boolean = false,
    ) {
        val result = deliver
        cancel()
        result?.invoke(WatchConnectResult(message, success, retryable, requiresRebind))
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
        val classicSocket = socket
        socket = null
        try {
            classicSocket?.close()
        } catch (_: IOException) {
            // A cancelled RFCOMM probe may already have closed its socket.
        }
        if (ownsGate) {
            ownsGate = false
            WatchSyncGate.release()
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startClassic(
        device: BluetoothDevice,
        createNewBinding: Boolean = false,
        progress: (String) -> Unit = {},
        result: (WatchConnectResult) -> Unit,
    ) {
        cancel()
        if (!WatchSyncGate.tryAcquire()) {
            result(
                WatchConnectResult(
                    message = "另一个手表同步任务正在进行，请稍后重试。",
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
        val classicSocket = try {
            device.createRfcommSocketToServiceRecord(huaweiSdp)
        } catch (_: SecurityException) {
            finish("附近设备权限不可用。")
            return
        } catch (_: IOException) {
            finish("无法创建经典蓝牙通道。")
            return
        }
        socket = classicSocket
        val sessionTimeoutMs = if (createNewBinding) 90_000L else 45_000L
        scheduleTimeout(15_000) { finish("经典蓝牙 RFCOMM 连接超时。") }
        Thread({
            var connected = false
            try {
                classicSocket.connect()
                connected = true
                main.post {
                    if (socket === classicSocket) {
                        scheduleTimeout(sessionTimeoutMs) {
                            finish("本应用与手表的连接等待超时。请确认手表已亮屏并保持靠近手机。")
                        }
                        progress("经典蓝牙已连接，正在完成本应用与手表的认证")
                    }
                }
                val outcome = WatchSyncRunner.run(
                    app,
                    device.address,
                    classicSocket.inputStream,
                    classicSocket.outputStream,
                    progress = { stage ->
                        android.util.Log.d("WatchSync", stage)
                        main.post {
                            if (socket === classicSocket) {
                        scheduleTimeout(sessionTimeoutMs) {
                                    finish("本应用与手表的连接等待超时。请确认手表已亮屏并保持靠近手机。")
                                }
                                progress(stage)
                            }
                        }
                    },
                    allowNewBinding = true,
                    createNewBinding = createNewBinding,
                )
                WatchDevicePreferences.remember(app, device.address, device.name)
                if (WatchBatteryAlertPreferences.read(app).watchesNeedSampling) {
                    WatchBatteryAlertEngine.onWatchSample(
                        app,
                        device.address,
                        outcome.batteryPercent,
                        outcome.batteryCharging,
                    )
                }
                WatchDevicePreferences.recordSync(
                    app,
                    outcome.message,
                    success = outcome.healthCompleted,
                    battery = outcome.batteryPercent,
                )
                val savedDevice = SavedWatchDevice(
                    device.address,
                    device.name ?: WatchDevicePreferences.device(app)?.name ?: "华为穿戴设备",
                )
                WatchDeviceSpacePublisher.publishConnected(
                    app,
                    savedDevice,
                    outcome.batteryPercent,
                    outcome.batteryCharging,
                )
                HuaweiHealthDeviceImageResolver.refreshAsync(app, savedDevice)
                main.post {
                    if (socket === classicSocket) {
                        finish(
                            outcome.message,
                            success = outcome.healthCompleted,
                        )
                    }
                }
            } catch (error: WatchAuthenticationException) {
                WatchDevicePreferences.recordSync(
                    app,
                    error.message ?: "手表拒绝了本应用保存的旧绑定。",
                    success = false,
                )
                WatchDeviceSpacePublisher.publishDisconnected(app)
                main.post {
                    if (socket === classicSocket) {
                        finish(
                            error.message ?: "手表拒绝了本应用保存的旧绑定。",
                            success = false,
                            requiresRebind = true,
                        )
                    }
                }
            } catch (error: WatchProtocolException) {
                WatchDevicePreferences.recordSync(
                    app,
                    error.message ?: "本应用的手表连接检查失败。",
                    success = false,
                )
                WatchDeviceSpacePublisher.publishDisconnected(app)
                main.post {
                    if (socket === classicSocket) {
                        finish(
                            error.message ?: "本应用的手表连接检查失败。",
                            success = false,
                        )
                    }
                }
            } catch (_: IOException) {
                val message = if (connected) {
                    "本应用与手表的连接已中断：手表已断开或未完成认证。"
                } else {
                    "经典蓝牙 RFCOMM 未连接：通道可能正被华为运动健康占用，或手表已断开。"
                }
                WatchDevicePreferences.recordSync(app, message, success = false)
                WatchDeviceSpacePublisher.publishDisconnected(app)
                main.post {
                    if (socket === classicSocket) {
                        finish(message, success = false)
                    }
                }
            } catch (_: SecurityException) {
                main.post {
                    if (socket === classicSocket) {
                        finish("附近设备权限不可用。", success = false)
                    }
                }
            } catch (_: Exception) {
                main.post {
                    if (socket === classicSocket) {
                        finish(
                            "本应用的手表连接初始化失败，请确认系统存储和蓝牙状态正常。",
                            success = false,
                        )
                    }
                }
            }
        }, "HP-watch-rfcomm").apply {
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
