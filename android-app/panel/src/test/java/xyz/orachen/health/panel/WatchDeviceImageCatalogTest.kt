package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDeviceImageCatalogTest {
    @Test
    fun manualImageOverridesTheCachedProductImage() {
        assertEquals(
            WatchDeviceImageSource.CUSTOM,
            WatchDeviceImageSourcePolicy.choose(
                validCustom = true,
                validCatalog = true,
            ),
        )
    }

    @Test
    fun cachedProductImageIsUsedWhenNoManualImageExists() {
        assertEquals(
            WatchDeviceImageSource.CATALOG,
            WatchDeviceImageSourcePolicy.choose(
                validCustom = false,
                validCatalog = true,
            ),
        )
    }

    @Test
    fun missingOrDamagedImagesFallBackToTheGenericWatch() {
        assertEquals(
            WatchDeviceImageSource.FALLBACK,
            WatchDeviceImageSourcePolicy.choose(
                validCustom = false,
                validCatalog = false,
            ),
        )
    }

    @Test
    fun matchesConnectedBluetoothNameAndPrefersTheDefaultProductImage() {
        val match = WatchDeviceImageCatalog.match(
            productDescription(
                bluetoothNames = listOf("HUAWEI SAMPLE-", "SAMPLE-"),
                defaultImage = "sample_default",
                skuImages = listOf("sample_sku_01", "sample_sku_02"),
            ),
            "HUAWEI SAMPLE-1A2B",
        )

        assertNotNull(match)
        assertEquals("sample_default", match!!.imageNames.first())
        assertTrue(match.imageNames.contains("sample_sku_01"))
    }

    @Test
    fun rejectsADifferentModelInsteadOfUsingItsProductImage() {
        val match = WatchDeviceImageCatalog.match(
            productDescription(
                bluetoothNames = listOf("HUAWEI SAMPLE-", "SAMPLE-"),
                defaultImage = "sample_default",
            ),
            "HUAWEI OTHER-1A2B",
        )

        assertNull(match)
    }

    @Test
    fun matchesThePairModelBluetoothNameUsedByOtherProducts() {
        val description = """
            {
              "wear_device_info": {
                "pair_model_bt_name": ["HUAWEI WATCH SAMPLE PRO"],
                "home_img_new": "sample_pro_default",
                "product": {
                  "product_default": {
                    "home_background_image_sku": ["sample_pro_sku"]
                  }
                }
              }
            }
        """.trimIndent()

        val match = WatchDeviceImageCatalog.match(
            description,
            "HUAWEI WATCH SAMPLE PRO-4A3",
        )

        assertNotNull(match)
        assertEquals("sample_pro_default", match!!.imageNames.first())
    }

    @Test
    fun fallsBackToTheDeviceNpsNameWhenBluetoothPrefixesAreUnavailable() {
        val match = WatchDeviceImageCatalog.match(
            productDescription(
                bluetoothNames = emptyList(),
                npsName = "SAMPLEFIT",
                defaultImage = "sample_default",
            ),
            "HUAWEI SAMPLEFIT-9F",
        )

        assertNotNull(match)
        assertEquals("sample_default", match!!.imageNames.single())
    }

    @Test
    fun selectsTheModelSpecificDescriptionFromSeveralCachedProducts() {
        val descriptions = listOf(
            productDescription(
                bluetoothNames = listOf("HUAWEI OTHER-"),
                defaultImage = "other_default",
            ),
            productDescription(
                bluetoothNames = listOf("HUAWEI SAMPLE-"),
                defaultImage = "sample_default",
            ),
        )

        val best = WatchDeviceImageCatalog.selectBest(descriptions, "SAMPLE-1A2B")

        assertNotNull(best)
        assertEquals(1, best!!.index)
        assertEquals("sample_default", best.match.imageNames.first())
    }

    @Test
    fun ignoresUnsafeImageReferencesAndNormalizesSupportedExtensions() {
        val match = WatchDeviceImageCatalog.match(
            """
            {
              "wear_device_info": {
                "bluetooth_name": ["HUAWEI SAMPLE-"],
                "home_img_new": "../private/secret",
                "entry_img": "https://example.invalid/watch.png",
                "des_img": ["sample_photo.png", "sample_photo.webp"]
              }
            }
            """.trimIndent(),
            "HUAWEI SAMPLE-1A2B",
        )

        assertNotNull(match)
        assertEquals(listOf("sample_photo"), match!!.imageNames)
    }

    private fun productDescription(
        bluetoothNames: List<String>,
        defaultImage: String,
        skuImages: List<String> = emptyList(),
        npsName: String? = null,
    ): String {
        val names = bluetoothNames.joinToString(",") { "\"$it\"" }
        val skus = skuImages.joinToString(",") { "\"$it\"" }
        val nps = npsName?.let { "\"nps_name\":\"$it\"," }.orEmpty()
        return """
            {
              "name": [{"en_us": "HUAWEI SAMPLE PRODUCT"}],
              "wear_device_info": {
                "bluetooth_name": [$names],
                $nps
                "entry_img": "$defaultImage",
                "home_img_new": "$defaultImage",
                "product": {
                  "product_default": {
                    "home_background_image_sku": [$skus]
                  }
                }
              }
            }
        """.trimIndent()
    }
}
