package xyz.orachen.health.panel

import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Copies a matching product image from Huawei Health's local resource cache into HP's private
 * storage. The copied WebP is independent of Huawei Health afterwards.
 *
 * Root is used only to read the fixed Huawei Health plugin directory. Device names never enter a
 * shell command: matching happens in [WatchDeviceImageCatalog], and image paths are constructed
 * from validated plugin segments before they are passed to the fixed read loop.
 */
internal object HuaweiHealthDeviceImageResolver {
    private const val HUAWEI_PLUGIN_DIRECTORY =
        "/data/data/com.huawei.health/files/plugins"
    private const val MAX_DESCRIPTION_BYTES = 256 * 1024
    private const val MAX_DESCRIPTION_FILES = 64
    private const val MAX_CATALOG_OUTPUT_BYTES = 8 * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
    private const val ROOT_TIMEOUT_MS = 8_000L
    private const val RETRY_GAP_MS = 5L * 60_000L
    private const val MAX_CANDIDATE_IMAGES = 64
    private val safeSegment = Regex("^[A-Za-z0-9._-]{1,128}$")
    private val safeImageName = Regex("^[A-Za-z0-9._-]{1,160}$")
    private val imageExtensions = listOf("png", "webp", "jpg", "jpeg")

    private data class DescriptionEntry(
        val path: String,
        val json: String,
    )

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HP-device-image").apply { isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val lastAttemptElapsedMs = ConcurrentHashMap<String, Long>()

    /**
     * Starts a bounded background lookup. It returns false when the image is already cached, the
     * same device is being resolved, or a recent lookup missed. A cached image is published again
     * as soon as this lookup succeeds, so Device Space updates without another RFCOMM session.
     */
    fun refreshAsync(
        context: Context,
        device: SavedWatchDevice,
        onResolved: (() -> Unit)? = null,
    ): Boolean {
        val app = context.applicationContext
        val deviceId = WatchDeviceSpaceModel.syntheticDeviceId(device.address)
        if (WatchDeviceSpaceImage.hasCatalog(app, deviceId)) return false
        val now = SystemClock.elapsedRealtime()
        val previous = lastAttemptElapsedMs[deviceId]
        if (previous != null && now - previous < RETRY_GAP_MS) return false
        if (!inFlight.add(deviceId)) return false
        lastAttemptElapsedMs[deviceId] = now
        executor.execute {
            val resolved = runCatching {
                resolveBlocking(app, deviceId, device.name)
            }.getOrDefault(false)
            inFlight.remove(deviceId)
            if (resolved) {
                WatchDiagnosticLog.info(
                    app,
                    "device_space",
                    "catalog_image_cached",
                )
                WatchDeviceSpacePublisher.publishCurrent(app)
                onResolved?.invoke()
            } else {
                WatchDiagnosticLog.info(
                    app,
                    "device_space",
                    "catalog_image_unavailable",
                )
            }
        }
        return true
    }

    private fun resolveBlocking(
        app: Context,
        deviceId: String,
        watchName: String,
    ): Boolean {
        if (WatchDeviceSpaceImage.hasCatalog(app, deviceId)) return true
        val entries = readDescriptions() ?: return false
        val best = WatchDeviceImageCatalog.selectBest(
            entries.map { it.json },
            watchName,
        ) ?: return false
        val entry = entries[best.index]
        val candidates = buildImageCandidates(entry.path, best.match.imageNames)
        if (candidates.isEmpty()) return false
        val image = readFirstImage(candidates) ?: return false
        return WatchDeviceSpaceImage.saveCatalogImage(app, deviceId, image)
    }

    private fun readDescriptions(): List<DescriptionEntry>? {
        val script = """
            base='$HUAWEI_PLUGIN_DIRECTORY'
            find "${'$'}base" -mindepth 1 -maxdepth 5 -type f -name description.json \
              -size -${MAX_DESCRIPTION_BYTES + 1}c -print 2>/dev/null |
              head -n $MAX_DESCRIPTION_FILES |
              while IFS= read -r f; do
                n=${'$'}(wc -c < "${'$'}f" 2>/dev/null) || continue
                n=${'$'}(printf '%s' "${'$'}n" | tr -d ' ')
                case "${'$'}n" in ''|*[!0-9]*) continue;; esac
                if [ "${'$'}n" -gt 0 ] && [ "${'$'}n" -le $MAX_DESCRIPTION_BYTES ]; then
                  printf '%s\t%s\n' "${'$'}n" "${'$'}f"
                  cat "${'$'}f"
                  printf '\n'
                fi
              done
        """.trimIndent()
        val output = runRoot(script, MAX_CATALOG_OUTPUT_BYTES) ?: return null
        return parseDescriptions(output)
    }

    private fun parseDescriptions(output: ByteArray): List<DescriptionEntry>? {
        val input = ByteArrayInputStream(output)
        val entries = mutableListOf<DescriptionEntry>()
        while (true) {
            val header = readAsciiLine(input, 2_048) ?: break
            if (header.isBlank()) continue
            val separator = header.indexOf('\t')
            if (separator <= 0) return null
            val size = header.substring(0, separator).toIntOrNull() ?: return null
            val path = header.substring(separator + 1)
            if (size !in 1..MAX_DESCRIPTION_BYTES) return null
            val bytes = readExact(input, size) ?: return null
            if (!isSafeDescriptionPath(path)) continue
            entries += DescriptionEntry(
                path = path,
                json = String(bytes, StandardCharsets.UTF_8),
            )
            if (entries.size >= MAX_DESCRIPTION_FILES) break
        }
        return entries
    }

    private fun buildImageCandidates(
        descriptionPath: String,
        imageNames: List<String>,
    ): List<String> {
        if (!isSafeDescriptionPath(descriptionPath)) return emptyList()
        val relative = descriptionPath.removePrefix("$HUAWEI_PLUGIN_DIRECTORY/")
        val segments = relative.split('/')
        if (segments.size < 2) return emptyList()
        val pluginFolder = segments.first()
        val pluginRoot = "$HUAWEI_PLUGIN_DIRECTORY/$pluginFolder"
        val descriptionDirectory = descriptionPath.substringBeforeLast('/')
        val directories = listOf(
            "$pluginRoot/$pluginFolder/img",
            "$descriptionDirectory/img",
            "$pluginRoot/img",
            "$pluginRoot/$pluginFolder/image",
            "$descriptionDirectory/image",
            "$pluginRoot/image",
            "$pluginRoot/$pluginFolder",
            descriptionDirectory,
            pluginRoot,
        ).distinct()
        val candidates = mutableListOf<String>()
        for (directory in directories) {
            for (name in imageNames) {
                if (!safeImageName.matches(name)) continue
                for (extension in imageExtensions) {
                    val path = "$directory/$name.$extension"
                    if (isSafePluginFilePath(path) && path !in candidates) {
                        candidates += path
                        if (candidates.size >= MAX_CANDIDATE_IMAGES) return candidates
                    }
                }
            }
        }
        return candidates
    }

    private fun readFirstImage(candidates: List<String>): ByteArray? {
        if (candidates.isEmpty()) return null
        val paths = candidates.joinToString(" ") { "'$it'" }
        val script = """
            for f in $paths; do
              if [ -f "${'$'}f" ]; then
                n=${'$'}(wc -c < "${'$'}f" 2>/dev/null) || continue
                n=${'$'}(printf '%s' "${'$'}n" | tr -d ' ')
                case "${'$'}n" in ''|*[!0-9]*) continue;; esac
                if [ "${'$'}n" -gt 0 ] && [ "${'$'}n" -le $MAX_IMAGE_BYTES ]; then
                  cat "${'$'}f"
                  exit 0
                fi
              fi
            done
            exit 1
        """.trimIndent()
        return runRoot(script, MAX_IMAGE_BYTES)
    }

    private fun isSafeDescriptionPath(path: String): Boolean {
        if (!path.startsWith("$HUAWEI_PLUGIN_DIRECTORY/")) return false
        if (!path.endsWith("/description.json") || path.contains("//")) return false
        val segments = path.removePrefix("$HUAWEI_PLUGIN_DIRECTORY/").split('/')
        if (segments.size !in 2..6) return false
        return segments.all(::isSafeSegment)
    }

    private fun isSafePluginFilePath(path: String): Boolean {
        if (!path.startsWith("$HUAWEI_PLUGIN_DIRECTORY/") || path.contains("//")) return false
        val segments = path.removePrefix("$HUAWEI_PLUGIN_DIRECTORY/").split('/')
        if (segments.size !in 3..9) return false
        return segments.all(::isSafeSegment)
    }

    private fun isSafeSegment(segment: String): Boolean =
        segment != "." && segment != ".." && safeSegment.matches(segment)

    private fun runRoot(
        script: String,
        maximumBytes: Int,
    ): ByteArray? {
        val process = try {
            ProcessBuilder("su", "-M", "-c", script)
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                .start()
        } catch (_: Exception) {
            return null
        }
        val watchdog = Thread({
            try {
                Thread.sleep(ROOT_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (process.isAlive) process.destroyForcibly()
        }, "HP-device-image-root-watchdog").apply {
            isDaemon = true
            start()
        }
        return try {
            process.outputStream.close()
            process.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > maximumBytes - output.size()) return null
                    output.write(buffer, 0, count)
                }
                if (!process.waitFor(1, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    return null
                }
                output.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            watchdog.interrupt()
            if (process.isAlive) process.destroy()
        }
    }

    private fun readExact(input: ByteArrayInputStream, size: Int): ByteArray? {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(bytes, offset, size - offset)
            if (count < 0) return null
            offset += count
        }
        return bytes
    }

    private fun readAsciiLine(input: ByteArrayInputStream, maximumBytes: Int): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (output.size() == 0) null else output.toString(StandardCharsets.US_ASCII.name())
            if (value == '\n'.code) return output.toString(StandardCharsets.US_ASCII.name())
            if (value == '\r'.code) continue
            if (output.size() >= maximumBytes) return null
            output.write(value)
        }
    }
}
