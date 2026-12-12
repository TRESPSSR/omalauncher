package dev.omalauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LauncherUpdatesTest {
    @Test fun picksNewestExtendedReleaseAndIgnoresLegacyTags() {
        val json =
            """
            [
              {"tag_name":"v1.18.0-rc1","prerelease":true,"draft":false,"html_url":"https://example.com/rc","assets":[]},
              {"tag_name":"v1.19.2","prerelease":false,"draft":false,"html_url":"https://example.com/old-ksu","assets":[]},
              {"tag_name":"ksu-v1.17.0","prerelease":false,"draft":false,"html_url":"https://example.com/legacy","assets":[]},
              {"tag_name":"v1.17.0","prerelease":false,"draft":false,"html_url":"https://example.com/upstream","assets":[]},
              {
                "tag_name":"v1.17.0-ext.2",
                "prerelease":false,
                "draft":false,
                "html_url":"https://example.com/ext2",
                "assets":[
                  {"name":"omalauncher-foss.apk","browser_download_url":"https://example.com/foss.apk"},
                  {"name":"omalauncher-extended.apk","browser_download_url":"https://example.com/extended.apk"}
                ]
              }
            ]
            """.trimIndent()
        val found = LauncherUpdates.newerRelease(json, "1.17.0-ext.1")
        assertEquals("1.17.0-ext.2", found?.version)
        assertEquals("https://example.com/extended.apk", found?.apkUrl)
        assertNull(LauncherUpdates.newerRelease(json, "1.17.0-ext.2"))
        assertNull(LauncherUpdates.newerRelease("""[{"tag_name":"v1.17.0","prerelease":false,"draft":false,"html_url":"https://example.com/up","assets":[]}]""", "1.17.0-ext.1"))
        assertNull(LauncherUpdates.newerRelease("""[{"tag_name":"ksu-v1.17.0","prerelease":false,"draft":false,"html_url":"https://example.com/ksu","assets":[]}]""", "1.17.0-ext.1"))
        val nextMinor = """[{"tag_name":"v1.18.0-ext.1","prerelease":false,"draft":false,"html_url":"https://example.com/18","assets":[]}]"""
        assertEquals("1.18.0-ext.1", LauncherUpdates.newerRelease(nextMinor, "1.17.0-ext.9")?.version)
    }

    @Test fun installSelfScriptPassesPositionalArgsWithoutBrokenQuotes() {
        val script = LauncherUpdates.installSelfScript("/cache/a'b/app.apk", "/data/local/tmp/ota'x.apk", "dev.omalauncher")
        assert(script.contains("'sleep 1; pm install -r \"\$1\" && am start -n \"\$2/.MainActivity\"; rm -f \"\$1\"' _ "))
        assert(script.contains("'/data/local/tmp/ota'\\''x.apk' 'dev.omalauncher'"))
    }
}
