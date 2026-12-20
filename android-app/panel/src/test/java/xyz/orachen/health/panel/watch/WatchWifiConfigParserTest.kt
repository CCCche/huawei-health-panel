package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchWifiConfigParserTest {
    @Test
    fun parsesModernColorOsConfigWithoutChangingQuotedNumericSsids() {
        val xml = """
            <WifiConfigStoreData>
              <NetworkList>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;Lab Network&quot;</string>
                    <string name="PreSharedKey">&quot;correct horse&quot;</string>
                    <int name="SecurityType" value="2" />
                    <boolean name="HiddenSSID" value="true" />
                    <long name="LastConnectedTime" value="99" />
                    <string-array name="AllowedKeyMgmt"><item value="WPA_PSK" /></string-array>
                  </WifiConfiguration>
                </Network>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;1234&quot;</string>
                    <null name="PreSharedKey" />
                    <int name="SecurityType" value="0" />
                  </WifiConfiguration>
                </Network>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;OldWep&quot;</string>
                    <int name="SecurityType" value="1" />
                    <int name="WEPTxKeyIndex" value="1" />
                    <string-array name="WEPKeys">
                      <item value="first" />
                      <item value="selected" />
                    </string-array>
                  </WifiConfiguration>
                </Network>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;OfficeEap&quot;</string>
                    <int name="SecurityType" value="3" />
                  </WifiConfiguration>
                </Network>
              </NetworkList>
            </WifiConfigStoreData>
        """.trimIndent().toByteArray()

        val networks = WatchWifiConfigParser.parse(xml).associateBy { it.ssid }

        val lab = networks.getValue("Lab Network")
        assertEquals(WatchWifiProtocol.TYPE_PSK, lab.encodeType)
        assertEquals("correct horse", lab.password)
        assertTrue(lab.hidden)
        assertTrue(lab.supportedByProtocol)
        assertEquals(99L, lab.lastConnectedMs)
        assertTrue(networks.containsKey("1234"))
        val wep = networks.getValue("OldWep")
        assertEquals(WatchWifiProtocol.TYPE_WEP, wep.encodeType)
        assertEquals("selected", wep.password)
        assertTrue(wep.supportedByProtocol)
        val eap = networks.getValue("OfficeEap")
        assertEquals(WatchWifiProtocol.TYPE_EAP, eap.encodeType)
        assertFalse(eap.supportedByProtocol)
    }

    @Test
    fun parsesWpa3TransitionAndIgnoresUnknownSsids() {
        val xml = """
            <WifiConfigStoreData><NetworkList>
              <Network><WifiConfiguration>
                <string name="SSID">&quot;Transition&quot;</string>
                <string name="PreSharedKey">&quot;secret123&quot;</string>
                <SecurityParamsList><SecurityParams><int name="SecurityType" value="4" /></SecurityParams></SecurityParamsList>
                <string-array name="AllowedKeyMgmt"><item value="WPA_PSK" /><item value="SAE" /></string-array>
              </WifiConfiguration></Network>
              <Network><WifiConfiguration>
                <string name="SSID">&quot;&lt;unknown ssid&gt;&quot;</string>
              </WifiConfiguration></Network>
            </NetworkList></WifiConfigStoreData>
        """.trimIndent().toByteArray()

        val network = WatchWifiConfigParser.parse(xml).single()

        assertEquals("Transition", network.ssid)
        assertEquals(WatchWifiProtocol.TYPE_PSK, network.encodeType)
        assertTrue(network.capabilities.contains("SAE"))
    }
}
