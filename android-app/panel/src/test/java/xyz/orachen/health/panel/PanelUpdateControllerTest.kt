package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PanelUpdateControllerTest {
    @Test
    fun comparesSemanticVersionsAndBuildCodes() {
        assertTrue(PanelUpdateVersion.compareSemver("v1.6.16", "1.6.15") > 0)
        assertTrue(PanelUpdateVersion.compareSemver("v1.10.0", "1.6.15") > 0)
        assertTrue(PanelUpdateVersion.compareSemver("v2.0.0", "2.0.0-alpha1") > 0)
        assertEquals(0, PanelUpdateVersion.compareSemver("v1.6.15", "1.6.15"))
        assertTrue(PanelUpdateVersion.compareSemver("v1.6.0", "1.6.15") < 0)

        assertFalse(PanelUpdateVersion.isNewer("1.6.15", 89L, "1.6.15", 89L))
        assertTrue(PanelUpdateVersion.isNewer("1.6.15", 90L, "1.6.15", 89L))
        assertFalse(PanelUpdateVersion.isNewer("1.6.14", 95L, "1.6.15", 89L))
    }

    @Test
    fun parsesGitHubLatestReleaseAndMatchesPanelApkAsset() {
        val sampleJson = """
            {
              "tag_name": "v1.6.16",
              "name": "Health Panel v1.6.16",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-21T02:00:00Z",
              "html_url": "https://github.com/CCCche/huawei-health-panel/releases/tag/v1.6.16",
              "body": "• **启动自动检测更新**：无更新或失败时静默不打扰。",
              "assets": [
                {
                  "name": "checksums.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/CCCche/huawei-health-panel/releases/download/v1.6.16/checksums.txt"
                },
                {
                  "name": "health-panel-v1.6.16-vc90.apk",
                  "size": 26580000,
                  "browser_download_url": "https://github.com/CCCche/huawei-health-panel/releases/download/v1.6.16/health-panel-v1.6.16-vc90.apk"
                }
              ]
            }
        """.trimIndent()

        val newer = PanelUpdateVersion.parseRelease(sampleJson, "1.6.15", 89L)
        assertTrue(newer.hasUpdate)
        assertEquals("v1.6.16", newer.tagName)
        assertEquals("1.6.16", newer.versionName)
        assertEquals("health-panel-v1.6.16-vc90.apk", newer.apkName)
        assertEquals(90L, newer.apkVersionCode)
        assertEquals(26580000L, newer.apkSize)

        val current = PanelUpdateVersion.parseRelease(sampleJson, "1.6.16", 90L)
        assertFalse(current.hasUpdate)
    }

    @Test(expected = IOException::class)
    fun rejectsDraftOrPrereleasePayload() {
        val draftJson = """
            {
              "tag_name": "v2.0.0-alpha2",
              "prerelease": true,
              "html_url": "https://github.com/CCCche/huawei-health-panel/releases/tag/v2.0.0-alpha2"
            }
        """.trimIndent()
        PanelUpdateVersion.parseRelease(draftJson, "1.6.15", 89L)
    }

    @Test
    fun enforcesHttpsGitHubRepositoryDownloadAllowlist() {
        assertTrue(
            PanelUpdateVersion.isAllowedDownloadUrl(
                "https://github.com/CCCche/huawei-health-panel/releases/download/v1.6.15/health-panel-v1.6.15-vc89.apk",
            ),
        )
        assertTrue(
            PanelUpdateVersion.isAllowedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/12345",
            ),
        )
        assertFalse(
            PanelUpdateVersion.isAllowedDownloadUrl(
                "http://github.com/CCCche/huawei-health-panel/releases",
            ),
        )
        assertFalse(
            PanelUpdateVersion.isAllowedDownloadUrl(
                "https://github.com/evil-org/huawei-health-panel/releases",
            ),
        )
        assertFalse(PanelUpdateVersion.isAllowedDownloadUrl("javascript:alert(1)"))
    }
}
