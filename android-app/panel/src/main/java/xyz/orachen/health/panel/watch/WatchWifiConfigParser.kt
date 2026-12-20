package xyz.orachen.health.panel.watch

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Reads only saved-network display metadata and credentials from ColorOS/Android's in-memory XML.
 * Callers must keep the returned objects in memory and must never serialize them or log toString().
 */
internal object WatchWifiConfigParser {
    fun parse(xml: ByteArray): List<WatchWifiNetwork> {
        if (xml.isEmpty() || xml.size > MAX_XML_BYTES) return emptyList()
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val networks = document.getElementsByTagName("Network")
        val result = LinkedHashMap<String, WatchWifiNetwork>()
        for (index in 0 until networks.length) {
            val element = networks.item(index) as? Element ?: continue
            val network = parseNetwork(element) ?: continue
            val key = networkKey(network)
            val existing = result[key]
            if (existing == null || isBetter(network, existing)) result[key] = network
        }
        return result.values.sortedWith(
            compareByDescending<WatchWifiNetwork> { it.supportedByProtocol }
                .thenByDescending { it.lastConnectedMs }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.ssid },
        )
    }

    private fun parseNetwork(network: Element): WatchWifiNetwork? {
        val configuration = directChild(network, "WifiConfiguration") ?: return null
        val ssid = decodeSsid(readString(configuration, "SSID") ?: return null)
        if (ssid.isBlank() || ssid.equals("<unknown ssid>", ignoreCase = true)) return null
        val psk = unquote(readString(configuration, "PreSharedKey").orEmpty())
        val wepKeys = readArray(configuration, "WEPKeys")
        val wepIndex = readInt(configuration, "WEPTxKeyIndex", 0)
        val wep = wepKeys.getOrNull(wepIndex)?.takeIf { it.isNotEmpty() }
            ?: wepKeys.firstOrNull { it.isNotEmpty() }
            ?: ""
        val securityTypes = readSecurityParams(configuration)
        val keyManagement = readKeyManagement(configuration)
        val classification = classify(securityTypes, keyManagement, psk, wep)
        val password = when (classification.encodeType) {
            WatchWifiProtocol.TYPE_OPEN -> ""
            WatchWifiProtocol.TYPE_WEP -> wep
            else -> psk
        }
        val timestamp = maxOf(
            readLatestTimestamp(configuration),
            directChild(network, "NetworkStatus")?.let(::readLatestTimestamp) ?: 0L,
        )
        return WatchWifiNetwork(
            ssid = ssid,
            password = password,
            encodeType = classification.encodeType,
            capabilities = WatchWifiProtocol.defaultCapabilities(
                classification.encodeType,
                classification.wpa3Transition,
            ),
            hidden = readBoolean(configuration, "HiddenSSID", false),
            lastConnectedMs = timestamp.coerceAtLeast(0L),
        )
    }

    private data class Classification(
        val encodeType: Int,
        val wpa3Transition: Boolean,
    )

    private fun classify(
        securityTypes: Set<Int>,
        keyManagement: Set<String>,
        psk: String,
        wep: String,
    ): Classification {
        val enterprise = securityTypes.any { it in setOf(3, 5, 8, 9, 10, 11) } ||
            keyManagement.any {
                it.contains("EAP") || it.contains("8021X") || it.contains("WAPI_CERT") ||
                    it.contains("SUITE_B")
            }
        val pskMode = securityTypes.contains(2) ||
            keyManagement.any { it.contains("PSK") || it.contains("WAPI_PSK") }
        val sae = securityTypes.contains(4) || keyManagement.any { it.contains("SAE") }
        val owe = securityTypes.contains(6) || keyManagement.any { it.contains("OWE") }
        val open = securityTypes.contains(0) || keyManagement.any { it == "NONE" }
        val wepMode = securityTypes.contains(1) || wep.isNotEmpty()
        return when {
            enterprise && !pskMode && !sae -> Classification(WatchWifiProtocol.TYPE_EAP, false)
            pskMode && sae -> Classification(WatchWifiProtocol.TYPE_PSK, true)
            sae -> Classification(WatchWifiProtocol.TYPE_SAE, false)
            pskMode -> Classification(WatchWifiProtocol.TYPE_PSK, false)
            wepMode -> Classification(WatchWifiProtocol.TYPE_WEP, false)
            open || owe -> Classification(WatchWifiProtocol.TYPE_OPEN, false)
            psk.isNotEmpty() -> Classification(WatchWifiProtocol.TYPE_PSK, false)
            else -> Classification(WatchWifiProtocol.TYPE_OPEN, false)
        }
    }

    private fun readSecurityParams(configuration: Element): Set<Int> {
        val result = LinkedHashSet<Int>()
        val list = directChild(configuration, "SecurityParamsList")
        if (list != null) {
            val params = list.getElementsByTagName("SecurityParams")
            for (index in 0 until params.length) {
                val element = params.item(index) as? Element ?: continue
                val type = readInt(element, "SecurityType", -1)
                if (type >= 0) result += type
            }
        }
        // Older Android stores used a direct integer property.
        val legacy = readInt(configuration, "SecurityType", -1)
        if (legacy >= 0) result += legacy
        return result
    }

    private fun readKeyManagement(configuration: Element): Set<String> {
        return readArray(configuration, "AllowedKeyMgmt")
            .map { it.uppercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun readLatestTimestamp(parent: Element): Long {
        var latest = 0L
        val children = parent.childNodes
        for (index in 0 until children.length) {
            val element = children.item(index) as? Element ?: continue
            if (element.tagName != "long") continue
            val name = element.getAttribute("name").lowercase(Locale.ROOT)
            if (name in TIMESTAMP_NAMES) {
                latest = maxOf(
                    latest,
                    element.getAttribute("value").toLongOrNull()?.takeIf { it > 0L } ?: 0L,
                )
            }
        }
        return latest
    }

    private fun readString(parent: Element, name: String): String? {
        for (element in directElements(parent)) {
            if (element.getAttribute("name") != name) continue
            return when (element.tagName) {
                "null" -> null
                "string" -> element.textContent.orEmpty()
                else -> element.getAttribute("value")
            }
        }
        return null
    }

    private fun readInt(parent: Element, name: String, fallback: Int): Int {
        for (element in directElements(parent)) {
            if (element.getAttribute("name") == name && element.tagName in setOf("int", "byte", "short")) {
                return element.getAttribute("value").toIntOrNull() ?: fallback
            }
        }
        return fallback
    }

    private fun readBoolean(parent: Element, name: String, fallback: Boolean): Boolean {
        for (element in directElements(parent)) {
            if (element.getAttribute("name") == name && element.tagName == "boolean") {
                return element.getAttribute("value").equals("true", ignoreCase = true)
            }
        }
        return fallback
    }

    private fun readArray(parent: Element, name: String): List<String> {
        for (element in directElements(parent)) {
            if (element.getAttribute("name") != name ||
                element.tagName !in setOf("string-array", "ArrayOfString")
            ) {
                continue
            }
            val values = ArrayList<String>()
            for (item in directElements(element)) {
                val value = when (item.tagName) {
                    "item", "string" -> item.getAttribute("value").ifEmpty { item.textContent.orEmpty() }
                    "null" -> ""
                    else -> ""
                }
                values += unquote(value)
            }
            return values
        }
        return emptyList()
    }

    private fun directChild(parent: Element, tag: String): Element? =
        directElements(parent).firstOrNull { it.tagName == tag }

    private fun directElements(parent: Element): List<Element> =
        (0 until parent.childNodes.length).mapNotNull { index ->
            val node = parent.childNodes.item(index)
            if (node.nodeType == Node.ELEMENT_NODE) node as Element else null
        }

    private fun decodeSsid(raw: String): String {
        if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            return raw.substring(1, raw.length - 1)
        }
        val value = raw
        if (value.length in 2..MAX_SSID_BYTES * 2 &&
            value.length % 2 == 0 &&
            value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        ) {
            return runCatching {
                val bytes = ByteArray(value.length / 2)
                for (index in bytes.indices) {
                    bytes[index] = value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
                }
                String(bytes, StandardCharsets.UTF_8)
            }.getOrDefault(value)
        }
        return value
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1)
        } else {
            value
        }

    private fun networkKey(network: WatchWifiNetwork): String =
        "${network.encodeType}\u0000${network.ssid}"

    private fun isBetter(candidate: WatchWifiNetwork, existing: WatchWifiNetwork): Boolean =
        when {
            candidate.supportedByProtocol != existing.supportedByProtocol ->
                candidate.supportedByProtocol
            candidate.lastConnectedMs != existing.lastConnectedMs ->
                candidate.lastConnectedMs > existing.lastConnectedMs
            else -> candidate.password.isNotEmpty() && existing.password.isEmpty()
        }

    private const val MAX_XML_BYTES = 4 * 1024 * 1024
    private const val MAX_SSID_BYTES = 32
    private val TIMESTAMP_NAMES = setOf(
        "lastconnectedmillis",
        "lastconnectedtime",
        "lastconnected",
        "lastupdated",
        "lastupdatetime",
    )
}
