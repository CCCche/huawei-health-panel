package xyz.orachen.health.panel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Owns the image shown for the virtual watch in ColorOS Device Space.
 *
 * Images are stored per synthetic device ID, so changing to another watch never reuses the previous
 * model's product image. A product image matched from the locally installed Huawei Health
 * resource cache is kept in HP's private storage and remains available after Huawei Health is
 * disabled or uninstalled. Devices without a usable product image use the neutral fallback. A
 * user-selected image has priority, is bounded, square-fitted and re-encoded before it is shared
 * with MyDevices.
 */
internal object WatchDeviceSpaceImage {
    private const val PREFERENCES = "watch_device_space_image"
    private const val LEGACY_CUSTOM_FILE = "watch_device_space_custom.webp"
    private const val CUSTOM_DIRECTORY = "watch_device_images"
    private const val CATALOG_DIRECTORY = "watch_device_catalog_images"
    private const val DEFAULT_ASSET = "watch_device_icon.webp"
    private const val MAX_INPUT_BYTES = 24 * 1024 * 1024
    private const val MAX_CATALOG_INPUT_BYTES = 4 * 1024 * 1024
    private const val MAX_OUTPUT_BYTES = 200 * 1024
    private const val OUTPUT_SIZE = 512

    data class Payload(
        val bytes: ByteArray,
        val hash: String,
        val source: WatchDeviceImageSource,
    )

    fun current(
        context: Context,
        deviceId: String?,
    ): Payload {
        val app = context.applicationContext
        migrateLegacyCustom(app, deviceId)
        val customBytes = deviceId?.let { id ->
            runCatching { customFile(app, id).readBytes() }
                .getOrNull()
                ?.takeIf { validEncodedIcon(it) }
        }
        val catalogBytes = if (customBytes == null) {
            deviceId?.let { id ->
                runCatching { catalogFile(app, id).readBytes() }
                    .getOrNull()
                    ?.takeIf { validEncodedIcon(it) }
            }
        } else {
            null
        }
        val bytes = customBytes
            ?: catalogBytes
            ?: app.assets.open(DEFAULT_ASSET).use { it.readBytes() }
        require(validEncodedIcon(bytes)) { "Bundled Device Space image is invalid" }
        val source = WatchDeviceImageSourcePolicy.choose(
            validCustom = customBytes != null,
            validCatalog = catalogBytes != null,
        )
        return Payload(bytes, sha256(bytes), source)
    }

    fun current(context: Context): Payload {
        val device = WatchDevicePreferences.device(context.applicationContext)
        return current(
            context,
            device?.let { WatchDeviceSpaceModel.syntheticDeviceId(it.address) },
        )
    }

    fun isCustom(context: Context): Boolean {
        val app = context.applicationContext
        val device = WatchDevicePreferences.device(app) ?: return false
        val deviceId = WatchDeviceSpaceModel.syntheticDeviceId(device.address)
        migrateLegacyCustom(app, deviceId)
        return runCatching {
            validEncodedIcon(customFile(app, deviceId).readBytes())
        }.getOrDefault(false)
    }

    fun isCatalog(context: Context): Boolean =
        current(context).source == WatchDeviceImageSource.CATALOG

    fun hasCatalog(context: Context, deviceId: String): Boolean = runCatching {
        validEncodedIcon(catalogFile(context.applicationContext, deviceId).readBytes())
    }.getOrDefault(false)

    fun saveCatalogImage(
        context: Context,
        deviceId: String,
        source: ByteArray,
    ): Boolean {
        if (source.isEmpty() || source.size > MAX_CATALOG_INPUT_BYTES) return false
        val app = context.applicationContext
        val decoded = decodeBounded(source)
        val prepared = if (decoded.width == OUTPUT_SIZE && decoded.height == OUTPUT_SIZE &&
            decoded.config == Bitmap.Config.ARGB_8888
        ) {
            decoded
        } else {
            renderSquare(decoded).also { if (it !== decoded) decoded.recycle() }
        }
        val encoded = try {
            encodeBounded(prepared)
        } finally {
            prepared.recycle()
        }
        if (!validEncodedIcon(encoded)) return false
        replaceFile(catalogFile(app, deviceId), encoded)
        return true
    }

    fun previewDataUrl(context: Context): String {
        val payload = current(context)
        return "data:image/webp;base64," +
            Base64.encodeToString(payload.bytes, Base64.NO_WRAP)
    }

    fun saveFromUri(context: Context, uri: Uri): Boolean {
        val app = context.applicationContext
        val device = WatchDevicePreferences.device(app) ?: return false
        val deviceId = WatchDeviceSpaceModel.syntheticDeviceId(device.address)
        val source = readBounded(app, uri)
        val decoded = decodeBounded(source)
        val prepared = if (decoded.width == OUTPUT_SIZE && decoded.height == OUTPUT_SIZE &&
            decoded.config == Bitmap.Config.ARGB_8888
        ) {
            decoded
        } else {
            renderSquare(decoded).also { if (it !== decoded) decoded.recycle() }
        }
        val encoded = try {
            encodeBounded(prepared)
        } finally {
            prepared.recycle()
        }
        if (!validEncodedIcon(encoded)) throw IOException("Invalid Device Space image")
        replaceFile(customFile(app, deviceId), encoded)
        WatchDeviceSpacePublisher.publishCurrent(app)
        return true
    }

    fun reset(context: Context): Boolean {
        val app = context.applicationContext
        val device = WatchDevicePreferences.device(app) ?: return false
        val deviceId = WatchDeviceSpaceModel.syntheticDeviceId(device.address)
        runCatching { customFile(app, deviceId).delete() }
        WatchDeviceSpacePublisher.publishCurrent(app)
        return !customFile(app, deviceId).exists()
    }

    private fun readBounded(context: Context, uri: Uri): ByteArray {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Image is unavailable")
        input.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count > MAX_INPUT_BYTES - output.size()) {
                    throw IOException("Image is too large")
                }
                output.write(buffer, 0, count)
            }
            if (output.size() == 0) throw IOException("Image is empty")
            return output.toByteArray()
        }
    }

    private fun decodeBounded(source: ByteArray): Bitmap {
        val decoderSource = ImageDecoder.createSource(ByteBuffer.wrap(source))
        return ImageDecoder.decodeBitmap(decoderSource) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val width = info.size.width
            val height = info.size.height
            if (width <= 0 || height <= 0) throw IOException("Image has no pixels")
            val longest = max(width, height)
            if (longest > 1024) {
                val scale = 1024.0 / longest
                decoder.setTargetSize(
                    max(1, (width * scale).roundToInt()),
                    max(1, (height * scale).roundToInt()),
                )
            }
        }
    }

    private fun renderSquare(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(
            OUTPUT_SIZE,
            OUTPUT_SIZE,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (source.hasAlpha()) {
            val scale = min(
                OUTPUT_SIZE.toFloat() / source.width,
                OUTPUT_SIZE.toFloat() / source.height,
            )
            val width = source.width * scale
            val height = source.height * scale
            val left = (OUTPUT_SIZE - width) / 2f
            val top = (OUTPUT_SIZE - height) / 2f
            canvas.drawBitmap(
                source,
                null,
                RectF(left, top, left + width, top + height),
                paint,
            )
        } else {
            val edge = min(source.width, source.height)
            val left = (source.width - edge) / 2
            val top = (source.height - edge) / 2
            val sourceRect = Rect(left, top, left + edge, top + edge)
            val target = RectF(4f, 4f, OUTPUT_SIZE - 4f, OUTPUT_SIZE - 4f)
            val rounded = Path().apply {
                addRoundRect(target, 72f, 72f, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(rounded)
            canvas.drawBitmap(source, sourceRect, target, paint)
            canvas.restore()
        }
        return output
    }

    private fun encodeBounded(bitmap: Bitmap): ByteArray {
        for (quality in intArrayOf(92, 82, 72, 62)) {
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, output)) continue
            val bytes = output.toByteArray()
            if (bytes.isNotEmpty() && bytes.size <= MAX_OUTPUT_BYTES) return bytes
        }
        throw IOException("Image cannot be compressed below the Device Space limit")
    }

    private fun validEncodedIcon(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_OUTPUT_BYTES) return false
        val webp = bytes.size >= 12 &&
            bytes[0].toInt() == 'R'.code &&
            bytes[1].toInt() == 'I'.code &&
            bytes[2].toInt() == 'F'.code &&
            bytes[3].toInt() == 'F'.code &&
            bytes[8].toInt() == 'W'.code &&
            bytes[9].toInt() == 'E'.code &&
            bytes[10].toInt() == 'B'.code &&
            bytes[11].toInt() == 'P'.code
        if (!webp) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth in 1..OUTPUT_SIZE && bounds.outHeight in 1..OUTPUT_SIZE
    }

    private fun replaceFile(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        try {
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun migrateLegacyCustom(context: Context, deviceId: String?) {
        if (deviceId.isNullOrBlank()) return
        val legacy = File(context.filesDir, LEGACY_CUSTOM_FILE)
        if (!legacy.isFile) return
        val target = customFile(context, deviceId)
        if (!target.isFile) {
            target.parentFile?.mkdirs()
            runCatching { Files.copy(
                legacy.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            ) }
        }
        if (target.isFile) {
            legacy.delete()
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }

    private fun customFile(context: Context, deviceId: String): File {
        return File(
            File(context.filesDir, CUSTOM_DIRECTORY),
            "${safeDeviceId(deviceId)}.webp",
        )
    }

    private fun catalogFile(context: Context, deviceId: String): File = File(
        File(context.filesDir, CATALOG_DIRECTORY),
        "${safeDeviceId(deviceId)}.webp",
    )

    private fun safeDeviceId(deviceId: String): String = deviceId.removePrefix(
        WatchDeviceSpaceModel.DEVICE_ID_PREFIX,
    ).filter { it.isLetterOrDigit() }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            digest.forEach { byte ->
                append("0123456789abcdef"[(byte.toInt() ushr 4) and 0xf])
                append("0123456789abcdef"[byte.toInt() and 0xf])
            }
        }
    }
}
