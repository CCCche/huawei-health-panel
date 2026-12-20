package xyz.orachen.health.panel

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal enum class WatchDeviceImageSource {
    CUSTOM,
    CATALOG,
    FALLBACK,
}

internal object WatchDeviceImageSourcePolicy {
    fun choose(
        validCustom: Boolean,
        validCatalog: Boolean,
    ): WatchDeviceImageSource = when {
        validCustom -> WatchDeviceImageSource.CUSTOM
        validCatalog -> WatchDeviceImageSource.CATALOG
        else -> WatchDeviceImageSource.FALLBACK
    }
}

/**
 * Matches a connected Huawei wearable to the product metadata already cached by Huawei Health.
 *
 * Huawei Health stores one description.json per device-resource plugin. Its wear_device_info
 * section contains Bluetooth-name prefixes and the plugin's product-image references. This class
 * only interprets that metadata; file access and image conversion stay in the Android layer.
 */
internal object WatchDeviceImageCatalog {
    internal data class Match(
        val score: Int,
        val imageNames: List<String>,
    )

    internal data class IndexedMatch(
        val index: Int,
        val match: Match,
    )

    private val imageKeys = listOf(
        "home_background_img",
        "home_img_new",
        "home_img",
        "entry_img",
        "background_img",
        "update_img",
        "des_img",
        "home_background_image_sku",
        "entry_image_sku",
        "ota_background_image_sku",
        "disconnect_background_image_sku",
        "guide_img",
    )
    private val identityKeys = listOf(
        "bluetooth_name",
        "pair_model_bt_name",
        "pair_model_name",
    )
    private val secondaryIdentityKeys = listOf(
        "nps_name",
        "bi_name",
        "wear_type",
        "device_model",
        "device_model_id",
        "product_model",
    )
    private val imageExtensions = setOf("png", "webp", "jpg", "jpeg")
    private val genericAliases = setOf(
        "WATCH",
        "WATCHES",
        "WEAR",
        "WEARABLE",
        "HUAWEI",
        "HONOR",
        "BAND",
        "SMART WATCH",
        "GT",
        "FIT",
        "AIR",
    )
    private val trailingCode = Regex("^[A-Z0-9]{2,10}$")

    fun selectBest(
        descriptions: List<String>,
        deviceName: String?,
    ): IndexedMatch? {
        var best: IndexedMatch? = null
        descriptions.forEachIndexed { index, description ->
            val candidate = match(description, deviceName) ?: return@forEachIndexed
            if (candidate.score > (best?.match?.score ?: Int.MIN_VALUE)) {
                best = IndexedMatch(index, candidate)
            }
        }
        return best
    }

    fun match(descriptionJson: String?, deviceName: String?): Match? {
        if (descriptionJson.isNullOrBlank() || deviceName.isNullOrBlank()) return null
        val root = runCatching { JSONObject(descriptionJson) }.getOrNull() ?: return null
        val collector = Collector()
        collector.collect(root)
        val imageNames = imageKeys
            .flatMap { key -> collector.values[key].orEmpty() }
            .mapNotNull(::normalizeImageName)
            .distinct()
        if (imageNames.isEmpty()) return null

        val saved = normalizeName(deviceName)
        val savedWithoutCode = removeTrailingDeviceCode(saved)
        val savedCanonical = canonical(savedWithoutCode)
        var score = 0
        identityKeys
            .flatMap { key -> collector.values[key].orEmpty() }
            .forEach { alias -> score = maxOf(score, strongAliasScore(alias, saved, savedCanonical)) }
        readStringLeaves(root.opt("name"))
            .forEach { alias -> score = maxOf(score, displayNameScore(alias, savedCanonical)) }
        secondaryIdentityKeys
            .flatMap { key -> collector.values[key].orEmpty() }
            .forEach { alias -> score = maxOf(score, secondaryAliasScore(alias, savedCanonical)) }
        if (score <= 0) return null
        return Match(score, imageNames)
    }

    private fun strongAliasScore(
        alias: String,
        saved: String,
        savedCanonical: String,
    ): Int {
        val raw = normalizeName(alias)
        if (raw.length < 3) return 0
        val base = raw.trimEnd('-', '_', ' ')
        val aliasCanonical = canonical(base)
        if (aliasCanonical.length < 3 || aliasCanonical in genericAliases) return 0
        val specificity = aliasCanonical.length
        if (saved == raw || saved == base) return 1_000 + specificity
        val hasTrailingBoundary = raw.endsWith("-") || raw.endsWith("_")
        if (hasTrailingBoundary && saved.startsWith(raw)) return 980 + specificity
        if (saved.startsWith("$base-") || saved.startsWith("${base}_")) {
            return 960 + specificity
        }
        if (hasTrailingBoundary &&
            (savedCanonical == aliasCanonical ||
                savedCanonical.endsWith(" $aliasCanonical"))
        ) {
            return 940 + specificity
        }
        val withoutVendor = aliasCanonical
            .removePrefix("HUAWEI ")
            .removePrefix("HONOR ")
        if (withoutVendor != aliasCanonical &&
            withoutVendor.length >= 4 &&
            (savedCanonical == withoutVendor ||
                savedCanonical.endsWith(" $withoutVendor"))
        ) {
            return 920 + withoutVendor.length
        }
        return 0
    }

    private fun displayNameScore(alias: String, savedCanonical: String): Int {
        val aliasCanonical = canonical(alias)
        if (aliasCanonical.length < 3 || aliasCanonical in genericAliases) return 0
        return if (savedCanonical == aliasCanonical) {
            900 + aliasCanonical.length
        } else {
            0
        }
    }

    private fun secondaryAliasScore(alias: String, savedCanonical: String): Int {
        val aliasCanonical = canonical(alias)
        if (aliasCanonical.length < 4 || aliasCanonical in genericAliases) return 0
        val tokens = savedCanonical.split(' ').filter { it.isNotEmpty() }
        val aliasTokens = aliasCanonical.split(' ').filter { it.isNotEmpty() }
        if (aliasTokens.isEmpty() || aliasTokens.size > tokens.size) return 0
        val containsWholeAlias = tokens.windowed(aliasTokens.size)
            .any { window -> window == aliasTokens }
        return if (containsWholeAlias) 800 + aliasCanonical.length else 0
    }

    private fun normalizeImageName(raw: String): String? {
        val rawValue = raw.trim()
        if (rawValue.contains("://")) return null
        val relativePath = rawValue.replace('\\', '/')
        if (relativePath.contains("..")) return null
        val value = relativePath.substringAfterLast('/')
        if (value.isEmpty() || value.length > 160) return null
        if (!value.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$"))) return null
        val extension = value.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return if (extension in imageExtensions) {
            value.substring(0, value.length - extension.length - 1)
        } else {
            value
        }
    }

    private fun normalizeName(input: String): String =
        input.trim()
            .uppercase(Locale.ROOT)
            .replace(Regex("[\\s_]+"), " ")
            .trim()

    private fun removeTrailingDeviceCode(name: String): String {
        val separator = maxOf(name.lastIndexOf('-'), name.lastIndexOf('_'))
        if (separator <= 0 || separator == name.lastIndex) return name
        val suffix = name.substring(separator + 1).trim()
        if (!trailingCode.matches(suffix)) return name
        return name.substring(0, separator).trimEnd('-', '_', ' ')
    }

    private fun canonical(input: String): String =
        input.uppercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun readStringLeaves(value: Any?): List<String> = when (value) {
        null, JSONObject.NULL -> emptyList()
        is String -> listOf(value)
        is JSONArray -> (0 until value.length()).flatMap { readStringLeaves(value.opt(it)) }
        is JSONObject -> value.keys().asSequence()
            .flatMap { readStringLeaves(value.opt(it)) }
            .toList()
        else -> emptyList()
    }

    private class Collector {
        val values = linkedMapOf<String, MutableList<String>>()
        private val tracked = (imageKeys + identityKeys + secondaryIdentityKeys).toSet()

        fun collect(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = value.opt(key)
                        if (key in tracked) {
                            values.getOrPut(key) { mutableListOf() }
                                .addAll(readStringLeaves(child))
                        } else {
                            collect(child)
                        }
                    }
                }
                is JSONArray -> (0 until value.length()).forEach { collect(value.opt(it)) }
            }
        }
    }
}
