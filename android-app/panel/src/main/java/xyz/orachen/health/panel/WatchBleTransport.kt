package xyz.orachen.health.panel

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.io.IOException
import java.io.OutputStream
import java.util.Objects
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Huawei's wearable GATT service. All outbound protocol fragments fit a single ATT write. */
@SuppressLint("MissingPermission") // Both callers require BLUETOOTH_CONNECT and handle revocation.
internal class WatchBleTransport(
    private val context: Context,
    private val device: BluetoothDevice,
) : WatchTransport {
    override val kind = WatchTransportKind.BLE
    override val inputStream = WatchBleInput()

    private val lock = Any()
    private var gatt: BluetoothGatt? = null
    private var terminal: IOException? = null
    private val connected = CompletableFuture<Unit>()
    private val mtuResult = CompletableFuture<Int>()
    private val discovered = CompletableFuture<Int>()
    private val subscribed = CompletableFuture<Int>()
    private var pendingWrite: CompletableFuture<Int>? = null
    private var writer: BluetoothGattCharacteristic? = null
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var mtu = 23

    override val maxFrameBytes: Int get() = (mtu - 3).coerceIn(20, 512)
    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            Objects.checkFromIndexSize(offset, length, bytes.size)
            if (length == 0) return
            if (length > maxFrameBytes) throw failure("ble_frame_too_large", "低功耗蓝牙报文超过协商的分片大小")
            send(bytes.copyOfRange(offset, offset + length))
        }
    }

    override fun connect() {
        try {
            val client = synchronized(lock) {
                terminal?.let { throw it }
                check(gatt == null)
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                    ?.also { gatt = it }
                    ?: throw failure("ble_connect_rejected", "系统未能启动低功耗蓝牙连接")
            }
            connected.await(10, "ble_connect_timeout", "低功耗蓝牙连接超时")

            if (client.requestMtu(REQUESTED_MTU)) {
                // Older stacks may not send this optional callback. Android's default ATT MTU is 23.
                mtu = try {
                    mtuResult.await(3, "ble_mtu_timeout", "设备未回应低功耗蓝牙 MTU 协商")
                } catch (error: WatchTransportException) {
                    if (error.code != "ble_mtu_timeout") throw error
                    23
                }
            }
            if (!client.discoverServices() ||
                discovered.await(5, "ble_discovery_timeout", "低功耗蓝牙服务发现超时") != BluetoothGatt.GATT_SUCCESS
            ) {
                throw failure("ble_discovery_failed", "未能读取低功耗蓝牙服务")
            }
            val service = client.getService(HUAWEI_SERVICE)
                ?: throw failure("ble_service_missing", "设备未公开华为低功耗蓝牙互联服务")
            val tx = service.getCharacteristic(HUAWEI_WRITE)
                ?: throw failure("ble_write_missing", "设备缺少华为低功耗蓝牙写入通道")
            val rx = service.getCharacteristic(HUAWEI_READ)
                ?: throw failure("ble_notify_missing", "设备缺少华为低功耗蓝牙接收通道")
            val txType = when {
                tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else -> throw failure("ble_write_unsupported", "设备的低功耗蓝牙互联通道不可写入")
            }
            val subscription = when {
                rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                rx.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 ->
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> throw failure("ble_notify_unsupported", "设备的低功耗蓝牙互联通道不能推送数据")
            }
            val descriptor = rx.getDescriptor(CLIENT_CONFIG)
                ?: throw failure("ble_descriptor_missing", "设备缺少低功耗蓝牙通知配置")
            if (!client.setCharacteristicNotification(rx, true) ||
                !writeDescriptor(client, descriptor, subscription) ||
                subscribed.await(5, "ble_subscribe_timeout", "等待设备确认低功耗蓝牙通知超时") !=
                    BluetoothGatt.GATT_SUCCESS
            ) {
                throw failure("ble_subscribe_failed", "未能订阅设备的低功耗蓝牙数据")
            }
            synchronized(lock) {
                terminal?.let { throw it }
                writer = tx
                writeType = txType
            }
        } catch (error: IOException) {
            terminate(error)
            throw error
        }
    }

    private fun send(bytes: ByteArray) {
        val completion = CompletableFuture<Int>()
        try {
            synchronized(lock) {
                terminal?.let { throw it }
                val client = gatt ?: throw failure("ble_not_ready", "低功耗蓝牙连接尚未建立")
                val tx = writer ?: throw failure("ble_not_ready", "低功耗蓝牙发送通道尚未准备好")
                check(pendingWrite == null) { "The protocol must serialize writes" }
                pendingWrite = completion
                if (!writeCharacteristic(client, tx, bytes, writeType)) {
                    throw failure("ble_write_rejected", "系统未能写入低功耗蓝牙数据")
                }
            }
            // Even WRITE_NO_RESPONSE has a local Android completion callback. Wait before
            // submitting the next fragment; it does not imply acknowledgement by the wearable.
            if (completion.await(5, "ble_write_timeout", "写入低功耗蓝牙数据超时") != BluetoothGatt.GATT_SUCCESS) {
                throw failure("ble_write_failed", "低功耗蓝牙数据写入失败")
            }
        } catch (error: IOException) {
            // An accepted write may have reached the device. Close instead of retrying it.
            terminate(error)
            throw error
        } finally {
            synchronized(lock) {
                if (pendingWrite === completion) pendingWrite = null
            }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(client: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrent(client)) return
            when {
                newState == BluetoothProfile.STATE_DISCONNECTED && connected.isDone ->
                    terminate(failure("ble_disconnected_$status", "穿戴设备已断开低功耗蓝牙连接"))
                status != BluetoothGatt.GATT_SUCCESS ->
                    terminate(failure("ble_gatt_$status", "低功耗蓝牙连接失败（系统状态 $status）"))
                newState == BluetoothProfile.STATE_CONNECTED -> connected.complete(Unit)
                newState == BluetoothProfile.STATE_DISCONNECTED ->
                    terminate(failure("ble_disconnected", "穿戴设备已断开低功耗蓝牙连接"))
            }
        }

        override fun onMtuChanged(client: BluetoothGatt, value: Int, status: Int) {
            if (isCurrent(client)) mtuResult.complete(if (status == BluetoothGatt.GATT_SUCCESS) value.coerceIn(23, 517) else 23)
        }

        override fun onServicesDiscovered(client: BluetoothGatt, status: Int) {
            if (isCurrent(client)) discovered.complete(status)
        }

        override fun onDescriptorWrite(client: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (isCurrent(client) && descriptor.uuid == CLIENT_CONFIG && descriptor.characteristic.isReceiveChannel()) {
                subscribed.complete(status)
            }
        }

        override fun onCharacteristicWrite(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            synchronized(lock) {
                if (gatt === client && characteristic.uuid == HUAWEI_WRITE &&
                    characteristic.service?.uuid == HUAWEI_SERVICE
                ) pendingWrite?.complete(status)
            }
        }

        @Deprecated("Used by Android 12")
        override fun onCharacteristicChanged(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) characteristic.value?.let { receive(client, characteristic, it) }
        }

        override fun onCharacteristicChanged(
            client: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) = receive(client, characteristic, value)
    }

    private fun receive(client: BluetoothGatt, source: BluetoothGattCharacteristic, value: ByteArray) {
        if (isCurrent(client) && source.isReceiveChannel() && !inputStream.offer(value)) {
            terminate(failure("ble_rx_overflow", "低功耗蓝牙接收缓冲已满，本次同步中止"))
        }
    }

    private fun BluetoothGattCharacteristic.isReceiveChannel(): Boolean =
        uuid == HUAWEI_READ && service?.uuid == HUAWEI_SERVICE

    private fun isCurrent(client: BluetoothGatt): Boolean = synchronized(lock) { gatt === client }

    override fun close() = terminate(failure("ble_closed", "低功耗蓝牙连接已关闭"))

    override fun abort(error: WatchTransportException) = terminate(error)

    private fun terminate(error: IOException) {
        val client = synchronized(lock) {
            if (terminal != null) return
            terminal = error
            connected.completeExceptionally(error)
            mtuResult.completeExceptionally(error)
            discovered.completeExceptionally(error)
            subscribed.completeExceptionally(error)
            pendingWrite?.completeExceptionally(error)
            gatt.also { gatt = null }
        }
        inputStream.fail(error)
        if (client != null) {
            runCatching { client.disconnect() }
            runCatching { client.close() }
        }
    }

    private fun <T> CompletableFuture<T>.await(seconds: Long, code: String, message: String): T =
        try {
            get(seconds, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            throw failure(code, message)
        } catch (error: ExecutionException) {
            throw (error.cause as? IOException ?: IOException(message, error.cause))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("低功耗蓝牙操作被中断", error)
        }

    @Suppress("DEPRECATION")
    private fun writeDescriptor(
        client: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray,
    ): Boolean = if (Build.VERSION.SDK_INT >= 33) {
        client.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
    } else {
        descriptor.setValue(value) && client.writeDescriptor(descriptor)
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristic(
        client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, type: Int,
    ): Boolean = if (Build.VERSION.SDK_INT >= 33) {
        client.writeCharacteristic(characteristic, value, type) == BluetoothStatusCodes.SUCCESS
    } else {
        characteristic.writeType = type
        characteristic.setValue(value) && client.writeCharacteristic(characteristic)
    }

    private companion object {
        val HUAWEI_SERVICE = shortUuid("fe86")
        val HUAWEI_WRITE = shortUuid("fe01")
        val HUAWEI_READ = shortUuid("fe02")
        val CLIENT_CONFIG = shortUuid("2902")
        const val REQUESTED_MTU = 517

        fun shortUuid(value: String) = UUID.fromString("0000$value-0000-1000-8000-00805f9b34fb")
        fun failure(code: String, message: String) = WatchTransportException(code, message)
    }
}
