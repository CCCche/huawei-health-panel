package xyz.orachen.health.panel

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchWire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WatchBleTransportTest {
    @Test
    fun devicePickerFindsDifferentHuaweiBandsAndTheirShortNames() {
        for (name in listOf("HUAWEI Band 8-01AB", "huawei b10-01AB", "Band 9-01AB", "华为手环 9")) {
            val candidate = WatchSyncCandidate("00:11:22:33:44:55", name)
            assertEquals(candidate, WatchSyncTargetResolver.resolve(null, listOf(candidate)).start)
        }
    }

    @Test
    fun androidTypeDecidesTheInitialRouteUntilAnAuthenticatedLinkIsKnown() {
        val classic = WatchTransportKind.RFCOMM
        val ble = WatchTransportKind.BLE
        assertEquals(listOf(classic), watchTransportOrder(BluetoothDevice.DEVICE_TYPE_CLASSIC, null))
        assertEquals(listOf(ble), watchTransportOrder(BluetoothDevice.DEVICE_TYPE_LE, null))
        for (type in listOf(BluetoothDevice.DEVICE_TYPE_UNKNOWN, BluetoothDevice.DEVICE_TYPE_DUAL)) {
            assertEquals(listOf(classic, ble), watchTransportOrder(type, null))
            assertEquals(listOf(ble, classic), watchTransportOrder(type, ble))
        }
        assertEquals(listOf(ble, classic), watchTransportOrder(BluetoothDevice.DEVICE_TYPE_CLASSIC, ble))
    }

    @Test
    fun timedOutClassicLinkClosesBeforeBleOpensAndAnOpenedLinkDoesNotFallBack() {
        val classic = WatchTransportKind.RFCOMM
        val ble = WatchTransportKind.BLE
        val classicClosed = CountDownLatch(1)
        val events = mutableListOf<Pair<WatchTransportKind, String?>>()
        val route = WatchTransportRoute(
            listOf(classic, ble),
            create = { kind ->
                when (kind) {
                    classic -> FakeLink(kind, onClose = { classicClosed.countDown() }) {
                        check(classicClosed.await(2, TimeUnit.SECONDS))
                        throw IOException("closed")
                    }
                    else -> {
                        assertEquals(0L, classicClosed.count)
                        FakeLink(kind)
                    }
                }
            },
            budget = { if (it == classic) 30 else 2_000 },
            report = { kind, _, code -> events += kind to code },
        )
        route.use {
            route.connect()
            assertEquals(ble, route.kind)
            assertEquals(listOf(classic to "rfcomm_open_timeout", ble to null), events)
            assertThrows(IOException::class.java) { route.outputStream.write(1) }
            assertEquals(2, events.size)
        }
    }

    @Test
    fun cancellingAnOpenAttemptDoesNotStartAnotherLink() {
        val trying = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val completed = CompletableFuture<IOException>()
        val classic = WatchTransportKind.RFCOMM
        val route = WatchTransportRoute(listOf(classic, WatchTransportKind.BLE), create = { kind ->
            check(kind == classic) { "Cancellation attempted BLE" }
            FakeLink(kind, onClose = { closed.countDown() }) {
                trying.countDown()
                check(closed.await(2, TimeUnit.SECONDS))
                throw IOException("closed")
            }
        })
        val worker = Thread {
            try {
                route.connect()
                completed.completeExceptionally(AssertionError("Unexpected connection"))
            } catch (error: IOException) {
                completed.complete(error)
            } catch (error: Throwable) {
                completed.completeExceptionally(error)
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            assertTrue(trying.await(2, TimeUnit.SECONDS))
            route.close()
            assertEquals("link_closed", (completed.get(2, TimeUnit.SECONDS) as WatchTransportException).code)
        } finally {
            route.close()
            worker.join(2_000)
        }
    }

    @Test
    fun framesFitDefaultAttPayloadAndReassembleAcrossNotificationBoundaries() {
        val packet = ByteArray(160) { it.toByte() }
        val wire = ByteArrayOutputStream()
        val gattWriter = object : OutputStream() {
            override fun write(value: Int) = error("A protocol frame must be written as a unit")
            override fun write(bytes: ByteArray) {
                assertTrue("A frame exceeds the default ATT payload", bytes.size <= 20)
                wire.write(bytes)
            }
        }
        WatchWire.write(gattWriter, 20, packet)
        val input = WatchBleInput()
        for (chunk in wire.toByteArray().asList().chunked(13)) {
            val callbackBytes = chunk.toByteArray()
            assertTrue(input.offer(callbackBytes))
            callbackBytes.fill(0) // Android may reuse a callback buffer on older versions.
        }
        assertArrayEquals(packet, WatchWire.read(DataInputStream(input)))
        assertEquals(0, input.available())
    }

    @Test
    fun disconnectUnblocksAnEmptyReadAndTheTimedReadSeesTheSameFailure() {
        val input = WatchBleInput()
        val entered = CountDownLatch(1)
        val result = CompletableFuture<IOException>()
        val reader = Thread {
            entered.countDown()
            try {
                input.read()
                result.completeExceptionally(AssertionError("Read unexpectedly completed"))
            } catch (error: IOException) {
                result.complete(error)
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val failure = IOException("disconnected")
            input.fail(failure)
            assertSame(failure, result.get(2, TimeUnit.SECONDS))
            assertSame(failure, assertThrows(IOException::class.java) {
                WatchWire.read(DataInputStream(input), firstByteTimeoutMs = 1_000)
            })
        } finally {
            input.close()
            reader.join(2_000)
        }
    }

    @Test
    fun notificationOverflowRejectsTheWholeChunkRatherThanTruncatingTheStream() {
        val input = WatchBleInput(capacity = 4)
        assertTrue(input.offer(byteArrayOf(1, 2, 3)))
        assertFalse(input.offer(byteArrayOf(4, 5)))
        assertEquals(3, input.available())
        assertEquals(1, input.read())
        assertTrue(input.offer(byteArrayOf(4, 5)))
        val received = ByteArray(4)
        assertEquals(received.size, input.read(received))
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), received)
    }

    private class FakeLink(
        override val kind: WatchTransportKind,
        private val onClose: () -> Unit = {},
        private val onConnect: () -> Unit = {},
    ) : WatchTransport {
        override val inputStream = ByteArrayInputStream(byteArrayOf())
        override val outputStream = object : OutputStream() {
            override fun write(value: Int) { throw IOException("session disconnected") }
        }
        override fun connect() = onConnect()
        override fun close() = onClose()
    }
}
