package me.rerere.rikkahub.data.st.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TavernResourceRouteFallbackTest {

    @Test
    fun convertsAllSupportedJsDelivrSubdomainsToGitHubRaw() {
        val hosts = listOf("cdn", "gcore", "fastly", "testingcf", "originfastly")
        for (host in hosts) {
            val url = "https://$host.jsdelivr.net/gh/example-org/sample-repo@main/%E8%B5%AB%E5%A4%9C_%E6%97%A5%E5%B8%B8_2.png"
            assertEquals(
                "https://raw.githubusercontent.com/example-org/sample-repo/main/%E8%B5%AB%E5%A4%9C_%E6%97%A5%E5%B8%B8_2.png",
                TavernResourceRoute.jsDelivrToGitHubRawFallback(url),
            )
        }
    }

    @Test
    fun stripsQueryAndFragmentAndHandlesNestedPaths() {
        val url = "https://testingcf.jsdelivr.net/gh/owner/repo@v1.2.3/assets/portraits/hero.webp?cache=1#top"
        assertEquals(
            "https://raw.githubusercontent.com/owner/repo/v1.2.3/assets/portraits/hero.webp",
            TavernResourceRoute.jsDelivrToGitHubRawFallback(url),
        )
    }

    @Test
    fun returnsNullForNonGitHubOrMissingRefUrls() {
        assertNull(TavernResourceRoute.jsDelivrToGitHubRawFallback("https://raw.githubusercontent.com/owner/repo/main/a.png"))
        assertNull(TavernResourceRoute.jsDelivrToGitHubRawFallback("https://cdn.jsdelivr.net/npm/lodash@4.17.21/lodash.min.js"))
        assertNull(TavernResourceRoute.jsDelivrToGitHubRawFallback("https://cdn.jsdelivr.net/gh/owner/repo/a.png"))
        assertNull(TavernResourceRoute.jsDelivrToGitHubRawFallback("https://example.com/a.png"))
        assertNull(TavernResourceRoute.jsDelivrToGitHubRawFallback(""))
    }
}
